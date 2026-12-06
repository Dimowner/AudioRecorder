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

package com.dimowner.audiorecorder.v2.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.app.ActivityCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.app.main.MainActivity
import com.dimowner.audiorecorder.v2.DefaultValues
import com.dimowner.audiorecorder.v2.app.home.HomeViewModel
import com.dimowner.audiorecorder.v2.app.settings.OpenLocalDocumentTree
import com.dimowner.audiorecorder.v2.app.settings.StorageLocationDialog
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationGate
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationService
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationStarter
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.navigation.RecorderNavigationGraph
import com.dimowner.audiorecorder.v2.theme.AppTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

// Smallest screen width (in dp) that qualifies as a tablet/large screen per Material guidelines.
// Devices below this threshold are treated as phones and locked to portrait orientation.
private const val TABLET_MIN_SMALLEST_WIDTH_DP = 600

private const val KEY_STORAGE_LOCATION_PROMPT_POSTPONED_IN = "storage_location_prompt_postponed_in"

@AndroidEntryPoint
class HomeActivity: ComponentActivity() {

    private val viewModel: HomeViewModel by viewModels()

    @Inject
    lateinit var prefs: PrefsV2

    @Inject
    lateinit var fileDataSource: FileDataSource

    @Inject
    lateinit var recordsPublisher: RecordsPublisher

    @Inject
    lateinit var recordDocuments: RecordDocuments

    @Inject
    lateinit var storageMigrationStarter: RecordsStorageMigrationStarter

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled — no action needed */ }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        // Resolve again either way: granting it unlocks the shared folder, and a refusal has the
        // app settle on private storage and say so in Settings rather than failing a recording.
        fileDataSource.invalidateRecordingDir()
        startRecordsStorageMigrationIfNeeded(isExplicit = isGranted)
        val request = userStoragePermissionRequest
        userStoragePermissionRequest = null
        // Refused without the dialog being shown: the user had refused it for good before. Only
        // the app's page in system settings can grant it now. Not after a refusal for good made
        // in the dialog just shown, since the user has just answered; the next tap opens the page.
        if (!isGranted && request?.couldAskAgain == false && !canAskStoragePermissionAgain()) {
            openAppSystemSettings()
        }
    }

    /**
     * Set while a request the user started in Settings is waiting for its answer. [couldAskAgain]
     * is what the system said before asking: whether the user had refused once and could still be
     * asked. Activity state: lost with the activity, which only costs the system settings page.
     */
    private class UserStoragePermissionRequest(val couldAskAgain: Boolean)
    private var userStoragePermissionRequest: UserStoragePermissionRequest? = null

    /**
     * The storage location prompt shown to installs updated from a version without the setting.
     * Activity state rather than composition state: backing out of the folder picker brings it
     * back, since the user still has not chosen.
     */
    private var showStorageLocationPrompt by mutableStateOf(false)

    /**
     * Set by Back on the storage location prompt: closed without an answer, it stays closed while
     * the user stays in the app, across a rotation and a return from the permission dialog or the
     * folder picker. It comes back the next time the app is opened: from the launcher, a shortcut
     * or a notification ([onNewIntent], since this activity is `singleTask`), or after the process
     * was killed ([isStorageLocationPromptStillPostponed]).
     */
    private var isStorageLocationPromptPostponed = false

    /** Option selected when the storage location prompt opens: the last one the user confirmed. */
    private var storageLocationPromptSelection by mutableStateOf(DefaultValues.DefaultStorageLocation)

    private val folderPickerLauncher = registerForActivityResult(
        OpenLocalDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            onCustomFolderPicked(treeUri)
        } else {
            showStorageLocationPrompt = !prefs.isStorageLocationChosen
        }
    }

    /** The check behind [startRecordsStorageMigrationIfNeeded] while it runs. Main thread only. */
    private var storageMigrationCheck: Job? = null

    // The permission dialog is requested only once per activity instance. Re-entering the home
    // destination (back navigation) re-triggers the check, and launching a second request while
    // the first dialog is up makes the system fail to start the dialog activity.
    private var notificationPermissionRequested = false

    // Set when the check happens while the activity is not resumed, so it can be retried later.
    private var notificationPermissionCheckPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (resources.configuration.smallestScreenWidthDp < TABLET_MIN_SMALLEST_WIDTH_DP) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        installSplashScreen()
        isStorageLocationPromptPostponed = isStorageLocationPromptStillPostponed(
            postponedInProcessStartedAt = savedInstanceState
                ?.takeIf { it.containsKey(KEY_STORAGE_LOCATION_PROMPT_POSTPONED_IN) }
                ?.getLong(KEY_STORAGE_LOCATION_PROMPT_POSTPONED_IN),
            processStartedAt = Process.getStartElapsedRealtime(),
        )
        showStorageLocationPrompt = isStorageLocationPromptDue(prefs, isStorageLocationPromptPostponed)
        setContent {
            val isDark by prefs.isDarkThemeFlow.collectAsState()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val isDynamic by prefs.isDynamicThemeFlow.collectAsState()
                AppTheme(
                    dynamicColors = isDynamic,
                    darkTheme = isDark
                ) { RecorderApp(lifecycleScope) }
            } else {
                AppTheme(darkTheme = isDark) { RecorderApp(lifecycleScope) }
            }
        }
    }

    @Composable
    fun RecorderApp(
        coroutineScope: CoroutineScope
    ) {
        val navController = rememberNavController()
        if (showStorageLocationPrompt) {
            StorageLocationDialog(
                currentValue = prefs.storageLocation,
                initialSelection = storageLocationPromptSelection,
                explanation = stringResource(R.string.storage_location_update_explanation),
                // Cancel keeps recordings where they are and counts as an answer, so the prompt does
                // not come back on every launch; the location can still be changed in Settings.
                onDismiss = {
                    showStorageLocationPrompt = false
                    onStorageLocationChosen(prefs.storageLocation)
                },
                // Back answers nothing: it closes the prompt until the app is opened again. With
                // only Cancel and Apply to close it, a user who cannot read the prompt had no way
                // into the app that did not decide where their recordings go.
                onBack = {
                    showStorageLocationPrompt = false
                    isStorageLocationPromptPostponed = true
                },
                onConfirm = { selected ->
                    // Shown again when the prompt comes back after a folder picker the user
                    // backed out of.
                    storageLocationPromptSelection = selected
                    if (selected == StorageLocation.CustomFolder) {
                        showStorageLocationPrompt = false
                        launchFolderPicker()
                    } else {
                        showStorageLocationPrompt = false
                        onStorageLocationChosen(selected)
                    }
                },
            )
        }
        RecorderNavigationGraph(
            coroutineScope,
            viewModel,
            isFirstRun = prefs.isFirstRun,
            onSwitchToLegacyApp = {
                val intent = Intent(this, MainActivity::class.java)
                startActivity(intent)
                finish()
            },
            onCheckNotificationPermission = { checkNotificationPermission() },
            onRequestStoragePermission = { requestSharedStoragePermissionByUser() },
            navController = navController,
        )
    }


    /**
     * Answers the prompt shown to installs updated from a version without the storage location
     * setting. Their recordings stay in the app folder unless the user picks another location.
     */
    private fun onStorageLocationChosen(location: StorageLocation) {
        prefs.confirmStorageLocation(location)
        fileDataSource.invalidateRecordingDir()
        if (!requestSharedStoragePermissionIfNeeded()) {
            startRecordsStorageMigrationIfNeeded(isExplicit = true)
        }
    }

    private fun launchFolderPicker() {
        try {
            folderPickerLauncher.launch(prefs.customStorageFolderUri?.toUri())
        } catch (e: ActivityNotFoundException) {
            // Some devices ship without a documents UI; let the user pick another option.
            Timber.e(e, "No folder picker available")
            Toast.makeText(this, R.string.storage_location_custom_pick_failed, Toast.LENGTH_LONG).show()
            showStorageLocationPrompt = true
        }
    }

    /**
     * Applies the folder picked from the storage location prompt. Takes the persisted grant first,
     * as Settings does: without it the folder is unreachable after the next restart. A folder that
     * cannot be used brings the prompt back instead of leaving the choice half made.
     */
    private fun onCustomFolderPicked(treeUri: Uri) {
        lifecycleScope.launch {
            val isLocal = recordDocuments.isLocalFolder(treeUri)
            val isUsable = isLocal && withContext(ioDispatcher) {
                recordDocuments.takePersistableAccess(treeUri) &&
                    recordDocuments.isWritable(treeUri.toString())
            }
            if (!isUsable) {
                val message = if (isLocal) {
                    R.string.storage_location_custom_pick_failed
                } else {
                    R.string.storage_location_custom_pick_cloud
                }
                Toast.makeText(this@HomeActivity, message, Toast.LENGTH_LONG).show()
                showStorageLocationPrompt = !prefs.isStorageLocationChosen
                return@launch
            }
            prefs.confirmStorageLocation(StorageLocation.CustomFolder, treeUri.toString())
            fileDataSource.invalidateRecordingDir()
            startRecordsStorageMigrationIfNeeded(isExplicit = true)
        }
    }

    /**
     * Moves existing recordings into the directory the storage location names, once the user has
     * chosen one, and again after the user changes the setting: see
     * [RecordsStorageMigrationStarter]. Checked on [onResume], where the move starts on its own
     * once per process ([RecordsStorageMigrationGate]), and after the user acted here
     * ([isExplicit]), which starts it whenever it has work to do.
     *
     * The check is IO and runs in the background; the service is started from this activity only
     * while it is still at least started, because Android 8+ refuses a background service start.
     * One check at a time: a resume while one is running adds nothing, and a request from the user
     * replaces it, since what the user just chose may change its answer. The replacement waits for
     * the IO the cancelled check had started, see [RecordsStorageMigrationStarter].
     */
    private fun startRecordsStorageMigrationIfNeeded(isExplicit: Boolean) {
        val running = storageMigrationCheck
        if (running != null && running.isActive) {
            if (!isExplicit) return
            running.cancel()
        }
        storageMigrationCheck = lifecycleScope.launch {
            storageMigrationStarter.startIfDue(
                isExplicit = isExplicit,
                canStart = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
                start = { isAutomatic ->
                    RecordsStorageMigrationService.startService(this@HomeActivity, isAutomatic)
                },
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isStorageLocationPromptPostponed) {
            outState.putLong(KEY_STORAGE_LOCATION_PROMPT_POSTPONED_IN, Process.getStartElapsedRealtime())
        }
    }

    /**
     * The app opened again while this activity was still around: the launcher hands over through
     * [MainActivity], and a shortcut or a notification starts this activity directly. A storage
     * location prompt closed with Back is due again, as it is after the activity is created anew.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        isStorageLocationPromptPostponed = false
        showStorageLocationPrompt = isStorageLocationPromptDue(prefs, isPostponed = false)
    }

    override fun onResume() {
        super.onResume()
        if (notificationPermissionCheckPending) {
            notificationPermissionCheckPending = false
            checkNotificationPermission()
        }
        // The migration has to resolve the recordings directory, so the permission that directory
        // depends on must be settled first — otherwise every recording quietly lands in private
        // storage on the API levels that still require it.
        if (!requestSharedStoragePermissionIfNeeded()) {
            startRecordsStorageMigrationIfNeeded(isExplicit = false)
        }
        // Picks up recordings a crash, a lost folder grant or an unmounted SD card kept from being
        // published into the picked folder. A no-op for any other storage location.
        recordsPublisher.publishPendingAsync()
    }

    /**
     * Asks for `WRITE_EXTERNAL_STORAGE` where shared storage still needs it — up to API 29 only;
     * from API 30 MediaProvider grants an app write access to the files it creates itself. Asked
     * once per install, see [isSharedStoragePermissionRequestDue].
     *
     * @return true when a request was launched and the caller should wait for the answer.
     */
    private fun requestSharedStoragePermissionIfNeeded(): Boolean {
        if (!isSharedStoragePermissionRequestDue(prefs, hasSharedStorageWritePermission(this))) return false
        if (isFinishing || isDestroyed) return false
        prefs.isSharedStoragePermissionRequested = true
        @Suppress("DEPRECATION")
        storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return true
    }

    /**
     * Asks for `WRITE_EXTERNAL_STORAGE` because the user tapped "Allow access" in Settings, which
     * shows that button only up to API 29, while the shared folder is chosen and the permission is
     * missing. It counts as the app's request, so [onResume] does not ask on its own afterwards.
     * A permission the user refused for good is not asked for again by the system; the app's page
     * in system settings is opened instead, see [storagePermissionLauncher].
     */
    private fun requestSharedStoragePermissionByUser() {
        if (hasSharedStorageWritePermission(this) || userStoragePermissionRequest != null) return
        prefs.isSharedStoragePermissionRequested = true
        userStoragePermissionRequest = UserStoragePermissionRequest(canAskStoragePermissionAgain())
        try {
            @Suppress("DEPRECATION")
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } catch (e: ActivityNotFoundException) {
            Timber.e(e, "No permission dialog available")
            userStoragePermissionRequest = null
        }
    }

    @Suppress("DEPRECATION")
    private fun canAskStoragePermissionAgain(): Boolean =
        ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    /** The app's page in system settings, where a permission refused for good can still be granted. */
    private fun openAppSystemSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            )
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Timber.e(e, "No app settings screen available")
        }
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionRequested) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (isFinishing || isDestroyed) return
        // The check is triggered from a composition, which may run before the activity is resumed
        // or after it went to the background. Starting the permission dialog from a non-resumed
        // activity is rejected by the system, so postpone it until the next onResume().
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            notificationPermissionCheckPending = true
            return
        }
        notificationPermissionRequested = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)

    }
}
