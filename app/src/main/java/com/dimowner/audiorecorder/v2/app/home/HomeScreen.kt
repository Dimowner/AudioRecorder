/*
 * Copyright 2024 Dmytro Ponomarenko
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

package com.dimowner.audiorecorder.v2.app.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.app.Activity
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.flowWithLifecycle
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.util.TimeUtils
import com.dimowner.audiorecorder.v2.app.ComposableLifecycle
import com.dimowner.audiorecorder.v2.app.DeleteDialog
import com.dimowner.audiorecorder.v2.app.EditDescriptionDialog
import com.dimowner.audiorecorder.v2.app.RenameAlertDialog
import com.dimowner.audiorecorder.v2.app.SaveAsDialog
import com.dimowner.audiorecorder.v2.app.UpdateNameAndDescriptionDialog
import com.dimowner.audiorecorder.v2.app.isDescriptionFileWriteSupported
import com.dimowner.audiorecorder.v2.app.components.BluetoothMicSelector
import com.dimowner.audiorecorder.v2.app.components.KeepScreenOn
import com.dimowner.audiorecorder.v2.app.components.MAX_CONTENT_WIDTH_NARROW
import com.dimowner.audiorecorder.v2.app.components.WaveformComposeView
import com.dimowner.audiorecorder.v2.app.components.WaveformState
import com.dimowner.audiorecorder.v2.app.components.rememberSafePainterResource
import com.dimowner.audiorecorder.v2.app.components.rememberWindowLayout
import com.dimowner.audiorecorder.v2.app.getTestRecordingWaveformData
import com.dimowner.audiorecorder.v2.app.getTestWaveformData
import com.dimowner.audiorecorder.v2.app.lostrecords.LostRecordsDialog
import com.dimowner.audiorecorder.v2.data.model.Record
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import timber.log.Timber

@Composable
internal fun HomeScreen(
    showRecordsScreen: () -> Unit,
    showSettingsScreen: () -> Unit,
    showRecordInfoScreen: (String) -> Unit,
    showLostRecordsScreen: () -> Unit,
    uiState: HomeScreenState,
    event: SharedFlow<HomeScreenEvent?>,
    onAction: (HomeScreenAction) -> Unit
) {

    ComposableLifecycle { _, lifecycleEvent ->
        when (lifecycleEvent) {
            Lifecycle.Event.ON_START -> {
                Timber.d("HomeScreen: On Start")
                onAction(HomeScreenAction.OnStartHomeScreen)
            }
            Lifecycle.Event.ON_STOP -> {
                Timber.d("HomeScreen: On Stop")
                onAction(HomeScreenAction.OnStopHomeScreen)
            }
            else -> {}
        }
    }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    RecordFolderUnreachableMessage(
        show = uiState.showRecordFolderUnreachable,
        snackbarHostState = snackbarHostState,
        onShown = { onAction(HomeScreenAction.RecordFolderUnreachableShown) },
    )
    RecordReadAccessRequest(
        readAccess = uiState.recordReadAccess,
        snackbarHostState = snackbarHostState,
        onAction = onAction,
    )

    val showRenameDialog = remember { mutableStateOf(false) }
    val showDeleteDialog = remember { mutableStateOf(false) }
    val showSaveAsDialog = remember { mutableStateOf(false) }

    val context = LocalContext.current

    val msgPermissionDenied = stringResource(R.string.msg_permission_microphone_denied)
    val msgSystemAudioDenied = stringResource(R.string.msg_permission_system_audio_denied)
    val msgCanceled = stringResource(R.string.msg_recording_canceled)
    val actionUndo = stringResource(R.string.action_undo)
    val msgRecordMovedToTrashFormat = stringResource(R.string.msg_recording_moved_to_trash)

    // Consent for capturing what other apps are playing. The dialog can only be raised from an
    // Activity, and from Android 14 the granted token is single-use, so this runs before every
    // system-audio recording rather than once.
    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            onAction(HomeScreenAction.OnStartRecordingClick(result.resultCode, data))
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(
                    message = msgSystemAudioDenied,
                    duration = SnackbarDuration.Long
                )
            }
        }
    }

    // Starts recording, first collecting MediaProjection consent when the selected audio source
    // is system audio. RECORD_AUDIO is required for playback capture too, so it is checked first
    // either way.
    val startRecording: () -> Unit = {
        if (uiState.isSystemAudioRecordingSelected) {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as? MediaProjectionManager
            if (manager != null) {
                mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
            } else {
                // Not a reason to record the microphone: that is not what the user selected.
                Timber.e("MediaProjectionManager is unavailable; not starting the recording")
                scope.launch {
                    snackbarHostState.showSnackbar(
                        message = msgSystemAudioDenied,
                        duration = SnackbarDuration.Long
                    )
                }
            }
        } else {
            onAction(HomeScreenAction.OnStartRecordingClick())
        }
    }

    // Permission launcher for audio recording
    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            // Permission granted - start recording immediately
            startRecording()
        } else {
            // Permission denied - show snackbar
            scope.launch {
                snackbarHostState.showSnackbar(
                    message = msgPermissionDenied,
                    duration = SnackbarDuration.Long
                )
            }
        }
    }

    // Helper function to handle record button click with permission check
    val handleRecordButtonClick: () -> Unit = {
        when (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)) {
            PackageManager.PERMISSION_GRANTED -> {
                // Permission already granted - start recording
                startRecording()
            }
            else -> {
                // Permission not granted - request it
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        // Handle the selected document URI here
        if (uri != null) {
            onAction(HomeScreenAction.ImportAudioFile(uri))
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(key1 = event) {
        event.flowWithLifecycle(lifecycleOwner.lifecycle, Lifecycle.State.STARTED)
            .collect { event ->
                when (event) {
                    is HomeScreenEvent.ShowImportErrorError -> {
                        Timber.v("ON EVENT: ShowImportErrorError")
                    }

                    is HomeScreenEvent.RecordInformationEvent -> {
                        val json = Uri.encode(Gson().toJson(event.recordInfo))
                        Timber.v("ON EVENT: ShareRecord json = $json")
                        showRecordInfoScreen(json)
                    }

                    is HomeScreenEvent.RecordMovedToRecycleSnack -> {
                        val message = if (event.recordName != null) {
                            String.format(msgRecordMovedToTrashFormat, event.recordName)
                        } else {
                            msgCanceled
                        }
                        val result = snackbarHostState
                            .showSnackbar(
                                message = message,
                                actionLabel = actionUndo,
                                duration = SnackbarDuration.Short
                            )
                        when (result) {
                            SnackbarResult.ActionPerformed -> {
                                onAction(HomeScreenAction.RestoreRecordFromRecycle(event.recordId))
                            }

                            SnackbarResult.Dismissed -> {
                                /* Handle snackbar dismissed */
                            }
                        }
                    }

                    is HomeScreenEvent.ShowInfoSnack -> {
                        snackbarHostState
                            .showSnackbar(
                                message = event.message,
                                duration = SnackbarDuration.Short
                            )
                    }

                    is HomeScreenEvent.ShowErrorSnack -> {
                        snackbarHostState
                            .showSnackbar(
                                message = event.message,
                                duration = SnackbarDuration.Short
                            )
                    }

                    else -> {
                        Timber.v("ON EVENT: Unknown")
                        //Do nothing
                    }
                }
            }
    }
    KeepScreenOn(enabled = uiState.keepScreenOn)

    val windowLayout = rememberWindowLayout()

    val topBar: @Composable () -> Unit = {
        TopAppBar(
            onImportClick = {
                launcher.launch("audio/*")
            },
            onHomeMenuItemClick = {
                when (it) {
                    HomeDropDownMenuItemId.SHARE -> {
                        onAction(HomeScreenAction.ShareActiveRecord)
                    }

                    HomeDropDownMenuItemId.INFORMATION -> {
                        onAction(HomeScreenAction.ShowActiveRecordInfo)
                    }

                    HomeDropDownMenuItemId.RENAME -> {
                        showRenameDialog.value = true
                    }

                    HomeDropDownMenuItemId.DESCRIPTION -> {
                        onAction(HomeScreenAction.ShowDescriptionDialog)
                    }

                    HomeDropDownMenuItemId.OPEN_WITH -> {
                        onAction(HomeScreenAction.OpenActiveRecordWithAnotherApp)
                    }

                    HomeDropDownMenuItemId.SAVE_AS -> {
                        showSaveAsDialog.value = true
                    }

                    HomeDropDownMenuItemId.DELETE -> {
                        showDeleteDialog.value = true
                    }
                }
            },
            showImportButton = !uiState.isRecording(),
            showMenuButton = !uiState.isRecording() && uiState.isShowWaveform,
            compact = windowLayout.isCompactHeight,
        )
    }
    val statusPanels: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // Show Bluetooth and Audio Source settings when there are available BT devices.
            if (!uiState.isShowLoadingProgress
                && uiState.connectedBluetoothDevices.isNotEmpty()
            ) {
                BluetoothMicSelector(
                    connectedDevices = uiState.connectedBluetoothDevices,
                    selectedDevice = uiState.selectedBluetoothDevice,
                    isEnabled = uiState.isBluetoothMicEnabled,
                    alwaysUseWhenAvailable = uiState.alwaysUseBluetoothMic,
                    onDeviceSelected = { device ->
                        onAction(HomeScreenAction.SelectBluetoothDevice(device))
                    },
                    onToggleEnabled = { enabled ->
                        onAction(HomeScreenAction.SetBluetoothMicEnabled(enabled))
                    },
                    onAlwaysUseChanged = { enabled ->
                        onAction(HomeScreenAction.SetAlwaysUseBluetoothMic(enabled))
                    }
                )
            }
            if (uiState.isShowImportProgress) {
                Spacer(modifier = Modifier.width(24.dp))
                ProgressPanel(text = stringResource(R.string.import_progress))
            }
            if (uiState.isShowRecordProcessing) {
                Spacer(modifier = Modifier.width(24.dp))
                ProgressPanel(text = stringResource(R.string.record_processing))
            }
        }
    }
    val waveformPanel: @Composable (waveformHeight: Dp) -> Unit = { waveformHeight ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (uiState.isShowLoadingProgress) {
                //Show nothing because of progress takes very short period of time
            } else if (uiState.isShowWaveform) {
                WaveformComposeView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(waveformHeight),
                    state = uiState.waveformState,
                    showTimeline = true,
                    onSeekStart = {
                        onAction(HomeScreenAction.OnSeekStart)
                    },
                    onSeekProgress = { mills ->
                        onAction(HomeScreenAction.OnSeekProgress(mills))
                    },
                    onSeekEnd = { mills ->
                        onAction(HomeScreenAction.OnSeekEnd(mills))
                    }
                )
                if (!uiState.isRecording()) {
                    PlayPanel(
                        // Wraps its content on purpose: the panel keeps a constant width and is
                        // centered by the parent, so the play controls stay put as playback starts.
                        modifier = Modifier
                            .wrapContentSize()
                            .padding(8.dp, 8.dp),
                        showPause = uiState.showPause,
                        showStop = uiState.showStop,
                        selectedSpeed = uiState.playbackSpeed,
                        onPlayClick = { onAction(HomeScreenAction.OnPlayClick) },
                        onStopClick = { onAction(HomeScreenAction.OnStopClick) },
                        onPauseClick = { onAction(HomeScreenAction.OnPauseClick) },
                        onPlaybackSpeedClick = {
                            onAction(HomeScreenAction.OnPlaybackSpeedClick(it))
                        }
                    )
                }
            } else {
                val waveformPainter = rememberSafePainterResource(R.drawable.waveform)
                if (waveformPainter != null) {
                    Image(
                        painter = waveformPainter,
                        contentDescription = stringResource(R.string.app_name),
                        modifier = Modifier.wrapContentSize(),
                        colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
    val timePanel: @Composable () -> Unit = {
        TimePanel(
            uiState.recordName,
            uiState.recordDescription,
            uiState.recordInfo,
            uiState.time,
            uiState.startTime,
            uiState.endTime,
            uiState.progress,
            !uiState.isRecording() && uiState.isShowWaveform,
            !uiState.isRecording() && uiState.isShowWaveform,
            onRenameClick = { showRenameDialog.value = true },
            onDescriptionClick = { onAction(HomeScreenAction.ShowDescriptionDialog) },
            onProgressChange = { onAction(HomeScreenAction.OnProgressBarStateChange(it)) },
            compact = windowLayout.isCompactHeight,
        )
    }
    val bottomBar: @Composable () -> Unit = {
        BottomBar(
            onSettingsClick = { showSettingsScreen() },
            onRecordsListClick = { showRecordsScreen() },
            onStartRecordingClick = handleRecordButtonClick,
            onPauseRecordingClick = { onAction(HomeScreenAction.OnPauseRecordingClick) },
            onResumeRecordingClick = { onAction(HomeScreenAction.OnResumeRecordingClick) },
            onStopRecordingClick = { onAction(HomeScreenAction.OnStopRecordingClick) },
            onDeleteRecordingClick = { onAction(HomeScreenAction.OnDeleteRecordingProgressClick) },
            bottomBarState = uiState.bottomBarState
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        },
        bottomBar = {
            // In horizontal layout the recording controls live in the right pane instead.
            if (!windowLayout.useHorizontalLayout) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH_NARROW)) {
                        bottomBar()
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(12.dp)
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (windowLayout.useHorizontalLayout) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    topBar()
                    statusPanels()
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = MAX_CONTENT_WIDTH_NARROW * 2)
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            waveformPanel(if (windowLayout.isCompactHeight) 160.dp else 200.dp)
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            timePanel()
                            Spacer(modifier = Modifier.height(16.dp))
                            bottomBar()
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    topBar()
                    if (windowLayout.isCompactHeight) {
                        // A short window (a foldable's cover display, a small split-screen pane):
                        // the full stack does not fit above the bottom bar, so the content scrolls
                        // and the waveform gives up height to the time panel.
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH_NARROW)) {
                                statusPanels()
                            }
                            waveformPanel(56.dp)
                            Box(modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH_NARROW)) {
                                timePanel()
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            // Keep these panels readable on large screens...
                            Box(modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH_NARROW)) {
                                statusPanels()
                            }
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .wrapContentHeight()
                            )
                            // ...but let the waveform span the full screen width.
                            waveformPanel(200.dp)
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .wrapContentHeight()
                            )
                            Box(modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH_NARROW)) {
                                timePanel()
                            }
                        }
                    }
                }
            }
            Column {
                if (showDeleteDialog.value) {
                    DeleteDialog(
                        dialogText = stringResource(id = R.string.move_record_to_trash, uiState.recordName),
                        onAcceptClick = {
                            showDeleteDialog.value = false
                            onAction(HomeScreenAction.DeleteActiveRecord)
                        }, onDismissClick = {
                            showDeleteDialog.value = false
                        }
                    )
                } else if (showSaveAsDialog.value) {
                    SaveAsDialog(
                        dialogText = stringResource(
                            id = R.string.record_name_will_be_copied_into_downloads, uiState.recordName),
                        onAcceptClick = {
                            showSaveAsDialog.value = false
                            onAction(HomeScreenAction.SaveActiveRecordAs)
                        }, onDismissClick = {
                            showSaveAsDialog.value = false
                        }
                    )
                } else if (showRenameDialog.value) {
                    RenameAlertDialog(
                        uiState.recordName,
                        onAcceptClick = {
                            showRenameDialog.value = false
                            onAction(HomeScreenAction.RenameActiveRecord(it))
                        }, onDismissClick = {
                            showRenameDialog.value = false
                        }
                    )
                } else if (uiState.showDescriptionDialog) {
                    EditDescriptionDialog(
                        initialDescription = uiState.recordDescription,
                        initialWriteToFile = uiState.saveDescriptionToFile,
                        isWriteToFileSupported = isDescriptionFileWriteSupported(uiState.recordFormat),
                        onAcceptClick = { description, writeToFile ->
                            onAction(HomeScreenAction.SaveActiveRecordDescription(description, writeToFile))
                        },
                        onDismissClick = {
                            onAction(HomeScreenAction.DismissDescriptionDialog)
                        }
                    )
                }
                if (uiState.showLostRecordsDialog) {
                    LostRecordsDialog(
                        count = 1,
                        recordName = uiState.lostRecord?.name,
                        onDismiss = {
                            onAction(HomeScreenAction.DismissLostRecordsDialog)
                        },
                        onReviewClick = {
                            onAction(HomeScreenAction.ReviewLostRecords)
                            showLostRecordsScreen()
                        }
                    )
                }
                if (uiState.showRenameAfterRecordingDialog) {
                    UpdateNameAndDescriptionDialog(
                        recordName = uiState.recordName,
                        recordDescription = uiState.recordDescription,
                        isWriteToFileSupported = isDescriptionFileWriteSupported(uiState.recordFormat),
                        onAcceptClick = { newName, newDescription, writeToFile ->
                            onAction(HomeScreenAction.UpdateActiveRecordNameAndDescription(newName, newDescription, writeToFile))
                        },
                        onDismissClick = {
                            //Do nothing, onDontAskAgain triggers, it will dismiss the dialog
                        },
                        onDontAskAgain = { dontAskAgain ->
                            onAction(HomeScreenAction.DismissRenameAfterRecordingDialog(dontAskAgain))
                        },
                        showDontAskAgain = true
                    )
                }
//                if (uiState.showLocalStorageInfoDialog) {
//                    InfoAlertDialog(
//                        onDismissRequest = {
//                            onAction(HomeScreenAction.DismissLocalStorageInfoDialog)
//                        },
//                        onConfirmation = {
//                            onAction(HomeScreenAction.DismissLocalStorageInfoDialog)
//                        },
//                        dialogTitle = stringResource(id = R.string.local_storage_info_title),
//                        dialogText = AnnotatedString(stringResource(id = R.string.local_storage_info_message)),
//                        icon = Icons.Default.Info,
//                        dismissButton = stringResource(id = R.string.btn_got_it)
//                    )
//                }
                if (uiState.showBrokenRecordDialog) {
                    BrokenRecordDialog(
                        recordName = uiState.brokenRecord?.name ?: "",
                        onRestore = {
                            onAction(HomeScreenAction.RestoreBrokenRecord)
                        },
                        onDismiss = {
                            onAction(HomeScreenAction.DismissBrokenRecordDialog)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ProgressPanel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Preview
@Composable
fun HomeScreenPreview() {
    HomeScreen(
        {}, {}, {}, {}, uiState = HomeScreenState(
            waveformState = getTestWaveformData(),
            progress = 0.4f,
            startTime = "00:00",
            endTime = "3:42",
            time = "1:51",
            recordName = "Test Record Name",
            recordInfo = "1.5 MB, mp4, 192 kbps, 48 kHz",
            isStopRecordingButtonAvailable = true,
            isShowWaveform = true,
            showPause = true,
            showStop = true,
        ), MutableSharedFlow(), {})
}

@Preview(widthDp = 800, heightDp = 390)
@Composable
fun HomeScreenLandscapePreview() {
    HomeScreen(
        {}, {}, {}, {}, uiState = HomeScreenState(
            waveformState = getTestWaveformData(),
            progress = 0.4f,
            startTime = "00:00",
            endTime = "3:42",
            time = "1:51",
            recordName = "Test Record Name",
            recordInfo = "1.5 MB, mp4, 192 kbps, 48 kHz",
            isStopRecordingButtonAvailable = true,
            isShowWaveform = true,
            showPause = true,
            showStop = true,
        ), MutableSharedFlow(), {})
}

@Preview(widthDp = 1280, heightDp = 800)
@Composable
fun HomeScreenTabletLandscapePreview() {
    HomeScreen(
        {}, {}, {}, {}, uiState = HomeScreenState(
            waveformState = getTestWaveformData(),
            progress = 0.4f,
            startTime = "00:00",
            endTime = "3:42",
            time = "1:51",
            recordName = "Test Record Name",
            recordInfo = "1.5 MB, mp4, 192 kbps, 48 kHz",
            isStopRecordingButtonAvailable = true,
            isShowWaveform = true,
            showPause = true,
            showStop = true,
        ), MutableSharedFlow(), {})
}

@Preview(widthDp = 800, heightDp = 1280)
@Composable
fun HomeScreenTabletPortraitPreview() {
    HomeScreen(
        {}, {}, {}, {}, uiState = HomeScreenState(
            waveformState = getTestWaveformData(),
            progress = 0.4f,
            startTime = "00:00",
            endTime = "3:42",
            time = "1:51",
            recordName = "Test Record Name",
            recordInfo = "1.5 MB, mp4, 192 kbps, 48 kHz",
            isStopRecordingButtonAvailable = true,
            isShowWaveform = true,
            showPause = true,
            showStop = true,
        ), MutableSharedFlow(), {})
}

@Preview
@Composable
fun HomeScreenEmptyPreview() {
    HomeScreen({}, {}, {}, {}, uiState = HomeScreenState(), MutableSharedFlow(), {})
}

@Preview
@Composable
fun HomeScreenShowProgressPreview() {
    HomeScreen(
        {}, {}, {}, {}, uiState = HomeScreenState(
        isShowLoadingProgress = true
    ), MutableSharedFlow(), {})
}

@Preview
@Composable
fun HomeScreenShowRecordingProgressPreview() {
    HomeScreen(
        {}, {}, {}, {},
        uiState = HomeScreenState(
            isShowLoadingProgress = false,
            isShowWaveform = false,
            bottomBarState = BottomBarState.RECORDING,
            waveformState = WaveformState(),
            time = TimeUtils.formatTimeIntervalHourMinSec2(15000L),
            showPause = false,
            showStop = false,
            recordName = stringResource(R.string.recording_progress),
            recordInfo = "1.5 MB, mp4, 192 kbps, 48 kHz",
        ),
        MutableSharedFlow(), {},
    )
}

@Preview
@Composable
fun HomeScreenRecordProcessingPreview() {
    HomeScreen(
        {}, {}, {}, {},
        uiState = HomeScreenState(
            isShowRecordProcessing = true,
            isShowWaveform = false,
        ),
        MutableSharedFlow(), {},
    )
}

@Preview
@Composable
fun HomeScreenImportProgressPreview() {
    HomeScreen(
        {}, {}, {}, {},
        uiState = HomeScreenState(
            isShowImportProgress = true,
            isShowWaveform = false,
        ),
        MutableSharedFlow(), {},
    )
}

@Preview
@Composable
fun HomeScreenRecordingProgressWithWaveformPreview() {
    HomeScreen(
        {}, {}, {}, {},
        uiState = HomeScreenState(
            bottomBarState = BottomBarState.RECORDING,
            waveformState = getTestRecordingWaveformData(durationMills = 15000L),
            isShowLoadingProgress = false,
            isShowWaveform = true,
            time = TimeUtils.formatTimeIntervalHourMinSec2(15000L),
            recordName = "Recording...",
            recordInfo = "m4a, 128 kbps, 44.1 kHz",
            showPause = false,
            showStop = false,
        ),
        MutableSharedFlow(), {},
    )
}

@Preview
@Composable
fun HomeScreenRecordingPausedPreview() {
    HomeScreen(
        {}, {}, {}, {},
        uiState = HomeScreenState(
            bottomBarState = BottomBarState.PAUSED,
            waveformState = getTestRecordingWaveformData(durationMills = 32000L),
            isShowLoadingProgress = false,
            isShowWaveform = true,
            time = TimeUtils.formatTimeIntervalHourMinSec2(32000L),
            recordName = "Recording paused",
            recordInfo = "m4a, 128 kbps, 44.1 kHz",
            showPause = false,
            showStop = false,
        ),
        MutableSharedFlow(), {},
    )
}

/**
 * The snackbar for [HomeScreenState.showRecordFolderUnreachable], on whichever screen asked for
 * playback: Home or Records.
 */
@Composable
internal fun RecordFolderUnreachableMessage(
    show: Boolean,
    snackbarHostState: SnackbarHostState,
    onShown: () -> Unit,
) {
    val message = stringResource(R.string.error_record_folder_unreachable)
    val scope = rememberCoroutineScope()
    LaunchedEffect(show) {
        if (show) {
            onShown()
            // In a scope of its own: clearing the flag restarts this effect, which would cancel it.
            scope.launch { snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Long) }
        }
    }
}
