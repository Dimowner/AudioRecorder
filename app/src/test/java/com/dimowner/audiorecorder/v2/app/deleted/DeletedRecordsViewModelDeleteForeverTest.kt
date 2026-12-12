package com.dimowner.audiorecorder.v2.app.deleted

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * "Delete forever" on the Trash screen. The row is deleted before the file, so a reported failure
 * can still have removed the record; the list must not keep showing it (NEW-3).
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class DeletedRecordsViewModelDeleteForeverTest {

    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var context: Context

    private val record1 = trashedRecord(id = 1)
    private val record2 = trashedRecord(id = 2)

    @Before
    fun setup() {
        recordsDataSource = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
    }

    private fun createViewModel() = DeletedRecordsViewModel(
        recordsDataSource = recordsDataSource,
        mainDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
        context = context,
    )

    @Test
    fun `a deleted record leaves the list`() {
        coEvery { recordsDataSource.getMovedToRecycleRecords(any(), any()) } returns listOf(record1, record2)
        coEvery { recordsDataSource.deleteRecordAndFileForever(1) } returns true
        val viewModel = createViewModel()

        viewModel.onAction(DeletedRecordsScreenAction.DeleteForeverRecord(1))

        assertEquals(listOf(2L), viewModel.state.value.records.map { it.recordId })
    }

    @Test
    fun `a failed delete reloads the list, which drops a record whose row is gone`() {
        coEvery { recordsDataSource.getMovedToRecycleRecords(any(), any()) } returnsMany
            listOf(listOf(record1, record2), listOf(record2))
        coEvery { recordsDataSource.deleteRecordAndFileForever(1) } returns false
        val viewModel = createViewModel()

        viewModel.onAction(DeletedRecordsScreenAction.DeleteForeverRecord(1))

        coVerify(exactly = 2) { recordsDataSource.getMovedToRecycleRecords(any(), any()) }
        assertEquals(listOf(2L), viewModel.state.value.records.map { it.recordId })
    }

    private fun trashedRecord(id: Long) = Record(
        id = id,
        name = "Record-$id",
        durationMills = 1_000,
        created = 0,
        added = 0,
        removed = 0,
        path = "/storage/emulated/0/Music/AudioRecorder/.trash-Record-$id.m4a",
        format = "m4a",
        size = 1_000,
        sampleRate = 44_100,
        channelCount = 2,
        bitrate = 128_000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = true,
        amps = IntArray(0),
        description = "",
    )
}
