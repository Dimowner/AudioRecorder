package com.dimowner.audiorecorder.v2.app.home

import android.content.Context
import android.content.ServiceConnection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.app.DecodeService
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.AudioManagerHelper
import com.dimowner.audiorecorder.util.BluetoothMicState
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.audio.AudioRecordingService
import com.dimowner.audiorecorder.v2.audio.AudioRecordingServiceEvent
import com.dimowner.audiorecorder.v2.audio.RecordingServiceState
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Restoring a recording a crash interrupted. The crash leaves the recording's id in the
 * preferences as the one being recorded, and until something clears it the storage migration and
 * publishing keep deferring that file, as if it were still being written.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class HomeViewModelRestoreBrokenRecordTest {

    private lateinit var prefs: PrefsV2
    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var viewModel: HomeViewModel

    /** What [PrefsV2.recordedRecordId] holds. */
    private var storedRecordId = INTERRUPTED_ID

    /** What the stored id was when decoding of the restored file was requested; null if it was not. */
    private var idWhenDecodeRequested: Long? = null

    private val brokenRecord: Record = mockk(relaxed = true) {
        every { id } returns INTERRUPTED_ID
        every { name } returns "Recording-7"
        every { path } returns PATH
        every { format } returns "m4a"
        every { durationMills } returns 0L
    }

    private val restoredRecord: Record = mockk(relaxed = true) {
        every { id } returns INTERRUPTED_ID
        every { name } returns "Recording-7"
        every { path } returns PATH
        every { durationMills } returns 12_000L
    }

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        recordsDataSource = mockk(relaxed = true)
        val audioManagerHelper = mockk<AudioManagerHelper>(relaxed = true)
        every { audioManagerHelper.bluetoothMicState } returns MutableStateFlow(BluetoothMicState())
        every { prefs.recordedRecordId } answers { storedRecordId }
        every { prefs.recordedRecordId = any() } answers { storedRecordId = firstArg() }
        every { prefs.clearRecordedRecordIdIf(any()) } answers {
            (storedRecordId == firstArg<Long>()).also { if (it) storedRecordId = -1L }
        }

        coEvery { recordsDataSource.getBrokenRecords() } returns listOf(brokenRecord)
        coEvery { recordsDataSource.restoreBrokenRecord(INTERRUPTED_ID) } returns true
        coEvery { recordsDataSource.getRecord(INTERRUPTED_ID) } returns restoredRecord

        // Decoding is started through a static starter that reaches for Hilt, which this test has not.
        mockkObject(DecodeService.Companion)
        every { DecodeService.startNotificationV2(any(), any(), any(), any()) } answers {
            idWhenDecodeRequested = storedRecordId
        }

        viewModel = HomeViewModel(
            recordsDataSource = recordsDataSource,
            fileDataSource = mockk<FileDataSource>(relaxed = true),
            mediaStoreIndexer = mockk(relaxed = true),
            prefs = prefs,
            audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
            audioManagerHelper = audioManagerHelper,
            analyticsTracker = mockk<AnalyticsTracker>(relaxed = true),
            lostRecordsCheck = LostRecordsCheck(recordsDataSource, prefs),
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            context = ApplicationProvider.getApplicationContext(),
        )
    }

    @After
    fun tearDown() {
        unmockkObject(DecodeService.Companion)
    }

    /**
     * Connects an idle recording service, which is what makes the view model look for a recording
     * the app was killed in the middle of, and show the dialog for it.
     */
    private fun connectIdleRecordingService() {
        val service = mockk<AudioRecordingService>(relaxed = true)
        every { service.recordingState } returns MutableStateFlow(RecordingServiceState())
        every { service.event } returns MutableSharedFlow<AudioRecordingServiceEvent?>()
        val binder = mockk<AudioRecordingService.ServiceBinder>()
        every { binder.getService() } returns service

        val connection = HomeViewModel::class.java.getDeclaredField("recordingServiceConnection")
            .apply { isAccessible = true }
            .get(viewModel) as ServiceConnection
        connection.onServiceConnected(null, binder)
        assertTrue("the dialog for the interrupted recording is up", viewModel.state.value.showBrokenRecordDialog)
    }

    @Test
    fun `restoring forgets the interrupted recording once decoding holds its file`() {
        connectIdleRecordingService()

        viewModel.onAction(HomeScreenAction.RestoreBrokenRecord)

        assertEquals("cleared", -1L, storedRecordId)
        // Cleared before decoding was requested, the file would be up for a move in between.
        assertEquals(INTERRUPTED_ID, idWhenDecodeRequested)
    }

    @Test
    fun `restoring tells the user which recording was restored`() {
        val events = mutableListOf<HomeScreenEvent?>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { viewModel.event.collect { events += it } }
        connectIdleRecordingService()

        viewModel.onAction(HomeScreenAction.RestoreBrokenRecord)
        collector.cancel()

        val expected = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.msg_broken_record_restored, "Recording-7")
        assertEquals(listOf<HomeScreenEvent?>(HomeScreenEvent.ShowInfoSnack(expected)), events)
    }

    @Test
    fun `a recording started meanwhile keeps its own id`() {
        connectIdleRecordingService()
        storedRecordId = 9L

        viewModel.onAction(HomeScreenAction.RestoreBrokenRecord)

        // The restore did run, all the way to asking for the decode, with the new recording's id in place...
        coVerify(exactly = 1) { recordsDataSource.restoreBrokenRecord(INTERRUPTED_ID) }
        assertEquals(9L, idWhenDecodeRequested)
        // ...and it left that id alone.
        assertEquals(9L, storedRecordId)
    }

    @Test
    fun `a restore that failed keeps the id, so the recording is offered again`() {
        coEvery { recordsDataSource.restoreBrokenRecord(INTERRUPTED_ID) } returns false
        connectIdleRecordingService()

        viewModel.onAction(HomeScreenAction.RestoreBrokenRecord)

        // It was tried: an id that merely was never touched would look the same.
        coVerify(exactly = 1) { recordsDataSource.restoreBrokenRecord(INTERRUPTED_ID) }
        assertEquals(INTERRUPTED_ID, storedRecordId)
        assertEquals(null, idWhenDecodeRequested)
    }

    @Test
    fun `dismissing the dialog keeps the id, so the recording is offered again`() {
        connectIdleRecordingService()

        viewModel.onAction(HomeScreenAction.DismissBrokenRecordDialog)

        // The dialog is gone and nothing was restored: the id is what brings the dialog back.
        assertFalse(viewModel.state.value.showBrokenRecordDialog)
        coVerify(exactly = 0) { recordsDataSource.restoreBrokenRecord(any()) }
        assertEquals(INTERRUPTED_ID, storedRecordId)
    }

    private companion object {
        const val INTERRUPTED_ID = 7L
        const val PATH = "/storage/emulated/0/Music/AudioRecorder/Recording-7.m4a"
    }
}
