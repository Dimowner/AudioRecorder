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

package com.dimowner.audiorecorder.v2.app.lostrecords.widget

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.v2.app.ConfirmationAlertDialog

/**
 * A recording whose audio file is gone. "Remove" takes only its entry out of the app's list, so it
 * is worded and confirmed as removing from the list, not as deleting.
 */
@Composable
fun LostRecordsListItemWidget(
    name: String,
    date: String,
    duration: String,
    size: String,
    path: String,
    onClickItem: () -> Unit,
    onClickDelete: () -> Unit,
) {
    val showRemoveDialog = remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .clickable { onClickItem() }
            .fillMaxWidth()
            .padding(16.dp, 12.dp, 16.dp, 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
        ) {
            Text(
                text = name,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                modifier = Modifier.padding(top = 2.dp),
                text = listOf(date, duration, size).filter { it.isNotBlank() }.joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                modifier = Modifier.padding(top = 2.dp),
                text = stringResource(R.string.lost_records_last_location, path),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        OutlinedButton(onClick = { showRemoveDialog.value = true }) {
            Text(text = stringResource(id = R.string.btn_remove))
        }
    }
    if (showRemoveDialog.value) {
        ConfirmationAlertDialog(
            onDismissRequest = { showRemoveDialog.value = false },
            onConfirmation = {
                onClickDelete()
                showRemoveDialog.value = false
            },
            dialogTitle = stringResource(id = R.string.lost_records_remove_title),
            dialogText = stringResource(id = R.string.lost_records_remove_one, name),
            painter = rememberVectorPainter(Icons.Outlined.RemoveCircleOutline),
            positiveButton = stringResource(id = R.string.btn_remove),
            negativeButton = stringResource(id = R.string.btn_cancel),
        )
    }
}

@Preview(showBackground = true)
@Composable
fun LostRecordsListItemWidgetPreview() {
    LostRecordsListItemWidget(
        name = "Recording 001",
        date = "11/3/26, 2:22 PM",
        duration = "5:21",
        size = "3.50 MB",
        path = "Music/AudioRecorder/Recording_001.m4a",
        onClickItem = {},
        onClickDelete = {}
    )
}
