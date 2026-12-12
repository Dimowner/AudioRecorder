package com.dimowner.audiorecorder.v2.audio

import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Puts `unrestored_*` copies back, see [TagScratchCleaner.restoreUnrestored].
 *
 * The copies come from [tagThroughScratch] itself, with a write back that fails the way a full disk
 * or a lost provider would, so that the notes beside them are the ones it really writes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TagScratchRestoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val indexer = mockk<MediaStoreIndexer>(relaxed = true)
    private val recordDocuments = mockk<RecordDocuments>(relaxed = true)

    private lateinit var scratchDir: File
    private lateinit var recording: File
    private lateinit var cleaner: TagScratchCleaner

    @Before
    fun setUp() {
        scratchDir = tempFolder.newFolder("scratch")
        recording = File(tempFolder.newFolder("shared"), "Record-1.opus").apply { writeText(ORIGINAL) }
        cleaner = TagScratchCleaner(ScratchDirProvider { scratchDir }, indexer, recordDocuments)
    }

    /** Tags [recording] with [tagged], then fails to write it back after cutting the file short. */
    private fun failWriteBackMidway(tagged: String = TAGGED) {
        recording.tagThroughScratch(
            scratchDir,
            overwrite = { _, target ->
                target.writeText("")
                throw IOException("write failed")
            },
        ) { target ->
            target.writeText(tagged)
            true
        }
    }

    /** Tags [recording] with [tagged], then fails to write it back before touching the file. */
    private fun failWriteBackAtOnce(tagged: String) {
        recording.tagThroughScratch(scratchDir, overwrite = { _, _ -> throw IOException("no access") }) { target ->
            target.writeText(tagged)
            true
        }
    }

    private fun copy(): File = scratchDir.listFiles()!!.single { it.name.startsWith(UNRESTORED_PREFIX) && !it.name.endsWith(ORIGIN_SUFFIX) }

    private fun note(): File = RescueOrigin.noteFor(copy())

    private fun scratchFiles() = scratchDir.list()!!.sorted()

    // ── the note ──────────────────────────────────────────────────────────────

    @Test
    fun `a copy that could not be written back is kept with a note of where it belongs`() {
        failWriteBackMidway()

        assertEquals(RescueOrigin(recording.absolutePath, 0, recording.lastModified()), RescueOrigin.readBeside(copy()))
        assertEquals(2, scratchFiles().size)
    }

    // ── isRestorePending ─────────────────────────────────────────────────────

    @Test
    fun `a restore is pending for the recording a failed write back cut short`() {
        failWriteBackMidway()

        assertTrue(cleaner.isRestorePending(recording.absolutePath))
        assertFalse(cleaner.isRestorePending(File(recording.parentFile, "Record-2.opus").absolutePath))
    }

    @Test
    fun `no restore is pending once the copy is back`() {
        failWriteBackMidway()
        cleaner.restoreUnrestored()

        assertFalse(cleaner.isRestorePending(recording.absolutePath))
    }

    @Test
    fun `no restore is pending for a recording changed since, which restore would leave alone`() {
        failWriteBackMidway()
        recording.writeText("recorded over since")

        assertFalse(cleaner.isRestorePending(recording.absolutePath))
    }

    // ── putting the copy back ─────────────────────────────────────────────────

    @Test
    fun `puts the copy back over the recording the failed write left cut short`() {
        failWriteBackMidway()
        assertEquals("", recording.readText())

        val restored = cleaner.restoreUnrestored()

        assertEquals(1, restored)
        assertEquals(TAGGED, recording.readText())
        assertTrue("the copy and its note are gone: ${scratchFiles()}", scratchFiles().isEmpty())
        verify(exactly = 1) { indexer.index(recording) }
    }

    @Test
    fun `puts the copy back over a document the failed write back left cut short`() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecord-2.m4a"
        val copy = File(scratchDir, "${UNRESTORED_PREFIX}1_Record-2.m4a").apply { writeText(TAGGED) }
        RescueOrigin(document, 0, 123L).saveBeside(copy)
        var documentLength = 0L
        every { recordDocuments.length(document) } answers { documentLength }
        every { recordDocuments.lastModified(document) } returns 123L
        every { recordDocuments.overwriteWith(document, any()) } answers { documentLength = secondArg<File>().length() }

        val restored = cleaner.restoreUnrestored()

        assertEquals(1, restored)
        verify(exactly = 1) { recordDocuments.overwriteWith(document, any()) }
        assertTrue("the copy and its note are gone: ${scratchFiles()}", scratchFiles().isEmpty())
    }

    @Test
    fun `leaves the copy of a document that changed since alone`() {
        val document = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecord-3.m4a"
        val copy = File(scratchDir, "${UNRESTORED_PREFIX}1_Record-3.m4a").apply { writeText(TAGGED) }
        RescueOrigin(document, 0, 123L).saveBeside(copy)
        every { recordDocuments.length(document) } returns 0L
        every { recordDocuments.lastModified(document) } returns 456L

        assertEquals(0, cleaner.restoreUnrestored())
        verify(exactly = 0) { recordDocuments.overwriteWith(any(), any()) }
        assertTrue(copy.exists())
    }

    @Test
    fun `restores a copy that is too old to keep instead of deleting it`() {
        failWriteBackMidway()
        val later = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(40)

        cleaner.cleanUp(now = later)

        assertEquals(TAGGED, recording.readText())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `applies the tags when the failed write left the recording whole but shorter`() {
        failWriteBackAtOnce(tagged = TAGGED)

        assertEquals(1, cleaner.restoreUnrestored())

        assertEquals(TAGGED, recording.readText())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `deletes the copy without touching a recording that the failed write left whole and longer`() {
        failWriteBackAtOnce(tagged = "tagged")
        val modifiedBefore = recording.lastModified()

        assertEquals(1, cleaner.restoreUnrestored())

        assertEquals(ORIGINAL, recording.readText())
        assertEquals(modifiedBefore, recording.lastModified())
        assertTrue(scratchFiles().isEmpty())
        verify(exactly = 0) { indexer.index(any()) }
    }

    // ── when the recording is not the one the copy belongs to ─────────────────

    @Test
    fun `leaves the copy alone when the recording was changed after the failure`() {
        failWriteBackMidway()
        val modifiedByFailure = recording.lastModified()
        recording.writeText("a new recording")
        recording.setLastModified(modifiedByFailure + 10_000)

        assertEquals(0, cleaner.restoreUnrestored())

        assertEquals("a new recording", recording.readText())
        assertEquals(TAGGED, copy().readText())
        verify(exactly = 0) { indexer.index(any()) }
    }

    @Test
    fun `leaves the copy alone when only the recording's modification time differs`() {
        failWriteBackMidway()
        val modifiedByFailure = recording.lastModified()
        recording.setLastModified(modifiedByFailure + 10_000)

        assertEquals(0, cleaner.restoreUnrestored())

        assertEquals("", recording.readText())
        assertEquals(TAGGED, copy().readText())
    }

    @Test
    fun `does not bring back a recording that is gone`() {
        failWriteBackMidway()
        recording.delete()

        assertEquals(0, cleaner.restoreUnrestored())

        assertFalse(recording.exists())
        assertEquals(TAGGED, copy().readText())
    }

    @Test
    fun `leaves a copy that has no note of where it came from`() {
        failWriteBackMidway()
        note().delete()

        assertEquals(0, cleaner.restoreUnrestored())

        assertEquals("", recording.readText())
        assertEquals(TAGGED, copy().readText())
    }

    @Test
    fun `leaves a copy whose note cannot be read`() {
        failWriteBackMidway()
        note().writeText("${recording.absolutePath}\nnot a number\n")

        assertEquals(0, cleaner.restoreUnrestored())

        assertEquals("", recording.readText())
    }

    // ── when putting the copy back fails ──────────────────────────────────────

    @Test
    fun `keeps the copy when the restore fails and puts it back at the next start`() {
        failWriteBackMidway()

        val restoredFirst = cleaner.restoreUnrestored(overwrite = { _, target ->
            target.writeText("par")
            throw IOException("disk full")
        })

        assertEquals(0, restoredFirst)
        assertEquals("par", recording.readText())
        assertEquals(TAGGED, copy().readText())

        assertEquals("the next start still recognises the recording", 1, cleaner.restoreUnrestored())
        assertEquals(TAGGED, recording.readText())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `keeps the copy when the restore writes less than it should without failing`() {
        failWriteBackMidway()

        val restored = cleaner.restoreUnrestored(overwrite = { _, target -> target.writeText("par") })

        assertEquals(0, restored)
        assertEquals(TAGGED, copy().readText())
        verify(exactly = 0) { indexer.index(any()) }
        assertEquals(1, cleaner.restoreUnrestored())
        assertEquals(TAGGED, recording.readText())
    }

    // ── notes and the age limit ───────────────────────────────────────────────

    @Test
    fun `deletes the note together with a copy that is too old and cannot be restored`() {
        failWriteBackMidway()
        recording.delete()
        val later = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(40)

        cleaner.cleanUp(now = later)

        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `keeps a copy and its note while they are young`() {
        failWriteBackMidway()
        recording.delete()

        assertEquals(0, cleaner.deleteStale())

        assertEquals(2, scratchFiles().size)
    }

    @Test
    fun `deletes a note whose copy is gone`() {
        File(scratchDir, "${UNRESTORED_PREFIX}1700000000000_Record-1.opus$ORIGIN_SUFFIX").writeText("x")

        assertEquals(0, cleaner.deleteStale())

        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `restore touches nothing but unrestored copies`() {
        File(scratchDir, "${TAGGING_PREFIX}Record-1.opus").writeText("working")
        File(scratchDir, "Record-1_raw.aac").writeText("raw")

        assertEquals(0, cleaner.restoreUnrestored())

        assertEquals(listOf("Record-1_raw.aac", "${TAGGING_PREFIX}Record-1.opus"), scratchFiles())
    }

    private companion object {
        const val ORIGINAL = "original-audio"
        const val TAGGED = "original-audio+tags"
    }
}
