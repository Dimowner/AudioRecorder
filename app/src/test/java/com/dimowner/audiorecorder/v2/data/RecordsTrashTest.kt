package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.extensions.renameFileWithExtension
import com.dimowner.audiorecorder.v2.data.migration.RecordHolds
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the trash does to a recording's file. Real files in a temporary folder and the real rename,
 * which replaces a file that is in the way without a word — the very thing the code under test has
 * to avoid — and a database whose guarded statements behave like the real ones.
 */
class RecordsTrashTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val rows = mutableMapOf<Long, RecordEntity>()
    private val recordDao = mockk<RecordDao>()
    private val fileDataSource = mockk<FileDataSource>()
    private val mediaStoreIndexer = mockk<MediaStoreIndexer>(relaxed = true)
    private val recordHolds = RecordHolds()
    private val tagScratchCleaner = mockk<TagScratchCleaner>()
    private lateinit var trash: RecordsTrash
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = tempFolder.newFolder("Recordings")
        fakeDatabase()
        fakeFiles()
        every { tagScratchCleaner.isRestorePending(any()) } returns false
        trash = RecordsTrash(recordDao, fileDataSource, mediaStoreIndexer, recordHolds, tagScratchCleaner)
    }

    // ── trash ──────────────────────────────────────────────────────────────────

    @Test
    fun `trash renames the file to its trashed name and points the record at it`() {
        val record = givenRecord(1L, "Record-1.m4a", content = "audio-1")

        assertTrue(trash.trash(record, canHideFile = true, now = 500L))

        val hidden = File(dir, ".trash-Record-1.m4a")
        assertTrue(hidden.exists())
        assertFalse(File(dir, "Record-1.m4a").exists())
        assertEquals("audio-1", hidden.readText())
        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        assertEquals(500L, rows.getValue(1L).removed)
        assertEquals(hidden.absolutePath, rows.getValue(1L).path)
    }

    @Test
    fun `trash drops the stale MediaStore row and never indexes the hidden file`() {
        val record = givenRecord(1L, "Record-1.m4a")

        trash.trash(record, canHideFile = true)

        verify(exactly = 1) { mediaStoreIndexer.remove(File(dir, "Record-1.m4a").absolutePath) }
        verify(exactly = 0) { mediaStoreIndexer.index(any()) }
        verify(exactly = 0) { mediaStoreIndexer.reindex(any(), any()) }
    }

    @Test
    fun `trash of a record in use flags it and leaves the file where it is`() {
        val record = givenRecord(1L, "Record-1.m4a")

        assertTrue(trash.trash(record, canHideFile = false, now = 500L))

        assertTrue(File(dir, "Record-1.m4a").exists())
        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        assertEquals(File(dir, "Record-1.m4a").absolutePath, rows.getValue(1L).path)
        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun `trash never replaces a file that already has the trashed name`() {
        val earlier = File(dir, ".trash-Record-1.m4a").apply { writeText("an earlier trashed recording") }
        val record = givenRecord(1L, "Record-1.m4a", content = "the new one")

        trash.trash(record, canHideFile = true)

        assertEquals("an earlier trashed recording", earlier.readText())
        val hidden = File(rows.getValue(1L).path)
        assertEquals(".trash-Record-1-1.m4a", hidden.name)
        assertEquals("the new one", hidden.readText())
    }

    @Test
    fun `trash of a record whose file is already gone only flags it`() {
        val record = givenRecord(1L, "Record-1.m4a").also { File(dir, "Record-1.m4a").delete() }

        assertTrue(trash.trash(record, canHideFile = true, now = 500L))

        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        assertEquals(record.path, rows.getValue(1L).path)
        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun `trash of a record that is gone reports it and touches no file`() {
        val record = givenRecord(1L, "Record-1.m4a")
        rows.remove(1L)

        assertFalse(trash.trash(record, canHideFile = true))

        assertTrue(File(dir, "Record-1.m4a").exists())
    }

    @Test
    fun `trash still succeeds when the file cannot be renamed, and the sweep retries later`() {
        val record = givenRecord(1L, "Record-1.m4a")
        every { fileDataSource.renameFile(any(), any()) } returns null

        assertTrue(trash.trash(record, canHideFile = true))

        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        assertEquals(record.path, rows.getValue(1L).path)
        assertTrue(File(dir, "Record-1.m4a").exists())
    }

    @Test
    fun `trash still succeeds when renaming throws`() {
        val record = givenRecord(1L, "Record-1.m4a")
        every { fileDataSource.renameFile(any(), any()) } throws SecurityException("no access")

        assertTrue(trash.trash(record, canHideFile = true))

        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
    }

    @Test
    fun `trash puts the file back when the row was re-pointed while it was renamed`() {
        val record = givenRecord(1L, "Record-1.m4a", content = "audio-1")
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 0

        assertTrue(trash.trash(record, canHideFile = true))

        assertEquals("audio-1", File(dir, "Record-1.m4a").readText())
        assertFalse(File(dir, ".trash-Record-1.m4a").exists())
    }

    @Test
    fun `trash leaves a file with a trashed name as it is`() {
        val record = givenRecord(1L, ".trash-Record-1.m4a")

        assertTrue(trash.trash(record, canHideFile = true))

        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun `a name with several dots keeps its extension`() {
        val record = givenRecord(1L, "Rec-5 09.09.2026.m4a")

        trash.trash(record, canHideFile = true)

        assertEquals(".trash-Rec-5 09.09.2026.m4a", File(rows.getValue(1L).path).name)
    }

    @Test
    fun `a document in a picked folder is renamed through the provider and not indexed`() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2FRecord-1.m4a"
        val hiddenDocument = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2F.trash-Record-1.m4a"
        rows[1L] = entity(1L, document)
        every { fileDataSource.getRecordFileName(document) } returns "Record-1.m4a"
        every { fileDataSource.isRecordFileExists(document) } returns true
        every { fileDataSource.isRecordFileNameTaken(document, ".trash-Record-1.m4a") } returns false
        every { fileDataSource.renameFile(document, ".trash-Record-1") } returns hiddenDocument

        assertTrue(trash.trash(rows.getValue(1L), canHideFile = true))

        assertEquals(hiddenDocument, rows.getValue(1L).path)
        verify(exactly = 0) { mediaStoreIndexer.remove(any()) }
    }

    // ── restore ────────────────────────────────────────────────────────────────

    @Test
    fun `restore gives the file its name back and takes the record out of the trash`() {
        val record = givenTrashed(1L, "Record-1.m4a", content = "audio-1")

        assertTrue(trash.restore(record))

        val visible = File(dir, "Record-1.m4a")
        assertEquals("audio-1", visible.readText())
        assertFalse(File(dir, ".trash-Record-1.m4a").exists())
        assertEquals(false, rows.getValue(1L).isMovedToRecycle)
        assertEquals(Long.MAX_VALUE, rows.getValue(1L).removed)
        assertEquals(visible.absolutePath, rows.getValue(1L).path)
    }

    @Test
    fun `restore tells MediaStore about the file that came back`() {
        val record = givenTrashed(1L, "Record-1.m4a")

        trash.restore(record)

        verify(exactly = 1) {
            mediaStoreIndexer.reindex(File(dir, ".trash-Record-1.m4a").absolutePath, File(dir, "Record-1.m4a"))
        }
    }

    @Test
    fun `restore never replaces a recording made since under the same name`() {
        val record = givenTrashed(1L, "Record-1.m4a", content = "the trashed one")
        val newer = File(dir, "Record-1.m4a").apply { writeText("a newer recording") }

        assertTrue(trash.restore(record))

        assertEquals("a newer recording", newer.readText())
        val restored = File(rows.getValue(1L).path)
        assertEquals("Record-1-1.m4a", restored.name)
        assertEquals("the trashed one", restored.readText())
    }

    @Test
    fun `restore of a record whose file is gone only clears the flag`() {
        val record = givenTrashed(1L, "Record-1.m4a").also { File(dir, ".trash-Record-1.m4a").delete() }

        assertTrue(trash.restore(record))

        assertEquals(false, rows.getValue(1L).isMovedToRecycle)
        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun `restore of a record from before the file was hidden only clears the flag`() {
        val record = givenRecord(1L, "Record-1.m4a", content = "audio-1").let {
            rows[1L] = it.copy(isMovedToRecycle = true, removed = 100L)
            rows.getValue(1L)
        }

        assertTrue(trash.restore(record))

        assertEquals("audio-1", File(dir, "Record-1.m4a").readText())
        assertEquals(false, rows.getValue(1L).isMovedToRecycle)
        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun `restore fails and leaves the record in the trash when the file cannot be renamed back`() {
        val record = givenTrashed(1L, "Record-1.m4a")
        every { fileDataSource.renameFile(any(), any()) } returns null

        assertFalse(trash.restore(record))

        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        assertTrue(File(dir, ".trash-Record-1.m4a").exists())
    }

    @Test
    fun `restore puts the file back in the trash when the record changed while it was renamed`() {
        val record = givenTrashed(1L, "Record-1.m4a", content = "audio-1")
        every { recordDao.markRecordRestored(any(), any(), any(), any()) } returns 0

        assertFalse(trash.restore(record))

        assertEquals("audio-1", File(dir, ".trash-Record-1.m4a").readText())
        assertFalse(File(dir, "Record-1.m4a").exists())
    }

    // ── hideAll ────────────────────────────────────────────────────────────────

    @Test
    fun `hideAll hides the visible file of every trashed record and leaves the others alone`() {
        val trashedA = givenTrashedVisible(1L, "Record-1.m4a")
        val trashedB = givenTrashedVisible(2L, "Record-2.m4a")
        givenRecord(3L, "Record-3.m4a") // not in the trash: must stay visible
        givenTrashed(4L, "Record-4.m4a") // already hidden

        assertEquals(2, trash.hideAll())

        assertTrue(File(dir, ".trash-Record-1.m4a").exists())
        assertTrue(File(dir, ".trash-Record-2.m4a").exists())
        assertTrue(File(dir, "Record-3.m4a").exists())
        assertTrue(File(dir, ".trash-Record-4.m4a").exists())
        assertEquals(File(dir, ".trash-Record-1.m4a").absolutePath, rows.getValue(trashedA.id).path)
        assertEquals(File(dir, ".trash-Record-2.m4a").absolutePath, rows.getValue(trashedB.id).path)
        assertEquals(File(dir, "Record-3.m4a").absolutePath, rows.getValue(3L).path)
    }

    @Test
    fun `hideAll walks the trash a page at a time`() {
        repeat(120) { givenTrashedVisible(it + 1L, "Record-${it + 1}.m4a") }

        assertEquals(120, trash.hideAll())

        verify(exactly = 1) { recordDao.getTrashedRecordsPageAfterId(Long.MIN_VALUE, 50) }
        verify(exactly = 1) { recordDao.getTrashedRecordsPageAfterId(50L, 50) }
        verify(exactly = 1) { recordDao.getTrashedRecordsPageAfterId(100L, 50) }
        assertEquals(120, dir.list()!!.count { it.startsWith(".trash-") })
    }

    @Test
    fun `hideAll carries on past a record it cannot hide`() {
        givenTrashedVisible(1L, "Record-1.m4a")
        givenTrashedVisible(2L, "Record-2.m4a")
        every { fileDataSource.renameFile(File(dir, "Record-1.m4a").absolutePath, any()) } throws SecurityException()

        assertEquals(1, trash.hideAll())

        assertTrue(File(dir, "Record-1.m4a").exists())
        assertTrue(File(dir, ".trash-Record-2.m4a").exists())
    }

    @Test
    fun `hideAll does nothing with an empty trash`() {
        givenRecord(1L, "Record-1.m4a")

        assertEquals(0, trash.hideAll())
    }

    // ── crashes between the steps ──────────────────────────────────────────────

    @Test
    fun `hideAll finds the hidden file of a trash that was cut short after the rename`() {
        // The file was renamed, the process died before the row followed.
        val visible = File(dir, "Record-1.m4a")
        rows[1L] = entity(1L, visible.absolutePath).copy(isMovedToRecycle = true, removed = 100L)
        File(dir, ".trash-Record-1.m4a").writeText("audio-1")

        assertEquals(1, trash.hideAll())

        assertEquals(File(dir, ".trash-Record-1.m4a").absolutePath, rows.getValue(1L).path)
    }

    @Test
    fun `hideAll puts back in the trash a file whose restore was cut short`() {
        // The file was renamed back, the process died before the row was cleared.
        val hidden = File(dir, ".trash-Record-1.m4a")
        rows[1L] = entity(1L, hidden.absolutePath).copy(isMovedToRecycle = true, removed = 100L)
        File(dir, "Record-1.m4a").writeText("audio-1")

        assertEquals(1, trash.hideAll())

        assertEquals("audio-1", hidden.readText())
        assertFalse(File(dir, "Record-1.m4a").exists())
        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
    }

    @Test
    fun `hideAll leaves a visible file alone when another record points at it`() {
        // A lost trashed record, and a live recording that happens to have its original name.
        val hidden = File(dir, ".trash-Record-1.m4a")
        rows[1L] = entity(1L, hidden.absolutePath).copy(isMovedToRecycle = true, removed = 100L)
        val live = givenRecord(2L, "Record-1.m4a", content = "somebody else's recording")

        assertEquals(0, trash.hideAll())

        assertEquals("somebody else's recording", File(live.path).readText())
        assertFalse(hidden.exists())
    }

    @Test
    fun `hideAll leaves a hidden file alone when another record points at it`() {
        val visible = File(dir, "Record-1.m4a")
        rows[1L] = entity(1L, visible.absolutePath).copy(isMovedToRecycle = true, removed = 100L)
        givenTrashed(2L, "Record-1.m4a", content = "somebody else's trashed recording")

        assertEquals(0, trash.hideAll())

        assertEquals(visible.absolutePath, rows.getValue(1L).path)
    }

    @Test
    fun `hideAll skips a document that is missing, as it cannot name a sibling`() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2FRecord-1.m4a"
        rows[1L] = entity(1L, document).copy(isMovedToRecycle = true, removed = 100L)
        every { fileDataSource.getRecordFileName(document) } returns "Record-1.m4a"
        every { fileDataSource.isRecordFileExists(document) } returns false

        assertEquals(0, trash.hideAll())
    }

    @Test
    fun `hideAll skips a folder it has lost access to`() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2FRecord-1.m4a"
        rows[1L] = entity(1L, document).copy(isMovedToRecycle = true, removed = 100L)
        every { fileDataSource.getRecordFileName(document) } returns null

        assertEquals(0, trash.hideAll())
    }

    // ── hideIfTrashed ──────────────────────────────────────────────────────────

    @Test
    fun `hideIfTrashed hides the file of a record that was trashed while it was in use`() {
        val record = givenRecord(1L, "Record-1.m4a")
        trash.trash(record, canHideFile = false)

        assertTrue(trash.hideIfTrashed(1L))

        assertTrue(File(dir, ".trash-Record-1.m4a").exists())
        assertFalse(File(dir, "Record-1.m4a").exists())
    }

    @Test
    fun `hideIfTrashed leaves a record that is not in the trash alone`() {
        givenRecord(1L, "Record-1.m4a")

        assertFalse(trash.hideIfTrashed(1L))

        assertTrue(File(dir, "Record-1.m4a").exists())
    }

    @Test
    fun `hideIfTrashed ignores a record that does not exist`() {
        assertFalse(trash.hideIfTrashed(42L))
    }

    // ── holds and rescue copies ────────────────────────────────────────────────

    @Test
    fun `trash of a held record flags it and leaves the file to hideIfTrashed`() {
        val record = givenRecord(1L, "Record-1.m4a")
        recordHolds.hold(1L)

        assertTrue(trash.trash(record, canHideFile = true))

        assertTrue(File(dir, "Record-1.m4a").exists())
        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
        recordHolds.release(1L)
        assertTrue(trash.hideIfTrashed(1L))
        assertTrue(File(dir, ".trash-Record-1.m4a").exists())
    }

    @Test
    fun `trash hides the file the row points at now, not the one it was handed`() {
        val stale = givenRecord(1L, "Record-1.m4a")
        // The storage mover re-pointed the row at its copy and has yet to delete the source.
        val moved = File(tempFolder.newFolder("Moved"), "Record-1.m4a").apply { writeText("audio-1") }
        rows[1L] = stale.copy(path = moved.absolutePath)

        trash.trash(stale, canHideFile = true)

        assertTrue("the source is left for the mover to delete", File(dir, "Record-1.m4a").exists())
        assertFalse(moved.exists())
        assertEquals(File(moved.parentFile, ".trash-Record-1.m4a").absolutePath, rows.getValue(1L).path)
    }

    @Test
    fun `trash leaves visible a file a rescue copy waits to be written back over`() {
        val record = givenRecord(1L, "Record-1.m4a")
        every { tagScratchCleaner.isRestorePending(record.path) } returns true

        assertTrue(trash.trash(record, canHideFile = true))

        assertTrue(File(dir, "Record-1.m4a").exists())
        assertEquals(record.path, rows.getValue(1L).path)
    }

    @Test
    fun `hideAll skips a held record`() {
        givenTrashedVisible(1L, "Record-1.m4a")
        recordHolds.hold(1L)

        assertEquals(0, trash.hideAll())

        assertTrue(File(dir, "Record-1.m4a").exists())
    }

    @Test
    fun `restore of a held record whose file is hidden fails and leaves it in the trash`() {
        val record = givenTrashed(1L, "Record-1.m4a")
        recordHolds.hold(1L)

        assertFalse(trash.restore(record))

        assertTrue(File(dir, ".trash-Record-1.m4a").exists())
        assertEquals(true, rows.getValue(1L).isMovedToRecycle)
    }

    @Test
    fun `restore of a held record whose file was never hidden only clears the flag`() {
        val record = givenTrashedVisible(1L, "Record-1.m4a")
        recordHolds.hold(1L)

        assertTrue(trash.restore(record))

        assertEquals(false, rows.getValue(1L).isMovedToRecycle)
        assertTrue(File(dir, "Record-1.m4a").exists())
    }

    // ── fixtures ───────────────────────────────────────────────────────────────

    private fun entity(id: Long, path: String) = RecordEntity(
        id = id,
        name = File(path).nameWithoutExtension,
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = path,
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

    /** A live record with a file named [fileName] holding [content]. */
    private fun givenRecord(id: Long, fileName: String, content: String = "audio-$id"): RecordEntity {
        val file = File(dir, fileName).apply { writeText(content) }
        return entity(id, file.absolutePath).also { rows[id] = it }
    }

    /** A record in the trash whose file already has its trashed name. */
    private fun givenTrashed(id: Long, visibleName: String, content: String = "audio-$id"): RecordEntity {
        val file = File(dir, trashedFileName(visibleName)).apply { writeText(content) }
        return entity(id, file.absolutePath).copy(isMovedToRecycle = true, removed = 100L).also { rows[id] = it }
    }

    /** A record in the trash from before files were hidden: still under its visible name. */
    private fun givenTrashedVisible(id: Long, fileName: String): RecordEntity =
        givenRecord(id, fileName).copy(isMovedToRecycle = true, removed = 100L).also { rows[id] = it }

    /** The statements the trash uses, with the guards of the real ones. */
    private fun fakeDatabase() {
        every { recordDao.getRecordById(any()) } answers { rows[firstArg()] }
        every { recordDao.markRecordTrashed(any(), any()) } answers {
            val id = firstArg<Long>()
            rows[id]?.let { rows[id] = it.copy(isMovedToRecycle = true, removed = secondArg()); 1 } ?: 0
        }
        every { recordDao.markRecordRestored(any(), any(), any(), any()) } answers {
            val id = firstArg<Long>()
            val row = rows[id]
            if (row != null && row.path == secondArg<String>()) {
                rows[id] = row.copy(isMovedToRecycle = false, removed = arg(3), path = thirdArg())
                1
            } else {
                0
            }
        }
        every { recordDao.updateRecordPath(any(), any(), any()) } answers {
            val id = firstArg<Long>()
            val row = rows[id]
            if (row != null && row.path == secondArg<String>()) {
                rows[id] = row.copy(path = thirdArg())
                1
            } else {
                0
            }
        }
        every { recordDao.countRecordsAtPath(any()) } answers { rows.values.count { it.path == firstArg<String>() } }
        every { recordDao.getTrashedRecordsPageAfterId(any(), any()) } answers {
            rows.values.filter { it.isMovedToRecycle && it.id > firstArg<Long>() }
                .sortedBy { it.id }
                .take(secondArg())
        }
    }

    /** The file operations on real files, as FileDataSourceImpl does them for a plain path. */
    private fun fakeFiles() {
        every { fileDataSource.getRecordFileName(any()) } answers { File(firstArg<String>()).name }
        every { fileDataSource.isRecordFileExists(any()) } answers { File(firstArg<String>()).exists() }
        every { fileDataSource.isRecordFileNameTaken(any(), any()) } answers {
            File(File(firstArg<String>()).parentFile, secondArg<String>()).exists()
        }
        every { fileDataSource.renameFile(any(), any()) } answers {
            renameFileWithExtension(File(firstArg<String>()), secondArg())?.absolutePath
        }
    }
}
