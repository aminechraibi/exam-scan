package com.example.examscan.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.examscan.ExamScanApplication
import com.example.examscan.data.AppSettings
import com.example.examscan.data.ExamEntity
import com.example.examscan.data.ExportOptions
import com.example.examscan.data.ExportResult
import com.example.examscan.data.PageEditParams
import com.example.examscan.data.PageEntity
import com.example.examscan.data.PaperEntity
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

    val exams = repo.observeExams()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val settings: StateFlow<AppSettings?> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _busy = MutableStateFlow<BusyProgress?>(null)
    val busy: StateFlow<BusyProgress?> = _busy.asStateFlow()

    private val _pendingUndo = MutableStateFlow<UndoSnapshot?>(null)
    val pendingUndo: StateFlow<UndoSnapshot?> = _pendingUndo.asStateFlow()

    fun exam(id: Long) = repo.observeExam(id)
    fun papers(id: Long) = repo.observePapers(id)
    fun pages(id: Long) = repo.observePages(id)
    suspend fun getPage(pageId: Long) = repo.getPage(pageId)
    suspend fun getDuplicateHashes(examId: Long): Set<String> = repo.getDuplicateHashes(examId)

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

    fun deleteExam(e: ExamEntity) = viewModelScope.launch {
        repo.deleteExam(e)
    }

    fun deletePaperWithUndo(p: PaperEntity, onDone: (UndoSnapshot) -> Unit = {}) =
        viewModelScope.launch {
            if (_busy.value != null) return@launch
            val snapshot = repo.deletePaperWithUndo(p)
            _pendingUndo.value = snapshot
            onDone(snapshot)
        }

    fun deletePapersWithUndo(
        targets: List<PaperEntity>,
        onDone: (UndoSnapshot) -> Unit = {},
        onError: (Throwable) -> Unit = {}
    ) = viewModelScope.launch {
        if (_busy.value != null || targets.isEmpty()) return@launch
        try {
            val snapshot = repo.deletePapersWithUndo(targets)
            _pendingUndo.value = snapshot
            onDone(snapshot)
        } catch (t: Throwable) {
            Diagnostics.log(DiagnosticCategory.STORAGE, "batch_delete_failed", error = t)
            onError(t)
        }
    }

    fun deletePageWithUndo(page: PageEntity, onDone: (UndoSnapshot) -> Unit = {}) =
        viewModelScope.launch {
            if (_busy.value != null) return@launch
            val snapshot = repo.deletePageWithUndo(page) ?: return@launch
            _pendingUndo.value = snapshot
            onDone(snapshot)
        }

    fun performUndo(onDone: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val snapshot = _pendingUndo.value ?: return@launch
        _pendingUndo.value = null
        val restored = runCatching { repo.undo(snapshot) }
            .onFailure { Diagnostics.log(DiagnosticCategory.STORAGE, "undo_failed", error = it) }
            .getOrDefault(false)
        onDone(restored)
    }

    fun clearPendingUndo() {
        _pendingUndo.value = null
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
        repo.renamePaper(paperId, newName)
    }

    fun reorderPapers(examId: Long, orderedIds: List<Long>) = viewModelScope.launch {
        repo.reorderPapers(examId, orderedIds)
    }

    fun reorderPages(paperId: Long, orderedIds: List<Long>) = viewModelScope.launch {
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
    suspend fun restoreBackup(uri: Uri): RestoreSummary = backupManager.importFromUri(uri)
    suspend fun clearAllData() = repo.clearAllData()
}
