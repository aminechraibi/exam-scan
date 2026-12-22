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

private data class StagedSwap(
    val destination: File,
    val stagedNew: File,
    val backupOld: File?
)

class ExamRepository(
    private val context: Context,
    private val exams: ExamDao,
    private val papers: PaperDao,
    private val pages: PageDao,
    private val database: AppDatabase? = null
) {
    private val mutationMutex = Mutex()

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
            val allPapers = papers.getForExam(e.id)
            val allPages = allPapers.flatMap { it.pages }
            val trashDir = File(context.cacheDir, "trash/exam_${System.nanoTime()}").apply { mkdirs() }
            val staged = mutableListOf<Pair<File, File>>()
            try {
                allPages.forEach { pg ->
                    stageMoveToTrash(File(pg.originalPath), trashDir, "pg_${pg.id}_orig.jpg")?.let { staged += it }
                    stageMoveToTrash(File(pg.labeledPath), trashDir, "pg_${pg.id}_lab.jpg")?.let { staged += it }
                }
                withContext(NonCancellable) {
                    runInTx { exams.delete(e) }
                    deleteExamFiles(e.id)
                    trashDir.deleteRecursively()
                }
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    restoreStagedMoves(staged)
                    trashDir.deleteRecursively()
                }
                throw t
            }
        }
    }

    suspend fun deletePaper(p: PaperEntity) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paperPages = pages.getForPaper(p.id)
            val trashDir = File(context.cacheDir, "trash/paper_${System.nanoTime()}").apply { mkdirs() }
            val staged = mutableListOf<Pair<File, File>>()
            try {
                paperPages.forEach { pg ->
                    stageMoveToTrash(File(pg.originalPath), trashDir, "pg_${pg.id}_orig.jpg")?.let { staged += it }
                    stageMoveToTrash(File(pg.labeledPath), trashDir, "pg_${pg.id}_lab.jpg")?.let { staged += it }
                }
                withContext(NonCancellable) {
                    runInTx { papers.delete(p) }
                    trashDir.deleteRecursively()
                    pruneEmptyParentDirs(paperPages.map { File(it.originalPath).parentFile })
                }
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    restoreStagedMoves(staged)
                    trashDir.deleteRecursively()
                }
                throw t
            }
        }
    }

    suspend fun deletePaperWithUndo(p: PaperEntity): UndoSnapshot.DeletedPapers =
        deletePapersWithUndo(listOf(p))

    suspend fun deletePapersWithUndo(targets: List<PaperEntity>): UndoSnapshot.DeletedPapers =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val trashDir = File(context.cacheDir, "trash/batch_${System.nanoTime()}").apply { mkdirs() }
                val staged = mutableListOf<Pair<File, File>>()
                val trashedItems = mutableListOf<TrashedPaper>()
                try {
                    targets.forEach { paper ->
                        val currentPages = pages.getForPaper(paper.id)
                        val trashedPages = currentPages.map { pg ->
                            val o = File(trashDir, "p${paper.id}_${pg.id}_orig.jpg")
                            val l = File(trashDir, "p${paper.id}_${pg.id}_lab.jpg")
                            val origFile = File(pg.originalPath)
                            val labFile = File(pg.labeledPath)
                            if (origFile.isFile) {
                                moveFile(origFile, o)
                                staged += origFile to o
                            }
                            if (labFile.isFile) {
                                moveFile(labFile, l)
                                staged += labFile to l
                            }
                            TrashedPage(pg, o, l)
                        }
                        trashedItems += TrashedPaper(paper, trashedPages)
                    }
                    withContext(NonCancellable) {
                        runInTx {
                            targets.forEach { paper -> papers.delete(paper) }
                        }
                    }
                    val label = if (targets.size == 1) {
                        "Deleted ${targets.first().effectiveTitle()}"
                    } else {
                        "Deleted ${targets.size} papers"
                    }
                    UndoSnapshot.DeletedPapers(label = label, items = trashedItems)
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        restoreStagedMoves(staged)
                        trashDir.deleteRecursively()
                    }
                    throw t
                }
            }
        }

    suspend fun clearAllData() = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            withContext(NonCancellable) {
                exams.deleteAll()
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
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Long = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            addSinglePaperLocked(examId, uris, onProgress)
        }
    }

    private suspend fun addSinglePaperLocked(
        examId: Long,
        uris: List<Uri>,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Long {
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
        try {
            // Prepare and validate all page files BEFORE creating database rows.
            uris.forEachIndexed { i, u ->
                val saved = copyAndLabel(u, examId, n, i + 1)
                savedFiles += saved
                onProgress(i + 1, uris.size)
            }
            val pid = withContext(NonCancellable) {
                var insertedPaperId = 0L
                runInTx {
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
                }
                insertedPaperId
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
            withContext(NonCancellable) {
                val createdFiles = savedFiles.flatMap { listOf(File(it.originalPath), File(it.labeledPath)) }
                createdFiles.forEach { it.delete() }
                pruneEmptyParentDirs(createdFiles.map { it.parentFile })
            }
            throw failure
        }
    }

    suspend fun addBulk(
        examId: Long,
        pagesPerPaper: Int,
        uris: List<Uri>,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): List<Long> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            require(pagesPerPaper > 0) { "Pages per paper must be greater than zero" }
            if (uris.isEmpty()) return@withLock emptyList()
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)

            val total = uris.size
            var done = 0
            val ids = mutableListOf<Long>()
            val remaining = uris.toMutableList()
            val stagedForExisting = mutableListOf<SavedPageFiles>()
            val stagedNewPapers = mutableListOf<Pair<Int, List<SavedPageFiles>>>()
            var lastPaper: PaperEntity? = null
            var lastStartPageNo = 0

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
                        stagedForExisting += saved
                        done++
                        onProgress(done, total)
                    }
                }

                var nextNumber = nextUniquePaperNumberLocked(examId)
                ExamFileRules.groupPages(remaining, pagesPerPaper).forEach { group ->
                    val paperNo = nextNumber++
                    val groupSaved = group.mapIndexed { idx, uri ->
                        val saved = copyAndLabel(uri, examId, paperNo, idx + 1)
                        done++
                        onProgress(done, total)
                        saved
                    }
                    stagedNewPapers += paperNo to groupSaved
                }

                // Commit ALL DB changes atomically once every single image passed validation.
                withContext(NonCancellable) {
                    runInTx {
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
                    }
                }
                ids
            } catch (failure: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "bulk_import_rolled_back", error = failure)
                withContext(NonCancellable) {
                    val allFiles = buildList {
                        stagedForExisting.forEach { add(File(it.originalPath)); add(File(it.labeledPath)) }
                        stagedNewPapers.forEach { (_, list) ->
                            list.forEach { add(File(it.originalPath)); add(File(it.labeledPath)) }
                        }
                    }
                    allFiles.forEach { it.delete() }
                    pruneEmptyParentDirs(allFiles.map { it.parentFile })
                }
                throw failure
            }
        }
    }

    suspend fun replacePage(pageId: Long, uri: Uri) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val old = pages.get(pageId) ?: return@withLock
            val paper = papers.get(old.paperId) ?: return@withLock
            val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, old.pageNumber)
            try {
                withContext(NonCancellable) {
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
                    // Delete previous valid files ONLY after DB commit succeeds.
                    File(old.originalPath).delete()
                    File(old.labeledPath).delete()
                }
            } catch (failure: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "retake_rolled_back", error = failure)
                withContext(NonCancellable) {
                    File(saved.originalPath).delete()
                    File(saved.labeledPath).delete()
                }
                throw failure
            }
        }
    }

    suspend fun insertPage(paperId: Long, afterPage: Int, uri: Uri) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            ImageProcessor.ensureStorageAvailable(context.filesDir, ImageProcessor.MIN_FREE_BYTES_SCAN)
            val paper = papers.get(paperId) ?: return@withLock
            val current = pages.getForPaper(paperId)
            val expected = exams.get(paper.examId)?.pagesPerPaper ?: error("Exam not found")
            require(current.size < expected) { "Paper already has its maximum of $expected page(s)" }

            val saved = copyAndLabel(uri, paper.examId, paper.paperNumber, afterPage + 1)
            try {
                withContext(NonCancellable) {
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
                }
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    File(saved.originalPath).delete()
                    File(saved.labeledPath).delete()
                }
                throw failure
            }
        }
    }

    suspend fun deletePage(page: PageEntity) = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val paper = papers.get(page.paperId) ?: return@withLock
            val trashDir = File(context.cacheDir, "trash/del_pg_${System.nanoTime()}").apply { mkdirs() }
            val staged = mutableListOf<Pair<File, File>>()
            try {
                stageMoveToTrash(File(page.originalPath), trashDir, "pg_${page.id}_orig.jpg")?.let { staged += it }
                stageMoveToTrash(File(page.labeledPath), trashDir, "pg_${page.id}_lab.jpg")?.let { staged += it }
                withContext(NonCancellable) {
                    runInTx {
                        pages.delete(page)
                        renumberPages(paper.id)
                        papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                    }
                    trashDir.deleteRecursively()
                }
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    restoreStagedMoves(staged)
                    trashDir.deleteRecursively()
                }
                throw t
            }
        }
    }

    suspend fun deletePageWithUndo(page: PageEntity): UndoSnapshot.DeletedPage? =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val paper = papers.get(page.paperId) ?: return@withLock null
                val trashDir = File(context.cacheDir, "trash/page_${System.nanoTime()}").apply { mkdirs() }
                val staged = mutableListOf<Pair<File, File>>()
                try {
                    val trashedOrig = File(trashDir, "pg_${page.id}_orig.jpg")
                    val trashedLab = File(trashDir, "pg_${page.id}_lab.jpg")
                    val orig = File(page.originalPath)
                    val lab = File(page.labeledPath)
                    if (orig.isFile) {
                        moveFile(orig, trashedOrig)
                        staged += orig to trashedOrig
                    }
                    if (lab.isFile) {
                        moveFile(lab, trashedLab)
                        staged += lab to trashedLab
                    }
                    withContext(NonCancellable) {
                        runInTx {
                            pages.delete(page)
                            renumberPages(paper.id)
                            papers.update(paper.copy(updatedAt = System.currentTimeMillis()))
                        }
                    }
                    UndoSnapshot.DeletedPage(
                        label = "Deleted page ${page.pageNumber}",
                        page = page,
                        trashedOriginal = trashedOrig,
                        trashedLabeled = trashedLab
                    )
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        restoreStagedMoves(staged)
                        trashDir.deleteRecursively()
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
                    val copiedTargets = mutableListOf<File>()
                    try {
                        copyIfExists(snapshot.trashedOriginal, File(snapshot.page.originalPath))?.let { copiedTargets += it }
                        copyIfExists(snapshot.trashedLabeled, File(snapshot.page.labeledPath))?.let { copiedTargets += it }
                        withContext(NonCancellable) {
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
                        }
                        true
                    } catch (t: Throwable) {
                        withContext(NonCancellable) { copiedTargets.forEach { it.delete() } }
                        throw t
                    }
                }

                is UndoSnapshot.DeletedPapers -> {
                    val copiedTargets = mutableListOf<File>()
                    val swaps = mutableListOf<StagedSwap>()
                    try {
                        val preparedItems = snapshot.items.mapNotNull { item ->
                            if (exams.get(item.paper.examId) == null) return@mapNotNull null
                            val collision = papers.hasPaperNumber(item.paper.examId, item.paper.paperNumber)
                            val targetNumber = if (collision) {
                                nextUniquePaperNumberLocked(item.paper.examId)
                            } else {
                                item.paper.paperNumber
                            }
                            item.pages.forEach { tp ->
                                copyIfExists(tp.trashedOriginal, File(tp.page.originalPath))?.let { copiedTargets += it }
                                copyIfExists(tp.trashedLabeled, File(tp.page.labeledPath))?.let { copiedTargets += it }
                            }
                            if (collision) {
                                val label = ExamFileRules.paperLabel(targetNumber)
                                item.pages.forEach { tp ->
                                    val orig = File(tp.page.originalPath)
                                    val lab = File(tp.page.labeledPath)
                                    if (orig.isFile) {
                                        val tmp = ImageProcessor.renderEditedAndLabeledToTemp(
                                            context = context,
                                            original = orig,
                                            targetOutput = lab,
                                            label = label,
                                            edits = tp.page.editParams()
                                        )
                                        swaps += StagedSwap(lab, tmp, null)
                                    }
                                }
                            }
                            item.paper.copy(paperNumber = targetNumber, updatedAt = System.currentTimeMillis()) to item.pages
                        }
                        if (preparedItems.isEmpty()) return@withLock false
                        withContext(NonCancellable) {
                            runInTx {
                                val usedNumbers = mutableMapOf<Long, MutableSet<Int>>()
                                preparedItems.forEach { (paper, trashedPages) ->
                                    val used = usedNumbers.getOrPut(paper.examId) { mutableSetOf() }
                                    var finalNum = paper.paperNumber
                                    while (finalNum in used || papers.hasPaperNumber(paper.examId, finalNum)) {
                                        finalNum = maxOf(finalNum + 1, papers.nextNumber(paper.examId))
                                    }
                                    used += finalNum
                                    papers.insert(paper.copy(paperNumber = finalNum))
                                    trashedPages.forEach { tp -> pages.insert(tp.page) }
                                }
                            }
                            applyStagedSwaps(swaps)
                            cleanupSwapBackups(swaps)
                            snapshot.items.firstOrNull()?.pages?.firstOrNull()?.trashedOriginal?.parentFile?.deleteRecursively()
                        }
                        true
                    } catch (t: Throwable) {
                        withContext(NonCancellable) {
                            rollbackSwaps(swaps)
                            copiedTargets.forEach { it.delete() }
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
            val lab = File(page.labeledPath)
            val swaps = mutableListOf<StagedSwap>()
            try {
                if (orig.isFile) {
                    val tmp = ImageProcessor.renderEditedAndLabeledToTemp(
                        context = context,
                        original = orig,
                        targetOutput = lab,
                        label = ExamFileRules.paperLabel(targetPaper.paperNumber),
                        edits = page.editParams()
                    )
                    swaps += StagedSwap(lab, tmp, null)
                }
                withContext(NonCancellable) {
                    runInTx {
                        val targetPages = pages.getForPaper(targetPaperId)
                        pages.update(page.copy(paperId = targetPaperId, pageNumber = targetPages.size + 1))
                        renumberPages(sourcePaper.id)
                        papers.update(sourcePaper.copy(updatedAt = System.currentTimeMillis()))
                        papers.update(targetPaper.copy(updatedAt = System.currentTimeMillis()))
                    }
                    applyStagedSwaps(swaps)
                    cleanupSwapBackups(swaps)
                }
            } catch (t: Throwable) {
                withContext(NonCancellable) { rollbackSwaps(swaps) }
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
            val swaps = mutableListOf<StagedSwap>()
            try {
                pagesToMove.forEach { pg ->
                    val orig = File(pg.originalPath)
                    val lab = File(pg.labeledPath)
                    if (orig.isFile) {
                        val tmp = ImageProcessor.renderEditedAndLabeledToTemp(
                            context = context,
                            original = orig,
                            targetOutput = lab,
                            label = label,
                            edits = pg.editParams()
                        )
                        swaps += StagedSwap(lab, tmp, null)
                    }
                }
                withContext(NonCancellable) {
                    runInTx {
                        var nextPageNo = pages.getForPaper(destination.id).size + 1
                        others.forEach { other ->
                            pages.getForPaper(other.id).sortedBy { it.pageNumber }.forEach { pg ->
                                pages.update(pg.copy(paperId = destination.id, pageNumber = nextPageNo++))
                            }
                            papers.delete(other)
                        }
                        papers.update(destination.copy(updatedAt = System.currentTimeMillis()))
                    }
                    applyStagedSwaps(swaps)
                    cleanupSwapBackups(swaps)
                }
                destination.id
            } catch (t: Throwable) {
                withContext(NonCancellable) { rollbackSwaps(swaps) }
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
            val swaps = mutableListOf<StagedSwap>()
            var newPaperId = 0L

            try {
                tail.forEach { pg ->
                    val orig = File(pg.originalPath)
                    val lab = File(pg.labeledPath)
                    if (orig.isFile) {
                        val tmp = ImageProcessor.renderEditedAndLabeledToTemp(
                            context = context,
                            original = orig,
                            targetOutput = lab,
                            label = newLabel,
                            edits = pg.editParams()
                        )
                        swaps += StagedSwap(lab, tmp, null)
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
                            pages.update(pg.copy(paperId = newPaperId, pageNumber = idx + 1))
                        }
                        renumberPages(source.id)
                        papers.update(source.copy(updatedAt = System.currentTimeMillis()))
                    }
                    applyStagedSwaps(swaps)
                    cleanupSwapBackups(swaps)
                }
                newPaperId
            } catch (t: Throwable) {
                withContext(NonCancellable) { rollbackSwaps(swaps) }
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
            val labeled = File(page.labeledPath)
            require(original.isFile) { "Original scan file is missing" }

            val swaps = mutableListOf<StagedSwap>()
            try {
                val tmp = ImageProcessor.renderEditedAndLabeledToTemp(
                    context = context,
                    original = original,
                    targetOutput = labeled,
                    label = ExamFileRules.paperLabel(paper.paperNumber),
                    edits = normalized
                )
                swaps += StagedSwap(labeled, tmp, null)
                withContext(NonCancellable) {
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
                    applyStagedSwaps(swaps)
                    cleanupSwapBackups(swaps)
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
                withContext(NonCancellable) { rollbackSwaps(swaps) }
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

    private fun applyStagedSwaps(swaps: MutableList<StagedSwap>) {
        val applied = mutableListOf<StagedSwap>()
        try {
            swaps.forEach { swap ->
                val backup = if (swap.destination.exists()) {
                    val b = File(swap.destination.parentFile, "${swap.destination.name}.swap.bak")
                    b.delete()
                    moveFile(swap.destination, b)
                    b
                } else null
                moveFile(swap.stagedNew, swap.destination)
                applied += swap.copy(backupOld = backup)
            }
        } catch (t: Throwable) {
            rollbackSwaps(applied)
            swaps.drop(applied.size).forEach { it.stagedNew.delete() }
            throw t
        }
        applied.forEachIndexed { idx, s -> swaps[idx] = s }
    }

    private fun cleanupSwapBackups(swaps: List<StagedSwap>) {
        swaps.forEach {
            it.backupOld?.delete()
            it.stagedNew.delete()
        }
    }

    private fun rollbackSwaps(swaps: List<StagedSwap>) {
        swaps.asReversed().forEach { swap ->
            swap.stagedNew.delete()
            val backup = swap.backupOld
            if (backup != null && backup.exists()) {
                runCatching { moveFile(backup, swap.destination) }
            }
        }
    }

    private fun stageMoveToTrash(source: File, trashDir: File, fileName: String): Pair<File, File>? {
        if (!source.isFile) return null
        val target = File(trashDir, fileName)
        moveFile(source, target)
        return source to target
    }

    private fun restoreStagedMoves(staged: List<Pair<File, File>>) {
        staged.asReversed().forEach { (original, trashed) ->
            if (trashed.isFile) {
                runCatching { moveFile(trashed, original) }
            }
        }
    }

    private fun moveFile(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        if (!source.renameTo(destination)) {
            source.copyTo(destination, overwrite = true)
            source.delete()
        }
    }

    private fun copyIfExists(source: File, destination: File): File? {
        if (!source.isFile) return null
        destination.parentFile?.mkdirs()
        source.copyTo(destination, overwrite = true)
        return destination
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
