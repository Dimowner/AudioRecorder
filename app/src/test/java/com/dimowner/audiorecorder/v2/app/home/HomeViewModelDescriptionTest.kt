package com.dimowner.audiorecorder.v2.app.home

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.AudioManagerHelper
import com.dimowner.audiorecorder.util.BluetoothMicState
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Saving the description of the record on Home. A description that could not be stored used to be
 * shown as saved.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class HomeViewModelDescriptionTest {

    private lateinit var prefs: PrefsV2
    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var fileDataSource: FileDataSource
    private lateinit var audioManagerHelper: AudioManagerHelper
    private lateinit var context: Context
    private val events = mutableListOf<HomeScreenEvent?>()
    private val collector = CoroutineScope(Dispatchers.Unconfined)

    private val record: Record = mockk(relaxed = true) {
        every { id } returns 14L
        every { name } returns "Meeting"
        every { path } returns PATH
        every { description } returns "old"
    }

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        recordsDataSource = mockk(relaxed = true)
        fileDataSource = mockk(relaxed = true)
        audioManagerHelper = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()

        every { audioManagerHelper.bluetoothMicState } returns MutableStateFlow(BluetoothMicState())
        every { prefs.recordedRecordId } returns -1L
        coEvery { recordsDataSource.getActiveRecord() } returns record
        every { fileDataSource.getRecordFileName(PATH) } returns "Meeting.m4a"
    }

    @After
    fun tearDown() {
        collector.cancel()
    }

    private fun createViewModel() = HomeViewModel(
        recordsDataSource = recordsDataSource,
        fileDataSource = fileDataSource,
        mediaStoreIndexer = mockk(relaxed = true),
        prefs = prefs,
        audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
        audioManagerHelper = audioManagerHelper,
        analyticsTracker = mockk<AnalyticsTracker>(relaxed = true),
        lostRecordsCheck = LostRecordsCheck(recordsDataSource, prefs),
        mainDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
        context = context,
    ).also { viewModel ->
        collector.launch { viewModel.event.collect { events += it } }
    }

    private fun storeReturns(success: Boolean) {
        coEvery { recordsDataSource.updateRecordDescription(14L, "new", false) } returns success
    }

    private fun idle() {
        // Events are emitted on the main thread.
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a description that could not be stored is reported and not shown as saved`() {
        storeReturns(false)
        val viewModel = createViewModel()
        viewModel.showDescriptionDialog()

        viewModel.saveActiveRecordDescription("new", writeToFile = false)
        idle()

        assertEquals(
            listOf(HomeScreenEvent.ShowErrorSnack(context.getString(R.string.msg_operation_failed_generic))),
            events,
        )
        assertEquals("old", viewModel.state.value.recordDescription)
        assertFalse(viewModel.state.value.showDescriptionDialog)
    }

    @Test
    fun `a stored description is shown without a message`() {
        storeReturns(true)
        val viewModel = createViewModel()
        viewModel.showDescriptionDialog()

        viewModel.saveActiveRecordDescription("new", writeToFile = false)
        idle()

        assertEquals(emptyList<HomeScreenEvent?>(), events)
        assertEquals("new", viewModel.state.value.recordDescription)
        assertFalse(viewModel.state.value.showDescriptionDialog)
    }

    @Test
    fun `a description that could not be stored after a recording is reported`() {
        storeReturns(false)
        val viewModel = createViewModel()

        viewModel.onAction(HomeScreenAction.UpdateActiveRecordNameAndDescription("Meeting", "new", false))
        idle()

        assertEquals(
            listOf(HomeScreenEvent.ShowErrorSnack(context.getString(R.string.msg_operation_failed_generic))),
            events,
        )
        assertEquals("old", viewModel.state.value.recordDescription)
    }

    private companion object {
        const val PATH = "/storage/emulated/0/Recordings/AudioRecorder/Meeting.m4a"
    }
}
