package com.example.examscan.ui

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.example.examscan.R
import androidx.compose.material3.Button
import com.example.examscan.data.PageEntity
import com.example.examscan.data.PaperEntity
import com.example.examscan.data.PendingScanKind
import com.example.examscan.data.PendingScanRequest
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.launch
import java.io.File

private sealed interface PageAction {
    data class Replace(val id: Long) : PageAction
    data class Insert(val after: Int) : PageAction
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaperScreen(vm: AppViewModel, nav: NavHostController, paperId: Long, expected: Int) {
    val pages by vm.pages(paperId).collectAsState(initial = emptyList())
    val busy by vm.busy.collectAsStateWithLifecycle()
    val recoverableBatches by vm.recoverableBatches.collectAsStateWithLifecycle()
    val pendingUnstaged by vm.pendingUnstagedRequest.collectAsStateWithLifecycle()
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val ctx = LocalContext.current

    var error by remember { mutableStateOf<String?>(null) }
    var launchInFlight by remember { mutableStateOf(false) }
    var movingPage by remember { mutableStateOf<PageEntity?>(null) }
    var confirmMoveTarget by remember { mutableStateOf<Pair<PageEntity, PaperEntity>?>(null) }
    var examId by remember { mutableStateOf<Long?>(null) }
    var siblingPapers by remember { mutableStateOf<List<PaperEntity>>(emptyList()) }
    var duplicateHashes by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(paperId, pages) {
        val db = (ctx.applicationContext as com.example.examscan.ExamScanApplication).database
        val paper = db.paperDao().get(paperId)
        if (paper != null) {
            examId = paper.examId
            siblingPapers = db.paperDao().getForExam(paper.examId).map { it.paper }
            duplicateHashes = vm.getDuplicateHashes(paper.examId)
        }
    }

    val paperRecoveryBatches = remember(recoverableBatches, paperId) {
        recoverableBatches.filter {
            (it.request.kind == PendingScanKind.INSERT || it.request.kind == PendingScanKind.REPLACE) &&
                it.request.paperId == paperId
        }
    }
    val paperUnstagedRequest = remember(pendingUnstaged, paperId) {
        pendingUnstaged?.takeIf {
            (it.kind == PendingScanKind.INSERT || it.kind == PendingScanKind.REPLACE) &&
                it.paperId == paperId
        }
    }

    val launcher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { r ->
        launchInFlight = false
        val persistedReq = vm.peekPendingScanRequest()
        if (r.resultCode == Activity.RESULT_OK) {
            val uri = GmsDocumentScanningResult.fromActivityResultIntent(r.data)?.pages?.firstOrNull()?.imageUri
            if (uri != null) {
                val effectiveReq = persistedReq ?: PendingScanRequest(
                    kind = PendingScanKind.INSERT,
                    examId = examId ?: 0L,
                    paperId = paperId,
                    afterPage = pages.size
                )
                // Keep active_request persisted with result URIs until durable staging commits.
                vm.persistScanResultAndProcess(
                    request = effectiveReq,
                    uris = listOf(uri),
                    done = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    failed = { error = it.message ?: "Failed to save scanned page. You can retry from the recovery banner." }
                )
            } else {
                vm.clearPendingScanRequestIfMatches(persistedReq?.requestId)
                error = "Scanner returned no page image. Please try again."
            }
        } else {
            vm.clearPendingScanRequestIfMatches(persistedReq?.requestId)
        }
    }

    fun scan(a: PageAction) {
        if (busy != null || launchInFlight) return
        launchInFlight = true
        val req = when (a) {
            is PageAction.Replace -> PendingScanRequest(
                kind = PendingScanKind.REPLACE,
                examId = examId ?: 0L,
                paperId = paperId,
                pageId = a.id
            )
            is PageAction.Insert -> PendingScanRequest(
                kind = PendingScanKind.INSERT,
                examId = examId ?: 0L,
                paperId = paperId,
                afterPage = a.after
            )
        }
        vm.savePendingScanRequest(req)
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(1)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(activity)
            .addOnSuccessListener { launcher.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener {
                launchInFlight = false
                vm.clearPendingScanRequestIfMatches(req.requestId)
                error = it.message ?: "Scanner unavailable"
            }
    }

    val currentPaperTitle = remember(siblingPapers, paperId) {
        siblingPapers.firstOrNull { it.id == paperId }?.effectiveTitle()
            ?: "Paper editor"
    }
    val orderedPages = remember(pages) { pages.sortedBy { it.pageNumber } }
    val canInsert = pages.size < expected

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(currentPaperTitle, fontWeight = FontWeight.Bold)
                        Text(
                            "${pages.size}/$expected pages",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (canInsert) {
                ExtendedFloatingActionButton(
                    text = { Text(stringResource(R.string.paper_add_page)) },
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    onClick = { scan(PageAction.Insert(pages.size)) },
                    modifier = Modifier.testTag("add_page_button")
                )
            }
        }
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            paperUnstagedRequest?.let { pending ->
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
                    onDiscard = { vm.discardPendingUnstagedRequest(pending.requestId) },
                    modifier = Modifier.widthIn(max = 720.dp)
                )
            }

            paperRecoveryBatches.forEach { batch ->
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
                    onDiscard = { vm.discardRecoverableBatch(batch.id) },
                    modifier = Modifier.widthIn(max = 720.dp)
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.TopCenter
            ) {
                if (orderedPages.isEmpty()) {
                    EmptyState(
                        title = stringResource(R.string.paper_empty_title),
                        text = stringResource(R.string.paper_empty_body),
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 720.dp),
                        contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 100.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        itemsIndexed(orderedPages, key = { _, it -> it.id }) { index, page ->
                            val isDup = page.contentHash.isNotEmpty() && page.contentHash in duplicateHashes
                            PageEditorCard(
                                page = page,
                                isDuplicate = isDup,
                                canInsert = canInsert,
                                canMoveUp = index > 0,
                                canMoveDown = index < orderedPages.lastIndex,
                                onEdit = { nav.navigate("edit/${page.id}") },
                                onRetake = { scan(PageAction.Replace(page.id)) },
                                onInsertAfter = { scan(PageAction.Insert(page.pageNumber)) },
                                onMoveUp = {
                                    val ids = orderedPages.map { it.id }.toMutableList()
                                    val tmp = ids[index - 1]
                                    ids[index - 1] = ids[index]
                                    ids[index] = tmp
                                    vm.reorderPages(paperId, ids)
                                },
                                onMoveDown = {
                                    val ids = orderedPages.map { it.id }.toMutableList()
                                    val tmp = ids[index + 1]
                                    ids[index + 1] = ids[index]
                                    ids[index] = tmp
                                    vm.reorderPages(paperId, ids)
                                },
                                onMoveToPaper = { movingPage = page },
                                onDelete = {
                                    vm.deletePageWithUndo(
                                        page = page,
                                        onDone = { snap ->
                                            scope.launch {
                                                val res = snackbar.showSnackbar(
                                                    message = snap.label,
                                                    actionLabel = "Undo",
                                                    duration = SnackbarDuration.Long
                                                )
                                                if (res == SnackbarResult.ActionPerformed) {
                                                    vm.performUndo { ok ->
                                                        if (!ok) error = "Could not restore page."
                                                    }
                                                } else {
                                                    vm.clearPendingUndoIfMatches(snap)
                                                }
                                            }
                                        },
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

    movingPage?.let { targetPage ->
        MovePageDialog(
            currentPaperId = paperId,
            papers = siblingPapers,
            onDismiss = { movingPage = null },
            onSelect = { destPaperId ->
                movingPage = null
                val destPaper = siblingPapers.firstOrNull { it.id == destPaperId }
                if (destPaper != null) {
                    confirmMoveTarget = targetPage to destPaper
                }
            }
        )
    }

    confirmMoveTarget?.let { (pageToMove, destPaper) ->
        AlertDialog(
            onDismissRequest = { confirmMoveTarget = null },
            title = { Text(stringResource(R.string.move_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.move_confirm_body,
                        pageToMove.pageNumber,
                        currentPaperTitle,
                        destPaper.effectiveTitle()
                    )
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmMoveTarget = null
                    vm.movePageToPaper(
                        pageId = pageToMove.id,
                        targetPaperId = destPaper.id,
                        done = { scope.launch { snackbar.showSnackbar("Moved page to ${destPaper.effectiveTitle()}") } },
                        failed = { error = it.message ?: "Move failed" }
                    )
                }) {
                    Text(stringResource(R.string.move_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmMoveTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Action failed") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { error = null }) { Text(stringResource(R.string.action_ok)) }
            }
        )
    }

    busy?.let { BusyOverlay(it) }
}

@Composable
private fun PageEditorCard(
    page: PageEntity,
    isDuplicate: Boolean,
    canInsert: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onRetake: () -> Unit,
    onInsertAfter: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onMoveToPaper: () -> Unit,
    onDelete: () -> Unit
) {
    val ctx = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    val editedTag = if (!page.editParams().isIdentity()) " • Edited" else ""

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column {
            AsyncImage(
                model = ImageRequest.Builder(ctx)
                    .data(File(page.labeledPath))
                    .size(1200, 1600)
                    .memoryCacheKey("${page.labeledPath}#${page.createdAt}#${page.editRotation}_${page.editStraighten}_${page.editFilter}_${page.editContrast}_${page.editBrightness}_${page.editCropLeft}_${page.editCropTop}_${page.editCropRight}_${page.editCropBottom}")
                    .build(),
                contentDescription = "Page ${page.pageNumber}",
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.707f)
                    .clickable(onClick = onEdit),
                contentScale = ContentScale.Fit
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Page ${page.pageNumber}$editedTag", fontWeight = FontWeight.Bold)
                    if (isDuplicate) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Duplicate image detected",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.page_edit))
                }
                TextButton(onClick = onRetake) {
                    Icon(Icons.Default.Refresh, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.page_retake))
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "More page actions")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (canMoveUp) {
                            DropdownMenuItem(
                                text = { Text("Move up") },
                                leadingIcon = { Icon(Icons.Default.ArrowUpward, contentDescription = null) },
                                onClick = { menuOpen = false; onMoveUp() }
                            )
                        }
                        if (canMoveDown) {
                            DropdownMenuItem(
                                text = { Text("Move down") },
                                leadingIcon = { Icon(Icons.Default.ArrowDownward, contentDescription = null) },
                                onClick = { menuOpen = false; onMoveDown() }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Insert page after") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null) },
                            enabled = canInsert,
                            onClick = { menuOpen = false; onInsertAfter() }
                        )
                        DropdownMenuItem(
                            text = { Text("Move to paper…") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = null) },
                            onClick = { menuOpen = false; onMoveToPaper() }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete page") },
                            leadingIcon = { Icon(Icons.Default.DeleteOutline, contentDescription = null) },
                            onClick = { menuOpen = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}
