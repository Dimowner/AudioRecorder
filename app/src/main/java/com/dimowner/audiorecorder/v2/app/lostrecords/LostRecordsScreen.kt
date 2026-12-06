/*
 * Copyright 2026 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dimowner.audiorecorder.v2.app.lostrecords

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.v2.app.ConfirmationAlertDialog
import com.dimowner.audiorecorder.v2.app.ScrollableTitleBar
import com.dimowner.audiorecorder.v2.app.components.MAX_CONTENT_WIDTH_WIDE
import com.dimowner.audiorecorder.v2.app.lostrecords.widget.LostRecordsListItemWidget
import com.dimowner.audiorecorder.v2.data.displayRecordPath
import com.google.gson.Gson
import timber.log.Timber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LostRecordsScreen(
    onPopBackStack: () -> Unit,
    showRecordInfoScreen: (String) -> Unit,
    uiState: LostRecordsScreenState,
    event: LostRecordsScreenEvent?,
    onAction: (LostRecordsScreenAction) -> Unit,
) {
    val context = LocalContext.current
    val showRemoveAllDialog = remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()

    LaunchedEffect(key1 = event) {
        when (event) {
            is LostRecordsScreenEvent.RecordInformationEvent -> {
                val json = Uri.encode(Gson().toJson(event.recordInfo))
                Timber.v("ON EVENT: RecordInfo json = $json")
                showRecordInfoScreen(json)
            }
            else -> {
                Timber.v("ON EVENT: Unknown")
                //Do nothing
            }
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            ScrollableTitleBar(
                title = stringResource(id = R.string.lost_records_screen_title),
                onBackPressed = { onPopBackStack() },
                actionButtonText = stringResource(id = R.string.btn_remove_all),
                scrollBehavior = scrollBehavior,
                onActionClick = if (uiState.records.isNotEmpty()) {
                    { showRemoveAllDialog.value = true }
                } else null
            )
        }
    ) { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Keep list content readable on large screens instead of stretching edge-to-edge.
                    .wrapContentWidth(Alignment.CenterHorizontally)
                    .widthIn(max = MAX_CONTENT_WIDTH_WIDE)
                    .fillMaxSize()
            ) {
                if (uiState.isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (uiState.records.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(id = R.string.lost_records_empty),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        item(key = "info_header") {
                            LostRecordsExplanation(
                                modifier = Modifier.padding(16.dp, 8.dp, 16.dp, 8.dp)
                            )
                        }
                        items(uiState.records, key = { it.recordId }) { record ->
                            LostRecordsListItemWidget(
                                name = record.name,
                                date = record.date,
                                duration = record.duration,
                                path = displayRecordPath(context, record.path),
                                size = record.size,
                                onClickItem = {
                                    onAction(LostRecordsScreenAction.ShowRecordInfo(record.recordId))
                                },
                                onClickDelete = {
                                    onAction(LostRecordsScreenAction.DeleteRecord(record.recordId))
                                },
                            )
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
            if (showRemoveAllDialog.value) {
                ConfirmationAlertDialog(
                    onDismissRequest = { showRemoveAllDialog.value = false },
                    onConfirmation = {
                        onAction(LostRecordsScreenAction.DeleteAllRecords)
                        showRemoveAllDialog.value = false
                    },
                    dialogTitle = stringResource(id = R.string.lost_records_remove_title),
                    dialogText = stringResource(id = R.string.lost_records_remove_all),
                    painter = rememberVectorPainter(Icons.Outlined.RemoveCircleOutline),
                    positiveButton = stringResource(id = R.string.btn_remove_all),
                    negativeButton = stringResource(id = R.string.btn_cancel),
                )
            }
        }
    }
}

/**
 * What happened, why, and what the user can do about it. Users seeing this screen mostly had no
 * idea why recordings were "lost", and feared that "Delete" would destroy audio they still had.
 */
@Composable
private fun LostRecordsExplanation(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    modifier = Modifier.padding(end = 12.dp),
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.lost_records_explanation),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            ExplanationSection(
                title = stringResource(R.string.lost_records_causes_title),
                points = listOf(
                    stringResource(R.string.lost_records_cause_moved),
                    stringResource(R.string.lost_records_cause_cleaner),
                    stringResource(R.string.lost_records_cause_storage),
                ),
            )
            ExplanationSection(
                title = stringResource(R.string.lost_records_actions_title),
                points = listOf(
                    stringResource(R.string.lost_records_action_restore),
                    stringResource(R.string.lost_records_action_remove),
                ),
            )
        }
    }
}

@Composable
private fun ExplanationSection(title: String, points: List<String>) {
    Column(
        modifier = Modifier.padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        for (point in points) {
            Row {
                Text(
                    modifier = Modifier.padding(end = 8.dp),
                    text = "•",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = point,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun LostRecordsScreenPreview() {
    LostRecordsScreen(
        onPopBackStack = {},
        showRecordInfoScreen = {},
        uiState = LostRecordsScreenState(
            isLoading = false,
            records = listOf(
                LostRecordListItem(
                    recordId = 0,
                    name = "Record Name 1",
                    date = "11/3/26, 2:22 PM",
                    duration = "5:21",
                    size = "3.11Mb",
                    path = "/storage/emulated/0/AudioRecorder/Recording_001.m4a"
                ),
                LostRecordListItem(
                    recordId = 1,
                    name = "Record Name 2",
                    date = "11/4/26, 9:05 AM",
                    duration = "2:43",
                    size = "1.25Mb",
                    path = "/storage/emulated/0/AudioRecorder/Recording_002.m4a"
                )
            )
        ),
        event = null,
        onAction = {}
    )
}

@Preview(showBackground = true)
@Composable
fun LostRecordsScreenEmptyPreview() {
    LostRecordsScreen(
        onPopBackStack = {},
        showRecordInfoScreen = {},
        uiState = LostRecordsScreenState(records = emptyList(), isLoading = false),
        event = null,
        onAction = {}
    )
}
