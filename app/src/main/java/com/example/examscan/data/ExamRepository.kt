package com.example.examscan.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.example.examscan.diagnostics.DiagnosticCategory
import com.example.examscan.diagnostics.Diagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

sealed interface UndoSnapshot {
    val label: String

    data class DeletedPage(
        override val label: String,
        val page: PageEntity,
        val trashedOriginal: File,
        val trashedLabeled: File
    ) : UndoSnapshot

    data class DeletedPapers(
        override val label: String,
        val items: List<TrashedPaper>
    ) : UndoSnapshot
}

data class TrashedPaper(
    val paper: PaperEntity,
    val pages: List<TrashedPage>
)

data class TrashedPage(
    val page: PageEntity,
    val trashedOriginal: File,
    val trashedLabeled: File
)

class ExamRepository(
    private val context: Context,
    private val exams: ExamDao,
    private val papers: PaperDao,
    private val pages: PageDao,
    private val database: AppDatabase? = null
) {
    fun observeExams() = exams.observeAll()
    fun observeExam(id: Long) = exams.observe(id)
    fun observePapers(examId: Long) = papers.observeForExam(examId)
    fun observePages(paperId: Long) = pages.observeForPaper(paperId)
    suspend fun getPage(pageId: Long) = withContext(Dispatchers.IO) { pages.get(pageId) }

    suspend fun getDuplicateHashes(examId: Long): Set<String> = withContext(Dispatchers.IO) {
        pages.getDuplicateHashesForExam(examId).toSet()
    }

    suspend fun createExam(name: String, date: String, pagesPerPaper: Int): Long =
        exams.insert(ExamEntity(name = name.trim(), examDate = date.trim(), pagesPerPaper = pagesPerPaper))

    suspend fun deleteExam(e: ExamEntity) = withContext(Dispatchers.IO) {
        val allPapers = papers.getForExam(e.id)
        allPapers.flatMap { it.pages }.forEach { deletePageFiles(it) }
        deleteExamFiles(e.id)
        exams.delete(e)
    }

    suspend fun deletePaper(p: PaperEntity) = withContext(Dispatchers.IO) {
        val paperPages = pages.getForPaper(p.id)
        paperPages.forEach { deletePageFiles(it) }
        papers.delete(p)
        pruneEmptyParentDirs(paperPages.map { File(it.originalPath).parentFile })
    }

    suspend fun deletePaperWithUndo(p: PaperEntity): UndoSnapshot.DeletedPapers = withContext(Dispatchers.IO) {
        deletePapersWithUndo(listOf(p))
    }

    suspend fun deletePapersWithUndo(targets: List<PaperEntity>): UndoSnapshot.DeletedPapers =
        withContext(Dispatchers.IO) {
            val trashDir = File(context.cacheDir, "trash/batch_${System.nanoTime()}").apply { mkdirs() }
            val trashedItems = mutableListOf<TrashedPaper>()
            runInTx {
                targets.forEach { paper ->
                    val currentPages = pages.getForPaper(paper.id)
                    val trashedPages = currentPages.map { pg ->
                        val o = moveToTrash(File(pg.originalPath), trashDir, "p${paper.id}_${pg.id}_orig.jpg")
                        val l = moveToTrash(File(pg.labeledPath), trashDir, "p${paper.id}_${pg.id}_lab.jpg")
                        TrashedPage(pg, o, l)
                    }
                    trashedItems += TrashedPaper(paper, trashedPages)
                    papers.delete(paper)
                }
            }
            val label = if (targets.size == 1) {
                "Deleted ${targets.first().effectiveTitle()}"
            } else {
                "Deleted ${targets.size} papers"
            }
            UndoSnapshot.DeletedPapers(label = label, items = trashedItems)
        }

    suspend fun clearAllData() = withContext(Dispatchers.IO) {
        exams.deleteAll()
        File(context.filesDir, "scans").deleteRecursively()
        File(context.cacheDir, "exports").deleteRecursively()
        File(context.cacheDir, "trash").deleteRecursively()
    }

    suspend fun addSinglePaper(
        examId: Long,
        uris: List<Uri>,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Long = withContext(Dispatchers.IO) {
        val expected = exams.get(examId)?.pagesPerPaper ?: error("Exam not found")
        require(uris.isNotEmpty()) { "A paper must contain at least one page" }
        require(uris.size <= expected) { "Paper is limited to $expected page(s)" }
        ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

        val started = System.currentTimeMillis()
        val operationId = Diagnostics.operationStarted(
            DiagnosticCategory.STORAGE,
            "save_paper",
            mapOf("page_count" to uris.size)
        )
        val n = papers.nextNumber(examId)
        val order = papers.nextSortOrder(examId)
        val pid = papers.insert(PaperEntity(examId = examId, paperNumber = n, sortOrder = order))
        val createdFiles = mutableListOf<File>()
        try {
            uris.forEachIndexed { i, u ->
                val pair = savePage(examId, pid, n, i + 1, u)
                createdFiles += File(pair.originalPath)
                createdFiles += File(pair.labeledPath)
                onProgress(i + 1, uris.size)
            }
            Diagnostics.operationFinished(
                DiagnosticCategory.STORAGE,
                "save_paper",
                operationId,
                started,
                mapOf("page_count" to uris.size)
            )
            pid
        } catch (failure: Throwable) {
            Diagnostics.operationFailed(DiagnosticCategory.STORAGE, "save_paper", operationId, started, failure)
            Diagnostics.log(
                DiagnosticCategory.STORAGE,
                "paper_import_rolled_back",
                mapOf("page_count" to uris.size),
                failure
            )
            createdFiles.forEach { it.delete() }
            pruneEmptyParentDirs(createdFiles.map { it.parentFile })
            papers.get(pid)?.let { papers.delete(it) }
            throw failure
        }
    }

    suspend fun addBulk(
        examId: Long,
        pagesPerPaper: Int,
        uris: List<Uri>,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): List<Long> = withContext(Dispatchers.IO) {
        require(pagesPerPaper > 0) { "Pages per paper must be greater than zero" }
        if (uris.isEmpty()) return@withContext emptyList()
        ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

        val total = uris.size
        var done = 0
        val ids = mutableListOf<Long>()
        val remaining = uris.toMutableList()
        val createdPageIds = mutableListOf<Long>()
        val createdPaperIds = mutableListOf<Long>()
        val createdFiles = mutableListOf<File>()

        try {
            val last = papers.getForExam(examId).maxByOrNull { it.paper.paperNumber }
            if (last != null && last.pages.size < pagesPerPaper && remaining.isNotEmpty()) {
                val fill = minOf(pagesPerPaper - last.pages.size, remaining.size)
                repeat(fill) { index ->
                    val saved = savePage(
                        examId,
                        last.paper.id,
                        last.paper.paperNumber,
                        last.pages.size + index + 1,
                        remaining.removeAt(0)
                    )
                    createdPageIds += saved.id
                    createdFiles += File(saved.originalPath)
                    createdFiles += File(saved.labeledPath)
                    done++
                    onProgress(done, total)
                }
                papers.update(last.paper.copy(updatedAt = System.currentTimeMillis()))
                ids += last.paper.id
            }

            ExamFileRules.groupPages(remaining, pagesPerPaper).forEach { group ->
                val newPaperId = addSinglePaper(examId, group) { cur, _ ->
                    onProgress(done + cur, total)
                }
                done += group.size
                createdPaperIds += newPaperId
                ids += newPaperId
            }
            ids
        } catch (failure: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "bulk_import_rolled_back", error = failure)
            createdPageIds.forEach { id -> pages.get(id)?.let { pages.delete(it) } }
            createdPaperIds.forEach { id ->
                papers.get(id)?.let { p ->
                    pages.getForPaper(p.id).forEach { deletePageFiles(it) }
                    papers.delete(p)
                }
            }
            createdFiles.forEach { it.delete() }
            pruneEmptyParentDirs(createdFiles.map { it.parentFile })
            throw failure
        }
    }

    suspend fun replacePage(pageId: Long, uri: Uri) = withContext(Dispatchers.IO) {
        ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
        val old = pages.get(pageId) ?: return@withContext
        val paper = papers.get(old.paperId) ?: return@withContext
        val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, old.pageNumber)
        try {
            runInTx {
                pages.update(
                    old.copy(
                        originalPath = saved.originalPath,
                        labeledPath = saved.labeledPath,
                        contentHash = saved.contentHash,
                        createdAt = System.currentTimeMillis(),
                        editRotation = 0,
                        editStraighten = 0f,
                        editFilter = "ORIGINAL",
                        editContrast = 1f,
                        editBrightness = 0f,
                        editCropLeft = 0f,
                        editCropTop = 0f,
                        editCropRight = 0f,
                        editCropBottom = 0f
                    )
                )
                papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
            }
            File(old.originalPath).delete()
            File(old.labeledPath).delete()
        } catch (failure: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "retake_rolled_back", error = failure)
            File(saved.originalPath).delete()
            File(saved.labeledPath).delete()
            throw failure
        }
    }

    suspend fun insertPage(paperId: Long, afterPage: Int, uri: Uri) = withContext(Dispatchers.IO) {
        ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
        val paper = papers.get(paperId) ?: return@withContext
        val current = pages.getForPaper(paperId)
        val expected = exams.get(paper.examId)?.pagesPerPaper ?: error("Exam not found")
        require(current.size < expected) { "Paper already has its maximum of $expected page(s)" }

        val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, afterPage + 1)
        try {
            runInTx {
                current.filter { it.pageNumber > afterPage }
                    .sortedByDescending { it.pageNumber }
                    .forEach { pages.update(it.copy(pageNumber = it.pageNumber + 1)) }
                pages.insert(
                    PageEntity(
                        paperId = paper.id,
                        pageNumber = afterPage + 1,
                        originalPath = saved.originalPath,
                        labeledPath = saved.labeledPath,
                        contentHash = saved.contentHash
                    )
                )
                papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
            }
            relabelPaper(paper)
        } catch (failure: Throwable) {
            File(saved.originalPath).delete()
            File(saved.labeledPath).delete()
            throw failure
        }
    }

    suspend fun deletePage(page: PageEntity) = withContext(Dispatchers.IO) {
        val paper = papers.get(page.paperId) ?: return@withContext
        deletePageFiles(page)
        runInTx {
            pages.delete(page)
            renumberPages(paper.id)
            papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
        }
        relabelPaper(paper)
    }

    suspend fun deletePageWithUndo(page: PageEntity): UndoSnapshot.DeletedPage? =
        withContext(Dispatchers.IO) {
            val paper = papers.get(page.paperId) ?: return@withContext null
            val trashDir = File(context.cacheDir, "trash/page_${System.nanoTime()}").apply { mkdirs() }
            val trashedOrig = moveToTrash(File(page.originalPath), trashDir, "pg_${page.id}_orig.jpg")
            val trashedLab = moveToTrash(File(page.labeledPath), trashDir, "pg_${page.id}_lab.jpg")
            runInTx {
                pages.delete(page)
                renumberPages(paper.id)
                papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
            }
            UndoSnapshot.DeletedPage(
                label = "Deleted page ${page.pageNumber}",
                page = page,
                trashedOriginal = trashedOrig,
                trashedLabeled = trashedLab
            )
        }

    suspend fun undo(snapshot: UndoSnapshot): Boolean = withContext(Dispatchers.IO) {
        when (snapshot) {
            is UndoSnapshot.DeletedPage -> {
                val paper = papers.get(snapshot.page.paperId) ?: return@withContext false
                restoreFromTrash(snapshot.trashedOriginal, File(snapshot.page.originalPath))
                restoreFromTrash(snapshot.trashedLabeled, File(snapshot.page.labeledPath))
                runInTx {
                    val current = pages.getForPaper(paper.id)
                    val insertPos = snapshot.page.pageNumber.coerceIn(1, current.size + 1)
                    current.filter { it.pageNumber >= insertPos }
                        .sortedByDescending { it.pageNumber }
                        .forEach { pages.update(it.copy(pageNumber = it.pageNumber + 1)) }
                    pages.insert(snapshot.page.copy(pageNumber = insertPos))
                    papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                }
                snapshot.trashedOriginal.parentFile?.deleteRecursively()
                true
            }

            is UndoSnapshot.DeletedPapers -> {
                runInTx {
                    snapshot.items.forEach { item ->
                        if (exams.get(item.paper.examId) == null) return@forEach
                        papers.insert(item.paper)
                        item.pages.forEach { tp ->
                            restoreFromTrash(tp.trashedOriginal, File(tp.page.originalPath))
                            restoreFromTrash(tp.trashedLabeled, File(tp.page.labeledPath))
                            pages.insert(tp.page)
                        }
                    }
                }
                snapshot.items.firstOrNull()?.pages?.firstOrNull()?.trashedOriginal?.parentFile?.deleteRecursively()
                true
            }
        }
    }

    suspend fun renamePaper(paperId: Long, newDisplayName: String) = withContext(Dispatchers.IO) {
        val paper = papers.get(paperId) ?: return@withContext
        papers.update(
            paper.copy(
                displayName = newDisplayName.trim().take(80),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun reorderPapers(examId: Long, orderedPaperIds: List<Long>) = withContext(Dispatchers.IO) {
        runInTx {
            orderedPaperIds.forEachIndexed { index, id ->
                val p = papers.get(id)
                if (p != null && p.examId == examId) {
                    papers.update(p.copy(sortOrder = index + 1, updatedAt = System.currentTimeMillis()))
                }
            }
        }
    }

    suspend fun reorderPages(paperId: Long, orderedPageIds: List<Long>) = withContext(Dispatchers.IO) {
        val paper = papers.get(paperId) ?: return@withContext
        runInTx {
            val current = pages.getForPaper(paperId).associateBy { it.id }
            orderedPageIds.mapNotNull { current[it] }.forEachIndexed { index, page ->
                pages.update(page.copy(pageNumber = index + 1))
            }
            papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun movePageToPaper(pageId: Long, targetPaperId: Long) = withContext(Dispatchers.IO) {
        val page = pages.get(pageId) ?: return@withContext
        if (page.paperId == targetPaperId) return@withContext
        val sourcePaper = papers.get(page.paperId) ?: return@withContext
        val targetPaper = papers.get(targetPaperId) ?: return@withContext
        require(sourcePaper.examId == targetPaper.examId) { "Cannot move pages across different exams" }

        runInTx {
            val targetPages = pages.getForPaper(targetPaperId)
            pages.update(page.copy(paperId = targetPaperId, pageNumber = targetPages.size + 1))
            renumberPages(sourcePaper.id)
            papers.update(sourcePaper.copy(updatedAt = System.currentTimeMillis()))
            papers.update(targetPaper.copy(updatedAt = System.currentTimeMillis()))
        }
        val movedPage = pages.get(pageId)
        if (movedPage != null) {
            ImageProcessor.renderEditedAndLabeled(
                context = context,
                original = File(movedPage.originalPath),
                output = File(movedPage.labeledPath),
                label = ExamFileRules.paperLabel(targetPaper.paperNumber),
                edits = movedPage.editParams()
            )
        }
    }

    suspend fun mergePapers(examId: Long, paperIds: List<Long>): Long = withContext(Dispatchers.IO) {
        val ordered = paperIds.distinct().mapNotNull { papers.get(it) }.filter { it.examId == examId }
        require(ordered.size >= 2) { "Select at least two papers to merge" }
        val destination = ordered.first()
        val others = ordered.drop(1)

        val movedPages = mutableListOf<PageEntity>()
        runInTx {
            var nextPageNo = pages.getForPaper(destination.id).size + 1
            others.forEach { other ->
                val otherPages = pages.getForPaper(other.id).sortedBy { it.pageNumber }
                otherPages.forEach { pg ->
                    val updated = pg.copy(paperId = destination.id, pageNumber = nextPageNo++)
                    pages.update(updated)
                    movedPages += updated
                }
                papers.delete(other)
            }
            papers.update(destination.copy(updatedAt = System.currentTimeMillis()))
        }
        val label = ExamFileRules.paperLabel(destination.paperNumber)
        movedPages.forEach { pg ->
            if (File(pg.originalPath).isFile) {
                ImageProcessor.renderEditedAndLabeled(
                    context = context,
                    original = File(pg.originalPath),
                    output = File(pg.labeledPath),
                    label = label,
                    edits = pg.editParams()
                )
            }
        }
        destination.id
    }

    suspend fun splitPaper(paperId: Long, splitAfterPageNumber: Int): Long = withContext(Dispatchers.IO) {
        val source = papers.get(paperId) ?: error("Paper not found")
        val allPages = pages.getForPaper(paperId).sortedBy { it.pageNumber }
        val tail = allPages.filter { it.pageNumber > splitAfterPageNumber }
        require(splitAfterPageNumber >= 1 && tail.isNotEmpty()) {
            "Choose a page before the last page to split"
        }

        val nextNum = papers.nextNumber(source.examId)
        val nextOrder = source.sortOrder + 1
        var newPaperId = 0L
        val movedPages = mutableListOf<PageEntity>()

        runInTx {
            // Bump sortOrder of subsequent papers cleanly to keep the split pair adjacent.
            papers.getForExam(source.examId)
                .map { it.paper }
                .filter { it.id != source.id && it.sortOrder >= nextOrder }
                .forEach { papers.update(it.copy(sortOrder = it.sortOrder + 1)) }

            newPaperId = papers.insert(
                PaperEntity(
                    examId = source.examId,
                    paperNumber = nextNum,
                    sortOrder = nextOrder
                )
            )
            tail.forEachIndexed { idx, pg ->
                val updated = pg.copy(paperId = newPaperId, pageNumber = idx + 1)
                pages.update(updated)
                movedPages += updated
            }
            renumberPages(source.id)
            papers.update(source.copy(updatedAt = System.currentTimeMillis()))
        }

        val newLabel = ExamFileRules.paperLabel(nextNum)
        movedPages.forEach { pg ->
            if (File(pg.originalPath).isFile) {
                ImageProcessor.renderEditedAndLabeled(
                    context = context,
                    original = File(pg.originalPath),
                    output = File(pg.labeledPath),
                    label = newLabel,
                    edits = pg.editParams()
                )
            }
        }
        newPaperId
    }

    suspend fun applyPageEdits(
        pageId: Long,
        rotation: Int,
        filter: String,
        cropPercent: Int
    ) {
        val c = (cropPercent.coerceIn(0, 25) / 100f)
        applyPageEdits(
            pageId = pageId,
            edits = PageEditParams(
                rotation = rotation,
                filter = filter,
                cropLeft = c,
                cropTop = c,
                cropRight = c,
                cropBottom = c
            )
        )
    }

    suspend fun applyPageEdits(pageId: Long, edits: PageEditParams) = withContext(Dispatchers.IO) {
        ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
        val page = pages.get(pageId) ?: error("Page not found")
        val paper = papers.get(page.paperId) ?: error("Paper not found")
        val normalized = edits.normalized()
        val original = File(page.originalPath)
        require(original.isFile) { "Original scan file is missing" }

        ImageProcessor.renderEditedAndLabeled(
            context = context,
            original = original,
            output = File(page.labeledPath),
            label = ExamFileRules.paperLabel(paper.paperNumber),
            edits = normalized
        )
        runInTx {
            pages.update(
                page.copy(
                    editRotation = normalized.rotation,
                    editStraighten = normalized.straighten,
                    editFilter = normalized.filter,
                    editContrast = normalized.contrast,
                    editBrightness = normalized.brightness,
                    editCropLeft = normalized.cropLeft,
                    editCropTop = normalized.cropTop,
                    editCropRight = normalized.cropRight,
                    editCropBottom = normalized.cropBottom
                )
            )
            papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
        }
        Diagnostics.log(
            DiagnosticCategory.DOCUMENT_QUALITY,
            "page_edit_applied",
            mapOf(
                "rotation" to normalized.rotation,
                "straighten" to normalized.straighten,
                "filter" to normalized.filter,
                "contrast" to normalized.contrast,
                "brightness" to normalized.brightness
            )
        )
    }

    suspend fun resetPageEdits(pageId: Long) = applyPageEdits(pageId, PageEditParams())

    private suspend fun savePage(
        examId: Long,
        paperId: Long,
        paperNo: Int,
        pageNo: Int,
        uri: Uri
    ): PageEntity {
        val saved = copyAndLabel(uri, examId, paperNo, pageNo)
        return try {
            val entity = PageEntity(
                paperId = paperId,
                pageNumber = pageNo,
                originalPath = saved.originalPath,
                labeledPath = saved.labeledPath,
                contentHash = saved.contentHash
            )
            val id = pages.insert(entity)
            entity.copy(id = id)
        } catch (failure: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "page_database_insert_failed", error = failure)
            File(saved.originalPath).delete()
            File(saved.labeledPath).delete()
            throw failure
        }
    }

    private data class SavedPageFiles(
        val originalPath: String,
        val labeledPath: String,
        val contentHash: String
    )

    private fun copyAndLabel(uri: Uri, examId: Long, paperNo: Int, pageNo: Int): SavedPageFiles {
        val started = System.currentTimeMillis()
        val operationId = Diagnostics.operationStarted(
            DiagnosticCategory.STORAGE,
            "copy_and_label_page",
            mapOf("page_number" to pageNo)
        )
        val dir = File(context.filesDir, "scans/exam_$examId/paper_$paperNo").apply { mkdirs() }
        val token = "${System.currentTimeMillis()}_${System.nanoTime() % 100_000}"
        val original = File(dir, "page_${pageNo}_${token}_original.jpg")
        val labeled = File(dir, "page_${pageNo}_${token}_labeled.jpg")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Cannot open scan")
            input.use { source ->
                original.outputStream().use { out ->
                    source.copyTo(out)
                    out.flush()
                }
            }
            require(ImageProcessor.isReadableImage(original)) { "Scanned image is empty or corrupted" }
            val hash = ImageProcessor.computeSha256(original)
            ImageProcessor.renderEditedAndLabeled(
                context = context,
                original = original,
                output = labeled,
                label = ExamFileRules.paperLabel(paperNo)
            )
            Diagnostics.operationFinished(
                DiagnosticCategory.STORAGE,
                "copy_and_label_page",
                operationId,
                started,
                mapOf("input_bytes" to original.length(), "output_bytes" to labeled.length(), "page_number" to pageNo)
            )
            return SavedPageFiles(original.absolutePath, labeled.absolutePath, hash)
        } catch (failure: Throwable) {
            Diagnostics.operationFailed(DiagnosticCategory.STORAGE, "copy_and_label_page", operationId, started, failure)
            Diagnostics.log(DiagnosticCategory.STORAGE, "image_write_failed", error = failure)
            original.delete()
            labeled.delete()
            throw failure
        }
    }

    private suspend fun relabelPaper(paper: PaperEntity) {
        val label = ExamFileRules.paperLabel(paper.paperNumber)
        pages.getForPaper(paper.id).forEach { p ->
            val orig = File(p.originalPath)
            if (orig.isFile) {
                ImageProcessor.renderEditedAndLabeled(
                    context = context,
                    original = orig,
                    output = File(p.labeledPath),
                    label = label,
                    edits = p.editParams()
                )
            }
        }
        papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
    }

    private suspend fun renumberPages(paperId: Long) {
        pages.getForPaper(paperId).sortedBy { it.pageNumber }.forEachIndexed { idx, pg ->
            if (pg.pageNumber != idx + 1) {
                pages.update(pg.copy(pageNumber = idx + 1))
            }
        }
    }

    suspend fun exportPdf(examId: Long): Uri = exportWithOptions(
        examId,
        ExportOptions(format = ExportFormat.PDF, includeLabeled = true)
    ).uri

    suspend fun exportImagesZip(examId: Long): Uri = exportWithOptions(
        examId,
        ExportOptions(format = ExportFormat.ZIP, includeLabeled = true)
    ).uri

    suspend fun exportWithOptions(
        examId: Long,
        options: ExportOptions,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): ExportResult = withContext(Dispatchers.IO) {
        ImageProcessor.ensureStorageAvailable(context.cacheDir, ImageProcessor.MIN_FREE_BYTES_EXPORT)
        val exam = exams.get(examId) ?: error("Exam not found")
        val rawPapers = papers.getForExam(examId)
            .filter { options.selectedPaperIds == null || it.paper.id in options.selectedPaperIds }
            .sortedWith(compareBy<PaperWithPages> { it.paper.sortOrder }.thenBy { it.paper.paperNumber })

        val totalPages = rawPapers.sumOf { it.pages.size }
        check(totalPages > 0) { "Exam has no scanned pages" }

        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val ext = if (options.format == ExportFormat.PDF) "pdf" else "zip"
        val baseRaw = options.customFileName.ifBlank {
            if (options.format == ExportFormat.PDF) "${exam.name}_${exam.examDate}"
            else "${exam.name}_${exam.examDate}_images"
        }
        val safeBase = ExamFileRules.safeFileName(baseRaw).removeSuffix(".$ext")
        val targetFile = ExamFileRules.uniqueFile(dir, "$safeBase.$ext")
        val tempFile = File(dir, "${targetFile.name}.tmp.$ext")

        try {
            val exportedCount = if (options.format == ExportFormat.PDF) {
                writeValidatedPdf(rawPapers, options, tempFile, totalPages, onProgress)
            } else {
                writeValidatedZip(rawPapers, options, tempFile, totalPages, onProgress)
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            val mime = if (options.format == ExportFormat.PDF) "application/pdf" else "application/zip"
            Diagnostics.log(
                DiagnosticCategory.STORAGE,
                if (options.format == ExportFormat.PDF) "pdf_export_complete" else "zip_export_complete",
                mapOf("page_count" to exportedCount, "bytes" to targetFile.length(), "labeled" to options.includeLabeled)
            )
            ExportResult(
                uri = uri(targetFile),
                format = options.format,
                fileName = targetFile.name,
                mimeType = mime,
                pageCount = exportedCount,
                sizeBytes = targetFile.length()
            )
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun writeValidatedPdf(
        paperList: List<PaperWithPages>,
        options: ExportOptions,
        tempFile: File,
        totalPages: Int,
        onProgress: (Int, Int) -> Unit
    ): Int {
        val preset = options.pdfQuality
        val doc = PdfDocument()
        var index = 0
        try {
            paperList.forEach { pw ->
                pw.pages.sortedBy { it.pageNumber }.forEach { p ->
                    val path = if (options.includeLabeled) p.labeledPath else p.originalPath
                    val srcFile = File(path)
                    if (!srcFile.isFile) return@forEach
                    val bm = ImageProcessor.decodeSampledBitmap(srcFile, preset.maxDimension)
                    val pdfPageWidth = (preset.maxDimension * 0.707f).toInt().coerceAtLeast(595)
                    val pdfPageHeight = preset.maxDimension.coerceAtLeast(842)
                    val page = doc.startPage(
                        PdfDocument.PageInfo.Builder(pdfPageWidth, pdfPageHeight, index + 1).create()
                    )
                    val canvas = page.canvas
                    val scale = minOf(pdfPageWidth.toFloat() / bm.width, pdfPageHeight.toFloat() / bm.height)
                    val w = bm.width * scale
                    val h = bm.height * scale
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(
                        bm,
                        null,
                        RectF((pdfPageWidth - w) / 2f, (pdfPageHeight - h) / 2f, (pdfPageWidth + w) / 2f, (pdfPageHeight + h) / 2f),
                        Paint(Paint.FILTER_BITMAP_FLAG)
                    )
                    doc.finishPage(page)
                    bm.recycle()
                    index++
                    onProgress(index, totalPages)
                }
            }
            check(index > 0) { "No readable scanned pages found to export" }
            tempFile.outputStream().use { doc.writeTo(it); it.flush() }
        } finally {
            doc.close()
        }
        // Validate PDF magic header and non-trivial output size.
        val header = ByteArray(5)
        tempFile.inputStream().use { it.read(header) }
        check(tempFile.length() > 100L && String(header, Charsets.US_ASCII) == "%PDF-") {
            "Generated PDF failed integrity validation"
        }
        return index
    }

    private fun writeValidatedZip(
        paperList: List<PaperWithPages>,
        options: ExportOptions,
        tempFile: File,
        totalPages: Int,
        onProgress: (Int, Int) -> Unit
    ): Int {
        var count = 0
        ZipOutputStream(BufferedOutputStream(tempFile.outputStream())).use { zip ->
            paperList.forEach { pw ->
                pw.pages.sortedBy { it.pageNumber }.forEach { p ->
                    val path = if (options.includeLabeled) p.labeledPath else p.originalPath
                    val src = File(path)
                    if (!src.isFile) return@forEach
                    val entryName = "Paper_%03d/Page_%02d.jpg".format(pw.paper.paperNumber, p.pageNumber)
                    zip.putNextEntry(ZipEntry(entryName))
                    src.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    count++
                    onProgress(count, totalPages)
                }
            }
        }
        check(count > 0) { "No readable scanned pages found to export" }
        // Validate ZIP structure by counting entries.
        var verified = 0
        ZipInputStream(tempFile.inputStream()).use { zis ->
            while (zis.nextEntry != null) {
                verified++
                zis.closeEntry()
            }
        }
        check(verified == count) { "Generated ZIP failed integrity validation ($verified/$count entries)" }
        return count
    }

    private fun moveToTrash(source: File, trashDir: File, fileName: String): File {
        val target = File(trashDir, fileName)
        if (source.isFile) {
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                source.delete()
            }
        }
        return target
    }

    private fun restoreFromTrash(trashed: File, destination: File) {
        if (!trashed.isFile) return
        destination.parentFile?.mkdirs()
        if (!trashed.renameTo(destination)) {
            trashed.copyTo(destination, overwrite = true)
            trashed.delete()
        }
    }

    private fun deletePageFiles(page: PageEntity) {
        File(page.originalPath).delete()
        File(page.labeledPath).delete()
    }

    private fun pruneEmptyParentDirs(dirs: List<File?>) {
        dirs.filterNotNull().distinct().forEach { dir ->
            if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) {
                dir.delete()
            }
        }
    }

    private suspend fun runInTx(block: suspend () -> Unit) {
        val db = database
        if (db != null) db.withTransaction { block() } else block()
    }

    private fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    private fun deleteExamFiles(id: Long) = File(context.filesDir, "scans/exam_$id").deleteRecursively()
}
