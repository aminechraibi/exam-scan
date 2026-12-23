package com.example.examscan.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.examscan.ExamScanApplication
import com.example.examscan.data.AppSettings
import com.example.examscan.data.BackupConflictPolicy
import com.example.examscan.data.ExamEntity
import com.example.examscan.data.ExportOptions
import com.example.examscan.data.ExportResult
import com.example.examscan.data.PageEditParams
import com.example.examscan.data.PageEntity
import com.example.examscan.data.PaperEntity
import com.example.examscan.data.PendingScanKind
import com.example.examscan.data.PendingScanRequest
import com.example.examscan.data.RecoverableScanBatch
import com.example.examscan.data.RestoreSummary
import com.example.examscan.data.ThemeMode
import com.example.examscan.data.UndoSnapshot
import com.example.examscan.diagnostics.DiagnosticCategory
import com.example.examscan.diagnostics.Diagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class BusyProgress(
    val title: String,
    val current: Int = 0,
    val total: Int = 0
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val application = app as ExamScanApplication
    private val repo = application.repository
    private val settingsRepo = application.settingsRepository
    private val backupManager = application.backupManager
    private val pendingScanStore = application.pendingScanStore

    val exams = repo.observeExams()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val settings: StateFlow<AppSettings?> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _busy = MutableStateFlow<BusyProgress?>(null)
    val busy: StateFlow<BusyProgress?> = _busy.asStateFlow()

    private val _pendingUndo = MutableStateFlow<UndoSnapshot?>(null)
    val pendingUndo: StateFlow<UndoSnapshot?> = _pendingUndo.asStateFlow()

    private val _recoverableBatches = MutableStateFlow(pendingScanStore.listBatches())
    val recoverableBatches: StateFlow<List<RecoverableScanBatch>> = _recoverableBatches.asStateFlow()

    private val _pendingUnstagedRequest = MutableStateFlow(readUnstagedRequest())
    val pendingUnstagedRequest: StateFlow<PendingScanRequest?> = _pendingUnstagedRequest.asStateFlow()

    fun exam(id: Long) = repo.observeExam(id)
    fun papers(id: Long) = repo.observePapers(id)
    fun pages(id: Long) = repo.observePages(id)
    suspend fun getPage(pageId: Long) = repo.getPage(pageId)
    suspend fun getDuplicateHashes(examId: Long): Set<String> = repo.getDuplicateHashes(examId)

    fun backfillLegacyContentHashes(examId: Long) = viewModelScope.launch {
        runCatching { repo.backfillLegacyContentHashes(examId) }
            .onFailure { Diagnostics.log(DiagnosticCategory.STORAGE, "hash_backfill_failed", error = it) }
    }

    // Persistent pending scanner request helpers (survive recreation and process death).
    fun savePendingScanRequest(request: PendingScanRequest) = pendingScanStore.saveRequest(request)
    fun peekPendingScanRequest(): PendingScanRequest? = pendingScanStore.readRequest()
    fun consumePendingScanRequest(): PendingScanRequest? = pendingScanStore.consumeRequest()
    fun clearPendingScanRequest() {
        pendingScanStore.clearRequest()
        refreshRecoverableBatches()
    }
    fun clearPendingScanRequestIfMatches(requestId: String?) {
        pendingScanStore.clearRequestIfMatches(requestId)
        refreshRecoverableBatches()
    }

    private fun readUnstagedRequest(): PendingScanRequest? =
        pendingScanStore.readRequest()?.takeIf { it.resultUris.isNotEmpty() }

    fun refreshRecoverableBatches() {
        _recoverableBatches.value = pendingScanStore.listBatches()
        _pendingUnstagedRequest.value = readUnstagedRequest()
    }

    /**
     * Synchronously commits ML Kit result URIs onto the persisted request BEFORE launching
     * async staging so process death immediately after onActivityResult never loses the scan.
     */
    fun persistScanResultAndProcess(
        request: PendingScanRequest,
        uris: List<Uri>,
        done: (String) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) {
        if (uris.isEmpty()) return
        val durableReq = pendingScanStore.attachResultUris(request, uris)
        _pendingUnstagedRequest.value = durableReq
        stageAndProcessScanResult(durableReq, uris, done, failed)
    }

    fun retryPendingUnstagedRequest(
        request: PendingScanRequest,
        done: (String) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) {
        val uris = request.resultUris.map { Uri.parse(it) }
        if (uris.isEmpty()) {
            discardPendingUnstagedRequest(request.requestId)
            return
        }
        stageAndProcessScanResult(request, uris, done, failed)
    }

    fun discardPendingUnstagedRequest(requestId: String) {
        pendingScanStore.clearRequestIfMatches(requestId)
        refreshRecoverableBatches()
    }

    fun stageAndProcessScanResult(
        request: PendingScanRequest,
        uris: List<Uri>,
        done: (String) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (uris.isEmpty()) return@launch
        val durableReq = if (request.resultUris.isEmpty()) {
            pendingScanStore.attachResultUris(request, uris).also { _pendingUnstagedRequest.value = it }
        } else {
            request
        }
        if (_busy.value != null) {
            // Still stage so the successful scan result is never silently dropped.
            runCatching {
                pendingScanStore.stageIncomingBatch(durableReq, uris, batchId = durableReq.requestId)
                refreshRecoverableBatches()
            }.onFailure { t ->
                pendingScanStore.recordRequestError(durableReq.requestId, t.message ?: "Staging failed")
                refreshRecoverableBatches()
                failed(t)
            }
            return@launch
        }
        _busy.value = BusyProgress("Staging scan results…", 0, uris.size)
        val batch = try {
            pendingScanStore.stageIncomingBatch(durableReq, uris, batchId = durableReq.requestId)
                .also { refreshRecoverableBatches() }
        } catch (t: Throwable) {
            _busy.value = null
            pendingScanStore.recordRequestError(durableReq.requestId, t.message ?: "Staging failed")
            refreshRecoverableBatches()
            Diagnostics.log(DiagnosticCategory.STORAGE, "scan_stage_failed", error = t)
            failed(t)
            return@launch
        }
        processBatchInternal(batch, done, failed)
    }

    fun retryRecoverableBatch(
        batch: RecoverableScanBatch,
        done: (String) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        processBatchInternal(batch, done, failed)
    }

    fun discardRecoverableBatch(batchId: String) {
        pendingScanStore.removeBatch(batchId)
        refreshRecoverableBatches()
    }

    private suspend fun processBatchInternal(
        batch: RecoverableScanBatch,
        done: (String) -> Unit,
        failed: (Throwable) -> Unit
    ) {
        val uris = batch.filePaths.map { Uri.fromFile(File(it)) }
        val req = batch.request
        _busy.value = BusyProgress("Saving scan…", 0, uris.size)
        try {
            val message = when (req.kind) {
                PendingScanKind.SINGLE -> {
                    repo.addSinglePaper(
                        examId = req.examId,
                        uris = uris,
                        onProgress = { cur, total ->
                            _busy.value = BusyProgress("Saving scan ($cur/$total)…", cur, total)
                        },
                        batchId = batch.id
                    )
                    "Saved ${uris.size} page(s)"
                }
                PendingScanKind.BULK -> {
                    repo.addBulk(
                        examId = req.examId,
                        pagesPerPaper = req.pagesPerPaper,
                        uris = uris,
                        onProgress = { cur, total ->
                            _busy.value = BusyProgress("Saving bulk pages ($cur/$total)…", cur, total)
                        },
                        batchId = batch.id
                    )
                    "Grouped ${uris.size} scanned page(s)"
                }
                PendingScanKind.REPLACE -> {
                    repo.replacePage(req.pageId, uris.first(), batchId = batch.id)
                    "Page replaced"
                }
                PendingScanKind.INSERT -> {
                    repo.insertPage(req.paperId, req.afterPage, uris.first(), batchId = batch.id)
                    "Page inserted"
                }
            }
            pendingScanStore.removeBatch(batch.id)
            refreshRecoverableBatches()
            done(message)
        } catch (t: Throwable) {
            pendingScanStore.recordBatchError(batch.id, t.message ?: "Import failed")
            refreshRecoverableBatches()
            Diagnostics.log(DiagnosticCategory.STORAGE, "scan_batch_import_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun createExam(name: String, date: String, count: Int, onDone: (Long) -> Unit) =
        viewModelScope.launch {
            if (_busy.value != null) return@launch
            _busy.value = BusyProgress("Creating exam…")
            try {
                onDone(repo.createExam(name, date, count))
            } finally {
                _busy.value = null
            }
        }

    fun deleteExam(e: ExamEntity, onError: (Throwable) -> Unit = {}) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Deleting exam…")
        try {
            repo.deleteExam(e)
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "delete_exam_failed", error = t)
            onError(t)
        } finally {
            _busy.value = null
        }
    }

    fun deletePaperWithUndo(
        p: PaperEntity,
        onDone: (UndoSnapshot) -> Unit = {},
        onError: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Removing paper…")
        try {
            val snapshot = repo.deletePaperWithUndo(p)
            _pendingUndo.value = snapshot
            onDone(snapshot)
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "delete_paper_failed", error = t)
            onError(t)
        } finally {
            _busy.value = null
        }
    }

    fun deletePapersWithUndo(
        targets: List<PaperEntity>,
        onDone: (UndoSnapshot) -> Unit = {},
        onError: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null || targets.isEmpty()) return@launch
        _busy.value = BusyProgress("Removing ${targets.size} paper(s)…")
        try {
            val snapshot = repo.deletePapersWithUndo(targets)
            _pendingUndo.value = snapshot
            onDone(snapshot)
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "batch_delete_failed", error = t)
            onError(t)
        } finally {
            _busy.value = null
        }
    }

    fun deletePageWithUndo(
        page: PageEntity,
        onDone: (UndoSnapshot) -> Unit = {},
        onError: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Removing page…")
        try {
            val snapshot = repo.deletePageWithUndo(page) ?: return@launch
            _pendingUndo.value = snapshot
            onDone(snapshot)
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "delete_page_failed", error = t)
            onError(t)
        } finally {
            _busy.value = null
        }
    }

    fun performUndo(onDone: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        val snapshot = _pendingUndo.value ?: return@launch
        _pendingUndo.value = null
        _busy.value = BusyProgress("Restoring…")
        val restored = try {
            repo.undo(snapshot)
        } catch (t: Throwable) {
            _pendingUndo.value = snapshot
            Diagnostics.log(DiagnosticCategory.STORAGE, "undo_failed", error = t)
            false
        } finally {
            _busy.value = null
        }
        onDone(restored)
    }

    fun clearPendingUndo() {
        _pendingUndo.value = null
    }

    fun clearPendingUndoIfMatches(snapshot: UndoSnapshot) {
        if (_pendingUndo.value == snapshot) {
            _pendingUndo.value = null
        }
    }

    fun addSingle(
        examId: Long,
        uris: List<Uri>,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Saving scan…", 0, uris.size)
        try {
            repo.addSinglePaper(examId, uris) { cur, total ->
                _busy.value = BusyProgress("Saving scan ($cur/$total)…", cur, total)
            }
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "scan_save_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun addBulk(
        examId: Long,
        count: Int,
        uris: List<Uri>,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Saving & grouping bulk pages…", 0, uris.size)
        try {
            repo.addBulk(examId, count, uris) { cur, total ->
                _busy.value = BusyProgress("Saving bulk pages ($cur/$total)…", cur, total)
            }
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "bulk_save_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun replace(
        pageId: Long,
        uri: Uri,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Replacing page…")
        try {
            repo.replacePage(pageId, uri)
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "replace_page_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun insert(
        paperId: Long,
        after: Int,
        uri: Uri,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Inserting page…")
        try {
            repo.insertPage(paperId, after, uri)
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "insert_page_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun renamePaper(paperId: Long, newName: String) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        repo.renamePaper(paperId, newName)
    }

    fun reorderPapers(examId: Long, orderedIds: List<Long>) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        repo.reorderPapers(examId, orderedIds)
    }

    fun reorderPages(paperId: Long, orderedIds: List<Long>) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        repo.reorderPages(paperId, orderedIds)
    }

    fun movePageToPaper(
        pageId: Long,
        targetPaperId: Long,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Moving page…")
        try {
            repo.movePageToPaper(pageId, targetPaperId)
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "move_page_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun mergePapers(
        examId: Long,
        paperIds: List<Long>,
        done: (Long) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Merging papers…")
        try {
            done(repo.mergePapers(examId, paperIds))
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "merge_papers_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun splitPaper(
        paperId: Long,
        splitAfterPage: Int,
        done: (Long) -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Splitting paper…")
        try {
            done(repo.splitPaper(paperId, splitAfterPage))
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "split_paper_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun applyEdits(
        pageId: Long,
        edits: PageEditParams,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Applying edits…")
        try {
            repo.applyPageEdits(pageId, edits)
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "page_edit_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    fun resetEdits(
        pageId: Long,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null) return@launch
        _busy.value = BusyProgress("Resetting edits…")
        try {
            repo.resetPageEdits(pageId)
            done()
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.RUNTIME, "page_reset_failed", error = t)
            failed(t)
        } finally {
            _busy.value = null
        }
    }

    suspend fun exportWithOptions(
        examId: Long,
        options: ExportOptions,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): ExportResult = repo.exportWithOptions(examId, options, onProgress)

    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    fun setDefaultPagesPerPaper(count: Int) = viewModelScope.launch { settingsRepo.setDefaultPagesPerPaper(count) }
    fun setDefaultImageFilter(filter: String) = viewModelScope.launch { settingsRepo.setDefaultImageFilter(filter) }

    suspend fun exportBackup(uri: Uri) = backupManager.exportToUri(uri)
    suspend fun exportFullZipBackup(uri: Uri, onProgress: (Int, Int) -> Unit = { _, _ -> }) =
        backupManager.exportFullZipToUri(uri, onProgress)
    suspend fun restoreBackup(
        uri: Uri,
        conflictPolicy: BackupConflictPolicy = BackupConflictPolicy.FAIL,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): RestoreSummary = backupManager.importAutoFromUri(uri, onProgress, conflictPolicy)
    suspend fun clearAllData() {
        repo.clearAllData()
        pendingScanStore.clearAll()
        refreshRecoverableBatches()
    }
}
