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

package com.dimowner.audiorecorder.v2.app.settings

import android.os.Parcelable
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatus
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.NameFormat
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import kotlinx.parcelize.Parcelize

@Parcelize
data class SettingsState(
    val isDynamicColors: Boolean,
    val isDarkTheme: Boolean,
    val isAppV2: Boolean,
    val isKeepScreenOn: Boolean,
    val isShowRenameDialog: Boolean,
    val isRecordingSettingEditable: Boolean,
    val nameFormats: List<NameFormatItem>,
    val selectedNameFormat: NameFormatItem,
    val recordingSettings: List<RecordingSetting>,
    val sizePerMin: String,
    val recordingSettingsText: String,
    val totalRecordCount: Int,
    val totalRecordDuration: Long,
    val availableSpaceMills: Long,
    val availableSpaceBytes: Long,
    val appName: String,
    val appVersion: String,
    val maxRecordingDurationMinutes: Int,
    /** Where recordings are written; see [com.dimowner.audiorecorder.v2.data.PrefsV2.storageLocation]. */
    val storageLocation: StorageLocation,
    /** Folder picked for [StorageLocation.CustomFolder], as a tree Uri; null if none ever was. */
    val customFolderUri: String? = null,
    /** How the picked folder is shown to the user; null when its name cannot be read. */
    val customFolderLabel: String? = null,
    /**
     * False when [StorageLocation.CustomFolder] is selected but the folder cannot be written to —
     * access revoked, SD card removed. Recordings then stay in the app folder until it is back.
     */
    val isCustomFolderReachable: Boolean = true,
    /**
     * Why the shared Recordings folder cannot be used right now while [StorageLocation.PublicRecordings]
     * is selected, or null when it works or another location is selected. Recordings are then kept
     * in the app folder and moved into the shared folder once it works again.
     */
    val sharedFolderProblem: SharedFolderProblem? = null,
    /** Whether the move into [storageLocation] left recordings behind; shown with "Try again". */
    val storageMoveStatus: StorageMoveStatus = StorageMoveStatus.Ok,
    // Audio source selection
    val selectedAudioSource: AudioSource = AudioSource.MIC,
    val audioSourceOptions: List<AudioSource> = AudioSource.entries,
    //Recording author name tag to be added to each new recording.
    val recordAuthorName: String,
    /** True when the user previously used V1 and intentionally switched to V2. */
    val isLegacyAppUser: Boolean = false,
) : Parcelable

@Parcelize
data class RecordingSetting(
    val recordingFormat: ChipItem<RecordingFormat>,
    val sampleRates: List<ChipItem<SampleRate>>,
    val bitRates: List<ChipItem<BitRate>>,
    val channelCounts: List<ChipItem<ChannelCount>>,
) : Parcelable

@Parcelize
data class ChipItem<T:Parcelable>(
    val id: Int,
    val value: T,
    val name: String,
    val isSelected: Boolean
) : Parcelable

@Parcelize
data class NameFormatItem(
    val nameFormat: NameFormat,
    val nameText: String,
) : Parcelable

/** See [SettingsState.sharedFolderProblem]. */
enum class SharedFolderProblem {
    /** Up to API 29: `WRITE_EXTERNAL_STORAGE` is not granted. The user can grant it. */
    PermissionNeeded,

    /** The folder cannot be written for another reason: disk full, folder broken. */
    Unavailable,
}
