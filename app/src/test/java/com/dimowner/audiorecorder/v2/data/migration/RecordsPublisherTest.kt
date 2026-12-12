package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsChangeNotifier
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.RecordsTrash
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import com.dimowner.audiorecorder.v2.startup.FakeStartupJobGuard
import com.dimowner.audiorecorder.v2.startup.StartupJob
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Covers when [RecordsPublisher] moves finished recordings into the picked folder, and above all
 * when it must leave them alone.
 */
class RecordsPublisherTest {

    private val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    private val destination = RecordsDestination.DocumentTree(treeUri)

    private val prefs = mockk<PrefsV2>(relaxed = true)
    private val recordDao = mockk<RecordDao>()
    private val fileDataSource = mockk<FileDataSource>()
    private val mover = mockk<RecordsStorageMover>()
    private val recordsChangeNotifier = mockk<RecordsChangeNotifier>(relaxed = true)
    private val recordsTrash = mockk<RecordsTrash>(relaxed = true)
    private val recordHolds = RecordHolds()
    private val startupJobGuard = FakeStartupJobGuard()
    private lateinit var publisher: RecordsPublisher

    @Before
    fun setUp() {
        every { prefs.storageLocation } returns StorageLocation.CustomFolder
        every { prefs.customStorageFolderUri } returns treeUri
        every { prefs.isRecordsStorageMigrated } returns true
        every { prefs.recordedRecordId } returns -1L
        every { fileDataSource.getRecordsDestination() } returns destination
        every { mover.move(any(), any<RecordsDestination>(), any()) } returns RecordsStorageMover.Outcome.MOVED
        publisher = RecordsPublisher(
            prefs = prefs,
            recordDao = recordDao,
            fileDataSource = fileDataSource,
            mover = mover,
            recordsChangeNotifier = recordsChangeNotifier,
            recordsTrash = recordsTrash,
            recordHolds = recordHolds,
            startupJobGuard = startupJobGuard,
            applicationScope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun entity(id: Long) = RecordEntity(
        id = id,
        name = "Record-$id",
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = "/private/records/Record-$id.m4a",
        format = "m4a",
        size = 10,
        sampleRate = 44100,
        channelCount = 2,
        bitrate = 128000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = intArrayOf(1, 2, 3),
    )

    private fun givenFileRecords(vararg ids: Long) {
        every { recordDao.hasFileRecords() } returns ids.isNotEmpty()
        every { recordDao.getFileRecordsPageAfterId(Long.MIN_VALUE, any()) } returns ids.map { entity(it) }
        every { recordDao.getFileRecordsPageAfterId(neq(Long.MIN_VALUE), any()) } returns emptyList()
    }

    @Test
    fun `publishes every recording still kept as a file`() = runBlocking {
        givenFileRecords(1L, 2L)

        assertEquals(2, publisher.publishPending())

        verify(exactly = 2) { mover.move(any(), destination, -1L) }
        verify(exactly = 1) { recordsChangeNotifier.notifyRecordsChanged() }
    }

    @Test
    fun `leaves a held recording where it is until the hold is released`() = runBlocking {
        givenFileRecords(1L)
        publisher.hold(1L)

        assertEquals(0, publisher.publishPending())
        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }

        // Released, the record is published straight away — the scope here is unconfined.
        publisher.release(1L)
        verify(exactly = 1) { mover.move(match { it.id == 1L }, destination, any()) }
    }

    @Test
    fun `holds nest, so a record stays put until the last one is released`() = runBlocking {
        givenFileRecords(1L)
        publisher.hold(1L)
        publisher.hold(1L)

        publisher.release(1L)
        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }

        publisher.release(1L)
        verify(exactly = 1) { mover.move(any(), any<RecordsDestination>(), any()) }
    }

    @Test
    fun `does nothing for any other storage location`() = runBlocking {
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        givenFileRecords(1L)

        assertEquals(0, publisher.publishPending())
        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }
    }

    @Test
    fun `waits for the storage migration, which moves these recordings itself`() = runBlocking {
        every { prefs.isRecordsStorageMigrated } returns false
        givenFileRecords(1L)

        assertEquals(0, publisher.publishPending())
        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }
    }

    @Test
    fun `keeps recordings in private storage while the folder is out of reach`() = runBlocking {
        every { fileDataSource.getRecordsDestination() } returns null
        givenFileRecords(1L)

        assertEquals(0, publisher.publishPending())
        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }
    }

    @Test
    fun `stops at the first failure instead of failing every record the same way`() = runBlocking {
        givenFileRecords(1L, 2L, 3L)
        every { mover.move(match { it.id == 2L }, any<RecordsDestination>(), any()) } returns
            RecordsStorageMover.Outcome.FAILED

        assertEquals(1, publisher.publishPending())
        verify(exactly = 0) { mover.move(match { it.id == 3L }, any<RecordsDestination>(), any()) }
    }

    @Test
    fun `passes the recording in progress on, so the mover defers it`() = runBlocking {
        every { prefs.recordedRecordId } returns 7L
        givenFileRecords(7L)

        publisher.publishPending()

        verify(exactly = 1) { mover.move(any(), destination, 7L) }
    }

    @Test
    fun `publishes in the background through the startup job guard`() {
        givenFileRecords(1L)

        publisher.publishPendingAsync()

        assertEquals(listOf(StartupJob.RECORDS_PUBLISH), startupJobGuard.asked)
        verify(exactly = 1) { mover.move(any(), destination, any()) }
    }

    @Test
    fun `a publish disabled by the guard leaves the recordings in private storage`() {
        startupJobGuard.disabled = setOf(StartupJob.RECORDS_PUBLISH)
        givenFileRecords(1L)

        publisher.publishPendingAsync()

        verify(exactly = 0) { mover.move(any(), any<RecordsDestination>(), any()) }
    }

    @Test
    fun `asks the guard nothing when no recording waits to be published`() {
        givenFileRecords()

        publisher.publishPendingAsync()

        assertEquals(emptyList<StartupJob>(), startupJobGuard.asked)
    }

    @Test
    fun `asks the guard nothing while the storage migration is pending`() {
        every { prefs.isRecordsStorageMigrated } returns false
        givenFileRecords(1L)

        publisher.publishPendingAsync()

        assertEquals(emptyList<StartupJob>(), startupJobGuard.asked)
        verify(exactly = 0) { recordDao.hasFileRecords() }
    }

    @Test
    fun `a check that fails publishes nothing, and throws nothing at the application`() {
        every { recordDao.hasFileRecords() } throws IllegalStateException("database closed")

        publisher.publishPendingAsync()

        assertEquals(emptyList<StartupJob>(), startupJobGuard.asked)
    }

    @Test
    fun `asks the guard nothing for any other storage location`() {
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings

        publisher.publishPendingAsync()

        assertEquals(emptyList<StartupJob>(), startupJobGuard.asked)
    }

    // ── Trashed recordings held while they were trashed ────────────────────────

    @Test
    fun `isHeld is true from the first hold to the last release`() {
        assertEquals(false, publisher.isHeld(1L))

        publisher.hold(1L)
        publisher.hold(1L)
        publisher.release(1L)
        assertEquals(true, publisher.isHeld(1L))

        publisher.release(1L)
        assertEquals(false, publisher.isHeld(1L))
    }

    @Test
    fun `hides the file of a trashed recording once the last hold on it is released`() {
        publisher.hold(1L)
        publisher.hold(1L)

        publisher.release(1L)
        verify(exactly = 0) { recordsTrash.hideIfTrashed(any()) }

        publisher.release(1L)
        verify(exactly = 1) { recordsTrash.hideIfTrashed(1L) }
    }

    @Test
    fun `an invalid record id is ignored by release`() {
        publisher.release(-1L)

        verify(exactly = 0) { recordsTrash.hideIfTrashed(any()) }
    }

    @Test
    fun `a failure to hide the file does not break the release`() {
        every { recordsTrash.hideIfTrashed(1L) } throws IllegalStateException("provider went away")
        publisher.hold(1L)

        publisher.release(1L)

        assertEquals(false, publisher.isHeld(1L))
    }
}
