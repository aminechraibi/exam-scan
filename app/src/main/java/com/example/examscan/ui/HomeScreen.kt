package com.example.examscan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.example.examscan.R
import com.example.examscan.data.ExamEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, nav: NavHostController) {
    val exams by vm.exams.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    var showDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.app_tagline),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { nav.navigate("settings") },
                        modifier = Modifier.testTag("diagnostics_settings_button")
                    ) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_settings)
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text(stringResource(R.string.home_new_exam)) },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                onClick = { if (busy == null) showDialog = true },
                modifier = Modifier.testTag("create_exam_button")
            )
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            if (exams.isEmpty()) {
                EmptyState(
                    title = stringResource(R.string.home_empty_title),
                    text = stringResource(R.string.home_empty_body),
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 720.dp),
                    contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(exams, key = { it.id }) { exam ->
                        ExamCard(
                            exam = exam,
                            open = { nav.navigate("exam/${exam.id}") },
                            delete = { vm.deleteExam(exam) }
                        )
                    }
                }
            }
        }
    }

    if (showDialog) {
        NewExamDialog(
            initialPages = settings?.defaultPagesPerPaper ?: 2,
            close = { showDialog = false },
            create = { name, date, count ->
                vm.createExam(name, date, count) { id -> nav.navigate("exam/$id") }
                showDialog = false
            }
        )
    }

    busy?.let { BusyOverlay(it) }
}

@Composable
private fun ExamCard(exam: ExamEntity, open: () -> Unit, delete: () -> Unit) {
    Card(
        onClick = open,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Icon(
                    Icons.Default.Folder,
                    contentDescription = null,
                    modifier = Modifier.padding(14.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    exam.name,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${exam.examDate}  •  ${exam.pagesPerPaper} page(s) per paper",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ConfirmDeleteIconButton("Delete exam", delete)
        }
    }
}

@Composable
private fun NewExamDialog(
    initialPages: Int = 2,
    close: () -> Unit,
    create: (String, String, Int) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var date by remember {
        mutableStateOf(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()))
    }
    var pages by remember { mutableStateOf(initialPages.coerceIn(1, 50).toString()) }

    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.dialog_create_exam_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.label_exam_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("exam_name_input")
                )
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it },
                    label = { Text(stringResource(R.string.label_exam_date)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("exam_date_input")
                )
                OutlinedTextField(
                    value = pages,
                    onValueChange = { pages = it.filter(Char::isDigit) },
                    label = { Text(stringResource(R.string.label_pages_per_paper)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("pages_per_paper_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { create(name, date, pages.toInt()) },
                enabled = ExamUiRules.canCreateExam(name, pages),
                modifier = Modifier.testTag("confirm_create_exam_button")
            ) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = close) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
