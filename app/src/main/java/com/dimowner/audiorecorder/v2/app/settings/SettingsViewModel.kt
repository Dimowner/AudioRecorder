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

import android.content.Context
import android.net.Uri
import android.os.Parcelable
import android.widget.Toast
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.AndroidUtils
import com.dimowner.audiorecorder.v2.DefaultValues
import com.dimowner.audiorecorder.v2.app.formatBitRate
import com.dimowner.audiorecorder.v2.app.formatChannelCount
import com.dimowner.audiorecorder.v2.app.formatRecordingFormat
import com.dimowner.audiorecorder.v2.app.formatSampleRate
import com.dimowner.audiorecorder.v2.app.recordingSettingsCombinedText
import com.dimowner.audiorecorder.v2.audio.AudioRecorderDelegate
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationService
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatusSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.isSystemAudioCaptureSupported
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.di.qualifiers.MainDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
internal class SettingsViewModel @Inject constructor(
    private val prefs: PrefsV2,
    private val recordsDataSource: RecordsDataSource,
    private val fileDataSource: FileDataSource,
    private val recordDocuments: RecordDocuments,
    private val audioPlayer: PlayerContractNew.Player,
    private val audioRecorderDelegate: AudioRecorderDelegate,
    private val analyticsTracker: AnalyticsTracker,
    private val storageMoveStatusSource: StorageMoveStatusSource,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    private val decimalFormat: DecimalFormat

    private val selectedFormat = prefs.settingRecordingFormat
    private val selectedSampleRate = prefs.settingSampleRate
    private val selectedBitRate = prefs.settingBitrate
    private val selectedChannelCount = prefs.settingChannelCount

    private val formatsStrings = context.resources.getStringArray(R.array.formats2)
    private val sampleRateStrings = context.resources.getStringArray(R.array.sample_rates2)
    private val bitRateStrings = context.resources.getStringArray(R.array.bit_rates2)
    private val channelCountsStrings = context.resources.getStringArray(R.array.channels)

    init {
        val formatSymbols = DecimalFormatSymbols(Locale.getDefault())
        formatSymbols.decimalSeparator = '.'
        decimalFormat = DecimalFormat("#.#", formatSymbols)
    }

    private val _state: MutableState<SettingsState> = mutableStateOf(createDefaultState(context))

    val state: State<SettingsState> = _state

    private fun createDefaultState(context: Context): SettingsState {
        return SettingsState(
            isDynamicColors = prefs.isDynamicTheme,
            isDarkTheme = prefs.isDarkTheme,
            isAppV2 = prefs.isAppV2,
            isKeepScreenOn = prefs.isKeepScreenOn,
            isShowRenameDialog = prefs.askToRenameAfterRecordingStopped,
            isRecordingSettingEditable = true,
            selectedNameFormat = prefs.settingNamingFormat.toNameFormatItem(prefs.customNameFormat),
            nameFormats = makeNameFormats(prefs.customNameFormat),
            recordingSettings = RecordingFormat.entries.toList().mapIndexed { index, format ->
                RecordingSetting(
                    recordingFormat = ChipItem(
                        id = index,
                        value = format,
                        name = formatsStrings[index],
                        isSelected = format == selectedFormat
                    ),
                    sampleRates = getSampleRates(
                        selectedFormat,
                        selectedSampleRate,
                        sampleRateStrings
                    ),
                    bitRates = getBitRates(
                        selectedFormat,
                        selectedBitRate,
                        bitRateStrings
                    ),
                    channelCounts = getChannelCounts(
                        selectedFormat,
                        selectedChannelCount,
                        channelCountsStrings
                    ),
                )
            },
            sizePerMin = decimalFormat.format(
                sizeMbPerMin(
                    selectedFormat,
                    selectedSampleRate,
                    selectedBitRate,
                    selectedChannelCount
                )
            ),
            recordingSettingsText = recordingSettingsCombinedText(
                selectedFormat,
                formatRecordingFormat(formatsStrings, selectedFormat),
                formatSampleRate(sampleRateStrings, selectedSampleRate),
                formatBitRate(bitRateStrings, selectedBitRate),
                formatChannelCount(channelCountsStrings, selectedChannelCount),
            ),
            totalRecordCount = 0,
            totalRecordDuration = 0,
            availableSpaceMills = 0,
            availableSpaceBytes = 0,
            appName = context.getString(R.string.app_name),
            appVersion = context.getString(R.string.version, AndroidUtils.getAppVersion(context)),
            maxRecordingDurationMinutes = prefs.maxRecordingDurationMills / 60000,
            storageLocation = prefs.storageLocation,
            recordAuthorName = prefs.recordAuthorName,
            isLegacyAppUser = prefs.isLegacyAppUser,
            selectedAudioSource = prefs.settingAudioSource,
            audioSourceOptions = supportedAudioSources(),
        )
    }

    fun initSettings() {
        viewModelScope.launch(ioDispatcher) {
            val recordsCount = recordsDataSource.getRecordsCount()
            val recordsDuration = recordsDataSource.getRecordTotalDuration()
            val rawAvailableSpaceBytes = fileDataSource.getAvailableSpace()
            val settings = _state.value.recordingSettings.firstOrNull { it.recordingFormat.isSelected }
            val availableTimeMills = spaceToRecordingTimeMills(
                rawAvailableSpaceBytes,
                settings?.recordingFormat?.value,
                settings?.sampleRates?.firstOrNull { it.isSelected }?.value,
                settings?.bitRates?.firstOrNull { it.isSelected }?.value,
                settings?.channelCounts?.firstOrNull { it.isSelected }?.value,
            )
            withContext(mainDispatcher) {
                _state.value = _state.value.copy(
                    isRecordingSettingEditable = !audioRecorderDelegate.provideAudioRecorder().isRecording,
                    totalRecordCount = recordsCount,
                    totalRecordDuration = recordsDuration,
                    availableSpaceMills = availableTimeMills,
                    availableSpaceBytes = rawAvailableSpaceBytes,
                    // Load the selected audio source from preferences
                    selectedAudioSource = prefs.settingAudioSource,
                    audioSourceOptions = supportedAudioSources(),
                )
            }
            // The storage location warnings are refreshed by RefreshStorageLocationState, which
            // the screen sends on every resume, its first one included.
        }
    }

    fun setAudioSource(audioSource: AudioSource) {
        if (audioSource !in supportedAudioSources()) return
        _state.value = _state.value.copy(selectedAudioSource = audioSource)
        prefs.settingAudioSource = audioSource
        validateFormatForAudioSource(audioSource)
    }

    /**
     * System audio is captured with `AudioRecord`, and 3GP is the one format recorded through
     * `MediaRecorder` only, so the pair cannot be honoured. Switching the source moves the format
     * to the default rather than refusing the switch, because the source is what the user just
     * asked for.
     */
    private fun validateFormatForAudioSource(audioSource: AudioSource) {
        if (audioSource.isSystemAudio && prefs.settingRecordingFormat == RecordingFormat.ThreeGp) {
            selectRecordingFormat(DefaultValues.DefaultRecordingFormat)
        }
    }

    /**
     * The audio sources offered on this device. System audio needs Android 10 and the feature
     * flag; the microphone sources are always available.
     */
    private fun supportedAudioSources(): List<AudioSource> =
        AudioSource.entries.filter { !it.isSystemAudio || isSystemAudioCaptureSupported() }

    fun executeFirstRun() {
        if (prefs.isFirstRun) {
            // Settles the default location before isFirstRun stops vouching for it, so a fresh
            // install is never mistaken for an updated one that still has to be asked.
            prefs.confirmStorageLocation(prefs.storageLocation)
            prefs.confirmFirstRunExecuted()
        }
    }

    fun handleUseAppV2(value: Boolean) {
        if (prefs.isAppV2 != value) {
            prefs.isAppV2 = value
            if (value) {
                analyticsTracker.trackSwitchToAppV2()
            } else {
                analyticsTracker.trackSwitchToLegacyApp()
            }
        }
        audioPlayer.stop()
    }

    fun setDarkTheme(value: Boolean) {
        if (prefs.isDarkTheme != value) {
            prefs.isDarkTheme = value
            _state.value = _state.value.copy(isDarkTheme = value)
        }
    }

    fun setDynamicTheme(value: Boolean) {
        if (prefs.isDynamicTheme != value) {
            prefs.isDynamicTheme = value
            _state.value = _state.value.copy(isDynamicColors = value)
        }
    }

    fun setKeepScreenOn(value: Boolean) {
        prefs.isKeepScreenOn = value
        _state.value = _state.value.copy(isKeepScreenOn = value)
    }

    fun setShowRenamingDialog(value: Boolean) {
        prefs.askToRenameAfterRecordingStopped = value
        _state.value = _state.value.copy(isShowRenameDialog = value)
    }

    fun setNameFormat(value: NameFormatItem) {
        prefs.settingNamingFormat = value.nameFormat
        _state.value = _state.value.copy(selectedNameFormat = value)
    }

    /** Re-reads the name format from preferences, where the name format constructor stores it. */
    private fun refreshNameFormat() {
        val customTokens = prefs.customNameFormat
        _state.value = _state.value.copy(
            selectedNameFormat = prefs.settingNamingFormat.toNameFormatItem(customTokens),
            nameFormats = makeNameFormats(customTokens),
        )
    }

    fun resetRecordingSettings() {
        prefs.settingRecordingFormat = DefaultValues.DefaultRecordingFormat
        prefs.settingSampleRate = DefaultValues.DefaultSampleRate
        prefs.settingBitrate = DefaultValues.DefaultBitRate
        prefs.settingChannelCount = DefaultValues.DefaultChannelCount
        prefs.settingAudioSource = DefaultValues.DefaultAudioSource
        _state.value = _state.value.copy(
            recordingSettings = _state.value.recordingSettings.map { formatSetting ->
                RecordingSetting(
                    recordingFormat = formatSetting.recordingFormat.updateSelected(
                        DefaultValues.DefaultRecordingFormat
                    ),
                    sampleRates = getSampleRates(
                        DefaultValues.DefaultRecordingFormat,
                        DefaultValues.DefaultSampleRate,
                        sampleRateStrings
                    ),
                    bitRates = getBitRates(
                        DefaultValues.DefaultRecordingFormat,
                        DefaultValues.DefaultBitRate,
                        bitRateStrings
                    ),
                    channelCounts = getChannelCounts(
                        DefaultValues.DefaultRecordingFormat,
                        DefaultValues.DefaultChannelCount,
                        channelCountsStrings
                    ),
                )
            },
        ).recordingSettingsUpdated()
    }

    fun selectRecordingFormat(value: RecordingFormat) {
        prefs.settingRecordingFormat = value
        // The mirror of validateFormatForAudioSource(): 3GP has no AudioRecord-backed recorder,
        // so picking it gives up system audio capture.
        if (value == RecordingFormat.ThreeGp && prefs.settingAudioSource.isSystemAudio) {
            prefs.settingAudioSource = DefaultValues.DefaultAudioSource
            _state.value = _state.value.copy(
                selectedAudioSource = DefaultValues.DefaultAudioSource
            )
        }
        _state.value = _state.value.copy(
            recordingSettings = _state.value.recordingSettings.map { item ->
                item.copy(
                    recordingFormat = item.recordingFormat.updateSelected(value),
                    sampleRates = getSampleRates(
                        value,
                        prefs.settingSampleRate,
                        sampleRateStrings
                    ),
                    bitRates = getBitRates(
                        value,
                        prefs.settingBitrate,
                        bitRateStrings
                    ),
                    channelCounts = getChannelCounts(
                        value,
                        prefs.settingChannelCount,
                        channelCountsStrings
                    ),
                )
            }
        ).adjustSelectionToFormat(value)
        .recordingSettingsUpdated()
    }

    /**
     * Ensures the persisted sample rate, bitrate and channel count are all supported by the newly
     * selected [format]. Any unsupported selection is replaced with the format's default, the new
     * value is persisted, and the chips for that format are rebuilt so a valid chip stays selected.
     */
    private fun SettingsState.adjustSelectionToFormat(format: RecordingFormat): SettingsState {
        val config = format.config
        if (!config.isSampleRateSupported(prefs.settingSampleRate)) {
            prefs.settingSampleRate = format.defaultSampleRate()
        }
        if (!config.isChannelCountSupported(prefs.settingChannelCount)) {
            prefs.settingChannelCount = format.defaultChannelCount()
        }
        if (config.hasBitrate && !config.isBitRateSupported(prefs.settingBitrate)) {
            prefs.settingBitrate = DefaultValues.DefaultBitRate
        }
        return this.copy(
            recordingSettings = recordingSettings.map { recordingSetting ->
                if (recordingSetting.recordingFormat.value == format) {
                    recordingSetting.copy(
                        sampleRates = getSampleRates(format, prefs.settingSampleRate, sampleRateStrings),
                        bitRates = getBitRates(format, prefs.settingBitrate, bitRateStrings),
                        channelCounts = getChannelCounts(format, prefs.settingChannelCount, channelCountsStrings),
                    )
                } else {
                    recordingSetting
                }
            }
        )
    }

    fun selectSampleRate(value: SampleRate) {
        prefs.settingSampleRate = value
        _state.value = _state.value.copy(
            recordingSettings = _state.value.recordingSettings.map { formatSetting ->
                if (formatSetting.recordingFormat.isSelected) {
                    formatSetting.copy(
                        sampleRates = formatSetting.sampleRates.map { item ->
                            item.updateSelected(value)
                        }
                    )
                } else {
                    formatSetting
                }
            }
        ).recordingSettingsUpdated()
    }

    fun selectBitrate(value: BitRate) {
        prefs.settingBitrate = value
        _state.value = _state.value.copy(
            recordingSettings = _state.value.recordingSettings.map { formatSetting ->
                if (formatSetting.recordingFormat.isSelected) {
                    formatSetting.copy(
                        bitRates = formatSetting.bitRates.map { item ->
                            item.updateSelected(value)
                        }
                    )
                } else {
                    formatSetting
                }
            }
        ).recordingSettingsUpdated()
    }

    fun selectChannelCount(value: ChannelCount) {
        prefs.settingChannelCount = value
        _state.value = _state.value.copy(
            recordingSettings = _state.value.recordingSettings.map { formatSetting ->
                if (formatSetting.recordingFormat.isSelected) {
                    formatSetting.copy(
                        channelCounts = formatSetting.channelCounts.map { item ->
                            item.updateSelected(value)
                        }
                    )
                } else {
                    formatSetting
                }
            }
        ).recordingSettingsUpdated()
    }

    fun setMaxRecordingDuration(durationMinutes: Int) {
        if (durationMinutes > 0) {
            prefs.maxRecordingDurationMills = durationMinutes * 60 * 1000
            _state.value = _state.value.copy(maxRecordingDurationMinutes = durationMinutes)
        }
    }

    /**
     * Changes where recordings are kept and moves the existing ones to match.
     *
     * Clearing the migrated flag is what schedules the move; the service is started here rather
     * than waited on, and it re-runs on next launch if it cannot finish now. Changing it again
     * while a move is still running is safe: the service redirects that run, see
     * [RecordsStorageMigrationService].
     */
    fun setStorageLocation(location: StorageLocation) {
        // A picked folder needs the picker's answer; see setCustomStorageFolder().
        if (location == StorageLocation.CustomFolder) return
        if (prefs.storageLocation == location) return
        prefs.changeStorageLocation(location)
        fileDataSource.invalidateRecordingDir()
        _state.value = _state.value.copy(storageLocation = prefs.storageLocation)
        RecordsStorageMigrationService.startService(context)
        viewModelScope.launch(ioDispatcher) { refreshStorageLocationStateNow() }
    }

    /**
     * Switches to the folder the user just picked — or to another one, when the custom folder was
     * already in use. Takes the persisted grant first: without it the folder is unreachable after
     * the next restart, and recordings published there would vanish from the app.
     */
    fun setCustomStorageFolder(treeUri: Uri) {
        viewModelScope.launch(ioDispatcher) {
            val uri = treeUri.toString()
            val isLocal = recordDocuments.isLocalFolder(treeUri)
            val isUsable = isLocal && recordDocuments.takePersistableAccess(treeUri) &&
                recordDocuments.isWritable(uri)
            withContext(mainDispatcher) {
                if (!isUsable) {
                    val message = if (isLocal) {
                        R.string.storage_location_custom_pick_failed
                    } else {
                        R.string.storage_location_custom_pick_cloud
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    return@withContext
                }
                if (prefs.storageLocation == StorageLocation.CustomFolder && prefs.customStorageFolderUri == uri) {
                    return@withContext
                }
                prefs.changeStorageLocation(StorageLocation.CustomFolder, uri)
                fileDataSource.invalidateRecordingDir()
                _state.value = _state.value.copy(storageLocation = prefs.storageLocation)
                RecordsStorageMigrationService.startService(context)
            }
            refreshStorageLocationStateNow()
        }
    }

    /**
     * "Try again" under the storage location: the recordings the move left where they were, for
     * failing in several runs, are tried once more. Started like a change of location, since the
     * user asked for it.
     */
    fun retryStorageMove() {
        viewModelScope.launch(ioDispatcher) {
            storageMoveStatusSource.retry()
            withContext(mainDispatcher) {
                RecordsStorageMigrationService.startService(context)
            }
            refreshStorageLocationStateNow()
        }
    }

    /**
     * Re-reads what the storage location row warns about: whether the picked folder is still
     * reachable, whether the shared Recordings folder can be used or recordings are kept in the
     * app folder meanwhile, and whether the move left recordings behind. The first two change
     * outside the app — an SD card taken out, a grant or a permission given in system settings —
     * and the last while a move runs, so the screen asks again on every resume.
     */
    fun refreshStorageLocationState() {
        viewModelScope.launch(ioDispatcher) { refreshStorageLocationStateNow() }
    }

    /** Provider calls and, for the shared folder, a probe file: IO. */
    private suspend fun refreshStorageLocationStateNow() {
        val uri = prefs.customStorageFolderUri
        val label = uri?.let { recordDocuments.folderLabel(it) }
        val isReachable = prefs.storageLocation != StorageLocation.CustomFolder ||
            (uri != null && recordDocuments.isWritable(uri))
        val sharedFolderProblem = findSharedFolderProblem()
        val storageMoveStatus = storageMoveStatusSource.current()
        withContext(mainDispatcher) {
            _state.value = _state.value.copy(
                customFolderUri = uri,
                customFolderLabel = label,
                isCustomFolderReachable = isReachable,
                sharedFolderProblem = sharedFolderProblem,
                storageMoveStatus = storageMoveStatus,
            )
        }
    }

    /**
     * Why the shared folder is not in use while it is the chosen location, see
     * [FileDataSource.isUsingFallbackDirectory]. The fallback is cached, so it is resolved again
     * first, as HomeActivity does on resume: a permission just granted or space just freed has to
     * clear the warning. A working folder is not resolved again, since resolving writes a probe.
     */
    private fun findSharedFolderProblem(): SharedFolderProblem? {
        if (prefs.storageLocation != StorageLocation.PublicRecordings) return null
        if (fileDataSource.isUsingFallbackDirectory()) fileDataSource.invalidateRecordingDir()
        return when {
            !fileDataSource.isUsingFallbackDirectory() -> null
            !hasSharedStorageWritePermission(context) -> SharedFolderProblem.PermissionNeeded
            else -> SharedFolderProblem.Unavailable
        }
    }

    fun setRecordAuthorName(name: String) {
        val trimmed = name.trim()
        prefs.recordAuthorName = trimmed
        _state.value = _state.value.copy(recordAuthorName = trimmed)
    }

    fun onAction(action: SettingsScreenAction) {
        when (action) {
            SettingsScreenAction.InitSettingsScreen -> initSettings()
            SettingsScreenAction.RefreshStorageLocationState -> refreshStorageLocationState()
            is SettingsScreenAction.SetDynamicTheme -> setDynamicTheme(action.value)
            is SettingsScreenAction.SetDarkTheme -> setDarkTheme(action.value)
            is SettingsScreenAction.SetKeepScreenOn -> setKeepScreenOn(action.value)
            is SettingsScreenAction.SetShowRenamingDialog -> setShowRenamingDialog(action.value)
            is SettingsScreenAction.SetNameFormat -> setNameFormat(action.value)
            SettingsScreenAction.RefreshNameFormat -> refreshNameFormat()
            SettingsScreenAction.ResetRecordingSettings -> resetRecordingSettings()
            is SettingsScreenAction.SelectRecordingFormat -> selectRecordingFormat(action.value)
            is SettingsScreenAction.SelectSampleRate -> selectSampleRate(action.value)
            is SettingsScreenAction.SelectBitrate -> selectBitrate(action.value)
            is SettingsScreenAction.SelectChannelCount -> selectChannelCount(action.value)
            is SettingsScreenAction.SetMaxRecordingDuration -> setMaxRecordingDuration(action.durationMinutes)
            is SettingsScreenAction.SetAudioSource -> setAudioSource(action.audioSource)
            is SettingsScreenAction.SetRecordAuthorName -> setRecordAuthorName(action.name)
            is SettingsScreenAction.SetStorageLocation -> setStorageLocation(action.value)
            is SettingsScreenAction.SetCustomStorageFolder -> setCustomStorageFolder(action.treeUri)
            SettingsScreenAction.RetryStorageMove -> retryStorageMove()
            SettingsScreenAction.ExecuteFirstRun -> executeFirstRun()
            is SettingsScreenAction.SetAppV2 -> handleUseAppV2(action.value)
            SettingsScreenAction.UnlockLegacyAppSwitch -> unlockLegacyAppSwitch()
        }
    }

    fun unlockLegacyAppSwitch() {
        if (!prefs.isLegacyAppUser) {
            prefs.isLegacyAppUser = true
            _state.value = _state.value.copy(isLegacyAppUser = true)
        }
    }

    private fun SettingsState.recordingSettingsUpdated(): SettingsState {
        val settings = this.recordingSettings.firstOrNull { it.recordingFormat.isSelected }
        return this.copy(
            sizePerMin = decimalFormat.format(
                sizeMbPerMin(
                    settings?.recordingFormat?.value,
                    settings?.sampleRates?.firstOrNull { it.isSelected }?.value,
                    settings?.bitRates?.firstOrNull { it.isSelected }?.value,
                    settings?.channelCounts?.firstOrNull { it.isSelected }?.value,
                )
            ),
            recordingSettingsText = recordingSettingsCombinedText(
                settings?.recordingFormat?.value,
                formatRecordingFormat(formatsStrings, settings?.recordingFormat?.value),
                formatSampleRate(sampleRateStrings, settings?.sampleRates?.firstOrNull { it.isSelected }?.value),
                formatBitRate(bitRateStrings, settings?.bitRates?.firstOrNull { it.isSelected }?.value),
                formatChannelCount(channelCountsStrings, settings?.channelCounts?.firstOrNull { it.isSelected }?.value),
            ),
            availableSpaceMills = spaceToRecordingTimeMills(
                this.availableSpaceBytes,
                settings?.recordingFormat?.value,
                settings?.sampleRates?.firstOrNull { it.isSelected }?.value,
                settings?.bitRates?.firstOrNull { it.isSelected }?.value,
                settings?.channelCounts?.firstOrNull { it.isSelected }?.value,
            ),
            availableSpaceBytes = this.availableSpaceBytes,
        )
    }

    private fun <T : Parcelable> ChipItem<T>.updateSelected(value: T): ChipItem<T> {
        return if (this.value == value) {
            this.copy(isSelected = true)
        } else {
            this.copy(isSelected = false)
        }
    }
}

internal sealed class SettingsScreenAction {
    data object InitSettingsScreen : SettingsScreenAction()

    /** The screen resumed; see [SettingsViewModel.refreshStorageLocationState]. */
    data object RefreshStorageLocationState : SettingsScreenAction()

    data class SetAppV2(val value: Boolean) : SettingsScreenAction()
    data class SetDynamicTheme(val value: Boolean) : SettingsScreenAction()
    data class SetDarkTheme(val value: Boolean) : SettingsScreenAction()
    data class SetKeepScreenOn(val value: Boolean) : SettingsScreenAction()
    data class SetShowRenamingDialog(val value: Boolean) : SettingsScreenAction()
    data class SetNameFormat(val value: NameFormatItem) : SettingsScreenAction()
    data object RefreshNameFormat : SettingsScreenAction()
    data object ResetRecordingSettings : SettingsScreenAction()
    data class SelectRecordingFormat(val value: RecordingFormat) : SettingsScreenAction()
    data class SelectSampleRate(val value: SampleRate) : SettingsScreenAction()
    data class SelectBitrate(val value: BitRate) : SettingsScreenAction()
    data class SelectChannelCount(val value: ChannelCount) : SettingsScreenAction()
    data class SetMaxRecordingDuration(val durationMinutes: Int) : SettingsScreenAction()
    data class SetAudioSource(val audioSource: AudioSource) : SettingsScreenAction()
    data class SetRecordAuthorName(val name: String) : SettingsScreenAction()
    /** Private or shared storage; a picked folder goes through [SetCustomStorageFolder]. */
    data class SetStorageLocation(val value: StorageLocation) : SettingsScreenAction()
    /** The folder picker returned [treeUri]. */
    data class SetCustomStorageFolder(val treeUri: Uri) : SettingsScreenAction()
    /** "Try again" for recordings the storage move left behind, see [SettingsViewModel.retryStorageMove]. */
    data object RetryStorageMove : SettingsScreenAction()
    data object ExecuteFirstRun : SettingsScreenAction()
    data object UnlockLegacyAppSwitch : SettingsScreenAction()
}
