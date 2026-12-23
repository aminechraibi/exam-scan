package com.example.examscan.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Coffee
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.example.examscan.R
import com.example.examscan.data.AppSettings
import com.example.examscan.data.BackupConflictException
import com.example.examscan.data.BackupConflictPolicy
import com.example.examscan.data.ThemeMode
import com.example.examscan.diagnostics.DiagnosticCategory
import com.example.examscan.diagnostics.Diagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: AppViewModel, nav: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHost = remember { SnackbarHostState() }
    val settingsState by vm.settings.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val settings = settingsState ?: AppSettings()
    val metadata = remember(context) { AppMetadata.read(context) }

    var diagEnabled by remember { mutableStateOf(Diagnostics.isEnabled()) }
    var diagSize by remember { mutableLongStateOf(Diagnostics.logSize()) }
    var showCategories by remember { mutableStateOf(false) }
    var viewerText by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var backupProgress by remember { mutableStateOf<BusyProgress?>(null) }
    var pendingRestoreConflict by remember { mutableStateOf<Pair<Uri, List<String>>?>(null) }

    val noBrowserMessage = stringResource(R.string.error_no_browser)
    val backupExportedMsg = stringResource(R.string.backup_exported_msg)
    val backupClearedMsg = stringResource(R.string.backup_cleared_msg)
    val diagCopiedMsg = stringResource(R.string.diagnostics_copied)
    val diagSavedMsg = stringResource(R.string.diagnostics_saved)
    val diagClearedMsg = stringResource(R.string.diagnostics_cleared)
    val diagNoShareMsg = stringResource(R.string.diagnostics_no_share_app)

    val exportBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                backupProgress = BusyProgress("Exporting JSON metadata backup…")
                try {
                    vm.exportBackup(uri)
                    snackbarHost.showSnackbar(backupExportedMsg)
                } catch (it: Throwable) {
                    Diagnostics.log(DiagnosticCategory.STORAGE, "backup_export_failed", error = it)
                    snackbarHost.showSnackbar(
                        context.getString(R.string.backup_failed_msg, it.message ?: "Error")
                    )
                } finally {
                    backupProgress = null
                }
            }
        }
    }

    val exportZipBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                backupProgress = BusyProgress("Creating full portable ZIP backup…")
                try {
                    vm.exportFullZipBackup(uri) { cur, total ->
                        backupProgress = BusyProgress("Archiving scan $cur/$total…", cur, total)
                    }
                    snackbarHost.showSnackbar(backupExportedMsg)
                } catch (it: Throwable) {
                    Diagnostics.log(DiagnosticCategory.STORAGE, "backup_zip_export_failed", error = it)
                    snackbarHost.showSnackbar(
                        context.getString(R.string.backup_failed_msg, it.message ?: "Error")
                    )
                } finally {
                    backupProgress = null
                }
            }
        }
    }

    fun runRestore(uri: Uri, policy: BackupConflictPolicy) {
        scope.launch {
            backupProgress = BusyProgress("Validating and restoring backup…")
            try {
                val summary = vm.restoreBackup(uri, policy) { cur, total ->
                    backupProgress = BusyProgress("Restoring scan $cur/$total…", cur, total)
                }
                val parts = mutableListOf<String>()
                parts += if (summary.imagesRestored > 0) {
                    context.getString(
                        R.string.backup_restored_full_msg,
                        summary.examsRestored,
                        summary.imagesRestored
                    )
                } else {
                    context.getString(R.string.backup_restored_msg, summary.examsRestored)
                }
                if (summary.examsRenamed > 0) {
                    parts += context.getString(R.string.backup_restored_renamed_msg, summary.examsRenamed)
                }
                if (summary.examsSkipped > 0) {
                    parts += context.getString(R.string.backup_restored_skipped_msg, summary.examsSkipped)
                }
                summary.settingsWarning?.let { parts += it }
                snackbarHost.showSnackbar(parts.joinToString(" "))
            } catch (conflict: BackupConflictException) {
                pendingRestoreConflict = uri to conflict.conflictingExams
            } catch (it: Throwable) {
                Diagnostics.log(DiagnosticCategory.STORAGE, "backup_restore_failed", error = it)
                snackbarHost.showSnackbar(
                    context.getString(R.string.restore_failed_msg, it.message ?: "Invalid file")
                )
            } finally {
                backupProgress = null
            }
        }
    }

    val restoreBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runRestore(uri, BackupConflictPolicy.FAIL)
        }
    }

    val saveDiagLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { Diagnostics.saveToUri(context, uri) }
                }.onSuccess {
                    snackbarHost.showSnackbar(diagSavedMsg)
                }.onFailure {
                    snackbarHost.showSnackbar(it.message ?: "Save failed")
                }
            }
        }
    }

    fun openUrl(url: String) {
        if (!AppMetadata.openExternalUrl(context, url)) {
            scope.launch { snackbarHost.showSnackbar(noBrowserMessage) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title), fontWeight = FontWeight.Bold) },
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
        snackbarHost = { SnackbarHost(snackbarHost) }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
                    .testTag("diagnostics_list"),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Appearance / Theme
                item {
                    SectionCard(title = stringResource(R.string.settings_appearance)) {
                        Text(
                            stringResource(R.string.settings_theme_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        val modes = listOf(
                            ThemeMode.LIGHT to stringResource(R.string.theme_light),
                            ThemeMode.DARK to stringResource(R.string.theme_dark),
                            ThemeMode.SYSTEM to stringResource(R.string.theme_system)
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            modes.forEachIndexed { index, (mode, label) ->
                                SegmentedButton(
                                    selected = settings.themeMode == mode,
                                    onClick = { vm.setThemeMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                                    modifier = Modifier.testTag("theme_${mode.storageValue.lowercase(Locale.US)}_button")
                                ) {
                                    Text(label, maxLines = 1)
                                }
                            }
                        }
                    }
                }

                // App Defaults
                item {
                    SectionCard(title = stringResource(R.string.settings_defaults)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.settings_default_pages),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    stringResource(R.string.settings_default_pages_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        vm.setDefaultPagesPerPaper((settings.defaultPagesPerPaper - 1).coerceAtLeast(1))
                                    },
                                    enabled = settings.defaultPagesPerPaper > 1
                                ) {
                                    Icon(
                                        Icons.Default.Remove,
                                        contentDescription = stringResource(R.string.settings_decrease_pages)
                                    )
                                }
                                Text(
                                    "${settings.defaultPagesPerPaper}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                                IconButton(
                                    onClick = {
                                        vm.setDefaultPagesPerPaper((settings.defaultPagesPerPaper + 1).coerceAtMost(50))
                                    },
                                    enabled = settings.defaultPagesPerPaper < 50
                                ) {
                                    Icon(
                                        Icons.Default.Add,
                                        contentDescription = stringResource(R.string.settings_increase_pages)
                                    )
                                }
                            }
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                        Text(
                            stringResource(R.string.settings_default_filter),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            stringResource(R.string.settings_default_filter_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "ORIGINAL" to stringResource(R.string.filter_original),
                                "GRAYSCALE" to stringResource(R.string.filter_grayscale),
                                "HIGH_CONTRAST" to stringResource(R.string.filter_high_contrast)
                            ).forEach { (value, label) ->
                                FilterChip(
                                    selected = settings.defaultImageFilter == value,
                                    onClick = { vm.setDefaultImageFilter(value) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                }

                // Data & Backup
                item {
                    SectionCard(title = stringResource(R.string.settings_data_backup)) {
                        Text(
                            stringResource(R.string.backup_export_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                                    exportZipBackupLauncher.launch("examscan-full-backup-$stamp.zip")
                                },
                                modifier = Modifier.testTag("export_zip_backup_button")
                            ) {
                                Icon(Icons.Default.FolderZip, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.backup_export_zip_title))
                            }
                            OutlinedButton(
                                onClick = {
                                    val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                                    exportBackupLauncher.launch("examscan-backup-$stamp.json")
                                },
                                modifier = Modifier.testTag("export_backup_button")
                            ) {
                                Icon(Icons.Default.Download, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.backup_export_title))
                            }
                            OutlinedButton(
                                onClick = {
                                    restoreBackupLauncher.launch(
                                        arrayOf("application/zip", "application/json", "text/plain")
                                    )
                                },
                                modifier = Modifier.testTag("restore_backup_button")
                            ) {
                                Icon(Icons.Default.Restore, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.backup_restore_title))
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = { showClearConfirm = true },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.testTag("clear_all_data_button")
                        ) {
                            Icon(Icons.Default.DeleteForever, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.backup_clear_all_title))
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.backup_clear_all_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Diagnostics
                item {
                    SectionCard(
                        title = stringResource(R.string.diagnostics_title),
                        titleTestTag = "diagnostics_section_title",
                        leadingIcon = { Icon(Icons.Default.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                    ) {
                        Text(
                            stringResource(R.string.diagnostics_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.diagnostics_enable),
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    if (diagEnabled) stringResource(R.string.diagnostics_on_desc)
                                    else stringResource(R.string.diagnostics_off_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = diagEnabled,
                                onCheckedChange = {
                                    diagEnabled = it
                                    Diagnostics.setEnabled(it)
                                    if (it) Diagnostics.checkpoint(DiagnosticCategory.RELEASE)
                                    diagSize = Diagnostics.logSize()
                                },
                                modifier = Modifier.testTag("diagnostics_master_switch")
                            )
                        }

                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Log storage: ${diagSize / 1024} / ${Diagnostics.MAX_BYTES / 1024} KB",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = { showCategories = !showCategories }) {
                            Text(stringResource(R.string.diagnostics_categories))
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                if (showCategories) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null
                            )
                        }
                        AnimatedVisibility(visible = showCategories) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                DiagnosticCategory.entries.forEach { category ->
                                    var checked by remember(category) {
                                        mutableStateOf(Diagnostics.isCategoryEnabled(category))
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(category.title, style = MaterialTheme.typography.bodyMedium)
                                            TextButton(
                                                onClick = {
                                                    Diagnostics.checkpoint(category)
                                                    diagSize = Diagnostics.logSize()
                                                },
                                                enabled = diagEnabled
                                            ) {
                                                Text(stringResource(R.string.diagnostics_checkpoint))
                                            }
                                        }
                                        Switch(
                                            checked = checked,
                                            onCheckedChange = {
                                                checked = it
                                                Diagnostics.setCategoryEnabled(category, it)
                                            },
                                            enabled = diagEnabled
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        viewerText = withContext(Dispatchers.IO) {
                                            Diagnostics.readFormattedReport()
                                        }
                                        diagSize = Diagnostics.logSize()
                                    }
                                }
                            ) {
                                Icon(Icons.Default.Visibility, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_view))
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val report = withContext(Dispatchers.IO) {
                                            Diagnostics.readFormattedReport()
                                        }
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("ExamScan Diagnostics", report))
                                        snackbarHost.showSnackbar(diagCopiedMsg)
                                    }
                                }
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_copy))
                            }
                            OutlinedButton(
                                onClick = {
                                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                    saveDiagLauncher.launch("examscan-diagnostics-$stamp.txt")
                                }
                            ) {
                                Icon(Icons.Default.Save, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_save))
                            }
                            Button(
                                onClick = {
                                    val ok = Diagnostics.share(context)
                                    diagSize = Diagnostics.logSize()
                                    if (!ok) {
                                        scope.launch { snackbarHost.showSnackbar(diagNoShareMsg) }
                                    }
                                },
                                enabled = diagEnabled,
                                modifier = Modifier.testTag("share_diagnostics_button")
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.diagnostics_share_log))
                            }
                            OutlinedButton(
                                onClick = {
                                    Diagnostics.clear()
                                    diagSize = 0L
                                    scope.launch { snackbarHost.showSnackbar(diagClearedMsg) }
                                },
                                enabled = diagSize > 0L
                            ) {
                                Text(stringResource(R.string.action_clear))
                            }
                        }
                    }
                }

                // About
                item {
                    SectionCard(
                        title = stringResource(R.string.settings_about),
                        leadingIcon = { Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                    ) {
                        Text(
                            metadata.appName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            stringResource(R.string.about_version, metadata.versionName),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("about_version_text")
                        )
                        Text(
                            stringResource(R.string.about_min_android),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(onClick = { openUrl(AppMetadata.GITHUB_REPO_URL) }) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.about_github_repo))
                            }
                            OutlinedButton(onClick = { openUrl(AppMetadata.GITHUB_RELEASES_URL) }) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.about_github_releases))
                            }
                        }
                    }
                }

                // Support Card (exact required copy)
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Coffee,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    stringResource(R.string.support_heading),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                            Text(
                                stringResource(R.string.support_message),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Button(
                                onClick = { openUrl(AppMetadata.SUPPORT_URL) },
                                modifier = Modifier.testTag("support_coffee_button")
                            ) {
                                Icon(Icons.Default.Coffee, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.support_button))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.backup_clear_confirm_title)) },
            text = { Text(stringResource(R.string.backup_clear_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        scope.launch {
                            vm.clearAllData()
                            snackbarHost.showSnackbar(backupClearedMsg)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.action_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    viewerText?.let { report ->
        AlertDialog(
            onDismissRequest = { viewerText = null },
            title = { Text(stringResource(R.string.diagnostics_viewer_title)) },
            text = {
                SelectionContainer {
                    Text(
                        report,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewerText = null }) {
                    Text(stringResource(R.string.action_close))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ExamScan Diagnostics", report))
                        scope.launch { snackbarHost.showSnackbar(diagCopiedMsg) }
                    }
                ) {
                    Text(stringResource(R.string.action_copy))
                }
            }
        )
    }

    pendingRestoreConflict?.let { (conflictUri, names) ->
        AlertDialog(
            onDismissRequest = { pendingRestoreConflict = null },
            title = { Text(stringResource(R.string.backup_conflict_title)) },
            text = { Text(stringResource(R.string.backup_conflict_body, names.joinToString(", "))) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRestoreConflict = null
                        runRestore(conflictUri, BackupConflictPolicy.RENAME_DUPLICATES)
                    }
                ) {
                    Text(stringResource(R.string.backup_conflict_rename))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            pendingRestoreConflict = null
                            runRestore(conflictUri, BackupConflictPolicy.SKIP_EXISTING)
                        }
                    ) {
                        Text(stringResource(R.string.backup_conflict_skip))
                    }
                    TextButton(onClick = { pendingRestoreConflict = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        )
    }

    (backupProgress ?: busy)?.let { BusyOverlay(it) }
}

@Composable
private fun SectionCard(
    title: String,
    titleTestTag: String? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (leadingIcon != null) {
                    leadingIcon()
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = if (titleTestTag != null) Modifier.testTag(titleTestTag) else Modifier
                )
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}
