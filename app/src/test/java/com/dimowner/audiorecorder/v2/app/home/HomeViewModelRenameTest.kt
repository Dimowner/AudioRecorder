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
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Renaming the record on Home. The file is named without the characters shared storage refuses
 * (`recordFileBaseName`), so its name and the record's can differ; and a rename the storage
 * refused used to be reported as done.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class HomeViewModelRenameTest {

    private lateinit var prefs: PrefsV2
    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var fileDataSource: FileDataSource
    private lateinit var audioManagerHelper: AudioManagerHelper
    private lateinit var context: Context
    private val events = mutableListOf<HomeScreenEvent?>()
    private val collector = CoroutineScope(Dispatchers.Unconfined)

    /** Moved into shared storage under a safe name, shown under the one the user typed. */
    private val record: Record = mockk(relaxed = true) {
        every { id } returns 14L
        every { name } returns "Meeting 10:30?"
        every { path } returns PATH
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
        every { fileDataSource.getRecordFileName(PATH) } returns "Meeting 10_30_.m4a"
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

    private fun rename(viewModel: HomeViewModel, newName: String) {
        viewModel.renameActiveRecord(newName)
        // Events are emitted on the main thread.
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a rename the storage refused is reported as failed, not done`() {
        coEvery { recordsDataSource.renameRecord(record, "Other") } returns false
        val viewModel = createViewModel()

        rename(viewModel, "Other")

        assertEquals(
            listOf(HomeScreenEvent.ShowErrorSnack(context.getString(R.string.error_failed_to_rename))),
            events,
        )
    }

    @Test
    fun `a name that keeps the file name is not taken by the record's own file`() {
        // "Meeting 10:30*" is the same file name, which exists: the record's own file.
        every { fileDataSource.isRecordFileNameTaken(PATH, any()) } returns true
        coEvery { recordsDataSource.renameRecord(record, "Meeting 10:30*") } returns true
        val viewModel = createViewModel()

        rename(viewModel, "Meeting 10:30*")

        coVerify(exactly = 1) { recordsDataSource.renameRecord(record, "Meeting 10:30*") }
        assertEquals(
            listOf(HomeScreenEvent.ShowInfoSnack(context.getString(R.string.msg_record_renamed, "Meeting 10:30*"))),
            events,
        )
    }

    @Test
    fun `a name taken by another file is refused under its safe name`() {
        every { fileDataSource.isRecordFileNameTaken(PATH, "Other_.m4a") } returns true
        val viewModel = createViewModel()

        rename(viewModel, "Other?")

        coVerify(exactly = 0) { recordsDataSource.renameRecord(any(), any()) }
        assertEquals(
            listOf(HomeScreenEvent.ShowErrorSnack(context.getString(R.string.error_file_exists))),
            events,
        )
    }

    @Test
    fun `the name the record has already is no rename`() {
        val viewModel = createViewModel()

        rename(viewModel, "Meeting 10:30?")

        coVerify(exactly = 0) { recordsDataSource.renameRecord(any(), any()) }
        assertEquals(emptyList<HomeScreenEvent?>(), events)
    }

    private companion object {
        const val PATH = "/storage/emulated/0/Recordings/AudioRecorder/Meeting 10_30_.m4a"
    }
}
