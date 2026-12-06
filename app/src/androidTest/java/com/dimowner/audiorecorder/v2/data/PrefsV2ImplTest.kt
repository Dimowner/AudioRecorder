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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import com.dimowner.audiorecorder.AppConstantsV2
import com.dimowner.audiorecorder.data.PrefsImpl
import com.dimowner.audiorecorder.v2.DefaultValues
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.NameFormat
import com.dimowner.audiorecorder.v2.data.model.NameFormatToken
import com.dimowner.audiorecorder.v2.data.model.NameFormatTokenType
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class PrefsV2ImplTest {

    private lateinit var prefs: PrefsV2Impl

    @Before
    fun createPrefs() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = PrefsV2Impl(context)
    }

    @After
    fun resetPrefs() {
        prefs.fullPreferenceReset()
    }

    @Test
    fun test_fullPreferenceReset() {
        val id = 101L

        prefs.confirmFirstRunExecuted()
        prefs.activeRecordId = id
        prefs.recordedRecordId = id
        prefs.recordedRecordPartCounter = 10
        prefs.recordedRecordBaseName = "Record-1"
        prefs.isDarkTheme = true
        prefs.isAppV2 = true
        prefs.settingSampleRate = SampleRate.SR16000
        prefs.settingNamingFormat = NameFormat.DateUs

        prefs.fullPreferenceReset()

        assertEquals(-1, prefs.activeRecordId)
        assertEquals(-1, prefs.recordedRecordId)
        assertEquals(0, prefs.recordedRecordPartCounter)
        assertNull( prefs.recordedRecordBaseName)
        assertEquals(DefaultValues.IS_DARK_THEME, prefs.isDarkTheme)
        assertEquals(DefaultValues.IS_APP_V2, prefs.isAppV2)
        assertEquals(DefaultValues.DefaultSampleRate, prefs.settingSampleRate)
        assertEquals(DefaultValues.DefaultNameFormat, prefs.settingNamingFormat)
    }

    @Test
    fun test_firstRun() {
        assertTrue(prefs.isFirstRun)

        prefs.confirmFirstRunExecuted()
        assertFalse(prefs.isFirstRun)
    }

    @Test
    fun test_askToRenameAfterRecordingStopped() {
        assertEquals(DefaultValues.IS_ASK_TO_RENAME, prefs.askToRenameAfterRecordingStopped)

        prefs.askToRenameAfterRecordingStopped = !DefaultValues.IS_ASK_TO_RENAME
        assertEquals(!DefaultValues.IS_ASK_TO_RENAME, prefs.askToRenameAfterRecordingStopped)
    }

    @Test
    fun test_activeRecordId() {
        assertEquals(-1, prefs.activeRecordId)

        prefs.activeRecordId = 303
        assertEquals(303L, prefs.activeRecordId)
    }

    @Test
    fun test_lastLostRecordsCheckTime_isZeroUntilACheckHasRun() {
        assertEquals(0L, prefs.lastLostRecordsCheckTime)

        prefs.lastLostRecordsCheckTime = 1_762_000_000_000L
        assertEquals(1_762_000_000_000L, prefs.lastLostRecordsCheckTime)
    }

    @Test
    fun test_lastLostRecordsCheckTime_isClearedByAFullReset() {
        prefs.lastLostRecordsCheckTime = 1_762_000_000_000L

        prefs.fullPreferenceReset()

        assertEquals(0L, prefs.lastLostRecordsCheckTime)
    }

    @Test
    fun test_recordedRecordId() {
        assertEquals(-1, prefs.recordedRecordId)

        prefs.recordedRecordId = 404
        assertEquals(404L, prefs.recordedRecordId)
    }

    @Test
    fun test_recordedRecordPartCounter() {
        assertEquals(0, prefs.recordedRecordPartCounter)

        prefs.recordedRecordPartCounter = 10
        assertEquals(10, prefs.recordedRecordPartCounter)
    }

    @Test
    fun test_recordedRecordBaseName() {
        assertNull(prefs.recordedRecordBaseName)

        val name = "Record-2"
        prefs.recordedRecordBaseName = name
        assertEquals(name, prefs.recordedRecordBaseName)
    }

    @Test
    fun test_recordCounter() {
        assertEquals(1, prefs.recordCounter)

        prefs.incrementRecordCounter()
        assertEquals(2, prefs.recordCounter)
    }

    @Test
    fun test_isKeepScreenOn() {
        assertEquals(DefaultValues.IS_KEEP_SCREEN_ON, prefs.isKeepScreenOn)

        prefs.isKeepScreenOn = !DefaultValues.IS_KEEP_SCREEN_ON
        assertEquals(!DefaultValues.IS_KEEP_SCREEN_ON, prefs.isKeepScreenOn)
    }

    @Test
    fun test_recordsSortOrder() {
        assertEquals(DefaultValues.DefaultSortOrder, prefs.recordsSortOrder)

        prefs.recordsSortOrder = SortOrder.NameDesc
        assertEquals(SortOrder.NameDesc, prefs.recordsSortOrder)
    }

    @Test
    fun test_isDynamicTheme() {
        assertEquals(DefaultValues.IS_DYNAMIC_THEME, prefs.isDynamicTheme)

        prefs.isDynamicTheme = !DefaultValues.IS_DYNAMIC_THEME
        assertEquals(!DefaultValues.IS_DYNAMIC_THEME, prefs.isDynamicTheme)
    }

    @Test
    fun test_isDarkTheme() {
        assertEquals(DefaultValues.IS_DARK_THEME, prefs.isDarkTheme)

        prefs.isDarkTheme = !DefaultValues.IS_DARK_THEME
        assertEquals(!DefaultValues.IS_DARK_THEME, prefs.isDarkTheme)
    }

    @Test
    fun test_isAppV2() {
        assertEquals(DefaultValues.IS_APP_V2, prefs.isAppV2)

        prefs.isAppV2 = !DefaultValues.IS_APP_V2
        assertEquals(!DefaultValues.IS_APP_V2, prefs.isAppV2)
    }

    @Test
    fun test_storageLocation() {
        // Shared storage is the default on purpose: recordings in the app folder are destroyed by
        // an uninstall or a "Clear data", which is what users were losing them to.
        assertEquals(DefaultValues.DefaultStorageLocation, prefs.storageLocation)
        assertTrue(prefs.storageLocation.isDurable)

        prefs.storageLocation = StorageLocation.Private
        assertEquals(StorageLocation.Private, prefs.storageLocation)
    }

    @Test
    fun test_storageLocation_updatedInstallStaysInAppFolderUntilChosen() {
        // An install from before the setting has every recording in the app folder.
        prefs.confirmFirstRunExecuted()

        assertEquals(StorageLocation.Private, prefs.storageLocation)
        assertFalse(prefs.isStorageLocationChosen)
    }

    @Test
    fun test_isStorageLocationChosen_setByChangeStorageLocation() {
        assertFalse(prefs.isStorageLocationChosen)

        prefs.changeStorageLocation(StorageLocation.PublicRecordings)

        assertTrue(prefs.isStorageLocationChosen)
    }

    @Test
    fun test_isSharedStoragePermissionRequested() {
        assertFalse(prefs.isSharedStoragePermissionRequested)

        prefs.isSharedStoragePermissionRequested = true

        assertTrue(PrefsV2Impl(ApplicationProvider.getApplicationContext()).isSharedStoragePermissionRequested)
    }

    @Test
    fun test_confirmStorageLocation_keepingAppFolderHasNothingToMove() {
        prefs.confirmFirstRunExecuted()

        prefs.confirmStorageLocation(StorageLocation.Private)

        assertEquals(StorageLocation.Private, prefs.storageLocation)
        assertTrue(prefs.isStorageLocationChosen)
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_confirmStorageLocation_choosingRecordingsFolderSchedulesTheMove() {
        prefs.confirmFirstRunExecuted()

        prefs.confirmStorageLocation(StorageLocation.PublicRecordings)

        assertEquals(StorageLocation.PublicRecordings, prefs.storageLocation)
        assertTrue(prefs.isStorageLocationChosen)
        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_confirmStorageLocation_choosingPickedFolderSchedulesTheMove() {
        prefs.confirmFirstRunExecuted()
        val folder = "content://com.android.externalstorage.documents/tree/primary%3ARecordings"

        prefs.confirmStorageLocation(StorageLocation.CustomFolder, folder)

        assertEquals(StorageLocation.CustomFolder, prefs.storageLocation)
        assertEquals(folder, prefs.customStorageFolderUri)
        assertTrue(prefs.isStorageLocationChosen)
        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_confirmStorageLocation_keepsAnUnfinishedMovePending() {
        // A move toward the app folder was scheduled and has not finished yet.
        prefs.changeStorageLocation(StorageLocation.Private)

        prefs.confirmStorageLocation(StorageLocation.Private)

        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_isDatabaseMigratedToRoom_readsTheLegacyFlag() {
        // Written only by the legacy prefs; both classes share one SharedPreferences file.
        val legacyPrefs = PrefsImpl.getInstance(ApplicationProvider.getApplicationContext())
        legacyPrefs.setDatabaseMigratedToRoom(false)
        assertFalse(prefs.isDatabaseMigratedToRoom)

        legacyPrefs.setDatabaseMigratedToRoom(true)
        assertTrue(prefs.isDatabaseMigratedToRoom)
    }

    @Test
    fun test_isRecordsStorageMigrated() {
        // Defaults to false so an existing install moves its recordings on the next launch.
        assertFalse(prefs.isRecordsStorageMigrated)

        prefs.isRecordsStorageMigrated = true
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_changeStorageLocation_schedulesTheMove() {
        prefs.isRecordsStorageMigrated = true

        prefs.changeStorageLocation(StorageLocation.Private)

        assertEquals(StorageLocation.Private, prefs.storageLocation)
        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_markRecordsStorageMigrated_refusesAfterTheLocationChanged() {
        // A run that moved records to shared storage finishes after the user switched back.
        prefs.changeStorageLocation(StorageLocation.PublicRecordings)
        prefs.changeStorageLocation(StorageLocation.Private)

        assertFalse(prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings))
        assertFalse(prefs.isRecordsStorageMigrated)

        assertTrue(prefs.markRecordsStorageMigrated(StorageLocation.Private))
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_markRecordsStorageMigrated_refusesAfterTheCustomFolderChanged() {
        // A run that moved records into one picked folder finishes after the user picked another.
        prefs.changeStorageLocation(StorageLocation.CustomFolder, "content://tree/first")
        prefs.changeStorageLocation(StorageLocation.CustomFolder, "content://tree/second")

        assertFalse(prefs.markRecordsStorageMigrated(StorageLocation.CustomFolder, "content://tree/first"))
        assertFalse(prefs.isRecordsStorageMigrated)

        assertTrue(prefs.markRecordsStorageMigrated(StorageLocation.CustomFolder, "content://tree/second"))
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun test_customStorageFolderUri_isKeptWhenSwitchingAway() {
        prefs.changeStorageLocation(StorageLocation.CustomFolder, "content://tree/picked")
        prefs.changeStorageLocation(StorageLocation.PublicRecordings)

        assertEquals(StorageLocation.PublicRecordings, prefs.storageLocation)
        assertEquals("content://tree/picked", prefs.customStorageFolderUri)
    }

    @Test
    fun test_settingNamingFormat() {
        assertEquals(DefaultValues.DefaultNameFormat, prefs.settingNamingFormat)

        prefs.settingNamingFormat = NameFormat.DateUs
        assertEquals(NameFormat.DateUs, prefs.settingNamingFormat)
    }

    // -------------------------------------------------------------------------
    // customNameFormat
    // -------------------------------------------------------------------------

    @Test
    fun test_customNameFormat_defaultIsEmptyList() {
        assertEquals(emptyList<NameFormatToken>(), prefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_roundTripsTokens() {
        val tokens = listOf(
            NameFormatToken(NameFormatTokenType.Text, "Meeting"),
            NameFormatToken(NameFormatTokenType.Divider, "_"),
            NameFormatToken(NameFormatTokenType.DayOfWeek),
            NameFormatToken(NameFormatTokenType.Divider, "-"),
            NameFormatToken(NameFormatTokenType.Counter),
        )

        prefs.customNameFormat = tokens

        assertEquals(tokens, prefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_roundTripsValueContainingSeparators() {
        // Token values are URL encoded internally, so raw separator/percent characters
        // must not corrupt the stored format.
        val tokens = listOf(
            NameFormatToken(NameFormatTokenType.Text, "a|b:c d%e+f"),
            NameFormatToken(NameFormatTokenType.Counter),
        )

        prefs.customNameFormat = tokens

        assertEquals(tokens, prefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_overwritesPreviousValue() {
        prefs.customNameFormat = listOf(NameFormatToken(NameFormatTokenType.Timestamp))

        val newTokens = listOf(
            NameFormatToken(NameFormatTokenType.Text, "Note"),
            NameFormatToken(NameFormatTokenType.Divider, "-"),
        )
        prefs.customNameFormat = newTokens

        assertEquals(newTokens, prefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_settingEmptyListClearsStoredValue() {
        prefs.customNameFormat = listOf(NameFormatToken(NameFormatTokenType.Counter))

        prefs.customNameFormat = emptyList()

        assertEquals(emptyList<NameFormatToken>(), prefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_persistsAcrossInstances() {
        val tokens = listOf(
            NameFormatToken(NameFormatTokenType.Year),
            NameFormatToken(NameFormatTokenType.Divider, "-"),
            NameFormatToken(NameFormatTokenType.Month),
        )
        prefs.customNameFormat = tokens

        val context: Context = ApplicationProvider.getApplicationContext()
        val reloadedPrefs = PrefsV2Impl(context)

        assertEquals(tokens, reloadedPrefs.customNameFormat)
    }

    @Test
    fun test_customNameFormat_resetsToEmptyOnFullReset() {
        prefs.customNameFormat = listOf(NameFormatToken(NameFormatTokenType.Counter))

        prefs.fullPreferenceReset()

        assertEquals(emptyList<NameFormatToken>(), prefs.customNameFormat)
    }

    @Test
    fun test_settingRecordingFormat() {
        assertEquals(DefaultValues.DefaultRecordingFormat, prefs.settingRecordingFormat)

        prefs.settingRecordingFormat = RecordingFormat.ThreeGp
        assertEquals(RecordingFormat.ThreeGp, prefs.settingRecordingFormat)
    }

    @Test
    fun test_settingSampleRate() {
        assertEquals(DefaultValues.DefaultSampleRate, prefs.settingSampleRate)

        prefs.settingSampleRate = SampleRate.SR32000
        assertEquals(SampleRate.SR32000, prefs.settingSampleRate)
    }

    @Test
    fun test_settingBitrate() {
        assertEquals(DefaultValues.DefaultBitRate, prefs.settingBitrate)

        prefs.settingBitrate = BitRate.BR256
        assertEquals(BitRate.BR256, prefs.settingBitrate)
    }

    @Test
    fun test_settingChannelCount() {
        assertEquals(DefaultValues.DefaultChannelCount, prefs.settingChannelCount)

        prefs.settingChannelCount = ChannelCount.Mono
        assertEquals(ChannelCount.Mono, prefs.settingChannelCount)
    }

    @Test
    fun test_resetRecordingSettings() {
        prefs.settingRecordingFormat = RecordingFormat.ThreeGp
        prefs.settingSampleRate = SampleRate.SR32000
        prefs.settingBitrate = BitRate.BR256
        prefs.settingChannelCount = ChannelCount.Mono

        prefs.resetRecordingSettings()

        assertEquals(DefaultValues.DefaultRecordingFormat, prefs.settingRecordingFormat)
        assertEquals(DefaultValues.DefaultSampleRate, prefs.settingSampleRate)
        assertEquals(DefaultValues.DefaultBitRate, prefs.settingBitrate)
        assertEquals(DefaultValues.DefaultChannelCount, prefs.settingChannelCount)
    }

    @Test
    fun test_settingAudioSource() {
        assertEquals(DefaultValues.DefaultAudioSource, prefs.settingAudioSource)

        prefs.settingAudioSource = AudioSource.MIC
        assertEquals(AudioSource.MIC, prefs.settingAudioSource)

        prefs.settingAudioSource = AudioSource.VOICE_COMMUNICATION
        assertEquals(AudioSource.VOICE_COMMUNICATION, prefs.settingAudioSource)
    }

    @Test
    fun test_maxRecordingDurationMills() {
        val defaultValue = AppConstantsV2.DEFAULT_MAX_RECORDING_DURATION_MS
        assertEquals(defaultValue, prefs.maxRecordingDurationMills)

        val customDuration = 180 * 60 * 1000 // 180 minutes in ms
        prefs.maxRecordingDurationMills = customDuration
        assertEquals(customDuration, prefs.maxRecordingDurationMills)
    }

    @Test
    fun test_recordAuthorName() {
        val defaultValue = DefaultValues.DEFAULT_RECORD_AUTHOR_NAME
        assertEquals(defaultValue, prefs.recordAuthorName)

        val newName = "NEW_TEST_NAME"
        prefs.recordAuthorName = newName
        assertEquals(newName, prefs.recordAuthorName)
    }

    // ── Legacy app user ────────────────────────────────────────────────────────

    @Test
    fun test_isLegacyAppUser_returnsFalseByDefault() {
        assertFalse(prefs.isLegacyAppUser)
    }

    @Test
    fun test_isLegacyAppUser_persistsTrue() {
        prefs.isLegacyAppUser = true
        assertTrue(prefs.isLegacyAppUser)
    }

    @Test
    fun test_isLegacyAppUser_persistsFalse() {
        prefs.isLegacyAppUser = true
        prefs.isLegacyAppUser = false
        assertFalse(prefs.isLegacyAppUser)
    }

    // -------------------------------------------------------------------------
    // saveDescriptionToFile
    // -------------------------------------------------------------------------

    @Test
    fun test_saveDescriptionToFile_default_value_is_true() {
        assertEquals(DefaultValues.IS_SAVE_DESCRIPTION_TO_FILE, prefs.saveDescriptionToFile)
        assertTrue(prefs.saveDescriptionToFile)
    }

    @Test
    fun test_saveDescriptionToFile_stores_false_correctly() {
        prefs.saveDescriptionToFile = false
        assertFalse(prefs.saveDescriptionToFile)
    }

    @Test
    fun test_saveDescriptionToFile_stores_true_correctly_after_being_set_to_false() {
        prefs.saveDescriptionToFile = false
        assertFalse(prefs.saveDescriptionToFile)
        prefs.saveDescriptionToFile = true
        assertTrue(prefs.saveDescriptionToFile)
    }

    // -------------------------------------------------------------------------
    // isLocalStorageInfoShown
    // -------------------------------------------------------------------------

    @Test
    fun test_isLocalStorageInfoShown_returnsFalseByDefault() {
        assertFalse(prefs.isLocalStorageInfoShown)
    }

    @Test
    fun test_isLocalStorageInfoShown_persistsTrue() {
        prefs.isLocalStorageInfoShown = true
        assertTrue(prefs.isLocalStorageInfoShown)
    }

    @Test
    fun test_isLocalStorageInfoShown_persistsFalse() {
        prefs.isLocalStorageInfoShown = true
        prefs.isLocalStorageInfoShown = false
        assertFalse(prefs.isLocalStorageInfoShown)
    }

    @Test
    fun test_isLocalStorageInfoShown_resetsToFalseOnFullReset() {
        prefs.isLocalStorageInfoShown = true

        prefs.fullPreferenceReset()

        assertFalse(prefs.isLocalStorageInfoShown)
    }

    // -------------------------------------------------------------------------
    // alwaysUseBluetoothMic
    // -------------------------------------------------------------------------

    @Test
    fun test_alwaysUseBluetoothMic_default_value_is_false() {
        assertEquals(DefaultValues.IS_ALWAYS_USE_BLUETOOTH_MIC, prefs.alwaysUseBluetoothMic)
        assertFalse(prefs.alwaysUseBluetoothMic)
    }

    @Test
    fun test_alwaysUseBluetoothMic_stores_true_correctly() {
        prefs.alwaysUseBluetoothMic = true
        assertTrue(prefs.alwaysUseBluetoothMic)
    }

    @Test
    fun test_alwaysUseBluetoothMic_stores_false_correctly_after_being_set_to_true() {
        prefs.alwaysUseBluetoothMic = true
        assertTrue(prefs.alwaysUseBluetoothMic)
        prefs.alwaysUseBluetoothMic = false
        assertFalse(prefs.alwaysUseBluetoothMic)
    }
}
