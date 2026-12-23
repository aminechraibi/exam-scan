package com.example.examscan.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import com.example.examscan.R
import com.example.examscan.data.ExportFormat
import com.example.examscan.data.ExportOptions
import com.example.examscan.data.ExportResult
import com.example.examscan.data.PaperEntity
import com.example.examscan.data.PaperWithPages
import com.example.examscan.data.PendingScanKind
import com.example.examscan.data.PendingScanRequest
import com.example.examscan.data.UndoSnapshot
import com.example.examscan.diagnostics.DiagnosticCategory
import com.example.examscan.diagnostics.Diagnostics
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class ScanMode { Single, Bulk }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExamScreen(vm: AppViewModel, nav: NavHostController, examId: Long) {
    val exam by vm.exam(examId).collectAsState(initial = null)
    val rawPapers by vm.papers(examId).collectAsState(initial = emptyList())
    val busy by vm.busy.collectAsStateWithLifecycle()
    val recoverableBatches by vm.recoverableBatches.collectAsStateWithLifecycle()
    val pendingUnstaged by vm.pendingUnstagedRequest.collectAsStateWithLifecycle()
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(examId) {
        vm.backfillLegacyContentHashes(examId)
    }

    var duplicateHashes by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(rawPapers) {
        duplicateHashes = vm.getDuplicateHashes(examId)
    }

    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(PaperFilter.ALL) }
    var sort by remember { mutableStateOf(PaperSort.NEWEST) }
    var sortMenu by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }

    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    val selectionMode = selectedIds.isNotEmpty()

    var renamingPaper by remember { mutableStateOf<PaperEntity?>(null) }
    var splittingPaper by remember { mutableStateOf<PaperWithPages?>(null) }
    var confirmMergeIds by remember { mutableStateOf<List<Long>?>(null) }
    var showExportDialog by remember { mutableStateOf<ExportFormat?>(null) }
    var exportSelectionIds by remember { mutableStateOf<Set<Long>?>(null) }
    var readyExport by remember { mutableStateOf<ExportResult?>(null) }
    var exportProgress by remember { mutableStateOf<BusyProgress?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var launchInFlight by remember { mutableStateOf(false) }

    val noShareAppMsg = stringResource(R.string.error_no_share_app)
    val expected = exam?.pagesPerPaper ?: 1
    val stats = remember(rawPapers, expected, duplicateHashes) {
        ExamUiRules.computeExamStats(rawPapers, expected, duplicateHashes)
    }
    val hasActiveFilter = searchQuery.isNotBlank() || filter != PaperFilter.ALL
    val fullCustomOrder = remember(rawPapers) {
        rawPapers.sortedWith(compareBy<PaperWithPages> { it.paper.sortOrder }.thenBy { it.paper.paperNumber })
    }
    val displayedPapers = remember(rawPapers, expected, searchQuery, filter, sort, duplicateHashes) {
        ExamUiRules.filterAndSortPapers(rawPapers, expected, searchQuery, filter, sort, duplicateHashes)
    }
    val examRecoveryBatches = remember(recoverableBatches, examId) {
        recoverableBatches.filter {
            it.request.examId == examId &&
                (it.request.kind == PendingScanKind.SINGLE || it.request.kind == PendingScanKind.BULK)
        }
    }
    val examUnstagedRequest = remember(pendingUnstaged, examId) {
        pendingUnstaged?.takeIf {
            it.examId == examId &&
                (it.kind == PendingScanKind.SINGLE || it.kind == PendingScanKind.BULK)
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val target = result.data?.data
        val source = readyExport
        if (result.resultCode == Activity.RESULT_OK && target != null && source != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        activity.contentResolver.openInputStream(source.uri)?.use { input ->
                            activity.contentResolver.openOutputStream(target)?.use { input.copyTo(it) }
                                ?: error("Cannot open destination")
                        } ?: error("Cannot open export")
                    }
                    Diagnostics.log(DiagnosticCategory.SHARING, "export_saved", mapOf("type" to source.format.name))
                    readyExport = null
                    snackbar.showSnackbar("Saved ${source.fileName}")
                } catch (t: Throwable) {
                    Diagnostics.log(DiagnosticCategory.STORAGE, "export_save_failed", error = t)
                    error = t.message ?: "Save failed"
                }
            }
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { r ->
        launchInFlight = false
        val persistedReq = vm.peekPendingScanRequest()
        if (r.resultCode == Activity.RESULT_OK) {
            val result = GmsDocumentScanningResult.fromActivityResultIntent(r.data)
            val uris = result?.pages?.map { it.imageUri }.orEmpty()
            val effectiveReq = persistedReq ?: PendingScanRequest(
                kind = PendingScanKind.SINGLE,
                examId = examId,
                pagesPerPaper = exam?.pagesPerPaper ?: 1
            )
            Diagnostics.log(
                DiagnosticCategory.ML_KIT,
                "scanner_result",
                mapOf(
                    "mode" to effectiveReq.kind.name,
                    "page_count" to uris.size,
                    "recovered_req" to (persistedReq == null)
                )
            )
            if (uris.isNotEmpty()) {
                // Keep active_request persisted with result URIs until durable staging commits.
                vm.persistScanResultAndProcess(
                    request = effectiveReq,
                    uris = uris,
                    done = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    failed = { error = it.message ?: "Failed to save scan. You can retry from the recovery banner." }
                )
            } else {
                vm.clearPendingScanRequestIfMatches(persistedReq?.requestId)
                error = "Scanner returned no pages. Please try scanning again."
            }
        } else {
            vm.clearPendingScanRequestIfMatches(persistedReq?.requestId)
            Diagnostics.log(DiagnosticCategory.ML_KIT, "scanner_cancelled", mapOf("result_code" to r.resultCode))
        }
    }

    fun scan(mode: ScanMode) {
        val e = exam ?: return
        if (busy != null || launchInFlight) return
        launchInFlight = true
        val req = PendingScanRequest(
            kind = if (mode == ScanMode.Single) PendingScanKind.SINGLE else PendingScanKind.BULK,
            examId = examId,
            pagesPerPaper = e.pagesPerPaper
        )
        vm.savePendingScanRequest(req)
        val limit = if (mode == ScanMode.Single) e.pagesPerPaper else 200
        Diagnostics.log(DiagnosticCategory.ML_KIT, "scanner_requested", mapOf("mode" to mode.name, "page_limit" to limit))
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(limit)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(activity)
            .addOnSuccessListener {
                Diagnostics.log(DiagnosticCategory.ML_KIT, "scanner_ready")
                scanLauncher.launch(IntentSenderRequest.Builder(it).build())
            }
            .addOnFailureListener {
                launchInFlight = false
                vm.clearPendingScanRequestIfMatches(req.requestId)
                Diagnostics.log(DiagnosticCategory.ML_KIT, "scanner_launch_failed", error = it)
                error = it.message ?: "Scanner unavailable"
            }
    }

    fun showUndoSnackbar(snapshot: UndoSnapshot) {
        scope.launch {
            val res = snackbar.showSnackbar(
                message = snapshot.label,
                actionLabel = "Undo",
                duration = SnackbarDuration.Long
            )
            if (res == SnackbarResult.ActionPerformed) {
                vm.performUndo { ok ->
                    if (!ok) error = "Could not restore item."
                }
            } else {
                vm.clearPendingUndoIfMatches(snapshot)
            }
        }
    }

    fun runExport(options: ExportOptions) {
        showExportDialog = null
        val applied = options.copy(selectedPaperIds = exportSelectionIds)
        exportProgress = BusyProgress("Preparing ${applied.format.name} export…")
        scope.launch {
            try {
                val res = vm.exportWithOptions(examId, applied) { cur, total ->
                    exportProgress = BusyProgress("Exporting page $cur/$total…", cur, total)
                }
                readyExport = res
                selectedIds = emptySet()
            } catch (t: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "export_failed", error = t)
                error = t.message ?: "Export failed"
            } finally {
                exportProgress = null
            }
        }
    }

    val canExport = ExamUiRules.canExport(rawPapers.map { it.pages.size })

    Scaffold(
        topBar = {
            if (selectionMode) {
                TopAppBar(
                    title = { Text("${selectedIds.size} selected", fontWeight = FontWeight.Bold) },
                    navigationIcon = {
                        IconButton(onClick = { selectedIds = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear selection")
                        }
                    },
                    actions = {
                        IconButton(onClick = {
                            selectedIds = if (selectedIds.size == displayedPapers.size) emptySet()
                            else displayedPapers.map { it.paper.id }.toSet()
                        }) {
                            Icon(Icons.Default.SelectAll, contentDescription = "Select all")
                        }
                        if (selectedIds.size >= 2) {
                            IconButton(onClick = {
                                confirmMergeIds = displayedPapers.filter { it.paper.id in selectedIds }.map { it.paper.id }
                            }) {
                                Icon(Icons.AutoMirrored.Filled.MergeType, contentDescription = "Merge selected papers")
                            }
                        }
                        IconButton(onClick = {
                            exportSelectionIds = selectedIds
                            showExportDialog = ExportFormat.PDF
                        }) {
                            Icon(Icons.Default.PictureAsPdf, contentDescription = "Export selected")
                        }
                        IconButton(onClick = {
                            val toDelete = rawPapers.filter { it.paper.id in selectedIds }.map { it.paper }
                            selectedIds = emptySet()
                            vm.deletePapersWithUndo(
                                targets = toDelete,
                                onDone = { snap -> showUndoSnackbar(snap) },
                                onError = { error = it.message ?: "Delete failed" }
                            )
                        }) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "Delete selected")
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                exam?.name ?: "Exam",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            exam?.let {
                                Text(
                                    "${it.examDate} • ${stats.totalPapers} papers • ${stats.totalPages} pages",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { nav.popBackStack() }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back)
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { showSearch = !showSearch }) {
                            Icon(Icons.Default.Search, contentDescription = "Search papers")
                        }
                        Box {
                            IconButton(onClick = { sortMenu = true }) {
                                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Sort papers")
                            }
                            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                                PaperSort.entries.forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option.label) },
                                        leadingIcon = {
                                            if (sort == option) Icon(Icons.Default.CheckCircle, contentDescription = null)
                                        },
                                        onClick = { sort = option; sortMenu = false }
                                    )
                                }
                            }
                        }
                        IconButton(onClick = { nav.navigate("settings") }) {
                            Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.action_settings))
                        }
                        Box {
                            IconButton(
                                onClick = { menu = true },
                                modifier = Modifier.testTag("export_menu_button")
                            ) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.action_more_options))
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.exam_export_pdf)) },
                                    onClick = {
                                        menu = false
                                        exportSelectionIds = null
                                        showExportDialog = ExportFormat.PDF
                                    },
                                    leadingIcon = { Icon(Icons.Default.PictureAsPdf, contentDescription = null) },
                                    enabled = canExport,
                                    modifier = Modifier.testTag("export_pdf_button")
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.exam_export_zip)) },
                                    onClick = {
                                        menu = false
                                        exportSelectionIds = null
                                        showExportDialog = ExportFormat.ZIP
                                    },
                                    leadingIcon = { Icon(Icons.Default.FolderZip, contentDescription = null) },
                                    enabled = canExport,
                                    modifier = Modifier.testTag("export_zip_button")
                                )
                            }
                        }
                    }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (!selectionMode) {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SmallFloatingActionButton(
                        onClick = { scan(ScanMode.Bulk) },
                        modifier = Modifier.testTag("bulk_scan_button")
                    ) {
                        Icon(Icons.Default.Collections, contentDescription = stringResource(R.string.exam_bulk_scan))
                    }
                    ExtendedFloatingActionButton(
                        text = { Text(stringResource(R.string.exam_scan_paper)) },
                        icon = { Icon(Icons.Default.DocumentScanner, contentDescription = null) },
                        onClick = { scan(ScanMode.Single) },
                        modifier = Modifier.testTag("single_scan_button")
                    )
                }
            }
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
            ) {
                examUnstagedRequest?.let { pending ->
                    RecoverableScanBanner(
                        title = stringResource(R.string.scan_recovery_title),
                        subtitle = buildString {
                            append(stringResource(R.string.scan_recovery_body, pending.resultUris.size))
                            if (pending.lastError.isNotBlank()) {
                                append(" (${pending.lastError})")
                            }
                        },
                        onRetry = {
                            vm.retryPendingUnstagedRequest(
                                request = pending,
                                done = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                                failed = { error = it.message ?: "Failed to save scan" }
                            )
                        },
                        onDiscard = { vm.discardPendingUnstagedRequest(pending.requestId) }
                    )
                }

                examRecoveryBatches.forEach { batch ->
                    RecoverableScanBanner(
                        title = stringResource(R.string.scan_recovery_title),
                        subtitle = buildString {
                            append(stringResource(R.string.scan_recovery_body, batch.filePaths.size))
                            if (batch.lastError.isNotBlank()) {
                                append(" (${batch.lastError})")
                            }
                        },
                        onRetry = {
                            vm.retryRecoverableBatch(
                                batch = batch,
                                done = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                                failed = { error = it.message ?: "Failed to save scan" }
                            )
                        },
                        onDiscard = { vm.discardRecoverableBatch(batch.id) }
                    )
                }

                if (rawPapers.isNotEmpty()) {
                    StatsStrip(stats = stats)
                    if (showSearch) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search by paper number or name") },
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear search")
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PaperFilter.entries.forEach { f ->
                            FilterChip(
                                selected = filter == f,
                                onClick = { filter = f },
                                label = {
                                    val count = when (f) {
                                        PaperFilter.ALL -> stats.totalPapers
                                        PaperFilter.COMPLETE -> stats.completePapers
                                        PaperFilter.INCOMPLETE -> stats.incompletePapers
                                        PaperFilter.EXCESS -> stats.excessPapers
                                        PaperFilter.DUPLICATES -> rawPapers.count { pw ->
                                            pw.pages.any { it.contentHash.isNotEmpty() && it.contentHash in duplicateHashes }
                                        }
                                    }
                                    Text("${f.label} ($count)")
                                }
                            )
                        }
                    }
                }

                if (rawPapers.isEmpty()) {
                    EmptyState(
                        title = stringResource(R.string.exam_empty_title),
                        text = stringResource(R.string.exam_empty_body),
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (displayedPapers.isEmpty()) {
                    EmptyState(
                        title = "No matching papers",
                        text = "Try clearing the search query or switching filters.",
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 132.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        itemsIndexed(displayedPapers, key = { _, it -> it.paper.id }) { _, pw ->
                            val hasDup = pw.pages.any {
                                it.contentHash.isNotEmpty() && it.contentHash in duplicateHashes
                            }
                            val fullIndex = fullCustomOrder.indexOfFirst { it.paper.id == pw.paper.id }
                            ManagedPaperCard(
                                pw = pw,
                                expected = expected,
                                hasDuplicate = hasDup,
                                selected = pw.paper.id in selectedIds,
                                selectionMode = selectionMode,
                                canMoveUp = !hasActiveFilter && sort == PaperSort.CUSTOM_ORDER && fullIndex > 0,
                                canMoveDown = !hasActiveFilter && sort == PaperSort.CUSTOM_ORDER && fullIndex in 0 until fullCustomOrder.lastIndex,
                                onClick = {
                                    if (selectionMode) {
                                        selectedIds = if (pw.paper.id in selectedIds) {
                                            selectedIds - pw.paper.id
                                        } else {
                                            selectedIds + pw.paper.id
                                        }
                                    } else {
                                        nav.navigate("paper/${pw.paper.id}/$expected")
                                    }
                                },
                                onLongClick = {
                                    selectedIds = selectedIds + pw.paper.id
                                },
                                onRename = { renamingPaper = pw.paper },
                                onSplit = { splittingPaper = pw },
                                onMoveUp = {
                                    if (fullIndex > 0) {
                                        val ids = fullCustomOrder.map { it.paper.id }.toMutableList()
                                        val tmp = ids[fullIndex - 1]
                                        ids[fullIndex - 1] = ids[fullIndex]
                                        ids[fullIndex] = tmp
                                        vm.reorderPapers(examId, ids)
                                    }
                                },
                                onMoveDown = {
                                    if (fullIndex in 0 until fullCustomOrder.lastIndex) {
                                        val ids = fullCustomOrder.map { it.paper.id }.toMutableList()
                                        val tmp = ids[fullIndex + 1]
                                        ids[fullIndex + 1] = ids[fullIndex]
                                        ids[fullIndex] = tmp
                                        vm.reorderPapers(examId, ids)
                                    }
                                },
                                onExportPaper = {
                                    exportSelectionIds = setOf(pw.paper.id)
                                    showExportDialog = ExportFormat.PDF
                                },
                                onDelete = {
                                    vm.deletePaperWithUndo(
                                        p = pw.paper,
                                        onDone = { snap -> showUndoSnackbar(snap) },
                                        onError = { error = it.message ?: "Delete failed" }
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Action failed") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { error = null }) { Text(stringResource(R.string.action_ok)) }
            }
        )
    }

    renamingPaper?.let { p ->
        RenamePaperDialog(
            currentName = p.displayName,
            fallbackLabel = "Paper ${p.paperNumber}",
            onDismiss = { renamingPaper = null },
            onSave = { newName ->
                vm.renamePaper(p.id, newName)
                renamingPaper = null
            }
        )
    }

    splittingPaper?.let { pw ->
        SplitPaperDialog(
            pageCount = pw.pages.size,
            paperTitle = pw.paper.effectiveTitle(),
            onDismiss = { splittingPaper = null },
            onSplit = { after ->
                splittingPaper = null
                vm.splitPaper(
                    paperId = pw.paper.id,
                    splitAfterPage = after,
                    done = { scope.launch { snackbar.showSnackbar("Split into two papers") } },
                    failed = { error = it.message ?: "Split failed" }
                )
            }
        )
    }

    confirmMergeIds?.let { ids ->
        AlertDialog(
            onDismissRequest = { confirmMergeIds = null },
            title = { Text(stringResource(R.string.merge_confirm_title, ids.size)) },
            text = { Text(stringResource(R.string.merge_confirm_body)) },
            confirmButton = {
                Button(onClick = {
                    confirmMergeIds = null
                    vm.mergePapers(
                        examId = examId,
                        paperIds = ids,
                        done = {
                            selectedIds = emptySet()
                            scope.launch { snackbar.showSnackbar("Papers merged") }
                        },
                        failed = { error = it.message ?: "Merge failed" }
                    )
                }) {
                    Text(stringResource(R.string.merge_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmMergeIds = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    showExportDialog?.let { initialFmt ->
        val safeDefault = exam?.let { "${it.name}_${it.examDate}" } ?: "ExamScan"
        ExportOptionsDialog(
            initialFormat = initialFmt,
            defaultFileName = safeDefault,
            selectedCount = exportSelectionIds?.size,
            totalPaperCount = rawPapers.size,
            onDismiss = { showExportDialog = null },
            onExport = ::runExport
        )
    }

    (exportProgress ?: busy)?.let { BusyOverlay(it) }

    readyExport?.let { item ->
        val sizeKb = (item.sizeBytes / 1024L).coerceAtLeast(1L)
        AlertDialog(
            onDismissRequest = { readyExport = null },
            title = { Text(stringResource(R.string.exam_export_ready)) },
            text = {
                Text("${item.fileName}\n${item.pageCount} page(s) • $sizeKb KB\n\nSave to your device or share with another app.")
            },
            confirmButton = {
                Button(onClick = {
                    val launched = shareExportFile(activity, item.uri, item.mimeType)
                    readyExport = null
                    if (!launched) error = noShareAppMsg
                }) {
                    Text(stringResource(R.string.action_share))
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = item.mimeType
                            putExtra(Intent.EXTRA_TITLE, item.fileName)
                        }
                        saveLauncher.launch(intent)
                    }) {
                        Text(stringResource(R.string.action_save))
                    }
                    TextButton(onClick = { readyExport = null }) {
                        Text(stringResource(R.string.action_close))
                    }
                }
            }
        )
    }
}

@Composable
private fun StatsStrip(stats: ExamStats) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatItem("Complete", "${stats.completePapers}/${stats.totalPapers}", MaterialTheme.colorScheme.primary)
            StatItem("Missing", "${stats.incompletePapers}", if (stats.incompletePapers > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            StatItem("Excess", "${stats.excessPapers}", if (stats.excessPapers > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            StatItem("Dupes", "${stats.duplicatePages}", if (stats.duplicatePages > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatItem(label: String, value: String, tint: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = tint)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ManagedPaperCard(
    pw: PaperWithPages,
    expected: Int,
    hasDuplicate: Boolean,
    selected: Boolean,
    selectionMode: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRename: () -> Unit,
    onSplit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onExportPaper: () -> Unit,
    onDelete: () -> Unit
) {
    val count = pw.pages.size
    val status = ExamUiRules.paperStatus(count, expected)
    var cardMenu by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectionMode) {
                    Checkbox(checked = selected, onCheckedChange = { onClick() })
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        pw.paper.effectiveTitle(),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (pw.paper.displayName.isNotBlank()) {
                        Text(
                            "Tracking ID: Paper ${pw.paper.paperNumber}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (hasDuplicate) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = "Duplicate page detected",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Badge(
                    containerColor = if (status == PaperStatus.COMPLETE) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error
                ) {
                    Text(
                        "$count/$expected",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
                Box {
                    IconButton(onClick = { cardMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Paper actions")
                    }
                    DropdownMenu(expanded = cardMenu, onDismissRequest = { cardMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { cardMenu = false; onRename() }
                        )
                        if (canMoveUp) {
                            DropdownMenuItem(
                                text = { Text("Move up") },
                                leadingIcon = { Icon(Icons.Default.ArrowUpward, contentDescription = null) },
                                onClick = { cardMenu = false; onMoveUp() }
                            )
                        }
                        if (canMoveDown) {
                            DropdownMenuItem(
                                text = { Text("Move down") },
                                leadingIcon = { Icon(Icons.Default.ArrowDownward, contentDescription = null) },
                                onClick = { cardMenu = false; onMoveDown() }
                            )
                        }
                        if (count >= 2) {
                            DropdownMenuItem(
                                text = { Text("Split paper") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null) },
                                onClick = { cardMenu = false; onSplit() }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Export paper") },
                            leadingIcon = { Icon(Icons.Default.PictureAsPdf, contentDescription = null) },
                            enabled = count > 0,
                            onClick = { cardMenu = false; onExportPaper() }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Default.DeleteOutline, contentDescription = null) },
                            onClick = { cardMenu = false; onDelete() }
                        )
                    }
                }
            }
            if (pw.pages.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                val ctx = androidx.compose.ui.platform.LocalContext.current
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(pw.pages.sortedBy { it.pageNumber }, key = { it.id }) { page ->
                        AsyncImage(
                            model = coil3.request.ImageRequest.Builder(ctx)
                                .data(File(page.labeledPath))
                                .size(204, 276)
                                .memoryCacheKey("${page.labeledPath}#${pw.paper.updatedAt}#${page.createdAt}")
                                .build(),
                            contentDescription = "${pw.paper.effectiveTitle()} page ${page.pageNumber}",
                            modifier = Modifier.size(68.dp, 92.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                    }
                }
            }
            if (status != PaperStatus.COMPLETE || hasDuplicate) {
                val hint = buildList {
                    if (status == PaperStatus.INCOMPLETE) add("Missing ${expected - count} page(s)")
                    if (status == PaperStatus.EXCESS) add("${count - expected} extra page(s)")
                    if (hasDuplicate) add("Duplicate image detected")
                }.joinToString(" • ")
                Text(
                    hint,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}
