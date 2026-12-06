package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.audio.AacFrameIndex
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Covers the move ordering in [RecordsStorageMover]: copy → verify → update the database → delete
 * the source. Getting it wrong strands database rows on files that do not exist, which surfaces to
 * the user as their entire library being "lost".
 */
class RecordsStorageMoverTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val recordDao = mockk<RecordDao>()
    private val mediaStoreIndexer = mockk<MediaStoreIndexer>(relaxed = true)
    private val recordDocuments = mockk<RecordDocuments>(relaxed = true)
    private lateinit var journal: MoveJournal
    private lateinit var ledger: MoveFailureLedger
    private val recordHolds = RecordHolds()
    private val tagScratchCleaner = mockk<TagScratchCleaner>(relaxed = true)
    private lateinit var mover: RecordsStorageMover

    private lateinit var sourceDir: File
    private lateinit var destinationDir: File
    private lateinit var scratchDir: File

    @Before
    fun setUp() {
        journal = FileMoveJournal(File(tempFolder.root, "move-journal"))
        ledger = FileMoveFailureLedger(File(tempFolder.root, "move-failures"), versionCode = 1)
        scratchDir = tempFolder.newFolder("scratch")
        mover = newMover()
        sourceDir = tempFolder.newFolder("private")
        destinationDir = tempFolder.newFolder("shared")
    }

    private fun newMover() = RecordsStorageMover(
        recordDao, mediaStoreIndexer, recordDocuments, journal, recordHolds, tagScratchCleaner,
        ScratchDirProvider { scratchDir }, ledger,
    )

    @Test
    fun `move hands the frame index of an unfinished recording to its record`() {
        val clash = File(destinationDir, "Record-1.m4a").apply { writeText("another recording") }
        val source = recordFile("Record-1.m4a")
        val sidecar = AacFrameIndex.sidecarFile(source, scratchDir).apply { writeBytes(ByteArray(16) { 3 }) }
        val record = entity(id = 7L, path = source.absolutePath).copy(duration = 0)
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        assertEquals(RecordsStorageMover.Outcome.MOVED, mover.move(record, destinationDir, inFlightRecordId = -1L))

        // Published as Record-1-1.m4a: by name the index would be lost, or taken for the clash's.
        assertEquals("another recording", clash.readText())
        assertFalse(sidecar.exists())
        val claimed = AacFrameIndex.recordSidecarFile(7L, scratchDir)
        assertTrue(claimed.readBytes().contentEquals(ByteArray(16) { 3 }))
    }

    @Test
    fun `move leaves the frame index named after a finished recording alone`() {
        val source = recordFile("Record-1.m4a")
        val sidecar = AacFrameIndex.sidecarFile(source, scratchDir).apply { writeBytes(ByteArray(16)) }
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        mover.move(entity(id = 7L, path = source.absolutePath), destinationDir, inFlightRecordId = -1L)

        assertTrue(sidecar.exists())
        assertFalse(AacFrameIndex.recordSidecarFile(7L, scratchDir).exists())
    }

    private fun recordFile(name: String, content: String = "audio-bytes"): File =
        File(sourceDir, name).apply { writeText(content) }

    private fun entity(id: Long = 1L, path: String) = RecordEntity(
        id = id,
        name = File(path).nameWithoutExtension,
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = path,
        format = "m4a",
        size = File(path).length(),
        sampleRate = 44100,
        channelCount = 2,
        bitrate = 128000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = intArrayOf(1, 2, 3),
    )

    @Test
    fun `move copies the file, re-points the record and deletes the source`() {
        val source = recordFile("Record-1.m4a")
        val record = entity(path = source.absolutePath)
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        val target = File(destinationDir, "Record-1.m4a")
        assertTrue("the copy must exist at the destination", target.exists())
        assertEquals("audio-bytes", target.readText())
        assertFalse("the source must be gone once the row is updated", source.exists())
        assertEquals(target.absolutePath, updated.captured)
    }

    @Test
    fun `move leaves the source in place when the database update fails`() {
        val source = recordFile("Record-2.m4a")
        val record = entity(path = source.absolutePath)
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 0

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertTrue("the record must still be reachable at its old path", source.exists())
        assertFalse(
            "a half-migrated copy must not be left behind",
            File(destinationDir, "Record-2.m4a").exists(),
        )
        verify(exactly = 0) { mediaStoreIndexer.remove(any()) }
    }

    @Test
    fun `move leaves the record untouched when the destination has no room for it`() {
        val source = recordFile("Record-9.m4a", content = "0123456789")
        val record = entity(path = source.absolutePath)
        mover.usableSpace = { 10L } // Exactly the file size, short of the headroom.

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.NO_SPACE, outcome)
        assertTrue(source.exists())
        assertTrue("nothing may be written to a full volume", destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move needs room for only the one file, not the whole library`() {
        val source = recordFile("Record-10.m4a", content = "0123456789")
        val record = entity(path = source.absolutePath)
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1
        mover.usableSpace = { 11L }

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
    }

    @Test
    fun `move proceeds when free space cannot be read`() {
        val source = recordFile("Record-11.m4a")
        val record = entity(path = source.absolutePath)
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1
        mover.usableSpace = { 0L }

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
    }

    @Test
    fun `move skips a record whose file is missing`() {
        val record = entity(path = File(sourceDir, "gone.m4a").absolutePath)
        every { recordDao.getRecordById(record.id) } returns record

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move skips a record already at the destination`() {
        val alreadyThere = File(destinationDir, "Record-3.m4a").apply { writeText("x") }
        val record = entity(path = alreadyThere.absolutePath)

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        assertTrue(alreadyThere.exists())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move defers the recording that is currently being written`() {
        val source = recordFile("Record-4.m4a")
        val record = entity(id = 42L, path = source.absolutePath)

        val outcome = mover.move(record, destinationDir, inFlightRecordId = 42L)

        assertEquals(RecordsStorageMover.Outcome.DEFERRED, outcome)
        assertTrue(source.exists())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move defers a paused recording however long its file has gone unwritten`() {
        val source = recordFile("Record-5.m4a")
        // Paused for ten minutes: nothing touches the file, yet the recorder still has it open.
        assertTrue(source.setLastModified(System.currentTimeMillis() - 10 * 60_000L))
        val record = entity(id = 42L, path = source.absolutePath)

        val outcome = mover.move(record, destinationDir, inFlightRecordId = 42L)

        assertEquals(RecordsStorageMover.Outcome.DEFERRED, outcome)
        assertTrue(source.exists())
        assertTrue(destinationDir.list()!!.isEmpty())
    }

    @Test
    fun `move defers a held recording without copying it`() {
        val source = recordFile("Record-7.m4a")
        val record = entity(id = 7L, path = source.absolutePath)
        recordHolds.hold(7L)

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.DEFERRED, outcome)
        assertTrue(source.exists())
        assertTrue(destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move defers a recording a rescue copy waits to be written back over`() {
        val source = recordFile("Record-8.m4a")
        val record = entity(id = 8L, path = source.absolutePath)
        every { tagScratchCleaner.isRestorePending(source.absolutePath) } returns true

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.DEFERRED, outcome)
        assertTrue(source.exists())
        assertTrue(destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move drops its copy when a hold is taken while it copies`() {
        val source = recordFile("Record-8.m4a")
        val record = entity(id = 8L, path = source.absolutePath)
        // Asked for after the early hold check and before the copy: a hold taken right there.
        mover.usableSpace = {
            recordHolds.hold(8L)
            Long.MAX_VALUE
        }

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.DEFERRED, outcome)
        assertTrue(source.exists())
        assertTrue(destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move keeps both files when a name is already taken at the destination`() {
        val source = recordFile("Record-6.m4a", content = "new-recording")
        File(destinationDir, "Record-6.m4a").writeText("unrelated-existing-file")
        val record = entity(path = source.absolutePath)
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(
            "the existing file must not be overwritten",
            "unrelated-existing-file",
            File(destinationDir, "Record-6.m4a").readText(),
        )
        assertEquals("new-recording", File(updated.captured).readText())
    }

    @Test
    fun `pendingPages skips records already at the destination and includes trash`() {
        val stillPrivate = recordFile("Record-7.m4a")
        val alreadyMoved = File(destinationDir, "Record-8.m4a").apply { writeText("x") }
        val trashed = recordFile("Record-9.m4a")
        every { recordDao.getRecordsPageAfterId(Long.MIN_VALUE, any()) } returns listOf(
            entity(id = 7L, path = stillPrivate.absolutePath),
            entity(id = 8L, path = alreadyMoved.absolutePath),
            entity(id = 9L, path = trashed.absolutePath).copy(isMovedToRecycle = true),
        )

        val pages = mover.pendingPages(destinationDir).toList()

        assertEquals(1, pages.size)
        assertEquals(3, pages[0].scannedCount)
        assertEquals(listOf(7L, 9L), pages[0].pending.map { it.id })
    }

    @Test
    fun `pendingPages walks the library a page at a time by id`() {
        val pageSize = slot<Int>()
        val afterIds = mutableListOf<Long>()
        // 250 records with ids 1..250; the DAO is asked for them in pages.
        every { recordDao.getRecordsPageAfterId(capture(afterIds), capture(pageSize)) } answers {
            val afterId = firstArg<Long>()
            val from = maxOf(afterId, 0L) + 1
            (from..minOf(from + secondArg<Int>() - 1, 250L))
                .map { entity(id = it, path = File(sourceDir, "Record-$it.m4a").absolutePath) }
        }

        val pages = mover.pendingPages(destinationDir).toList()

        assertEquals(100, pageSize.captured)
        assertEquals(listOf(100, 100, 50), pages.map { it.scannedCount })
        assertEquals((1L..250L).toList(), pages.flatMap { it.pending }.map { it.id })
        // A short last page ends the walk without an extra, empty query.
        assertEquals(listOf(Long.MIN_VALUE, 100L, 200L), afterIds)
    }

    @Test
    fun `pendingPages yields nothing for an empty library`() {
        every { recordDao.getRecordsPageAfterId(any(), any()) } returns emptyList()

        assertTrue(mover.pendingPages(destinationDir).toList().isEmpty())
    }

    @Test
    fun `pendingPages is lazy and loads a page only when it is reached`() {
        every { recordDao.getRecordsPageAfterId(any(), any()) } answers {
            val from = maxOf(firstArg<Long>(), 0L) + 1
            (from until from + secondArg<Int>())
                .map { entity(id = it, path = File(sourceDir, "Record-$it.m4a").absolutePath) }
        }

        mover.pendingPages(destinationDir).first()

        verify(exactly = 1) { recordDao.getRecordsPageAfterId(any(), any()) }
    }

    // ── User-picked folder (SAF) ───────────────────────────────────────────────

    private val treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRec"

    private fun documentUri(name: String) =
        "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRec/document/primary%3AMusic%2FRec%2F$name"

    @Test
    fun `move publishes a file into a picked folder and re-points the record at the document`() {
        val source = recordFile("Record-10.m4a")
        val record = entity(id = 10L, path = source.absolutePath)
        val document = documentUri("Record-10.m4a")
        val written = ByteArrayOutputStream()
        every { recordDocuments.create(treeUri, "Record-10.m4a") } returns document
        every { recordDocuments.openOutput(document) } returns written
        every { recordDocuments.length(document) } answers { written.size().toLong() }
        every { recordDao.updateRecordPath(10L, source.absolutePath, document) } returns 1

        val outcome = mover.move(record, RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals("audio-bytes", written.toString())
        assertFalse("the local file must be gone once the row is updated", source.exists())
        verify(exactly = 1) { recordDao.updateRecordPath(10L, source.absolutePath, document) }
        verify(exactly = 0) { mediaStoreIndexer.index(any()) }
    }

    @Test
    fun `move deletes the document and keeps the file when the copy comes out short`() {
        val source = recordFile("Record-11.m4a")
        val record = entity(id = 11L, path = source.absolutePath)
        val document = documentUri("Record-11.m4a")
        every { recordDocuments.create(treeUri, any()) } returns document
        every { recordDocuments.openOutput(document) } returns ByteArrayOutputStream()
        every { recordDocuments.length(document) } returns 3L

        val outcome = mover.move(record, RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertTrue(source.exists())
        verify(exactly = 1) { recordDocuments.delete(document) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move deletes the document and keeps the file when the provider reports no size for the copy`() {
        val source = recordFile("Record-15.m4a")
        val record = entity(id = 15L, path = source.absolutePath)
        val document = documentUri("Record-15.m4a")
        every { recordDocuments.create(treeUri, any()) } returns document
        every { recordDocuments.openOutput(document) } returns ByteArrayOutputStream()
        every { recordDocuments.length(document) } returns -1L

        val outcome = mover.move(record, RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertTrue(source.exists())
        verify(exactly = 1) { recordDocuments.delete(document) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move does not copy from a document whose provider reports no size`() {
        // Between two picked folders both sides would read -1, which an equality check would pass
        // as a verified copy, and the source would be deleted without anything having been compared.
        val otherTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FOther"
        val document = documentUri("Record-16.m4a")
        val copy = "$otherTreeUri/document/primary%3AMusic%2FOther%2FRecord-16.m4a"
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.length(any()) } returns -1L
        every { recordDocuments.name(document) } returns "Record-16.m4a"
        // Real streams, so that without the size check the copy runs to its end instead of the
        // relaxed mocks' never-ending reads.
        every { recordDocuments.create(otherTreeUri, any()) } returns copy
        every { recordDocuments.openInput(document) } answers { ByteArrayInputStream("audio-bytes".toByteArray()) }
        every { recordDocuments.openOutput(copy) } returns ByteArrayOutputStream()
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = mover.move(
            entity(id = 16L, path = document),
            RecordsDestination.DocumentTree(otherTreeUri),
            inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        verify(exactly = 0) { recordDocuments.create(any(), any()) }
        verify(exactly = 0) { recordDocuments.delete(document) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move leaves a document with an unknown size in place when bringing it back into a directory`() {
        val document = documentUri("Record-17.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.length(document) } returns -1L
        every { recordDocuments.name(document) } returns "Record-17.m4a"
        every { recordDocuments.openInput(document) } answers { ByteArrayInputStream("audio-bytes".toByteArray()) }
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = mover.move(entity(id = 17L, path = document), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertTrue("nothing may be written for a copy that cannot be verified", destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDocuments.openInput(any()) }
        verify(exactly = 0) { recordDocuments.delete(any()) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move fails rather than skips a document in a folder the app cannot reach`() {
        // An SD card that is out, or a provider that fails (NEW-1).
        val document = documentUri("Record-12.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.OUT_OF_REACH

        val outcome = mover.move(entity(id = 12L, path = document), destinationDir, inFlightRecordId = -1L)

        // SKIPPED would let the migration call itself done with the record still out of reach.
        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move skips a document whose folder is gone for good`() {
        // No grant left on it, or deleted outside the app: lost, so the run can finish and the
        // record be offered for removal, rather than fail on every resume.
        val document = documentUri("Record-18.m4a")
        val record = entity(id = 18L, path = document)
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.MISSING
        every { recordDao.getRecordById(18L) } returns record

        val outcome = mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        verify(exactly = 0) { recordDocuments.openInput(any()) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `move treats the folder it moves into as the folder in use`() {
        val document = documentUri("Record-19.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.isIn(document, treeUri) } returns true
        // Stops the move into the directory before it copies, from the relaxed mock's endless stream.
        every { recordDocuments.length(document) } returns -1L

        mover.move(entity(id = 19L, path = document), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L)
        mover.move(entity(id = 19L, path = document), RecordsDestination.Directory(destinationDir), inFlightRecordId = -1L)

        verify(exactly = 1) { recordDocuments.presence(document, treeUri) }
        verify(exactly = 1) { recordDocuments.presence(document, null) }
    }

    @Test
    fun `move follows a record published into a picked folder after its page was read`() {
        // The migration's page holds the private path; RecordsPublisher has since re-pointed the
        // row into the picked folder and deleted the private file.
        val stalePath = File(sourceDir, "Record-20.m4a").absolutePath
        val document = documentUri("Record-20.m4a")
        every { recordDao.getRecordById(20L) } returns entity(id = 20L, path = document)
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.length(document) } returns "from-the-folder".length.toLong()
        every { recordDocuments.name(document) } returns "Record-20.m4a"
        every { recordDocuments.openInput(document) } answers { ByteArrayInputStream("from-the-folder".toByteArray()) }
        every { recordDocuments.delete(document) } returns true
        every { recordDao.updateRecordPath(20L, document, any()) } returns 1

        val outcome = mover.move(entity(id = 20L, path = stalePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals("from-the-folder", File(destinationDir, "Record-20.m4a").readText())
        verify(exactly = 1) { recordDocuments.delete(document) }
        verify(exactly = 0) { recordDao.updateRecordPath(20L, stalePath, any()) }
    }

    @Test
    fun `move reads a moved record again only once`() {
        val stalePath = File(sourceDir, "Record-21.m4a").absolutePath
        val alsoGone = File(sourceDir, "Record-21-1.m4a").absolutePath
        every { recordDao.getRecordById(21L) } returns entity(id = 21L, path = alsoGone)

        val outcome = mover.move(entity(id = 21L, path = stalePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        verify(exactly = 1) { recordDao.getRecordById(21L) }
    }

    @Test
    fun `move skips a record deleted since it was read`() {
        val stalePath = File(sourceDir, "Record-22.m4a").absolutePath
        every { recordDao.getRecordById(22L) } returns null

        val outcome = mover.move(entity(id = 22L, path = stalePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
    }

    @Test
    fun `move brings a document back into a directory and deletes the document`() {
        val document = documentUri("Record-13.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.length(document) } returns "from-the-folder".length.toLong()
        every { recordDocuments.name(document) } returns "Record-13.m4a"
        every { recordDocuments.openInput(document) } answers { ByteArrayInputStream("from-the-folder".toByteArray()) }
        every { recordDocuments.delete(document) } returns true
        val updated = slot<String>()
        every { recordDao.updateRecordPath(13L, document, capture(updated)) } returns 1

        val outcome = mover.move(entity(id = 13L, path = document), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        val target = File(destinationDir, "Record-13.m4a")
        assertEquals(target.absolutePath, updated.captured)
        assertEquals("from-the-folder", target.readText())
        verify(exactly = 1) { recordDocuments.delete(document) }
        verify(exactly = 0) { mediaStoreIndexer.remove(any()) }
    }

    @Test
    fun `move skips a document already in the picked folder`() {
        val document = documentUri("Record-14.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.isIn(document, treeUri) } returns true

        val outcome = mover.move(
            entity(id = 14L, path = document), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L
        )

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        verify(exactly = 0) { recordDocuments.create(any(), any()) }
    }

    @Test
    fun `a directory destination never claims a document`() {
        assertFalse(mover.isIn(documentUri("Record-15.m4a"), RecordsDestination.Directory(destinationDir)))
    }

    // ── Copies cut off by the process dying ────────────────────────────────────

    /** Stands in for the process being killed: nothing in the mover catches an [Error]. */
    private class ProcessKilled : Error("process killed")

    /** What a force-stop mid-copy leaves in the shared folder: the final name, half the bytes. */
    private fun interruptedCopy(name: String): File {
        val partial = File(destinationDir, name).apply { writeText("half") }
        journal.begin(partial.absolutePath)
        return partial
    }

    @Test
    fun `the next move removes the copy a killed move left and takes its name`() {
        interruptedCopy("Record-20.m4a")
        val source = recordFile("Record-20.m4a", content = "complete-recording")
        every { recordDao.countRecordsAtPath(File(destinationDir, "Record-20.m4a").absolutePath) } returns 0
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(
            "the leftover must be gone, so the copy keeps its own name",
            listOf("Record-20.m4a"),
            destinationDir.list()!!.toList(),
        )
        assertEquals("complete-recording", File(destinationDir, "Record-20.m4a").readText())
        assertEquals(null, journal.interrupted())
    }

    @Test
    fun `a move killed mid-way is cleaned up by the next process`() {
        val source = recordFile("Record-21.m4a", content = "complete-recording")
        val record = entity(path = source.absolutePath)
        val target = File(destinationDir, "Record-21.m4a")
        every { recordDao.updateRecordPath(any(), any(), any()) } throws ProcessKilled()

        try {
            mover.move(record, destinationDir, inFlightRecordId = -1L)
        } catch (_: ProcessKilled) {
            // The process is gone; whatever it wrote stays where it is.
        }
        assertTrue("the kill leaves the copy behind", target.exists())
        assertEquals(target.absolutePath, journal.interrupted())
        assertTrue("the source is only deleted after the row is updated", source.exists())

        // A fresh process: new mover, same journal on disk.
        val restarted = newMover()
        every { recordDao.countRecordsAtPath(target.absolutePath) } returns 0
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = restarted.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(listOf("Record-21.m4a"), destinationDir.list()!!.toList())
        assertEquals("complete-recording", target.readText())
        assertFalse(source.exists())
    }

    @Test
    fun `a failed copy that could not be deleted stays in the journal for the next try`() {
        val source = recordFile("Record-28.m4a")
        val document = documentUri("Record-28.m4a")
        every { recordDocuments.create(treeUri, "Record-28.m4a") } returns document
        every { recordDocuments.openOutput(document) } returns ByteArrayOutputStream()
        // Short, so the copy is thrown away, and the provider then refuses to delete it.
        every { recordDocuments.length(document) } returns 1L
        every { recordDocuments.delete(document) } returns false

        val outcome = mover.move(
            entity(id = 28L, path = source.absolutePath),
            RecordsDestination.DocumentTree(treeUri),
            inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertEquals(document, journal.interrupted())
    }

    @Test
    fun `a leftover that a record already points at is kept`() {
        // Killed after the row was re-pointed but before the entry was cleared: the file is the
        // recording, and deleting it would lose it.
        val recording = interruptedCopy("Record-22.m4a")
        val source = recordFile("Record-23.m4a")
        every { recordDao.countRecordsAtPath(recording.absolutePath) } returns 1
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals("half", recording.readText())
        assertEquals(null, journal.interrupted())
    }

    @Test
    fun `only the file the journal names is removed`() {
        // Same name as the source, unreferenced, but not ours: a user's own file must survive.
        File(destinationDir, "Record-24.m4a").writeText("users-own-file")
        val leftover = interruptedCopy("Record-24-1.m4a")
        val source = recordFile("Record-24.m4a", content = "complete-recording")
        every { recordDao.countRecordsAtPath(leftover.absolutePath) } returns 0
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        mover.move(entity(path = source.absolutePath), destinationDir, inFlightRecordId = -1L)

        assertEquals("users-own-file", File(destinationDir, "Record-24.m4a").readText())
        assertEquals("complete-recording", File(destinationDir, "Record-24-1.m4a").readText())
    }

    @Test
    fun `the journal is cleared after a move that failed cleanly`() {
        val source = recordFile("Record-25.m4a")
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 0

        mover.move(entity(path = source.absolutePath), destinationDir, inFlightRecordId = -1L)

        assertEquals(null, journal.interrupted())
        assertTrue(destinationDir.list()!!.isEmpty())
    }

    @Test
    fun `a skipped record leaves the journal untouched and writes nothing`() {
        val record = entity(path = File(sourceDir, "gone.m4a").absolutePath)
        every { recordDao.getRecordById(record.id) } returns record

        mover.move(record, destinationDir, inFlightRecordId = -1L)

        assertEquals(null, journal.interrupted())
    }

    @Test
    fun `the picked-folder document is journaled before its first byte and cleaned up after a kill`() {
        val source = recordFile("Record-26.m4a")
        val record = entity(id = 26L, path = source.absolutePath)
        val document = documentUri("Record-26.m4a")
        var journaledWhenWriting: String? = null
        every { recordDocuments.create(treeUri, "Record-26.m4a") } returns document
        every { recordDocuments.openOutput(document) } answers {
            journaledWhenWriting = journal.interrupted()
            ByteArrayOutputStream()
        }
        every { recordDocuments.length(document) } returns "audio-bytes".length.toLong()
        every { recordDao.updateRecordPath(any(), any(), any()) } throws ProcessKilled()

        try {
            mover.move(record, RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L)
        } catch (_: ProcessKilled) {
            // Gone.
        }
        assertEquals(document, journaledWhenWriting)
        assertEquals(document, journal.interrupted())

        every { recordDao.countRecordsAtPath(document) } returns 0
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1
        // The grant on the picked folder is still held, so the copy can be deleted.
        every { recordDocuments.folderOf(document) } returns treeUri
        every { recordDocuments.hasAccess(treeUri) } returns true
        every { recordDocuments.delete(document) } returns true
        val unrelated = recordFile("Record-27.m4a")
        mover.move(entity(id = 27L, path = unrelated.absolutePath), destinationDir, inFlightRecordId = -1L)

        verify(exactly = 1) { recordDocuments.delete(document) }
        assertEquals(null, journal.interrupted())
    }

    // ── Failure stages and parked records (MoveFailureLedger) ─────────────────────

    private fun park(recordId: Long) {
        ledger.beginRun("test")
        repeat(PARK_AFTER_FAILED_RUNS) { ledger.recordFailure(recordId, MoveStage.CREATE, "IOException", "run-$it") }
    }

    @Test
    fun `a parked record is left where it is, untouched`() {
        val source = recordFile("Record-40.m4a")
        park(40L)

        val result = mover.moveDetailed(
            entity(id = 40L, path = source.absolutePath), RecordsDestination.Directory(destinationDir), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.PARKED, result.outcome)
        assertTrue(source.exists())
        assertTrue(destinationDir.list()!!.isEmpty())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `pendingPages lists parked records apart from those to move`() {
        val parked = recordFile("Record-41.m4a")
        val pending = recordFile("Record-42.m4a")
        park(41L)
        every { recordDao.getRecordsPageAfterId(Long.MIN_VALUE, any()) } returns listOf(
            entity(id = 41L, path = parked.absolutePath),
            entity(id = 42L, path = pending.absolutePath),
        )

        val page = mover.pendingPages(destinationDir).single()

        assertEquals(2, page.scannedCount)
        assertEquals(listOf(42L), page.pending.map { it.id })
        assertEquals(listOf(41L), page.parkedIds)
    }

    @Test
    fun `a file that cannot be created fails at create, naming its type and not the file`() {
        // A file where the directory should be: nothing can be created in it.
        val blocked = File(destinationDir, "blocked").apply { writeText("x") }
        val source = recordFile("Anna birthday.m4a.del")

        val result = mover.moveDetailed(
            entity(id = 43L, path = source.absolutePath), RecordsDestination.Directory(blocked), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.FAILED, result.outcome)
        val failure = result.failure!!
        assertEquals(MoveStage.CREATE, failure.stage)
        assertEquals("del", failure.extension)
        assertEquals(MoveTargetKind.AUDIO_DIR, failure.target)
        assertTrue(failure.errorText, failure.errorText.startsWith("IOException"))
        assertFalse(failure.errorText, failure.errorText.contains("Anna"))
        assertTrue(source.exists())
    }

    @Test
    fun `a document that cannot be created fails at create, with neither its name nor the folder in the error`() {
        val source = recordFile("Anna birthday.m4a")
        every { recordDocuments.create(treeUri, any()) } throws
            IOException("Could not create Anna birthday.m4a in $treeUri")

        val failure = mover.moveDetailed(
            entity(id = 44L, path = source.absolutePath), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L,
        ).failure!!

        assertEquals(MoveStage.CREATE, failure.stage)
        assertEquals(MoveTargetKind.DOCUMENT_TREE, failure.target)
        assertEquals("IOException: Could not create <name> in <path>", failure.errorText)
    }

    @Test
    fun `a picked folder that fills up during the copy waits for space instead of failing`() {
        val source = recordFile("Record-51.m4a")
        val document = documentUri("Record-51.m4a")
        every { recordDocuments.create(treeUri, any()) } returns document
        every { recordDocuments.openOutput(document) } returns object : java.io.OutputStream() {
            override fun write(b: Int) = throw IOException("write failed: ENOSPC (No space left on device)")
        }
        every { recordDocuments.delete(document) } returns true

        val result = mover.moveDetailed(
            entity(id = 51L, path = source.absolutePath), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.NO_SPACE, result.outcome)
        assertEquals(null, result.failure)
        assertTrue(source.exists())
        verify(exactly = 1) { recordDocuments.delete(document) }
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
        assertEquals("nothing left for the next move to clean up", null, journal.interrupted())
    }

    @Test
    fun `a picked folder too full to create the copy in waits for space instead of failing`() {
        val source = recordFile("Record-52.m4a")
        every { recordDocuments.create(treeUri, any()) } throws
            IOException("Could not create Record-52.m4a", IOException("ENOSPC (No space left on device)"))

        val result = mover.moveDetailed(
            entity(id = 52L, path = source.absolutePath), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.NO_SPACE, result.outcome)
        assertTrue(source.exists())
    }

    @Test
    fun `a copy that comes out short fails at verify`() {
        val source = recordFile("Record-45.m4a")
        val document = documentUri("Record-45.m4a")
        every { recordDocuments.create(treeUri, any()) } returns document
        every { recordDocuments.openOutput(document) } returns ByteArrayOutputStream()
        every { recordDocuments.length(document) } returns 3L

        val failure = mover.moveDetailed(
            entity(id = 45L, path = source.absolutePath), RecordsDestination.DocumentTree(treeUri), inFlightRecordId = -1L,
        ).failure!!

        assertEquals(MoveStage.VERIFY, failure.stage)
        assertEquals("copied 3 of 11 bytes", failure.errorText)
    }

    @Test
    fun `a row that changed meanwhile fails at repoint`() {
        val source = recordFile("Record-46.m4a")
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 0

        val failure = mover.moveDetailed(
            entity(id = 46L, path = source.absolutePath), RecordsDestination.Directory(destinationDir), inFlightRecordId = -1L,
        ).failure!!

        assertEquals(MoveStage.REPOINT, failure.stage)
    }

    @Test
    fun `a document in a folder out of reach fails at unreachable_folder`() {
        val document = documentUri("Record-47.m4a")
        every { recordDocuments.presence(document, any()) } returns RecordDocuments.Presence.OUT_OF_REACH

        val failure = mover.moveDetailed(
            entity(id = 47L, path = document), RecordsDestination.Directory(destinationDir), inFlightRecordId = -1L,
        ).failure!!

        assertEquals(MoveStage.UNREACHABLE_FOLDER, failure.stage)
        assertFalse(failure.stage.counts)
        assertEquals("taken from the document id", "m4a", failure.extension)
    }

    @Test
    fun `a document whose size or name cannot be read fails at size_unknown or read_name`() {
        val noSize = documentUri("Record-48.m4a")
        val noName = documentUri("Record-49.mp3")
        every { recordDocuments.presence(any(), any()) } returns RecordDocuments.Presence.PRESENT
        every { recordDocuments.length(noSize) } returns -1L
        every { recordDocuments.length(noName) } returns 11L
        every { recordDocuments.name(noName) } returns null
        val destination = RecordsDestination.Directory(destinationDir)

        val sizeFailure = mover.moveDetailed(entity(id = 48L, path = noSize), destination, inFlightRecordId = -1L).failure!!
        val nameFailure = mover.moveDetailed(entity(id = 49L, path = noName), destination, inFlightRecordId = -1L).failure!!

        assertEquals(MoveStage.SIZE_UNKNOWN, sizeFailure.stage)
        assertEquals(MoveStage.READ_NAME, nameFailure.stage)
        assertEquals("mp3", nameFailure.extension)
    }

    @Test
    fun `an exception after the row was re-pointed keeps the copy the record now points at`() {
        val source = recordFile("Record-50.m4a")
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1
        every { mediaStoreIndexer.index(any()) } throws SecurityException("denied")

        val result = mover.moveDetailed(
            entity(id = 50L, path = source.absolutePath), RecordsDestination.Directory(destinationDir), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.MOVED, result.outcome)
        assertEquals("audio-bytes", File(destinationDir, "Record-50.m4a").readText())
    }
}
