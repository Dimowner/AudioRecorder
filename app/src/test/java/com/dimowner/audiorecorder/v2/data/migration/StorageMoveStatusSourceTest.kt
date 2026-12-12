package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What Settings says about recordings the move left behind, and its "Try again". */
class StorageMoveStatusSourceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val prefs = mockk<PrefsV2>(relaxed = true)
    private val recordDao = mockk<RecordDao>()
    private lateinit var ledger: MoveFailureLedger
    private lateinit var source: StorageMoveStatusSource

    @Before
    fun setUp() {
        ledger = FileMoveFailureLedger(File(tempFolder.root, "move-failures"), versionCode = 954)
        source = StorageMoveStatusSource(ledger, recordDao, prefs)
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        every { prefs.customStorageFolderUri } returns null
        every { recordDao.getExistingRecordIds(any()) } answers { firstArg() }
    }

    private fun park(vararg ids: Long, location: StorageLocation = StorageLocation.PublicRecordings) {
        ledger.beginRun(moveDestinationKey(location, null))
        ids.forEach { id -> ledger.park(id, ParkReason.REPEATED_FAILURE, MoveStage.CREATE, "IOException") }
    }

    @Test
    fun `nothing parked is nothing to report`() {
        assertEquals(StorageMoveStatus.Ok, source.current())
    }

    @Test
    fun `parked records are counted`() {
        park(1L, 2L)

        assertEquals(StorageMoveStatus.RecordsLeftBehind(2), source.current())
    }

    @Test
    fun `a parked record deleted since is not counted`() {
        park(1L, 2L)
        every { recordDao.getExistingRecordIds(any()) } returns listOf(2L)

        assertEquals(StorageMoveStatus.RecordsLeftBehind(1), source.current())

        every { recordDao.getExistingRecordIds(any()) } returns emptyList()
        assertEquals(StorageMoveStatus.Ok, source.current())
    }

    @Test
    fun `records parked on the way to another location are not reported`() {
        park(1L, location = StorageLocation.Private)

        assertEquals(StorageMoveStatus.Ok, source.current())
    }

    @Test
    fun `try again forgets the parked records and schedules the move`() {
        park(1L)

        source.retry()

        assertFalse(ledger.isParked(1L))
        assertEquals(StorageMoveStatus.Ok, source.current())
        verify(exactly = 1) { prefs.requestRecordsStorageMoveRetry() }
    }

    @Test
    fun `try again forgets the parked records before it supersedes the run under way`() {
        park(1L)
        // A run that starts once the retry is requested must not find the record still parked.
        var wasParkedAtRequest: Boolean? = null
        every { prefs.requestRecordsStorageMoveRetry() } answers { wasParkedAtRequest = ledger.isParked(1L) }

        source.retry()

        assertEquals(false, wasParkedAtRequest)
    }
}
