package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrashMaintenanceTest {

    private val recordsTrash = mockk<RecordsTrash>()
    private val recordsDataSource = mockk<RecordsDataSource>()
    private val recordDao = mockk<RecordDao>()
    private lateinit var maintenance: TrashMaintenance

    private val now = 10L * AppConstants.RECORD_IN_TRASH_MAX_DURATION

    @Before
    fun setUp() {
        every { recordsTrash.hideAll() } returns 0
        every { recordDao.getTrashedRecordIdsRemovedBefore(any()) } returns emptyList()
        coEvery { recordsDataSource.deleteRecordAndFileForever(any()) } returns true
        maintenance = TrashMaintenance(
            recordsTrash = recordsTrash,
            recordsDataSource = recordsDataSource,
            recordDao = recordDao,
            applicationScope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun `deletes what went to the trash more than the maximum ago, and only that`() = runBlocking {
        val cutoff = now - AppConstants.RECORD_IN_TRASH_MAX_DURATION
        every { recordDao.getTrashedRecordIdsRemovedBefore(cutoff) } returns listOf(4L, 9L)

        val purged = maintenance.purgeExpired(now)

        assertEquals(2, purged)
        coVerify(exactly = 1) { recordsDataSource.deleteRecordAndFileForever(4L) }
        coVerify(exactly = 1) { recordsDataSource.deleteRecordAndFileForever(9L) }
        verify(exactly = 1) { recordDao.getTrashedRecordIdsRemovedBefore(cutoff) }
    }

    @Test
    fun `counts only the records it managed to delete`() = runBlocking {
        every { recordDao.getTrashedRecordIdsRemovedBefore(any()) } returns listOf(1L, 2L, 3L)
        coEvery { recordsDataSource.deleteRecordAndFileForever(2L) } returns false

        assertEquals(2, maintenance.purgeExpired(now))
    }

    @Test
    fun `deletes nothing when nothing is due`() = runBlocking {
        assertEquals(0, maintenance.purgeExpired(now))

        coVerify(exactly = 0) { recordsDataSource.deleteRecordAndFileForever(any()) }
    }

    @Test
    fun `hides the files first, since it mends the paths the deletion goes by`() = runBlocking {
        every { recordDao.getTrashedRecordIdsRemovedBefore(any()) } returns listOf(1L)

        maintenance.run(now)

        coVerifyOrder {
            recordsTrash.hideAll()
            recordDao.getTrashedRecordIdsRemovedBefore(any())
            recordsDataSource.deleteRecordAndFileForever(1L)
        }
    }

    @Test
    fun `a failure in the background is logged, not thrown at the application`() {
        every { recordsTrash.hideAll() } throws IllegalStateException("database closed")

        maintenance.runInBackground() // would crash the test thread if it escaped

        verify(exactly = 1) { recordsTrash.hideAll() }
    }

    @Test
    fun `runSafely lets cancellation through`() = runBlocking {
        every { recordDao.getTrashedRecordIdsRemovedBefore(any()) } throws CancellationException("scope cancelled")

        val isCancelled = try {
            maintenance.runSafely()
            false
        } catch (e: CancellationException) {
            true
        }

        assertTrue("cancellation must not be swallowed", isCancelled)
    }
}
