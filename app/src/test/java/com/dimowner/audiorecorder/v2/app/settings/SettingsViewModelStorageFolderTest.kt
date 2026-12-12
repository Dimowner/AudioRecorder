package com.dimowner.audiorecorder.v2.app.settings

import android.content.Context
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatus
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Covers choosing a custom recordings folder in [SettingsViewModel]. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class SettingsViewModelStorageFolderTest {

    private lateinit var prefs: PrefsV2
    private lateinit var recordDocuments: RecordDocuments
    private lateinit var analyticsTracker: AnalyticsTracker
    private lateinit var context: Context

    private val folderUri: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ARecordings")

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        recordDocuments = mockk(relaxed = true)
        analyticsTracker = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
    }

    private fun createViewModel(): SettingsViewModel {
        every { prefs.settingRecordingFormat } returns RecordingFormat.M4a
        every { prefs.settingAudioSource } returns AudioSource.MIC
        every { prefs.settingSampleRate } returns SampleRate.SR44100
        every { prefs.settingBitrate } returns BitRate.BR128
        every { prefs.settingChannelCount } returns ChannelCount.Stereo
        every { prefs.storageLocation } returns StorageLocation.Private
        every { prefs.customStorageFolderUri } returns null
        every { recordDocuments.isLocalFolder(any()) } returns true
        every { recordDocuments.takePersistableAccess(any()) } returns true
        every { recordDocuments.isWritable(any()) } returns true
        return SettingsViewModel(
            prefs = prefs,
            recordsDataSource = mockk<RecordsDataSource>(relaxed = true),
            fileDataSource = mockk<FileDataSource>(relaxed = true),
            recordDocuments = recordDocuments,
            audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
            audioRecorderDelegate = mockk<AudioRecorderDelegate>(relaxed = true),
            analyticsTracker = analyticsTracker,
            storageMoveStatusSource = mockk(relaxed = true) { every { current() } returns StorageMoveStatus.Ok },
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            context = context,
        )
    }

    @Test
    fun `choosing a folder switches the storage location to it`() {
        val viewModel = createViewModel()

        viewModel.setCustomStorageFolder(folderUri)

        verify(exactly = 1) { recordDocuments.takePersistableAccess(folderUri) }
        verify(exactly = 1) {
            prefs.changeStorageLocation(StorageLocation.CustomFolder, folderUri.toString())
        }
    }
}
