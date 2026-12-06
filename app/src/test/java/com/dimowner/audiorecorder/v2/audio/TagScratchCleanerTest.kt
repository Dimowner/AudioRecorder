package com.dimowner.audiorecorder.v2.audio

import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class TagScratchCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val now = 1_800_000_000_000L
    private val day = TimeUnit.DAYS.toMillis(1)

    private lateinit var scratchDir: File

    @Before
    fun setUp() {
        scratchDir = tempFolder.newFolder("scratch")
    }

    private fun cleaner(dir: File? = scratchDir) =
        TagScratchCleaner(ScratchDirProvider { dir }, mockk<MediaStoreIndexer>(relaxed = true), mockk<RecordDocuments>(relaxed = true))

    private fun scratchFile(name: String, ageMillis: Long): File =
        File(scratchDir, name).apply {
            writeText("audio")
            setLastModified(now - ageMillis)
        }

    private fun remaining() = scratchDir.list()!!.sorted()

    @Test
    fun `deletes a rescue copy and a working copy older than the limit`() {
        scratchFile("unrestored_1700000000000_Record-1.opus", 31 * day)
        scratchFile("tagging_Record-2.opus", 31 * day)

        val deleted = cleaner().deleteStale(now)

        assertEquals(2, deleted)
        assertTrue(remaining().isEmpty())
    }

    @Test
    fun `keeps a rescue copy and a working copy younger than the limit`() {
        scratchFile("unrestored_1700000000000_Record-1.opus", 29 * day)
        scratchFile("tagging_Record-2.opus", day / 2)

        val deleted = cleaner().deleteStale(now)

        assertEquals(0, deleted)
        assertEquals(listOf("tagging_Record-2.opus", "unrestored_1700000000000_Record-1.opus"), remaining())
    }

    @Test
    fun `a file exactly as old as the limit is kept`() {
        scratchFile("unrestored_1700000000000_Record-1.opus", TagScratchCleaner.MAX_AGE_MILLIS)
        scratchFile("unrestored_1700000000001_Record-1.opus", TagScratchCleaner.MAX_AGE_MILLIS + 1)

        cleaner().deleteStale(now)

        assertEquals(listOf("unrestored_1700000000000_Record-1.opus"), remaining())
    }

    @Test
    fun `leaves old files that other features keep in scratch`() {
        val others = listOf("Record-1_raw.aac", "Record-1.m4a.aacidx", "Record-1_restored.m4a", "recording.pcm")
        others.forEach { scratchFile(it, 365 * day) }
        scratchFile("unrestored_1700000000000_Record-1.opus", 365 * day)

        val deleted = cleaner().deleteStale(now)

        assertEquals(1, deleted)
        assertEquals(others.sorted(), remaining())
    }

    @Test
    fun `a file whose clock is ahead of now is kept`() {
        scratchFile("unrestored_1700000000000_Record-1.opus", -3 * day)

        assertEquals(0, cleaner().deleteStale(now))
    }

    @Test
    fun `does not touch a directory that happens to carry the prefix`() {
        val directory = File(scratchDir, "tagging_folder").apply { mkdir() }
        File(directory, "inner.opus").writeText("audio")
        directory.setLastModified(now - 365 * day)

        assertEquals(0, cleaner().deleteStale(now))
        assertTrue(File(directory, "inner.opus").exists())
    }

    @Test
    fun `does nothing when there is no scratch directory`() {
        assertEquals(0, cleaner(dir = null).deleteStale(now))
    }

    @Test
    fun `does nothing when the scratch directory is gone`() {
        assertEquals(0, cleaner(dir = File(scratchDir, "missing")).deleteStale(now))
    }

    @Test
    fun `cleanUpSafely deletes what is old with the real clock`() {
        val old = scratchFile("unrestored_1700000000000_Record-1.opus", 0).apply {
            setLastModified(System.currentTimeMillis() - 40 * day)
        }
        val recent = scratchFile("tagging_Record-2.opus", 0).apply {
            setLastModified(System.currentTimeMillis())
        }

        cleaner().cleanUpSafely()

        assertTrue(!old.exists())
        assertTrue(recent.exists())
    }
}
