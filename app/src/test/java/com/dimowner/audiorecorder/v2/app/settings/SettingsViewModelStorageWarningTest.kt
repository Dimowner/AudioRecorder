package com.dimowner.audiorecorder.v2.app.settings

import android.Manifest
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatus
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.audio.AudioRecorderDelegate
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The storage location warnings in Settings. The shared Recordings folder can be in use in name
 * only, recordings kept in the app folder meanwhile, and Settings said nothing about it (OBS-H).
 * Neither that warning nor the picked folder's was re-checked when the screen came back from
 * system settings (OBS-B). API 29: the last level where the shared folder needs a permission.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [29])
class SettingsViewModelStorageWarningTest {

    private lateinit var prefs: PrefsV2
    private lateinit var fileDataSource: FileDataSource
    private lateinit var recordDocuments: RecordDocuments
    private lateinit var context: Context

    private val folderUri = "content://com.android.externalstorage.documents/tree/primary%3ARecordings"

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        fileDataSource = mockk(relaxed = true)
        recordDocuments = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
        every { prefs.settingRecordingFormat } returns RecordingFormat.M4a
        every { prefs.settingAudioSource } returns AudioSource.MIC
        every { prefs.settingSampleRate } returns SampleRate.SR44100
        every { prefs.settingBitrate } returns BitRate.BR128
        every { prefs.settingChannelCount } returns ChannelCount.Stereo
        every { prefs.customStorageFolderUri } returns null
    }

    private fun createViewModel(location: StorageLocation): SettingsViewModel {
        every { prefs.storageLocation } returns location
        return SettingsViewModel(
            prefs = prefs,
            recordsDataSource = mockk<RecordsDataSource>(relaxed = true),
            fileDataSource = fileDataSource,
            recordDocuments = recordDocuments,
            audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
            audioRecorderDelegate = mockk<AudioRecorderDelegate>(relaxed = true),
            analyticsTracker = mockk(relaxed = true),
            storageMoveStatusSource = mockk(relaxed = true) { every { current() } returns StorageMoveStatus.Ok },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            context = context,
        )
    }

    private fun SettingsViewModel.resume() = onAction(SettingsScreenAction.RefreshStorageLocationState)

    private fun grantStoragePermission() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    @Test
    fun `a shared folder in fallback for want of the permission asks for it`() {
        every { fileDataSource.isUsingFallbackDirectory() } returns true
        val viewModel = createViewModel(StorageLocation.PublicRecordings)

        viewModel.resume()

        assertEquals(SharedFolderProblem.PermissionNeeded, viewModel.state.value.sharedFolderProblem)
    }

    @Test
    fun `a shared folder in fallback with the permission granted is reported as unavailable`() {
        grantStoragePermission()
        every { fileDataSource.isUsingFallbackDirectory() } returns true
        val viewModel = createViewModel(StorageLocation.PublicRecordings)

        viewModel.resume()

        assertEquals(SharedFolderProblem.Unavailable, viewModel.state.value.sharedFolderProblem)
    }

    @Test
    fun `the cached fallback is resolved again on resume, so a folder that works again clears the warning`() {
        // First resume: in fallback, and still in fallback once resolved again. Second resume, back
        // from granting the permission in system settings: resolved again, the folder works.
        every { fileDataSource.isUsingFallbackDirectory() } returnsMany listOf(true, true, true, false)
        val viewModel = createViewModel(StorageLocation.PublicRecordings)

        viewModel.resume()
        assertEquals(SharedFolderProblem.PermissionNeeded, viewModel.state.value.sharedFolderProblem)

        grantStoragePermission()
        viewModel.resume()

        assertNull(viewModel.state.value.sharedFolderProblem)
        verify(exactly = 2) { fileDataSource.invalidateRecordingDir() }
    }

    @Test
    fun `a working shared folder shows no warning and is not resolved again`() {
        every { fileDataSource.isUsingFallbackDirectory() } returns false
        val viewModel = createViewModel(StorageLocation.PublicRecordings)

        viewModel.resume()

        assertNull(viewModel.state.value.sharedFolderProblem)
        // Resolving writes a probe file: not on every visit to Settings.
        verify(exactly = 0) { fileDataSource.invalidateRecordingDir() }
    }

    @Test
    fun `the shared folder is not looked at while another location is selected`() {
        val viewModel = createViewModel(StorageLocation.Private)

        viewModel.resume()

        assertNull(viewModel.state.value.sharedFolderProblem)
        verify(exactly = 0) { fileDataSource.isUsingFallbackDirectory() }
    }

    @Test
    fun `the picked folder warning follows access lost and regained across resumes`() {
        every { prefs.customStorageFolderUri } returns folderUri
        every { recordDocuments.isWritable(folderUri) } returnsMany listOf(true, false, true)
        val viewModel = createViewModel(StorageLocation.CustomFolder)

        viewModel.resume()
        assertTrue(viewModel.state.value.isCustomFolderReachable)

        viewModel.resume()
        assertFalse(viewModel.state.value.isCustomFolderReachable)

        viewModel.resume()
        assertTrue(viewModel.state.value.isCustomFolderReachable)
        assertNull(viewModel.state.value.sharedFolderProblem)
    }

    @Test
    fun `switching to the shared folder while it cannot be used shows the warning at once`() {
        every { fileDataSource.isUsingFallbackDirectory() } returns true
        val viewModel = createViewModel(StorageLocation.Private)
        var location = StorageLocation.Private
        every { prefs.storageLocation } answers { location }
        every { prefs.changeStorageLocation(any(), any()) } answers { location = firstArg() }

        viewModel.setStorageLocation(StorageLocation.PublicRecordings)

        assertEquals(StorageLocation.PublicRecordings, viewModel.state.value.storageLocation)
        assertEquals(SharedFolderProblem.PermissionNeeded, viewModel.state.value.sharedFolderProblem)
    }
}
