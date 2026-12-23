package com.example.examscan.data

import android.content.Context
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val database: AppDatabase? = null,
    private val processedBatches: ProcessedScanBatchDao? = database?.processedScanBatchDao(),
    val mutationMutex: Mutex = Mutex()
) {
    internal var afterDbCommitHookForTest: ((operation: String) -> Unit)? = null
    internal var beforeCopyAndLabelHookForTest: ((callIndex: Int) -> Unit)? = null
    private var copyCallCounter = 0

    companion object {
        // Standard A4 dimensions in PDF points (72 dpi). Independent of image quality presets.
        const val A4_WIDTH_PT = 595
        const val A4_HEIGHT_PT = 842
    }

    fun observeExams() = exams.observeAll()
    fun observeExam(id: Long) = exams.observe(id)
    fun observePapers(examId: Long) = papers.observeForExam(examId)
    fun observePages(paperId: Long) = pages.observeForPaper(paperId)
    suspend fun getPage(pageId: Long) = withContext(Dispatchers.IO) { pages.get(pageId) }

    suspend fun getDuplicateHashes(examId: Long): Set<String> = withContext(Dispatchers.IO) {
        pages.getDuplicateHashesForExam(examId).toSet()
    }

    suspend fun backfillLegacyContentHashes(examId: Long) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val missing = pages.getPagesMissingHash(examId)
            missing.forEach { page ->
                val orig = File(page.originalPath)
                if (orig.isFile && orig.length() > 0L) {
                    val hash = runCatching { ImageProcessor.computeSha256(orig) }.getOrNull()
                    if (!hash.isNullOrEmpty()) {
                        // Never modifies originalPath or labeledPath pixels.
                        val current = pages.get(page.id)
                        if (current != null && current.contentHash.isEmpty()) {
                            pages.update(current.copy(contentHash = hash))
                        }
                    }
                }
            }
        }
    }

    suspend fun createExam(name: String, date: String, pagesPerPaper: Int): Long =
        mutationMutex.withLock {
            exams.insert(ExamEntity(name = name.trim(), examDate = date.trim(), pagesPerPaper = pagesPerPaper))
        }

    suspend fun deleteExam(e: ExamEntity) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            // Commit DB deletion FIRST so process kill before commit never removes referenced images.
            withContext(NonCancellable) {
                runInTx { exams.delete(e) }
                afterDbCommitHookForTest?.invoke("deleteExam")
                deleteExamFiles(e.id)
            }
        }
    }

    suspend fun deletePaper(p: PaperEntity) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paperPages = pages.getForPaper(p.id)
            withContext(NonCancellable) {
                runInTx { papers.delete(p) }
                afterDbCommitHookForTest?.invoke("deletePaper")
                paperPages.forEach { pg ->
                    runCatching { File(pg.originalPath).delete() }
                    runCatching { File(pg.labeledPath).delete() }
                }
                pruneEmptyParentDirs(paperPages.flatMap { listOf(File(it.originalPath).parentFile, File(it.labeledPath).parentFile) })
            }
        }
    }

    suspend fun deletePaperWithUndo(p: PaperEntity): UndoSnapshot.DeletedPapers =
        deletePapersWithUndo(listOf(p))

    suspend fun deletePapersWithUndo(targets: List<PaperEntity>): UndoSnapshot.DeletedPapers =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val trashDir = File(context.cacheDir, "trash/batch_${System.nanoTime()}").apply { mkdirs() }
                val trashedItems = mutableListOf<TrashedPaper>()
                val oldFilesToDelete = mutableListOf<File>()
                var dbCommitted = false
                try {
                    // COPY (never move) files into trash before DB commit so process kill before commit
                    // leaves all DB-referenced images intact on disk.
                    targets.forEach { paper ->
                        val currentPages = pages.getForPaper(paper.id)
                        val trashedPages = currentPages.map { pg ->
                            val o = File(trashDir, "p${paper.id}_${pg.id}_orig.jpg")
                            val l = File(trashDir, "p${paper.id}_${pg.id}_lab.jpg")
                            val origFile = File(pg.originalPath)
                            val labFile = File(pg.labeledPath)
                            if (origFile.isFile) {
                                copyFileVerified(origFile, o)
                                oldFilesToDelete += origFile
                            }
                            if (labFile.isFile) {
                                copyFileVerified(labFile, l)
                                oldFilesToDelete += labFile
                            }
                            TrashedPage(pg, o, l)
                        }
                        trashedItems += TrashedPaper(paper, trashedPages)
                    }
                    withContext(NonCancellable) {
                        runInTx {
                            targets.forEach { paper -> papers.delete(paper) }
                        }
                        dbCommitted = true
                        afterDbCommitHookForTest?.invoke("deletePapersWithUndo")
                        oldFilesToDelete.forEach { runCatching { it.delete() } }
                        pruneEmptyParentDirs(oldFilesToDelete.map { it.parentFile })
                    }
                    val label = if (targets.size == 1) {
                        "Deleted ${targets.first().effectiveTitle()}"
                    } else {
                        "Deleted ${targets.size} papers"
                    }
                    UndoSnapshot.DeletedPapers(label = label, items = trashedItems)
                } catch (t: Throwable) {
                    if (!dbCommitted) {
                        withContext(NonCancellable) {
                            trashDir.deleteRecursively()
                        }
                    }
                    throw t
                }
            }
        }

    suspend fun clearAllData() = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            withContext(NonCancellable) {
                runInTx {
                    exams.deleteAll()
                    processedBatches?.deleteAll()
                }
                File(context.filesDir, "scans").deleteRecursively()
                File(context.cacheDir, "exports").deleteRecursively()
                File(context.cacheDir, "trash").deleteRecursively()
                File(context.filesDir, "pending_scans").deleteRecursively()
            }
        }
    }

    suspend fun addSinglePaper(
        examId: Long,
        uris: List<Uri>,
        batchId: String? = null,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Long = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            addSinglePaperLocked(examId, uris, batchId, onProgress)
        }
    }

    private suspend fun addSinglePaperLocked(
        examId: Long,
        uris: List<Uri>,
        batchId: String? = null,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Long {
        if (!batchId.isNullOrBlank()) {
            processedBatches?.get(batchId)?.let { existing ->
                return existing.targetId
            }
        }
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
        val n = nextUniquePaperNumberLocked(examId)
        val order = papers.nextSortOrder(examId)
        val savedFiles = mutableListOf<SavedPageFiles>()
        val allCreatedFiles = mutableListOf<File>()
        var dbCommitted = false
        try {
            // Prepare and validate all page files BEFORE creating database rows.
            uris.forEachIndexed { i, u ->
                val saved = copyAndLabel(u, examId, n, i + 1)
                allCreatedFiles += File(saved.originalPath)
                allCreatedFiles += File(saved.labeledPath)
                savedFiles += saved
                onProgress(i + 1, uris.size)
            }
            var alreadyProcessedTarget: Long? = null
            val pid = withContext(NonCancellable) {
                var insertedPaperId = 0L
                runInTx {
                    if (!batchId.isNullOrBlank()) {
                        val existing = processedBatches?.get(batchId)
                        if (existing != null) {
                            alreadyProcessedTarget = existing.targetId
                            return@runInTx
                        }
                    }
                    insertedPaperId = papers.insert(PaperEntity(examId = examId, paperNumber = n, sortOrder = order))
                    savedFiles.forEachIndexed { i, saved ->
                        pages.insert(
                            PageEntity(
                                paperId = insertedPaperId,
                                pageNumber = i + 1,
                                originalPath = saved.originalPath,
                                labeledPath = saved.labeledPath,
                                contentHash = saved.contentHash
                            )
                        )
                    }
                    if (!batchId.isNullOrBlank()) {
                        processedBatches?.insert(
                            ProcessedScanBatchEntity(
                                batchId = batchId,
                                kind = PendingScanKind.SINGLE.name,
                                examId = examId,
                                targetId = insertedPaperId,
                                resultSummary = "Saved ${uris.size} page(s)"
                            )
                        )
                    }
                }
                if (alreadyProcessedTarget == null) {
                    dbCommitted = true
                    afterDbCommitHookForTest?.invoke("addSinglePaper")
                }
                alreadyProcessedTarget ?: insertedPaperId
            }
            if (alreadyProcessedTarget != null) {
                withContext(NonCancellable) {
                    allCreatedFiles.forEach { it.delete() }
                    pruneEmptyParentDirs(allCreatedFiles.map { it.parentFile })
                }
            }
            Diagnostics.operationFinished(
                DiagnosticCategory.STORAGE,
                "save_paper",
                operationId,
                started,
                mapOf("page_count" to uris.size)
            )
            return pid
        } catch (failure: Throwable) {
            Diagnostics.operationFailed(DiagnosticCategory.STORAGE, "save_paper", operationId, started, failure)
            Diagnostics.log(
                DiagnosticCategory.STORAGE,
                "paper_import_rolled_back",
                mapOf("page_count" to uris.size),
                failure
            )
            if (!dbCommitted) {
                withContext(NonCancellable) {
                    allCreatedFiles.forEach { it.delete() }
                    pruneEmptyParentDirs(allCreatedFiles.map { it.parentFile })
                }
            }
            throw failure
        }
    }

    suspend fun addBulk(
        examId: Long,
        pagesPerPaper: Int,
        uris: List<Uri>,
        batchId: String? = null,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): List<Long> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            require(pagesPerPaper > 0) { "Pages per paper must be greater than zero" }
            if (uris.isEmpty()) return@withLock emptyList()
            if (!batchId.isNullOrBlank()) {
                processedBatches?.get(batchId)?.let {
                    return@withLock emptyList()
                }
            }
            check(exams.get(examId) != null) { "Exam not found" }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

            val total = uris.size
            var done = 0
            val ids = mutableListOf<Long>()
            val remaining = uris.toMutableList()
            val stagedForExisting = mutableListOf<SavedPageFiles>()
            val stagedNewPapers = mutableListOf<Pair<Int, List<SavedPageFiles>>>()
            // Flat tracker guarantees zero orphaned files even when a failure happens mid-group.
            val allCreatedFiles = mutableListOf<File>()
            var lastPaper: PaperEntity? = null
            var lastStartPageNo = 0
            var dbCommitted = false

            try {
                val last = papers.getForExam(examId).maxByOrNull { it.paper.paperNumber }
                if (last != null && last.pages.size < pagesPerPaper && remaining.isNotEmpty()) {
                    lastPaper = last.paper
                    lastStartPageNo = last.pages.size
                    val fill = minOf(pagesPerPaper - last.pages.size, remaining.size)
                    repeat(fill) { index ->
                        val saved = copyAndLabel(
                            remaining.removeAt(0),
                            examId,
                            last.paper.paperNumber,
                            last.pages.size + index + 1
                        )
                        allCreatedFiles += File(saved.originalPath)
                        allCreatedFiles += File(saved.labeledPath)
                        stagedForExisting += saved
                        done++
                        onProgress(done, total)
                    }
                }

                var nextNumber = nextUniquePaperNumberLocked(examId)
                ExamFileRules.groupPages(remaining, pagesPerPaper).forEach { group ->
                    val paperNo = nextNumber++
                    val groupSaved = mutableListOf<SavedPageFiles>()
                    group.forEachIndexed { idx, uri ->
                        val saved = copyAndLabel(uri, examId, paperNo, idx + 1)
                        allCreatedFiles += File(saved.originalPath)
                        allCreatedFiles += File(saved.labeledPath)
                        groupSaved += saved
                        done++
                        onProgress(done, total)
                    }
                    stagedNewPapers += paperNo to groupSaved
                }

                // Commit ALL DB changes atomically once every single image passed validation.
                var alreadyProcessed = false
                withContext(NonCancellable) {
                    runInTx {
                        if (!batchId.isNullOrBlank() && processedBatches?.get(batchId) != null) {
                            alreadyProcessed = true
                            return@runInTx
                        }
                        val existing = lastPaper
                        if (existing != null && stagedForExisting.isNotEmpty()) {
                            stagedForExisting.forEachIndexed { idx, saved ->
                                pages.insert(
                                    PageEntity(
                                        paperId = existing.id,
                                        pageNumber = lastStartPageNo + idx + 1,
                                        originalPath = saved.originalPath,
                                        labeledPath = saved.labeledPath,
                                        contentHash = saved.contentHash
                                    )
                                )
                            }
                            papers.update(existing.copy(updatedAt = System.currentTimeMillis()))
                            ids += existing.id
                        }
                        var nextSort = papers.nextSortOrder(examId)
                        stagedNewPapers.forEach { (paperNo, groupSaved) ->
                            val newPaperId = papers.insert(
                                PaperEntity(examId = examId, paperNumber = paperNo, sortOrder = nextSort++)
                            )
                            groupSaved.forEachIndexed { idx, saved ->
                                pages.insert(
                                    PageEntity(
                                        paperId = newPaperId,
                                        pageNumber = idx + 1,
                                        originalPath = saved.originalPath,
                                        labeledPath = saved.labeledPath,
                                        contentHash = saved.contentHash
                                    )
                                )
                            }
                            ids += newPaperId
                        }
                        if (!batchId.isNullOrBlank()) {
                            processedBatches?.insert(
                                ProcessedScanBatchEntity(
                                    batchId = batchId,
                                    kind = PendingScanKind.BULK.name,
                                    examId = examId,
                                    targetId = ids.firstOrNull() ?: 0L,
                                    resultSummary = "Grouped ${uris.size} scanned page(s)"
                                )
                            )
                        }
                    }
                    if (!alreadyProcessed) {
                        dbCommitted = true
                        afterDbCommitHookForTest?.invoke("addBulk")
                    } else {
                        allCreatedFiles.forEach { it.delete() }
                        pruneEmptyParentDirs(allCreatedFiles.map { it.parentFile })
                    }
                }
                if (alreadyProcessed) emptyList() else ids
            } catch (failure: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "bulk_import_rolled_back", error = failure)
                if (!dbCommitted) {
                    withContext(NonCancellable) {
                        allCreatedFiles.forEach { it.delete() }
                        pruneEmptyParentDirs(allCreatedFiles.map { it.parentFile })
                    }
                }
                throw failure
            }
        }
    }

    suspend fun replacePage(pageId: Long, uri: Uri, batchId: String? = null) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!batchId.isNullOrBlank() && processedBatches?.get(batchId) != null) {
                return@withLock
            }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val old = pages.get(pageId)
                ?: throw NoSuchElementException("Target page no longer exists.")
            val paper = papers.get(old.paperId)
                ?: throw NoSuchElementException("Target paper no longer exists.")
            val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, old.pageNumber)
            var dbCommitted = false
            var alreadyProcessed = false
            try {
                withContext(NonCancellable) {
                    runInTx {
                        if (!batchId.isNullOrBlank() && processedBatches?.get(batchId) != null) {
                            alreadyProcessed = true
                            return@runInTx
                        }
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
                        if (!batchId.isNullOrBlank()) {
                            processedBatches?.insert(
                                ProcessedScanBatchEntity(
                                    batchId = batchId,
                                    kind = PendingScanKind.REPLACE.name,
                                    examId = paper.examId,
                                    targetId = pageId,
                                    resultSummary = "Page replaced"
                                )
                            )
                        }
                    }
                    if (!alreadyProcessed) {
                        dbCommitted = true
                        afterDbCommitHookForTest?.invoke("replacePage")
                        // Delete previous valid files ONLY after DB commit succeeds.
                        if (old.originalPath != saved.originalPath) File(old.originalPath).delete()
                        if (old.labeledPath != saved.labeledPath) File(old.labeledPath).delete()
                    } else {
                        File(saved.originalPath).delete()
                        File(saved.labeledPath).delete()
                    }
                }
            } catch (failure: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "retake_rolled_back", error = failure)
                if (!dbCommitted) {
                    withContext(NonCancellable) {
                        File(saved.originalPath).delete()
                        File(saved.labeledPath).delete()
                    }
                }
                throw failure
            }
        }
    }

    suspend fun insertPage(paperId: Long, afterPage: Int, uri: Uri, batchId: String? = null) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            if (!batchId.isNullOrBlank() && processedBatches?.get(batchId) != null) {
                return@withLock
            }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val paper = papers.get(paperId)
                ?: throw NoSuchElementException("Target paper no longer exists.")
            val current = pages.getForPaper(paperId)
            val expected = exams.get(paper.examId)?.pagesPerPaper ?: error("Exam not found")
            require(current.size < expected) { "Paper already has its maximum of $expected page(s)" }

            val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, afterPage + 1)
            var dbCommitted = false
            var alreadyProcessed = false
            try {
                withContext(NonCancellable) {
                    runInTx {
                        if (!batchId.isNullOrBlank() && processedBatches?.get(batchId) != null) {
                            alreadyProcessed = true
                            return@runInTx
                        }
                        current.filter { it.pageNumber > afterPage }
                            .sortedByDescending { it.pageNumber }
                            .forEach { pages.update(it.copy(pageNumber = it.pageNumber + 1)) }
                        val insertedId = pages.insert(
                            PageEntity(
                                paperId = paper.id,
                                pageNumber = afterPage + 1,
                                originalPath = saved.originalPath,
                                labeledPath = saved.labeledPath,
                                contentHash = saved.contentHash
                            )
                        )
                        papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                        if (!batchId.isNullOrBlank()) {
                            processedBatches?.insert(
                                ProcessedScanBatchEntity(
                                    batchId = batchId,
                                    kind = PendingScanKind.INSERT.name,
                                    examId = paper.examId,
                                    targetId = insertedId,
                                    resultSummary = "Page inserted"
                                )
                            )
                        }
                    }
                    if (!alreadyProcessed) {
                        dbCommitted = true
                        afterDbCommitHookForTest?.invoke("insertPage")
                    } else {
                        File(saved.originalPath).delete()
                        File(saved.labeledPath).delete()
                    }
                }
            } catch (failure: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) {
                        File(saved.originalPath).delete()
                        File(saved.labeledPath).delete()
                    }
                }
                throw failure
            }
        }
    }

    suspend fun deletePage(page: PageEntity) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paper = papers.get(page.paperId) ?: return@withLock
            withContext(NonCancellable) {
                runInTx {
                    pages.delete(page)
                    renumberPages(paper.id)
                    papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                }
                afterDbCommitHookForTest?.invoke("deletePage")
                runCatching { File(page.originalPath).delete() }
                runCatching { File(page.labeledPath).delete() }
            }
        }
    }

    suspend fun deletePageWithUndo(page: PageEntity): UndoSnapshot.DeletedPage? =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val paper = papers.get(page.paperId) ?: return@withLock null
                val trashDir = File(context.cacheDir, "trash/page_${System.nanoTime()}").apply { mkdirs() }
                val oldFilesToDelete = mutableListOf<File>()
                var dbCommitted = false
                try {
                    val trashedOrig = File(trashDir, "pg_${page.id}_orig.jpg")
                    val trashedLab = File(trashDir, "pg_${page.id}_lab.jpg")
                    val orig = File(page.originalPath)
                    val lab = File(page.labeledPath)
                    if (orig.isFile) {
                        copyFileVerified(orig, trashedOrig)
                        oldFilesToDelete += orig
                    }
                    if (lab.isFile) {
                        copyFileVerified(lab, trashedLab)
                        oldFilesToDelete += lab
                    }
                    withContext(NonCancellable) {
                        runInTx {
                            pages.delete(page)
                            renumberPages(paper.id)
                            papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                        }
                        dbCommitted = true
                        afterDbCommitHookForTest?.invoke("deletePageWithUndo")
                        oldFilesToDelete.forEach { runCatching { it.delete() } }
                    }
                    UndoSnapshot.DeletedPage(
                        label = "Deleted page ${page.pageNumber}",
                        page = page,
                        trashedOriginal = trashedOrig,
                        trashedLabeled = trashedLab
                    )
                } catch (t: Throwable) {
                    if (!dbCommitted) {
                        withContext(NonCancellable) {
                            trashDir.deleteRecursively()
                        }
                    }
                    throw t
                }
            }
        }

    suspend fun undo(snapshot: UndoSnapshot): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            when (snapshot) {
                is UndoSnapshot.DeletedPage -> {
                    val paper = papers.get(snapshot.page.paperId) ?: return@withLock false
                    if (pages.get(snapshot.page.id) != null) return@withLock false
                    // Validate trash images before restoring any DB row.
                    if (!ImageProcessor.isReadableImage(snapshot.trashedOriginal) ||
                        !ImageProcessor.isReadableImage(snapshot.trashedLabeled)
                    ) {
                        return@withLock false
                    }
                    val destDir = File(context.filesDir, "scans/exam_${paper.examId}/paper_${paper.paperNumber}").apply { mkdirs() }
                    val newOrig = ImageProcessor.newImmutablePageFile(destDir, snapshot.page.pageNumber, "original")
                    val newLab = ImageProcessor.newImmutablePageFile(destDir, snapshot.page.pageNumber, "labeled")
                    val createdFiles = mutableListOf<File>()
                    var dbCommitted = false
                    try {
                        copyFileVerified(snapshot.trashedOriginal, newOrig)
                        createdFiles += newOrig
                        copyFileVerified(snapshot.trashedLabeled, newLab)
                        createdFiles += newLab
                        require(ImageProcessor.isReadableImage(newOrig) && ImageProcessor.isReadableImage(newLab)) {
                            "Restored page images failed validation"
                        }
                        withContext(NonCancellable) {
                            runInTx {
                                val current = pages.getForPaper(paper.id)
                                val insertPos = snapshot.page.pageNumber.coerceIn(1, current.size + 1)
                                current.filter { it.pageNumber >= insertPos }
                                    .sortedByDescending { it.pageNumber }
                                    .forEach { pages.update(it.copy(pageNumber = it.pageNumber + 1)) }
                                pages.insert(
                                    snapshot.page.copy(
                                        pageNumber = insertPos,
                                        originalPath = newOrig.absolutePath,
                                        labeledPath = newLab.absolutePath
                                    )
                                )
                                papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                            }
                            dbCommitted = true
                            afterDbCommitHookForTest?.invoke("undoDeletedPage")
                            snapshot.trashedOriginal.parentFile?.deleteRecursively()
                        }
                        true
                    } catch (t: Throwable) {
                        if (!dbCommitted) {
                            withContext(NonCancellable) { createdFiles.forEach { it.delete() } }
                        }
                        throw t
                    }
                }

                is UndoSnapshot.DeletedPapers -> {
                    if (snapshot.items.isEmpty()) return@withLock false
                    // Validate every paper and trashed page BEFORE copying or writing DB.
                    for (item in snapshot.items) {
                        if (exams.get(item.paper.examId) == null) return@withLock false
                        if (papers.get(item.paper.id) != null) return@withLock false
                        for (tp in item.pages) {
                            if (!ImageProcessor.isReadableImage(tp.trashedOriginal) ||
                                !ImageProcessor.isReadableImage(tp.trashedLabeled)
                            ) {
                                return@withLock false
                            }
                        }
                    }

                    val createdFiles = mutableListOf<File>()
                    var dbCommitted = false
                    try {
                        val preparedItems = snapshot.items.map { item ->
                            val collision = papers.hasPaperNumber(item.paper.examId, item.paper.paperNumber)
                            val targetNumber = if (collision) {
                                nextUniquePaperNumberLocked(item.paper.examId)
                            } else {
                                item.paper.paperNumber
                            }
                            val destDir = File(context.filesDir, "scans/exam_${item.paper.examId}/paper_$targetNumber").apply { mkdirs() }
                            val label = ExamFileRules.paperLabel(targetNumber)
                            val preparedPages = item.pages.map { tp ->
                                val newOrig = ImageProcessor.newImmutablePageFile(destDir, tp.page.pageNumber, "original")
                                val newLab = ImageProcessor.newImmutablePageFile(destDir, tp.page.pageNumber, "labeled")
                                copyFileVerified(tp.trashedOriginal, newOrig)
                                createdFiles += newOrig
                                if (collision) {
                                    ImageProcessor.renderLegacyPreservingLabel(
                                        context = context,
                                        original = newOrig,
                                        existingLabeled = tp.trashedLabeled,
                                        output = newLab,
                                        label = label,
                                        edits = tp.page.editParams()
                                    )
                                } else {
                                    copyFileVerified(tp.trashedLabeled, newLab)
                                }
                                createdFiles += newLab
                                require(ImageProcessor.isReadableImage(newOrig) && ImageProcessor.isReadableImage(newLab)) {
                                    "Restored paper images failed validation"
                                }
                                tp.page.copy(
                                    originalPath = newOrig.absolutePath,
                                    labeledPath = newLab.absolutePath
                                )
                            }
                            item.paper.copy(paperNumber = targetNumber, updatedAt = System.currentTimeMillis()) to preparedPages
                        }
                        if (preparedItems.isEmpty()) return@withLock false
                        withContext(NonCancellable) {
                            runInTx {
                                val usedNumbers = mutableMapOf<Long, MutableSet<Int>>()
                                preparedItems.forEach { (paper, restoredPages) ->
                                    val used = usedNumbers.getOrPut(paper.examId) { mutableSetOf() }
                                    var finalNum = paper.paperNumber
                                    while (finalNum in used || papers.hasPaperNumber(paper.examId, finalNum)) {
                                        finalNum = maxOf(finalNum + 1, papers.nextNumber(paper.examId))
                                    }
                                    used += finalNum
                                    papers.insert(paper.copy(paperNumber = finalNum))
                                    restoredPages.forEach { pg -> pages.insert(pg) }
                                }
                            }
                            dbCommitted = true
                            afterDbCommitHookForTest?.invoke("undoDeletedPapers")
                            snapshot.items.firstOrNull()?.pages?.firstOrNull()?.trashedOriginal?.parentFile?.deleteRecursively()
                        }
                        true
                    } catch (t: Throwable) {
                        if (!dbCommitted) {
                            withContext(NonCancellable) {
                                createdFiles.forEach { it.delete() }
                                pruneEmptyParentDirs(createdFiles.map { it.parentFile })
                            }
                        }
                        throw t
                    }
                }
            }
        }
    }

    suspend fun renamePaper(paperId: Long, newDisplayName: String) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paper = papers.get(paperId) ?: return@withLock
            papers.update(
                paper.copy(
                    displayName = newDisplayName.trim().take(80),
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun reorderPapers(examId: Long, orderedPaperIds: List<Long>) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            runInTx {
                val all = papers.getForExam(examId).map { it.paper }
                val byId = all.associateBy { it.id }
                val seen = mutableSetOf<Long>()
                val mergedOrder = buildList {
                    orderedPaperIds.forEach { id ->
                        val p = byId[id]
                        if (p != null && seen.add(id)) add(p)
                    }
                    all.sortedWith(compareBy<PaperEntity> { it.sortOrder }.thenBy { it.paperNumber })
                        .forEach { p -> if (seen.add(p.id)) add(p) }
                }
                mergedOrder.forEachIndexed { index, p ->
                    val targetOrder = index + 1
                    if (p.sortOrder != targetOrder) {
                        papers.update(p.copy(sortOrder = targetOrder, updatedAt = System.currentTimeMillis()))
                    }
                }
            }
        }
    }

    suspend fun reorderPages(paperId: Long, orderedPageIds: List<Long>) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paper = papers.get(paperId) ?: return@withLock
            runInTx {
                val current = pages.getForPaper(paperId).associateBy { it.id }
                orderedPageIds.mapNotNull { current[it] }.forEachIndexed { index, page ->
                    pages.update(page.copy(pageNumber = index + 1))
                }
                papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
            }
        }
    }

    suspend fun movePageToPaper(pageId: Long, targetPaperId: Long) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val page = pages.get(pageId) ?: return@withLock
            if (page.paperId == targetPaperId) return@withLock
            val sourcePaper = papers.get(page.paperId) ?: return@withLock
            val targetPaper = papers.get(targetPaperId) ?: return@withLock
            require(sourcePaper.examId == targetPaper.examId) { "Cannot move pages across different exams" }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

            val orig = File(page.originalPath)
            val oldLab = File(page.labeledPath)
            val newLab = ImageProcessor.newImmutablePageFile(
                oldLab.parentFile ?: File(context.filesDir, "scans/exam_${targetPaper.examId}/paper_${targetPaper.paperNumber}"),
                page.pageNumber,
                "labeled"
            )
            val createdFiles = mutableListOf<File>()
            var dbCommitted = false
            try {
                if (ImageProcessor.isReadableImage(orig) || ImageProcessor.isReadableImage(oldLab)) {
                    ImageProcessor.renderLegacyPreservingLabel(
                        context = context,
                        original = orig,
                        existingLabeled = oldLab,
                        output = newLab,
                        label = ExamFileRules.paperLabel(targetPaper.paperNumber),
                        edits = page.editParams()
                    )
                    createdFiles += newLab
                    require(ImageProcessor.isReadableImage(newLab)) { "Relabeled page failed validation" }
                }
                val newLabeledPath = if (createdFiles.isNotEmpty()) newLab.absolutePath else page.labeledPath
                withContext(NonCancellable) {
                    runInTx {
                        val targetPages = pages.getForPaper(targetPaperId)
                        pages.update(
                            page.copy(
                                paperId = targetPaperId,
                                pageNumber = targetPages.size + 1,
                                labeledPath = newLabeledPath
                            )
                        )
                        renumberPages(sourcePaper.id)
                        papers.update(sourcePaper.copy(updatedAt = System.currentTimeMillis()))
                        papers.update(targetPaper.copy(updatedAt = System.currentTimeMillis()))
                    }
                    dbCommitted = true
                    afterDbCommitHookForTest?.invoke("movePageToPaper")
                    if (newLabeledPath != page.labeledPath) runCatching { oldLab.delete() }
                }
            } catch (t: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) { createdFiles.forEach { it.delete() } }
                }
                throw t
            }
        }
    }

    suspend fun mergePapers(examId: Long, paperIds: List<Long>): Long = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val ordered = paperIds.distinct().mapNotNull { papers.get(it) }.filter { it.examId == examId }
            require(ordered.size >= 2) { "Select at least two papers to merge" }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

            val destination = ordered.first()
            val others = ordered.drop(1)
            val label = ExamFileRules.paperLabel(destination.paperNumber)

            val pagesToMove = others.flatMap { other ->
                pages.getForPaper(other.id).sortedBy { it.pageNumber }
            }
            val newLabeledByPageId = mutableMapOf<Long, String>()
            val oldFilesToDelete = mutableListOf<File>()
            val createdFiles = mutableListOf<File>()
            var dbCommitted = false
            try {
                pagesToMove.forEach { pg ->
                    val orig = File(pg.originalPath)
                    val oldLab = File(pg.labeledPath)
                    if (ImageProcessor.isReadableImage(orig) || ImageProcessor.isReadableImage(oldLab)) {
                        val newLab = ImageProcessor.newImmutablePageFile(
                            oldLab.parentFile ?: File(context.filesDir, "scans/exam_$examId/paper_${destination.paperNumber}"),
                            pg.pageNumber,
                            "labeled"
                        )
                        ImageProcessor.renderLegacyPreservingLabel(
                            context = context,
                            original = orig,
                            existingLabeled = oldLab,
                            output = newLab,
                            label = label,
                            edits = pg.editParams()
                        )
                        createdFiles += newLab
                        require(ImageProcessor.isReadableImage(newLab)) { "Relabeled page failed validation" }
                        newLabeledByPageId[pg.id] = newLab.absolutePath
                        oldFilesToDelete += oldLab
                    }
                }
                withContext(NonCancellable) {
                    runInTx {
                        var nextPageNo = pages.getForPaper(destination.id).size + 1
                        others.forEach { other ->
                            pages.getForPaper(other.id).sortedBy { it.pageNumber }.forEach { pg ->
                                pages.update(
                                    pg.copy(
                                        paperId = destination.id,
                                        pageNumber = nextPageNo++,
                                        labeledPath = newLabeledByPageId[pg.id] ?: pg.labeledPath
                                    )
                                )
                            }
                            papers.delete(other)
                        }
                        papers.update(destination.copy(updatedAt = System.currentTimeMillis()))
                    }
                    dbCommitted = true
                    afterDbCommitHookForTest?.invoke("mergePapers")
                    oldFilesToDelete.forEach { runCatching { it.delete() } }
                }
                destination.id
            } catch (t: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) { createdFiles.forEach { it.delete() } }
                }
                throw t
            }
        }
    }

    suspend fun splitPaper(paperId: Long, splitAfterPageNumber: Int): Long = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val source = papers.get(paperId) ?: error("Paper not found")
            val allPages = pages.getForPaper(paperId).sortedBy { it.pageNumber }
            val tail = allPages.filter { it.pageNumber > splitAfterPageNumber }
            require(splitAfterPageNumber >= 1 && tail.isNotEmpty()) {
                "Choose a page before the last page to split"
            }
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

            val nextNum = nextUniquePaperNumberLocked(source.examId)
            val nextOrder = source.sortOrder + 1
            val newLabel = ExamFileRules.paperLabel(nextNum)
            val newLabeledByPageId = mutableMapOf<Long, String>()
            val oldFilesToDelete = mutableListOf<File>()
            val createdFiles = mutableListOf<File>()
            var newPaperId = 0L
            var dbCommitted = false

            try {
                tail.forEach { pg ->
                    val orig = File(pg.originalPath)
                    val oldLab = File(pg.labeledPath)
                    if (ImageProcessor.isReadableImage(orig) || ImageProcessor.isReadableImage(oldLab)) {
                        val newLab = ImageProcessor.newImmutablePageFile(
                            oldLab.parentFile ?: File(context.filesDir, "scans/exam_${source.examId}/paper_$nextNum"),
                            pg.pageNumber,
                            "labeled"
                        )
                        ImageProcessor.renderLegacyPreservingLabel(
                            context = context,
                            original = orig,
                            existingLabeled = oldLab,
                            output = newLab,
                            label = newLabel,
                            edits = pg.editParams()
                        )
                        createdFiles += newLab
                        require(ImageProcessor.isReadableImage(newLab)) { "Relabeled page failed validation" }
                        newLabeledByPageId[pg.id] = newLab.absolutePath
                        oldFilesToDelete += oldLab
                    }
                }
                withContext(NonCancellable) {
                    runInTx {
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
                            pages.update(
                                pg.copy(
                                    paperId = newPaperId,
                                    pageNumber = idx + 1,
                                    labeledPath = newLabeledByPageId[pg.id] ?: pg.labeledPath
                                )
                            )
                        }
                        renumberPages(source.id)
                        papers.update(source.copy(updatedAt = System.currentTimeMillis()))
                    }
                    dbCommitted = true
                    afterDbCommitHookForTest?.invoke("splitPaper")
                    oldFilesToDelete.forEach { runCatching { it.delete() } }
                }
                newPaperId
            } catch (t: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) { createdFiles.forEach { it.delete() } }
                }
                throw t
            }
        }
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
        mutationMutex.withLock {
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val page = pages.get(pageId) ?: error("Page not found")
            val paper = papers.get(page.paperId) ?: error("Paper not found")
            val normalized = edits.normalized()
            val original = File(page.originalPath)
            val oldLabeled = File(page.labeledPath)
            require(original.isFile) { "Original scan file is missing" }

            val newLabeled = ImageProcessor.newImmutablePageFile(
                oldLabeled.parentFile ?: File(context.filesDir, "scans/exam_${paper.examId}/paper_${paper.paperNumber}"),
                page.pageNumber,
                "labeled"
            )
            var dbCommitted = false
            try {
                ImageProcessor.renderEditedAndLabeled(
                    context = context,
                    original = original,
                    output = newLabeled,
                    label = ExamFileRules.paperLabel(paper.paperNumber),
                    edits = normalized
                )
                require(ImageProcessor.isReadableImage(newLabeled)) { "Edited image failed validation" }
                withContext(NonCancellable) {
                    runInTx {
                        pages.update(
                            page.copy(
                                labeledPath = newLabeled.absolutePath,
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
                    dbCommitted = true
                    afterDbCommitHookForTest?.invoke("applyPageEdits")
                    if (newLabeled.absolutePath != oldLabeled.absolutePath) {
                        runCatching { oldLabeled.delete() }
                    }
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
            } catch (t: Throwable) {
                if (!dbCommitted) {
                    withContext(NonCancellable) { newLabeled.delete() }
                }
                throw t
            }
        }
    }

    suspend fun resetPageEdits(pageId: Long) = applyPageEdits(pageId, PageEditParams())

    private suspend fun nextUniquePaperNumberLocked(examId: Long): Int {
        var candidate = papers.nextNumber(examId).coerceAtLeast(1)
        while (papers.hasPaperNumber(examId, candidate)) {
            candidate++
        }
        return candidate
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
        val idx = copyCallCounter++
        beforeCopyAndLabelHookForTest?.invoke(idx)
        val examDir = File(context.filesDir, "scans/exam_$examId")
        val dir = File(examDir, "paper_$paperNo")
        var original: File? = null
        var labeled: File? = null
        var tempCopy: File? = null
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Cannot open scan")
            dir.mkdirs()
            val origFile = ImageProcessor.newImmutablePageFile(dir, pageNo, "original")
            original = origFile
            val labFile = ImageProcessor.newImmutablePageFile(dir, pageNo, "labeled")
            labeled = labFile
            val tmpFile = File(dir, "${origFile.name}.tmp.jpg")
            tempCopy = tmpFile
            input.use { source ->
                tmpFile.outputStream().use { out ->
                    source.copyTo(out)
                    out.flush()
                }
            }
            require(ImageProcessor.isReadableImage(tmpFile)) { "Scanned image is empty or corrupted" }
            if (!tmpFile.renameTo(origFile)) {
                tmpFile.copyTo(origFile, overwrite = true)
                tmpFile.delete()
            }
            tempCopy = null
            val hash = ImageProcessor.computeSha256(origFile)
            ImageProcessor.renderEditedAndLabeled(
                context = context,
                original = origFile,
                output = labFile,
                label = ExamFileRules.paperLabel(paperNo)
            )
            require(ImageProcessor.isReadableImage(labFile)) { "Labeled image failed validation" }
            Diagnostics.operationFinished(
                DiagnosticCategory.STORAGE,
                "copy_and_label_page",
                operationId,
                started,
                mapOf("input_bytes" to origFile.length(), "output_bytes" to labFile.length(), "page_number" to pageNo)
            )
            return SavedPageFiles(origFile.absolutePath, labFile.absolutePath, hash)
        } catch (failure: Throwable) {
            Diagnostics.operationFailed(DiagnosticCategory.STORAGE, "copy_and_label_page", operationId, started, failure)
            Diagnostics.log(DiagnosticCategory.STORAGE, "image_write_failed", error = failure)
            tempCopy?.delete()
            original?.let { f ->
                f.delete()
                File(dir, "${f.name}.tmp.jpg").delete()
                File(dir, "${f.name}.swap.bak").delete()
            }
            labeled?.let { f ->
                f.delete()
                File(dir, "${f.name}.swap.bak").delete()
                dir.listFiles()?.forEach { candidate ->
                    if (candidate.isFile && candidate.name.startsWith("${f.name}.") && candidate.name.endsWith(".tmp.jpg")) {
                        candidate.delete()
                    }
                }
            }
            pruneEmptyParentDirs(listOf(dir, examDir))
            throw failure
        }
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
        mutationMutex.withLock {
            ImageProcessor.ensureStorageAvailable(context.cacheDir, ImageProcessor.MIN_FREE_BYTES_EXPORT)
            val exam = exams.get(examId) ?: error("Exam not found")
            val rawPapers = papers.getForExam(examId)
                .filter { options.selectedPaperIds == null || it.paper.id in options.selectedPaperIds }
                .sortedWith(compareBy<PaperWithPages> { it.paper.sortOrder }.thenBy { it.paper.paperNumber })

            val totalPages = rawPapers.sumOf { it.pages.size }
            check(totalPages > 0) { "Exam has no scanned pages" }

            // Fail fast: verify every expected page exists and is readable BEFORE creating output.
            rawPapers.forEach { pw ->
                pw.pages.sortedBy { it.pageNumber }.forEach { pg ->
                    val path = if (options.includeLabeled) pg.labeledPath else pg.originalPath
                    val file = File(path)
                    check(ImageProcessor.isReadableImage(file)) {
                        "${pw.paper.effectiveTitle()}, Page ${pg.pageNumber} is missing or corrupted."
                    }
                }
            }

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
                check(exportedCount == totalPages) {
                    "Export incomplete ($exportedCount of $totalPages pages exported)."
                }
                ImageProcessor.replaceFileSafely(tempFile, targetFile)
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
                    check(ImageProcessor.isReadableImage(srcFile)) {
                        "${pw.paper.effectiveTitle()}, Page ${p.pageNumber} is missing or corrupted."
                    }
                    val sampled = ImageProcessor.decodeSampledBitmap(srcFile, preset.maxDimension)
                    val bm = ImageProcessor.reencodeForPdf(sampled, preset.jpegQuality)
                    try {
                        // Standard A4 dimensions (595 x 842 pt) independent of image quality preset.
                        val page = doc.startPage(
                            PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, index + 1).create()
                        )
                        val canvas = page.canvas
                        val scale = minOf(A4_WIDTH_PT.toFloat() / bm.width, A4_HEIGHT_PT.toFloat() / bm.height)
                        val w = bm.width * scale
                        val h = bm.height * scale
                        canvas.drawColor(Color.WHITE)
                        canvas.drawBitmap(
                            bm,
                            null,
                            RectF((A4_WIDTH_PT - w) / 2f, (A4_HEIGHT_PT - h) / 2f, (A4_WIDTH_PT + w) / 2f, (A4_HEIGHT_PT + h) / 2f),
                            Paint(Paint.FILTER_BITMAP_FLAG)
                        )
                        doc.finishPage(page)
                    } finally {
                        if (!bm.isRecycled) bm.recycle()
                    }
                    index++
                    onProgress(index, totalPages)
                }
            }
            check(index == totalPages) { "PDF export incomplete ($index of $totalPages pages)." }
            tempFile.outputStream().use { doc.writeTo(it); it.flush() }
        } finally {
            doc.close()
        }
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
        val expectedEntries = mutableListOf<String>()
        ZipOutputStream(BufferedOutputStream(tempFile.outputStream())).use { zip ->
            paperList.forEach { pw ->
                pw.pages.sortedBy { it.pageNumber }.forEach { p ->
                    val path = if (options.includeLabeled) p.labeledPath else p.originalPath
                    val src = File(path)
                    check(ImageProcessor.isReadableImage(src)) {
                        "${pw.paper.effectiveTitle()}, Page ${p.pageNumber} is missing or corrupted."
                    }
                    val entryName = "Paper_%03d/Page_%02d.jpg".format(pw.paper.paperNumber, p.pageNumber)
                    expectedEntries += entryName
                    zip.putNextEntry(ZipEntry(entryName))
                    src.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    count++
                    onProgress(count, totalPages)
                }
            }
        }
        check(count == totalPages) { "ZIP export incomplete ($count of $totalPages pages)." }
        // Verify every ZIP entry exists and decompresses cleanly with non-empty bytes.
        val verifiedEntries = mutableListOf<String>()
        val buf = ByteArray(8192)
        ZipInputStream(tempFile.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                var entryBytes = 0L
                while (true) {
                    val r = zis.read(buf)
                    if (r <= 0) break
                    entryBytes += r
                }
                check(entryBytes > 0L) { "Generated ZIP contains empty entry: ${entry.name}" }
                verifiedEntries += entry.name
                zis.closeEntry()
            }
        }
        check(verifiedEntries == expectedEntries) {
            "Generated ZIP failed integrity validation (${verifiedEntries.size}/${expectedEntries.size} entries)"
        }
        return count
    }

    private fun copyFileVerified(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        source.copyTo(destination, overwrite = true)
        if (!destination.isFile || destination.length() != source.length() || destination.length() == 0L) {
            destination.delete()
            error("Failed to copy image file cleanly")
        }
    }

    private fun pruneEmptyParentDirs(dirs: List<File?>) {
        val scansRoot = File(context.filesDir, "scans")
        val scansPrefix = scansRoot.absolutePath + File.separator
        val candidates = linkedSetOf<File>()
        dirs.filterNotNull().forEach { dir ->
            candidates += dir
            val parent = dir.parentFile
            if (parent != null && parent != scansRoot && parent.absolutePath.startsWith(scansPrefix)) {
                candidates += parent
            }
        }
        candidates.sortedByDescending { it.absolutePath.length }.forEach { dir ->
            if (dir != scansRoot && dir.isDirectory && dir.listFiles().isNullOrEmpty()) {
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
