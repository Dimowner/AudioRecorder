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

package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.NameFormat
import com.dimowner.audiorecorder.v2.data.model.NameFormatToken
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import kotlinx.coroutines.flow.StateFlow

interface PrefsV2 {
    val isFirstRun: Boolean
    fun confirmFirstRunExecuted()

    /** Whether the "records are stored locally" info dialog has already been shown on Home screen. */
    var isLocalStorageInfoShown: Boolean

    /**
     * Where recordings are written. Defaults to [StorageLocation.PublicRecordings] on a fresh
     * install so that recordings survive an uninstall or a "Clear data". An install updated from a
     * version without this setting reads [StorageLocation.Private] — where its recordings already
     * are — until the user picks a location; see [isStorageLocationChosen].
     *
     * Written back by [com.dimowner.audiorecorder.v2.data.FileDataSourceImpl] when the chosen
     * location turns out to be unusable, so this always reflects where recordings really go.
     */
    var storageLocation: StorageLocation

    /**
     * Whether existing recordings have already been moved to the directory [storageLocation] names:
     * every record that can be moved has been. Cleared whenever the user changes the location,
     * which is what schedules the migration.
     *
     * Records whose move kept failing are left where they are ("parked", see
     * [com.dimowner.audiorecorder.v2.data.migration.MoveFailureLedger]) and do not keep it from
     * being set; otherwise the move would be retried on every start for good. A move that left
     * records behind reads as not done again once the app is updated, so the new version tries
     * them again. Setting it directly forgets that records were left behind.
     */
    var isRecordsStorageMigrated: Boolean

    /**
     * Persisted SAF tree Uri of the folder [StorageLocation.CustomFolder] writes into, or null when
     * the user never picked one. Kept when switching to another location, so the picker can open
     * on the folder last used.
     */
    val customStorageFolderUri: String?

    /**
     * Switches [storageLocation] and clears [isRecordsStorageMigrated] in one step, which schedules
     * the move to the new location. Atomic with respect to [markRecordsStorageMigrated].
     *
     * @param customFolderUri the picked folder, required for [StorageLocation.CustomFolder] and
     * ignored for any other location. Picking another folder while already on
     * [StorageLocation.CustomFolder] is a location change too, and schedules a move.
     */
    fun changeStorageLocation(location: StorageLocation, customFolderUri: String? = null)

    /**
     * Whether the user has settled on a [storageLocation] — by finishing the welcome screen,
     * changing it in Settings, or answering the prompt shown to installs updated from a version
     * without the setting. Recordings are not moved anywhere until it is set.
     */
    val isStorageLocationChosen: Boolean

    /**
     * Records [location] as the user's choice. When it differs from [storageLocation] this is
     * [changeStorageLocation], which schedules the move; when it matches and no location was ever
     * written, there is nothing to move and the migration is marked done.
     *
     * @param customFolderUri the picked folder, required for [StorageLocation.CustomFolder]; a
     * picked folder always goes through [changeStorageLocation].
     */
    fun confirmStorageLocation(location: StorageLocation, customFolderUri: String? = null)

    /**
     * Sets [isRecordsStorageMigrated], but only while [storageLocation] is still [location] — the
     * one a migration run moved the records to — and, for [StorageLocation.CustomFolder], while
     * [customStorageFolderUri] is still [customFolderUri]. Returns false, leaving the flag cleared,
     * when the user switched location while the run was in progress: the move to the new location
     * has not happened yet and must not be called done.
     *
     * @param hasRecordsLeftBehind whether the run left parked records where they were, which makes
     * the next app version run the move again, see [isRecordsStorageMigrated].
     * @param retryCount the [recordsStorageMoveRetryCount] the run started at. Refused, like a
     * location change, when the user has asked to try again since. Null skips the check.
     */
    fun markRecordsStorageMigrated(
        location: StorageLocation,
        customFolderUri: String? = null,
        hasRecordsLeftBehind: Boolean = false,
        retryCount: Int? = null,
    ): Boolean

    /**
     * How many times the user asked to try the move again ([requestRecordsStorageMoveRetry]) in
     * this process. A run reads it when it starts and hands it to [markRecordsStorageMigrated].
     * Kept in memory only: no run outlives the process.
     */
    val recordsStorageMoveRetryCount: Int

    /**
     * Clears [isRecordsStorageMigrated] for Settings' "Try again", and supersedes a run already
     * under way, as a location change does: that run counted the records left behind before the
     * user asked, and must not mark the move done over records it never tried again. Atomic with
     * respect to [markRecordsStorageMigrated].
     */
    fun requestRecordsStorageMoveRetry()

    /**
     * Whether the app has asked for `WRITE_EXTERNAL_STORAGE`, which the Recordings folder needs up
     * to API 29. Home asks on its own only while this is false, so a user who refused does not meet
     * the system dialog every time the app opens. Settings' "Allow access" asks whatever this says.
     */
    var isSharedStoragePermissionRequested: Boolean

    /**
     * Whether the app has asked for
     * [com.dimowner.audiorecorder.v2.data.extensions.sharedAudioReadPermission], to play a recording
     * it no longer owns. A refusal is taken for one made for good, and the app's page in system
     * settings offered, only when the app had asked before and the system did not show its dialog:
     * before the first request the system says it may not show a rationale just as it does after a
     * refusal for good.
     */
    var isSharedAudioReadPermissionRequested: Boolean

    /**
     * Whether the legacy SQLite database has been copied into Room. Read-only here: the legacy
     * [com.dimowner.audiorecorder.app.migration.DatabaseMigrationService] owns the flag, and both
     * prefs classes share one SharedPreferences file.
     *
     * The records storage migration must wait for it. Until it is set, Room may hold none or only
     * some of the records — the storage migration would call the move done without having seen
     * them — and a retried database migration re-inserts every row with its pre-move path.
     */
    val isDatabaseMigratedToRoom: Boolean

    var askToRenameAfterRecordingStopped: Boolean

    /** Last chosen state of the "Also save to audio file" checkbox in the description dialog. */
    var saveDescriptionToFile: Boolean

    /** When true, Bluetooth microphone routing is enabled automatically when a device is available. */
    var alwaysUseBluetoothMic: Boolean

    var activeRecordId: Long
    //Stores the last recorded record id. It is not gets cleared after recording stops.
    // It gets overwritten after new recording starts.
    var recordedRecordId: Long

    /**
     * Sets [recordedRecordId] to -1, but only if it still is [expectedId], in one step: an id that
     * a new recording writes meanwhile is kept. Returns whether it was cleared.
     */
    fun clearRecordedRecordIdIf(expectedId: Long): Boolean
    var recordedRecordPartCounter: Int
    var recordedRecordBaseName: String?

    /**
     * When the last check of the whole library for records whose file is gone finished, in epoch
     * milliseconds, or 0 if there has been none. It decides when the next one is due, see
     * [LostRecordsCheck].
     */
    var lastLostRecordsCheckTime: Long

    val recordCounter: Long
    fun incrementRecordCounter()

    var isKeepScreenOn: Boolean

    var recordsSortOrder: SortOrder

    var isDynamicTheme: Boolean
    val isDynamicThemeFlow: StateFlow<Boolean>
    var isDarkTheme: Boolean
    val isDarkThemeFlow: StateFlow<Boolean>
    var isAppV2: Boolean

    /**
     * Flag indicates that the user previously used the legacy V1 app and intentionally switched to V2.
     * Read-only in V2 — set by V1's SettingsPresenter.confirmSwitchAppV2().
     */
    var isLegacyAppUser: Boolean

    var settingNamingFormat: NameFormat

    /**
     * Tokens of the format built in the name format constructor. Only used for record naming while
     * [settingNamingFormat] is [NameFormat.Custom], but kept stored regardless so that switching to
     * a preset and back does not lose the user's work.
     */
    var customNameFormat: List<NameFormatToken>
    var settingRecordingFormat: RecordingFormat
    var settingSampleRate: SampleRate
    var settingBitrate: BitRate
    var settingChannelCount: ChannelCount
    var settingAudioSource: AudioSource

    var maxRecordingDurationMills: Int

    var recordAuthorName: String

    fun resetRecordingSettings()

    fun fullPreferenceReset()
}
