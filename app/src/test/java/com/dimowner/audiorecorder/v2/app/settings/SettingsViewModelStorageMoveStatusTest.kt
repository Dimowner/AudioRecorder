package com.dimowner.audiorecorder.v2.app.settings

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.audio.AudioRecorderDelegate
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.migration.FileMoveFailureLedger
import com.dimowner.audiorecorder.v2.data.migration.MoveFailureLedger
import com.dimowner.audiorecorder.v2.data.migration.MoveStage
import com.dimowner.audiorecorder.v2.data.migration.PARK_AFTER_FAILED_RUNS
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationService
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatus
import com.dimowner.audiorecorder.v2.data.migration.StorageMoveStatusSource
import com.dimowner.audiorecorder.v2.data.migration.moveDestinationKey
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Recordings the storage move left where they were, for failing in several runs: Settings says
 * how many, and "Try again" tries them once more.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [30])
class SettingsViewModelStorageMoveStatusTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var prefs: PrefsV2
    private lateinit var ledger: MoveFailureLedger
    private lateinit var context: Context
    private var location = StorageLocation.PublicRecordings

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
        ledger = FileMoveFailureLedger(File(tempFolder.root, "move-failures"), versionCode = 954)
        every { prefs.settingRecordingFormat } returns RecordingFormat.M4a
        every { prefs.settingAudioSource } returns AudioSource.MIC
        every { prefs.settingSampleRate } returns SampleRate.SR44100
        every { prefs.settingBitrate } returns BitRate.BR128
        every { prefs.settingChannelCount } returns ChannelCount.Stereo
        every { prefs.customStorageFolderUri } returns null
        every { prefs.storageLocation } answers { location }
        every { prefs.changeStorageLocation(any(), any()) } answers { location = firstArg() }
    }

    private fun createViewModel(): SettingsViewModel {
        val recordDao = mockk<RecordDao> {
            every { getExistingRecordIds(any()) } answers { firstArg() }
        }
        val fileDataSource = mockk<FileDataSource>(relaxed = true) {
            every { isUsingFallbackDirectory() } returns false
        }
        return SettingsViewModel(
            prefs = prefs,
            recordsDataSource = mockk<RecordsDataSource>(relaxed = true),
            fileDataSource = fileDataSource,
            recordDocuments = mockk<RecordDocuments>(relaxed = true),
            audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
            audioRecorderDelegate = mockk<AudioRecorderDelegate>(relaxed = true),
            analyticsTracker = mockk(relaxed = true),
            storageMoveStatusSource = StorageMoveStatusSource(ledger, recordDao, prefs),
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            context = context,
        )
    }

    private fun SettingsViewModel.resume() = onAction(SettingsScreenAction.RefreshStorageLocationState)

    private fun parkInSharedFolder(vararg ids: Long) {
        ledger.beginRun(moveDestinationKey(StorageLocation.PublicRecordings, null))
        ids.forEach { id ->
            repeat(PARK_AFTER_FAILED_RUNS) { run ->
                ledger.recordFailure(id, MoveStage.CREATE, "IOException: Operation not permitted", "run-$run")
            }
        }
    }

    private fun startedServices(): List<Intent> {
        val app = shadowOf(context as Application)
        return generateSequence { app.nextStartedService }.toList()
    }

    @Test
    fun `nothing is said while every recording moved`() {
        val viewModel = createViewModel()

        viewModel.resume()

        assertEquals(StorageMoveStatus.Ok, viewModel.state.value.storageMoveStatus)
    }

    @Test
    fun `the recordings left behind are counted`() {
        parkInSharedFolder(3L, 4L)
        val viewModel = createViewModel()

        viewModel.resume()

        assertEquals(StorageMoveStatus.RecordsLeftBehind(2), viewModel.state.value.storageMoveStatus)
    }

    @Test
    fun `try again forgets them, schedules the move and starts it`() {
        parkInSharedFolder(3L)
        val viewModel = createViewModel()
        viewModel.resume()
        startedServices()

        viewModel.onAction(SettingsScreenAction.RetryStorageMove)

        assertFalse(ledger.isParked(3L))
        verify { prefs.requestRecordsStorageMoveRetry() }
        assertTrue(
            startedServices().any { it.component?.className == RecordsStorageMigrationService::class.java.name },
        )
        assertEquals(StorageMoveStatus.Ok, viewModel.state.value.storageMoveStatus)
    }

    @Test
    fun `another location is not held back by what the old one left behind`() {
        parkInSharedFolder(3L)
        val viewModel = createViewModel()
        viewModel.resume()

        viewModel.setStorageLocation(StorageLocation.Private)

        assertEquals(StorageMoveStatus.Ok, viewModel.state.value.storageMoveStatus)
    }
}
