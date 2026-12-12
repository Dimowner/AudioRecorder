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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.dimowner.audiorecorder.R

/**
 * Tells the user that recordings listed in the app have lost their audio file, and why that
 * usually happens: almost always something outside the app (a file manager, a cleaner app) and not
 * the app losing data, which a bare "Warning!" made users fear.
 *
 * @param count how many recordings are missing their file.
 * @param recordName the recording's name when [count] is 1 and it is known; it is named then.
 */
@Composable
fun LostRecordsDialog(
    count: Int,
    recordName: String?,
    onDismiss: () -> Unit,
    onReviewClick: () -> Unit,
) {
    val isSingle = count <= 1
    AlertDialog(
        icon = {
            Icon(
                painter = painterResource(id = R.drawable.ic_warning_yellow),
                contentDescription = null,
            )
        },
        title = {
            Text(
                text = stringResource(
                    id = if (isSingle) R.string.lost_records_dialog_title_one
                    else R.string.lost_records_dialog_title_many
                )
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = if (isSingle && recordName != null) {
                        stringResource(R.string.lost_records_dialog_message_one, recordName)
                    } else {
                        pluralStringResource(R.plurals.lost_records_dialog_message_many, count, count)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = stringResource(R.string.lost_records_dialog_cause),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onReviewClick) {
                Text(stringResource(id = R.string.btn_review))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(id = R.string.btn_not_now))
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
fun LostRecordsDialogSinglePreview() {
    LostRecordsDialog(
        count = 1,
        recordName = "Recording-14",
        onDismiss = {},
        onReviewClick = {}
    )
}

@Preview(showBackground = true)
@Composable
fun LostRecordsDialogManyPreview() {
    LostRecordsDialog(
        count = 5,
        recordName = null,
        onDismiss = {},
        onReviewClick = {}
    )
}
