package com.dimowner.audiorecorder.v2.app.home

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.v2.data.extensions.sharedAudioReadPermission
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Takes up [HomeScreenState.recordReadAccess] on whichever screen asked for playback: Home or
 * Records.
 *
 * [RecordReadAccess.PERMISSION_NEEDED] explains why in a dialog whose button asks for the read
 * permission; once granted, the view model plays the record. The answer goes to the view model with
 * what the system said about a rationale before and after the request, which it needs to tell a
 * refusal made in the system's dialog from one the system made on its own.
 * [RecordReadAccess.PERMISSION_REFUSED] is the latter: a permission refused for good, which the
 * system does not ask for any more, so the app's page in system settings is offered instead.
 * [RecordReadAccess.DENIED] only says that the recording cannot be opened.
 */
@Composable
internal fun RecordReadAccessRequest(
    readAccess: RecordReadAccess?,
    snackbarHostState: SnackbarHostState,
    onAction: (HomeScreenAction) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val msgDenied = stringResource(R.string.error_record_read_denied)
    val msgRefused = stringResource(R.string.msg_record_read_permission_refused)
    val actionSettings = stringResource(R.string.settings)
    // The dialog steps aside while the system's own is up. Saved, so a rotation meanwhile does
    // not bring it back behind the system dialog, whose answer still comes to the launcher.
    var isAsking by rememberSaveable { mutableStateOf(false) }
    // Whether the system would show a rationale right before the request; saved for the same reason.
    var couldAskBefore by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        isAsking = false
        onAction(
            HomeScreenAction.RecordReadPermissionResult(
                isGranted = isGranted,
                couldAskBefore = couldAskBefore,
                couldAskAfter = context.shouldShowReadPermissionRationale(),
            )
        )
    }

    when (readAccess) {
        RecordReadAccess.PERMISSION_NEEDED -> if (!isAsking) {
            RecordReadAccessDialog(
                onDismiss = { onAction(HomeScreenAction.RecordReadAccessShown) },
                onAllowClick = {
                    try {
                        couldAskBefore = context.shouldShowReadPermissionRationale()
                        isAsking = true
                        permissionLauncher.launch(sharedAudioReadPermission())
                    } catch (e: ActivityNotFoundException) {
                        Timber.e(e, "No permission dialog available")
                        isAsking = false
                        onAction(HomeScreenAction.RecordReadAccessShown)
                    }
                },
            )
        }
        RecordReadAccess.DENIED -> LaunchedEffect(readAccess) {
            onAction(HomeScreenAction.RecordReadAccessShown)
            // In a scope of its own: clearing the state restarts this effect, which would cancel it.
            scope.launch { snackbarHostState.showSnackbar(msgDenied, duration = SnackbarDuration.Long) }
        }
        RecordReadAccess.PERMISSION_REFUSED -> LaunchedEffect(readAccess) {
            onAction(HomeScreenAction.RecordReadAccessShown)
            scope.launch {
                val result = snackbarHostState.showSnackbar(
                    message = msgRefused,
                    actionLabel = actionSettings,
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) openAppSystemSettings(context)
            }
        }
        null -> Unit
    }
}

@Composable
private fun RecordReadAccessDialog(
    onDismiss: () -> Unit,
    onAllowClick: () -> Unit,
) {
    AlertDialog(
        icon = {
            Icon(
                painter = painterResource(id = R.drawable.ic_warning_yellow),
                contentDescription = null,
            )
        },
        title = { Text(stringResource(R.string.record_read_access_title)) },
        text = { Text(stringResource(R.string.record_read_access_message)) },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onAllowClick) {
                Text(stringResource(R.string.storage_location_shared_allow_access))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_not_now))
            }
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** `shouldShowRequestPermissionRationale` for the read permission; false without an activity. */
private fun Context.shouldShowReadPermissionRationale(): Boolean {
    val activity = findActivity() ?: return false
    return ActivityCompat.shouldShowRequestPermissionRationale(activity, sharedAudioReadPermission())
}

/** The app's page in system settings, where a permission refused for good can still be granted. */
private fun openAppSystemSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Timber.e(e, "No app settings screen available")
    }
}
