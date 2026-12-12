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

import android.content.Context
import android.content.SharedPreferences
import com.dimowner.audiorecorder.BuildConfig
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_IS_APP_V2
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_IS_RECORDS_STORAGE_MIGRATED
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_IS_LEGACY_APP_USER
import com.dimowner.audiorecorder.AppConstants.PREF_NAME
import com.dimowner.audiorecorder.v2.DefaultValues
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.NameFormat
import com.dimowner.audiorecorder.v2.data.model.NameFormatToken
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.model.convertToBitRate
import com.dimowner.audiorecorder.v2.data.model.convertToChannelCount
import com.dimowner.audiorecorder.v2.data.model.convertToNameFormat
import com.dimowner.audiorecorder.v2.data.model.convertToNameFormatTokens
import com.dimowner.audiorecorder.v2.data.model.serialize
import com.dimowner.audiorecorder.v2.data.model.convertToRecordingFormat
import com.dimowner.audiorecorder.v2.data.model.convertToSampleRate
import com.dimowner.audiorecorder.v2.data.model.convertToSortOrder
import com.dimowner.audiorecorder.v2.data.model.convertToStorageLocation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import androidx.core.content.edit
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_ACTIVE_RECORD
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_IS_DATABASE_MIGRATED_TO_ROOM
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_IS_FIRST_RUN
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_KEEP_SCREEN_ON
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_RECORD_COUNTER
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_SETTING_BITRATE
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_SETTING_CHANNEL_COUNT
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_SETTING_NAMING_FORMAT
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_SETTING_RECORDING_FORMAT
import com.dimowner.audiorecorder.AppConstants.PREF_KEY_SETTING_SAMPLE_RATE
import com.dimowner.audiorecorder.AppConstantsV2

/**
 * App V2 preferences implementation
 */
@Singleton
class PrefsV2Impl @Inject internal constructor(@ApplicationContext context: Context) : PrefsV2 {

    private val sharedPreferences: SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val _isDarkThemeFlow = MutableStateFlow(
        sharedPreferences.getBoolean(PREF_KEY_IS_DARK_THEME, DefaultValues.IS_DARK_THEME)
    )

    override val isDarkThemeFlow: StateFlow<Boolean> = _isDarkThemeFlow.asStateFlow()

    private val _isDynamicThemeFlow = MutableStateFlow(
        sharedPreferences.getBoolean(PREF_KEY_IS_DYNAMIC_THEME, DefaultValues.IS_DYNAMIC_THEME)
    )

    override val isDynamicThemeFlow: StateFlow<Boolean> = _isDynamicThemeFlow.asStateFlow()

    override val isFirstRun: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_FIRST_RUN, true)

    override fun confirmFirstRunExecuted() {
        sharedPreferences.edit {
            putBoolean(PREF_KEY_IS_FIRST_RUN, false) //Set to False, because next app start won't be first
        }
    }

    override var isLocalStorageInfoShown: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_LOCAL_STORAGE_INFO_SHOWN, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_LOCAL_STORAGE_INFO_SHOWN, value)
            }
        }

    override var storageLocation: StorageLocation
        get() = sharedPreferences.getString(PREF_KEY_STORAGE_LOCATION, null)
            ?.convertToStorageLocation() ?: unsetStorageLocation()
        set(value) {
            synchronized(storageLocationLock) {
                sharedPreferences.edit {
                    putString(PREF_KEY_STORAGE_LOCATION, value.value)
                }
            }
        }

    override var isRecordsStorageMigrated: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_RECORDS_STORAGE_MIGRATED, false) &&
            sharedPreferences.getInt(PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION, BuildConfig.VERSION_CODE) ==
            BuildConfig.VERSION_CODE
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_RECORDS_STORAGE_MIGRATED, value)
                remove(PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION)
            }
        }

    /**
     * Guards [storageLocation] against [markRecordsStorageMigrated]'s check-then-set: without it a
     * migration run could confirm the old location, lose the race to a location change, and then
     * mark the new location's move as done.
     */
    private val storageLocationLock = Any()

    /**
     * Where recordings go while the location was never written. A fresh install has nothing
     * recorded yet and starts in the default; an install from before the setting existed has every
     * recording in app-private storage and stays there until the user picks a location.
     */
    private fun unsetStorageLocation(): StorageLocation =
        if (isFirstRun) DefaultValues.DefaultStorageLocation else StorageLocation.Private

    override val isStorageLocationChosen: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_STORAGE_LOCATION_CHOSEN, false)

    override val customStorageFolderUri: String?
        get() = sharedPreferences.getString(PREF_KEY_CUSTOM_STORAGE_FOLDER_URI, null)

    override fun changeStorageLocation(location: StorageLocation, customFolderUri: String?) {
        require(location != StorageLocation.CustomFolder || customFolderUri != null) {
            "A custom storage location needs the folder it points at"
        }
        synchronized(storageLocationLock) {
            sharedPreferences.edit {
                putString(PREF_KEY_STORAGE_LOCATION, location.value)
                if (location == StorageLocation.CustomFolder) {
                    putString(PREF_KEY_CUSTOM_STORAGE_FOLDER_URI, customFolderUri)
                }
                putBoolean(PREF_KEY_IS_RECORDS_STORAGE_MIGRATED, false)
                remove(PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION)
                putBoolean(PREF_KEY_IS_STORAGE_LOCATION_CHOSEN, true)
            }
        }
    }

    override fun confirmStorageLocation(location: StorageLocation, customFolderUri: String?) {
        synchronized(storageLocationLock) {
            if (location != storageLocation || location == StorageLocation.CustomFolder) {
                changeStorageLocation(location, customFolderUri)
                return
            }
            // An unset location means no move ever ran, so every record is already where
            // unsetStorageLocation() says. Once set, a cleared flag may be a move still in progress.
            val isNothingToMove = !sharedPreferences.contains(PREF_KEY_STORAGE_LOCATION)
            sharedPreferences.edit {
                putString(PREF_KEY_STORAGE_LOCATION, location.value)
                putBoolean(PREF_KEY_IS_STORAGE_LOCATION_CHOSEN, true)
                if (isNothingToMove) putBoolean(PREF_KEY_IS_RECORDS_STORAGE_MIGRATED, true)
            }
        }
    }

    override fun markRecordsStorageMigrated(
        location: StorageLocation,
        customFolderUri: String?,
        hasRecordsLeftBehind: Boolean,
        retryCount: Int?,
    ): Boolean {
        synchronized(storageLocationLock) {
            if (retryCount != null && retryCount != storageMoveRetryCount) return false
            if (storageLocation != location) return false
            if (location == StorageLocation.CustomFolder && customStorageFolderUri != customFolderUri) {
                return false
            }
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_RECORDS_STORAGE_MIGRATED, true)
                if (hasRecordsLeftBehind) {
                    putInt(PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION, BuildConfig.VERSION_CODE)
                } else {
                    remove(PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION)
                }
            }
            return true
        }
    }

    /** Written under [storageLocationLock]. */
    @Volatile
    private var storageMoveRetryCount = 0

    override val recordsStorageMoveRetryCount: Int
        get() = storageMoveRetryCount

    override fun requestRecordsStorageMoveRetry() {
        synchronized(storageLocationLock) {
            storageMoveRetryCount++
            isRecordsStorageMigrated = false
        }
    }

    override var isSharedStoragePermissionRequested: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_SHARED_STORAGE_PERMISSION_REQUESTED, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_SHARED_STORAGE_PERMISSION_REQUESTED, value)
            }
        }

    override var isSharedAudioReadPermissionRequested: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_SHARED_AUDIO_READ_PERMISSION_REQUESTED, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_SHARED_AUDIO_READ_PERMISSION_REQUESTED, value)
            }
        }

    override val isDatabaseMigratedToRoom: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_DATABASE_MIGRATED_TO_ROOM, false)

    override var askToRenameAfterRecordingStopped: Boolean
        get() = sharedPreferences.getBoolean(
            PREF_KEY_ASK_TO_RENAME_AFTER_RECORDING_STOPPED, DefaultValues.IS_ASK_TO_RENAME
        )
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_ASK_TO_RENAME_AFTER_RECORDING_STOPPED, value)
            }
        }

    override var saveDescriptionToFile: Boolean
        get() = sharedPreferences.getBoolean(
            PREF_KEY_SAVE_DESCRIPTION_TO_FILE, DefaultValues.IS_SAVE_DESCRIPTION_TO_FILE
        )
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_SAVE_DESCRIPTION_TO_FILE, value)
            }
        }

    override var alwaysUseBluetoothMic: Boolean
        get() = sharedPreferences.getBoolean(
            PREF_KEY_ALWAYS_USE_BLUETOOTH_MIC, DefaultValues.IS_ALWAYS_USE_BLUETOOTH_MIC
        )
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_ALWAYS_USE_BLUETOOTH_MIC, value)
            }
        }

    override var activeRecordId: Long
        get() = sharedPreferences.getLong(PREF_KEY_ACTIVE_RECORD, -1)
        set(value) {
            sharedPreferences.edit {
                putLong(PREF_KEY_ACTIVE_RECORD, value)
            }
        }

    override var recordedRecordId: Long
        get() = sharedPreferences.getLong(PREF_KEY_RECORDED_RECORD_ID, -1)
        set(value) {
            synchronized(recordedRecordIdLock) {
                sharedPreferences.edit {
                    putLong(PREF_KEY_RECORDED_RECORD_ID, value)
                }
            }
        }

    override fun clearRecordedRecordIdIf(expectedId: Long): Boolean {
        synchronized(recordedRecordIdLock) {
            if (recordedRecordId != expectedId) return false
            sharedPreferences.edit {
                putLong(PREF_KEY_RECORDED_RECORD_ID, -1)
            }
            return true
        }
    }

    /**
     * Guards [recordedRecordId] against [clearRecordedRecordIdIf]'s check-then-clear: without it the
     * id of a recording started between the check and the clear would be overwritten with -1, and
     * stopping that recording would then find nothing to finalize.
     */
    private val recordedRecordIdLock = Any()

    override var lastLostRecordsCheckTime: Long
        get() = sharedPreferences.getLong(PREF_KEY_LAST_LOST_RECORDS_CHECK_TIME, 0)
        set(value) {
            sharedPreferences.edit {
                putLong(PREF_KEY_LAST_LOST_RECORDS_CHECK_TIME, value)
            }
        }

    override var recordedRecordPartCounter: Int
        get() = sharedPreferences.getInt(PREF_KEY_RECORDED_RECORD_PART_COUNTER, 0)
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_RECORDED_RECORD_PART_COUNTER, value)
            }
        }

    override var recordedRecordBaseName: String?
        get() = sharedPreferences.getString(PREF_KEY_RECORDED_RECORD_BASE_NAME, null)
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_RECORDED_RECORD_BASE_NAME, value)
            }
        }

    override val recordCounter: Long
        get() = sharedPreferences.getLong(PREF_KEY_RECORD_COUNTER, 1)

    override fun incrementRecordCounter() {
        sharedPreferences.edit {
            putLong(PREF_KEY_RECORD_COUNTER, recordCounter + 1)
        }
    }

    override var isKeepScreenOn: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_KEEP_SCREEN_ON, DefaultValues.IS_KEEP_SCREEN_ON)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_KEEP_SCREEN_ON, value)
            }
        }

    override var recordsSortOrder: SortOrder
        get() = sharedPreferences.getString(
            PREF_KEY_RECORDS_SORT_ORDER,
            SortOrder.DateAsc.toString()
        )?.convertToSortOrder() ?: SortOrder.DateAsc
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_RECORDS_SORT_ORDER, value.toString())
            }
        }

    override var isDynamicTheme: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_DYNAMIC_THEME, DefaultValues.IS_DYNAMIC_THEME)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_DYNAMIC_THEME, value)
            }
            _isDynamicThemeFlow.value = value
        }

    override var isDarkTheme: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_DARK_THEME, DefaultValues.IS_DARK_THEME)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_DARK_THEME, value)
            }
            _isDarkThemeFlow.value = value
        }

    override var isAppV2: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_APP_V2, DefaultValues.IS_APP_V2)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_APP_V2, value)
            }
        }

    override var isLegacyAppUser: Boolean
        get() = sharedPreferences.getBoolean(PREF_KEY_IS_LEGACY_APP_USER, DefaultValues.IS_LEGACY_APP_USER)
        set(value) {
            sharedPreferences.edit {
                putBoolean(PREF_KEY_IS_LEGACY_APP_USER, value)
            }
        }

    override var settingNamingFormat: NameFormat
        get() = sharedPreferences.getString(
            PREF_KEY_SETTING_NAMING_FORMAT,
            DefaultValues.DefaultNameFormat.name
        )?.convertToNameFormat() ?: DefaultValues.DefaultNameFormat
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_SETTING_NAMING_FORMAT, value.name)
            }
        }

    override var customNameFormat: List<NameFormatToken>
        get() = sharedPreferences.getString(PREF_KEY_CUSTOM_NAME_FORMAT, null)
            ?.convertToNameFormatTokens() ?: emptyList()
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_CUSTOM_NAME_FORMAT, value.serialize())
            }
        }

    override var settingRecordingFormat: RecordingFormat
        get() = sharedPreferences.getString(
            PREF_KEY_SETTING_RECORDING_FORMAT,
            RecordingFormat.M4a.value
        )?.convertToRecordingFormat() ?: RecordingFormat.M4a
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_SETTING_RECORDING_FORMAT, value.value)
            }
        }

    override var settingSampleRate: SampleRate
        get() = sharedPreferences.getInt(
            PREF_KEY_SETTING_SAMPLE_RATE,
            DefaultValues.DefaultSampleRate.value
        ).convertToSampleRate() ?: DefaultValues.DefaultSampleRate
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_SETTING_SAMPLE_RATE, value.value)
            }
        }

    override var settingBitrate: BitRate
        get() = sharedPreferences.getInt(
            PREF_KEY_SETTING_BITRATE,
            DefaultValues.DefaultBitRate.value
        ).convertToBitRate() ?: DefaultValues.DefaultBitRate
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_SETTING_BITRATE, value.value)
            }
        }

    override var settingChannelCount: ChannelCount
        get() = sharedPreferences.getInt(
            PREF_KEY_SETTING_CHANNEL_COUNT,
            DefaultValues.DefaultChannelCount.value
        ).convertToChannelCount() ?: DefaultValues.DefaultChannelCount
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_SETTING_CHANNEL_COUNT, value.value)
            }
        }

    override var settingAudioSource: AudioSource
        get() = sharedPreferences.getInt(
            PREF_KEY_SETTING_AUDIO_SOURCE,
            DefaultValues.DefaultAudioSource.value
        ).let { AudioSource.fromValue(it) }
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_SETTING_AUDIO_SOURCE, value.value)
            }
        }

    override var maxRecordingDurationMills: Int
        get() = sharedPreferences.getInt(
            PREF_KEY_MAX_RECORDING_DURATION_MILLS,
            AppConstantsV2.DEFAULT_MAX_RECORDING_DURATION_MS
        )
        set(value) {
            sharedPreferences.edit {
                putInt(PREF_KEY_MAX_RECORDING_DURATION_MILLS, value)
            }
        }

    override var recordAuthorName: String
        get() = sharedPreferences.getString(
            PREF_KEY_RECORD_AUTHOR_NAME,
            DefaultValues.DEFAULT_RECORD_AUTHOR_NAME
        ) ?: DefaultValues.DEFAULT_RECORD_AUTHOR_NAME
        set(value) {
            sharedPreferences.edit {
                putString(PREF_KEY_RECORD_AUTHOR_NAME, value)
            }
        }

    override fun resetRecordingSettings() {
        sharedPreferences.edit {
            putString(
                PREF_KEY_SETTING_RECORDING_FORMAT,
                DefaultValues.DefaultRecordingFormat.value
            )
            putInt(
                PREF_KEY_SETTING_SAMPLE_RATE,
                DefaultValues.DefaultSampleRate.value
            )
            putInt(
                PREF_KEY_SETTING_BITRATE,
                DefaultValues.DefaultBitRate.value
            )
            putInt(
                PREF_KEY_SETTING_CHANNEL_COUNT,
                DefaultValues.DefaultChannelCount.value
            )
        }
    }

    override fun fullPreferenceReset() {
        sharedPreferences.edit {
            clear()
        }
    }

    companion object {
        private const val PREF_KEY_ASK_TO_RENAME_AFTER_RECORDING_STOPPED =
            "ask_to_rename_after_recording_stopped"
        private const val PREF_KEY_RECORDED_RECORD_ID = "recorded_record_id"
        private const val PREF_KEY_RECORDED_RECORD_PART_COUNTER = "recorded_record_part_counter"
        private const val PREF_KEY_RECORDED_RECORD_BASE_NAME = "recorded_record_base_name"
        private const val PREF_KEY_LAST_LOST_RECORDS_CHECK_TIME = "pref_key_last_lost_records_check_time"
        private const val PREF_KEY_RECORDS_SORT_ORDER = "pref_records_sort_order"
        private const val PREF_KEY_IS_DYNAMIC_THEME = "pref_is_dynamic_theme"
        private const val PREF_KEY_IS_DARK_THEME = "pref_is_dark_theme"
        private const val PREF_KEY_MAX_RECORDING_DURATION_MILLS = "pref_key_max_recording_duration_mills"
        private const val PREF_KEY_SETTING_AUDIO_SOURCE = "pref_key_setting_audio_source"
        private const val PREF_KEY_RECORD_AUTHOR_NAME = "pref_key_record_author_name"
        private const val PREF_KEY_SAVE_DESCRIPTION_TO_FILE = "pref_key_save_description_to_file"
        private const val PREF_KEY_IS_LOCAL_STORAGE_INFO_SHOWN = "pref_key_is_local_storage_info_shown"
        private const val PREF_KEY_CUSTOM_NAME_FORMAT = "pref_key_custom_name_format"
        private const val PREF_KEY_ALWAYS_USE_BLUETOOTH_MIC = "pref_key_always_use_bluetooth_mic"
        private const val PREF_KEY_STORAGE_LOCATION = "pref_key_storage_location"
        private const val PREF_KEY_IS_STORAGE_LOCATION_CHOSEN = "pref_key_is_storage_location_chosen"
        private const val PREF_KEY_IS_SHARED_STORAGE_PERMISSION_REQUESTED =
            "pref_key_is_shared_storage_permission_requested"
        private const val PREF_KEY_IS_SHARED_AUDIO_READ_PERMISSION_REQUESTED =
            "pref_key_is_shared_audio_read_permission_requested"
        private const val PREF_KEY_CUSTOM_STORAGE_FOLDER_URI = "pref_key_custom_storage_folder_uri"

        /**
         * The version code of the app that marked the move done while leaving records behind;
         * absent when none were left. See [PrefsV2.isRecordsStorageMigrated].
         */
        private const val PREF_KEY_RECORDS_LEFT_BEHIND_IN_VERSION = "pref_key_records_left_behind_in_version"
    }
}
