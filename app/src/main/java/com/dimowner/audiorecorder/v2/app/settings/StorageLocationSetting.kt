package com.dimowner.audiorecorder.v2.app.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.v2.theme.AppTheme
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatus
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import timber.log.Timber

/**
 * An [ActivityResultContracts.OpenDocumentTree] contract that requests only local roots (on-device
 * and SD cards), asking the system picker to hide cloud storage providers such as Google Drive.
 */
class OpenLocalDocumentTree : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input).apply {
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
}

/**
 * Settings row for choosing where recordings are kept, and the picker it opens.
 *
 * This is the setting behind the app's most damaging failure mode: recordings in app-private
 * storage are destroyed by an uninstall or a "Clear data" and cannot be recovered. The wording
 * throughout leads with that, not with which apps can see the files.
 *
 * @param sharedFolderProblem see [SettingsState.sharedFolderProblem]; shown as a warning, with an
 * "Allow access" button when the storage permission is what is missing.
 * @param onAllowAccess asks for that permission. The activity asks, see
 * [com.dimowner.audiorecorder.v2.app.HomeActivity.requestSharedStoragePermissionByUser]: it also
 * asks by itself on resume, and two requests from two places would put up two dialogs in a row.
 * @param storageMoveStatus see [SettingsState.storageMoveStatus]; shown under the folder's own
 * warning, since the folder works, with a "Try again" button.
 */
@Composable
internal fun StorageLocationSettingRow(
    currentValue: StorageLocation,
    onAction: (SettingsScreenAction) -> Unit,
    modifier: Modifier = Modifier,
    customFolderUri: String? = null,
    customFolderLabel: String? = null,
    isCustomFolderReachable: Boolean = true,
    sharedFolderProblem: SharedFolderProblem? = null,
    storageMoveStatus: StorageMoveStatus = StorageMoveStatus.Ok,
    onAllowAccess: () -> Unit = {},
) {
    var showDialog by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(
        OpenLocalDocumentTree()
    ) { treeUri ->
        // Null when the user backed out of the picker: nothing changes.
        if (treeUri != null) {
            onAction(SettingsScreenAction.SetCustomStorageFolder(treeUri))
        }
    }
    StorageLocationSettingItem(
        currentValue = currentValue,
        customFolderLabel = customFolderLabel,
        isCustomFolderReachable = isCustomFolderReachable,
        sharedFolderProblem = sharedFolderProblem,
        storageMoveStatus = storageMoveStatus,
        onClick = { showDialog = true },
        onAllowAccess = onAllowAccess,
        onRetryMove = { onAction(SettingsScreenAction.RetryStorageMove) },
        modifier = modifier,
    )

    if (showDialog) {
        StorageLocationDialog(
            currentValue = currentValue,
            customFolderLabel = customFolderLabel,
            isCustomFolderReachable = isCustomFolderReachable,
            sharedFolderProblem = sharedFolderProblem,
            onDismiss = { showDialog = false },
            onConfirm = { selected ->
                showDialog = false
                if (selected == StorageLocation.CustomFolder) {
                    // Also when the custom folder is already in use: confirming it again is how
                    // the user switches to another folder, or re-grants access to a lost one.
                    launchFolderPicker(folderPicker, customFolderUri)
                } else if (selected != currentValue) {
                    onAction(SettingsScreenAction.SetStorageLocation(selected))
                }
            },
        )
    }
}

/**
 * Opens the system folder picker, on the folder in use when there is one. Some devices ship
 * without a documents UI; that is reported rather than crashing the settings screen.
 */
private fun launchFolderPicker(
    picker: ManagedActivityResultLauncher<Uri?, Uri?>,
    currentFolderUri: String?,
) {
    try {
        picker.launch(currentFolderUri?.toUri())
    } catch (e: ActivityNotFoundException) {
        Timber.e(e, "No folder picker available")
    }
}

@Composable
private fun StorageLocationSettingItem(
    currentValue: StorageLocation,
    customFolderLabel: String?,
    isCustomFolderReachable: Boolean,
    sharedFolderProblem: SharedFolderProblem?,
    storageMoveStatus: StorageMoveStatus,
    onClick: () -> Unit,
    onAllowAccess: () -> Unit,
    onRetryMove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Pulled back by the button's own start padding, so that its label lines up with the text
    // above rather than sitting indented under it.
    val buttonStartPadding = ButtonDefaults.TextButtonContentPadding
        .calculateStartPadding(LocalLayoutDirection.current)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight()
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            modifier = Modifier
                .padding(16.dp)
                .wrapContentSize(),
            painter = painterResource(id = R.drawable.ic_folder_open),
            contentDescription = stringResource(R.string.storage_location),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .wrapContentHeight()
        ) {
            Text(
                text = stringResource(R.string.storage_location),
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = rowSummary(currentValue, customFolderLabel),
                fontSize = 14.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            locationWarningRes(currentValue, isCustomFolderReachable, sharedFolderProblem)?.let { warning ->
                Text(
                    text = stringResource(warning),
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (currentValue == StorageLocation.PublicRecordings &&
                sharedFolderProblem == SharedFolderProblem.PermissionNeeded
            ) {
                TextButton(
                    onClick = onAllowAccess,
                    modifier = Modifier.offset(x = -buttonStartPadding),
                ) {
                    Text(stringResource(R.string.storage_location_shared_allow_access))
                }
            }
            storageMoveStatusText(storageMoveStatus)?.let { status ->
                Text(
                    text = status,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 2.dp)
                )
                TextButton(
                    onClick = onRetryMove,
                    modifier = Modifier.offset(x = -buttonStartPadding),
                ) {
                    Text(stringResource(R.string.storage_move_try_again))
                }
            }
        }
    }
}

/** What the row says about [status], or null when there is nothing to say. */
@Composable
private fun storageMoveStatusText(status: StorageMoveStatus): String? = when (status) {
    StorageMoveStatus.Ok -> null
    is StorageMoveStatus.RecordsLeftBehind ->
        pluralStringResource(R.plurals.storage_move_records_left_behind, status.count, status.count)
}

/**
 * What keeps [currentValue] from being where recordings go right now, or null when nothing does.
 * Recordings are kept in the app folder meanwhile, whichever location it is.
 */
private fun locationWarningRes(
    currentValue: StorageLocation,
    isCustomFolderReachable: Boolean,
    sharedFolderProblem: SharedFolderProblem?,
): Int? = when (currentValue) {
    StorageLocation.CustomFolder ->
        if (isCustomFolderReachable) null else R.string.storage_location_custom_unreachable
    StorageLocation.PublicRecordings -> when (sharedFolderProblem) {
        SharedFolderProblem.PermissionNeeded -> R.string.storage_location_shared_permission_needed
        SharedFolderProblem.Unavailable -> R.string.storage_location_shared_unavailable
        null -> null
    }
    StorageLocation.Private -> null
}

/** The row names the picked folder itself rather than repeating the option's description. */
@Composable
private fun rowSummary(currentValue: StorageLocation, customFolderLabel: String?): String =
    if (currentValue == StorageLocation.CustomFolder && customFolderLabel != null) {
        stringResource(R.string.storage_location_custom_folder_name, customFolderLabel)
    } else {
        stringResource(currentValue.summaryRes())
    }

/**
 * Picker for the storage location.
 *
 * @param initialSelection option selected when the dialog opens; the current value by default.
 * @param explanation shown above the options, for when the app rather than the user opened it.
 * @param onDismiss called by the Cancel button, and by Back or a tap outside unless [onBack] is set.
 * @param onBack for when Cancel is itself an answer: Back calls this instead of [onDismiss], and a
 * tap outside does nothing, so a stray tap cannot answer for the user.
 * @param options locations offered. [StorageLocation.CustomFolder] makes [onConfirm] the caller's
 * cue to open the folder picker, so a caller without one leaves it out.
 * @param customFolderLabel name of the folder in use for [StorageLocation.CustomFolder], if any.
 * @param isCustomFolderReachable and [sharedFolderProblem] put the current location's warning
 * under it, as the settings row does.
 */
@Composable
internal fun StorageLocationDialog(
    currentValue: StorageLocation,
    onDismiss: () -> Unit,
    onConfirm: (StorageLocation) -> Unit,
    initialSelection: StorageLocation = currentValue,
    explanation: String? = null,
    onBack: (() -> Unit)? = null,
    options: List<StorageLocation> = StorageLocation.entries,
    customFolderLabel: String? = null,
    isCustomFolderReachable: Boolean = true,
    sharedFolderProblem: SharedFolderProblem? = null,
) {
    var selected by remember { mutableStateOf(initialSelection) }

    Dialog(
        onDismissRequest = onBack ?: onDismiss,
        properties = DialogProperties(dismissOnClickOutside = onBack == null),
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                Text(
                    text = stringResource(R.string.storage_location),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(16.dp))
                if (explanation != null) {
                    Text(
                        text = explanation,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                options.forEach { option ->
                    StorageLocationOption(
                        option = option,
                        isSelected = option == selected,
                        isCurrent = option == currentValue,
                        onSelect = { selected = option },
                        folderLabel = if (option == StorageLocation.CustomFolder) customFolderLabel else null,
                        warningRes = if (option == currentValue) {
                            locationWarningRes(currentValue, isCustomFolderReachable, sharedFolderProblem)
                        } else {
                            null
                        },
                    )
                }

                if (selected == StorageLocation.CustomFolder) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.storage_location_custom_pick_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (selected != currentValue) {
                    // Only worth saying when something will actually be moved.
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.storage_location_move_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!selected.isDurable) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.storage_location_private_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.btn_cancel))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { onConfirm(selected) }) {
                        Text(
                            stringResource(
                                if (selected == StorageLocation.CustomFolder) {
                                    R.string.storage_location_custom_choose
                                } else {
                                    R.string.btn_apply
                                }
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StorageLocationOption(
    option: StorageLocation,
    isSelected: Boolean,
    isCurrent: Boolean,
    onSelect: () -> Unit,
    folderLabel: String? = null,
    warningRes: Int? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        RadioButton(selected = isSelected, onClick = onSelect)
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp, top = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(option.titleRes()),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // The radio button follows the pending choice, so it cannot tell the user where
                // their recordings are right now; this badge does.
                if (isCurrent) {
                    CurrentLocationBadge(modifier = Modifier.padding(start = 8.dp))
                }
            }
            Text(
                text = stringResource(option.summaryRes()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (folderLabel != null) {
                Text(
                    text = stringResource(R.string.storage_location_custom_folder_name, folderLabel),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (warningRes != null) {
                Text(
                    text = stringResource(warningRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun CurrentLocationBadge(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            text = stringResource(R.string.storage_location_current),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

private fun StorageLocation.titleRes(): Int = when (this) {
    StorageLocation.Private -> R.string.storage_location_private
    StorageLocation.PublicRecordings -> R.string.storage_location_shared
    StorageLocation.CustomFolder -> R.string.storage_location_custom
}

private fun StorageLocation.summaryRes(): Int = when (this) {
    StorageLocation.Private -> R.string.storage_location_private_summary
    StorageLocation.PublicRecordings -> R.string.storage_location_shared_summary
    StorageLocation.CustomFolder -> R.string.storage_location_custom_summary
}

@Preview(name = "Private", showBackground = true)
@Composable
private fun StorageLocationSettingRowPrivatePreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.Private,
            onAction = {},
        )
    }
}

@Preview(name = "Shared recordings", showBackground = true)
@Composable
private fun StorageLocationSettingRowSharedPreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.PublicRecordings,
            onAction = {},
        )
    }
}

@Preview(name = "Custom folder", showBackground = true)
@Composable
private fun StorageLocationSettingRowCustomFolderPreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.CustomFolder,
            onAction = {},
            customFolderLabel = "Documents/Recordings",
        )
    }
}

@Preview(name = "Custom folder unreachable", showBackground = true)
@Composable
private fun StorageLocationSettingRowUnreachablePreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.CustomFolder,
            onAction = {},
            customFolderLabel = "Documents/Recordings",
            isCustomFolderReachable = false,
        )
    }
}

@Preview(name = "Shared folder, permission needed", showBackground = true)
@Composable
private fun StorageLocationSettingRowPermissionNeededPreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.PublicRecordings,
            onAction = {},
            sharedFolderProblem = SharedFolderProblem.PermissionNeeded,
        )
    }
}

@Preview(name = "Shared folder, recordings left behind", showBackground = true)
@Composable
private fun StorageLocationSettingRowLeftBehindPreview() {
    AppTheme(darkTheme = false) {
        StorageLocationSettingRow(
            currentValue = StorageLocation.PublicRecordings,
            onAction = {},
            storageMoveStatus = StorageMoveStatus.RecordsLeftBehind(count = 2),
        )
    }
}

@Preview(name = "Shared folder unavailable, dark", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun StorageLocationSettingRowSharedUnavailableDarkPreview() {
    AppTheme(darkTheme = true) {
        Surface {
            StorageLocationSettingRow(
                currentValue = StorageLocation.PublicRecordings,
                onAction = {},
                sharedFolderProblem = SharedFolderProblem.Unavailable,
            )
        }
    }
}

@Preview(name = "Dark", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun StorageLocationSettingRowDarkPreview() {
    AppTheme(darkTheme = true) {
        Surface {
            StorageLocationSettingRow(
                currentValue = StorageLocation.CustomFolder,
                onAction = {},
                customFolderLabel = "Documents/Recordings",
                isCustomFolderReachable = false,
            )
        }
    }
}

@Preview(name = "Dialog: private current", showBackground = true)
@Composable
private fun StorageLocationDialogPrivatePreview() {
    AppTheme(darkTheme = false) {
        StorageLocationDialog(
            currentValue = StorageLocation.Private,
            onDismiss = {},
            onConfirm = {},
        )
    }
}

@Preview(name = "Dialog: shared current, move notice", showBackground = true)
@Composable
private fun StorageLocationDialogMoveNoticePreview() {
    AppTheme(darkTheme = false) {
        StorageLocationDialog(
            currentValue = StorageLocation.PublicRecordings,
            initialSelection = StorageLocation.CustomFolder,
            customFolderLabel = "Documents/Recordings",
            onDismiss = {},
            onConfirm = {},
        )
    }
}

@Preview(name = "Dialog: with explanation", showBackground = true)
@Composable
private fun StorageLocationDialogExplanationPreview() {
    AppTheme(darkTheme = false) {
        StorageLocationDialog(
            currentValue = StorageLocation.Private,
            initialSelection = StorageLocation.PublicRecordings,
            explanation = "Choose where your recordings should be kept.",
            onBack = {},
            onDismiss = {},
            onConfirm = {},
        )
    }
}

@Preview(name = "Dialog: custom unreachable, dark", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun StorageLocationDialogUnreachableDarkPreview() {
    AppTheme(darkTheme = true) {
        StorageLocationDialog(
            currentValue = StorageLocation.CustomFolder,
            customFolderLabel = "Documents/Recordings",
            isCustomFolderReachable = false,
            onDismiss = {},
            onConfirm = {},
        )
    }
}
