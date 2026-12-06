package com.dimowner.audiorecorder.v2.data.migration

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import timber.log.Timber
import java.io.File

/**
 * MediaProvider lets only audio types into the shared audio directory: it refuses a `.3gp` (video),
 * a V1 trash file (`.m4a.del`, no type) and a file without an extension with EPERM. So
 * [RecordsStorageMover] puts such recordings in the destination's
 * [RecordsDestination.Directory.nonAudioDir]. Left alone, every one of them failed the migration,
 * and failed it again on each retry.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [Build.VERSION_CODES.R])
class RecordsStorageMoverNonAudioDirTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** Failures logged as unexpected, at error level with an exception. */
    private val reported = mutableListOf<Throwable>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (priority >= Log.ERROR && t != null) reported += t
        }
    }

    private val recordDao = mockk<RecordDao>()
    private val mediaStoreIndexer = mockk<MediaStoreIndexer>(relaxed = true)
    private val recordDocuments = mockk<RecordDocuments>(relaxed = true)
    private lateinit var journal: MoveJournal
    private val recordHolds = RecordHolds()
    private val tagScratchCleaner = mockk<TagScratchCleaner>(relaxed = true)
    private lateinit var mover: RecordsStorageMover

    private lateinit var sourceDir: File
    private lateinit var audioDir: File
    private lateinit var nonAudioDir: File
    private lateinit var destination: RecordsDestination.Directory

    @Before
    fun setUp() {
        journal = FileMoveJournal(File(tempFolder.root, "move-journal"))
        mover = RecordsStorageMover(
            recordDao, mediaStoreIndexer, recordDocuments, journal, recordHolds, tagScratchCleaner,
            ScratchDirProvider { null }, FileMoveFailureLedger(File(tempFolder.root, "move-failures"), versionCode = 1),
        )
        sourceDir = tempFolder.newFolder("private")
        audioDir = tempFolder.newFolder("Music", "AudioRecorder")
        // Not created up front: like Documents/AudioRecorder, it appears on first use.
        nonAudioDir = File(tempFolder.root, "Documents/AudioRecorder")
        destination = RecordsDestination.Directory(audioDir, nonAudioDir)
        Timber.plant(tree)
    }

    @After
    fun tearDown() {
        Timber.uproot(tree)
        // A refusal is staged with a read-only directory; TemporaryFolder could not clean it up.
        audioDir.setWritable(true)
        nonAudioDir.setWritable(true)
    }

    /** Shared storage refusing every file in [dir], as MediaProvider does with a name it will not take. */
    private fun refuseCreatesIn(dir: File) {
        dir.mkdirs()
        assertTrue(dir.setWritable(false))
    }

    private fun recordFile(name: String): File = File(sourceDir, name).apply { writeText("audio-bytes") }

    private fun entity(id: Long = 1L, path: String, format: String = File(path).extension) = RecordEntity(
        id = id,
        name = File(path).nameWithoutExtension,
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = path,
        format = format,
        size = File(path).length(),
        sampleRate = 16000,
        channelCount = 1,
        bitrate = 12000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = intArrayOf(1, 2, 3),
    )

    @Test
    fun `a 3gp is moved into the companion directory and the record follows it`() {
        val source = recordFile("Record-1.3gp")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        val target = File(nonAudioDir, "Record-1.3gp")
        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals("audio-bytes", target.readText())
        assertEquals(target.absolutePath, updated.captured)
        assertFalse("the source must be gone once the row is updated", source.exists())
        assertTrue("nothing may land in the audio directory", audioDir.list()!!.isEmpty())
    }

    @Test
    fun `an m4a still goes to the audio directory and leaves the companion directory uncreated`() {
        val source = recordFile("Record-2.m4a")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(File(audioDir, "Record-2.m4a").absolutePath, updated.captured)
        assertFalse("an empty Documents folder would be clutter", nonAudioDir.exists())
    }

    @Test
    fun `a 3gp already in the companion directory is left alone`() {
        nonAudioDir.mkdirs()
        val alreadyThere = File(nonAudioDir, "Record-3.3gp").apply { writeText("x") }

        val outcome = mover.move(
            entity(path = alreadyThere.absolutePath), destination, inFlightRecordId = -1L,
        )

        // Were it moved again, a -1 copy would land beside it on every run and the migration would
        // never see a clean pass.
        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        assertEquals(listOf("Record-3.3gp"), nonAudioDir.list()!!.toList())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
    }

    @Test
    fun `pendingPages does not offer a record that sits in either directory`() {
        nonAudioDir.mkdirs()
        val inAudioDir = File(audioDir, "Record-4.m4a").apply { writeText("x") }
        val inNonAudioDir = File(nonAudioDir, "Record-5.3gp").apply { writeText("x") }
        val stillPrivate = recordFile("Record-6.3gp")
        every { recordDao.getRecordsPageAfterId(Long.MIN_VALUE, any()) } returns listOf(
            entity(id = 4L, path = inAudioDir.absolutePath),
            entity(id = 5L, path = inNonAudioDir.absolutePath),
            entity(id = 6L, path = stillPrivate.absolutePath),
        )

        val pages = mover.pendingPages(destination).toList()

        assertEquals(listOf(6L), pages.single().pending.map { it.id })
    }

    @Test
    fun `without a companion directory a 3gp is placed with the others as before`() {
        val source = recordFile("Record-7.3gp")
        every { recordDao.updateRecordPath(any(), any(), any()) } returns 1

        val outcome = mover.move(
            entity(path = source.absolutePath), RecordsDestination.Directory(audioDir), inFlightRecordId = -1L,
        )

        // Private storage takes any file, so nothing is diverted there.
        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertTrue(File(audioDir, "Record-7.3gp").exists())
    }

    @Test
    fun `a name clash in the companion directory is resolved with a suffix, not an overwrite`() {
        nonAudioDir.mkdirs()
        File(nonAudioDir, "Record-8.3gp").writeText("unrelated-existing-file")
        val source = recordFile("Record-8.3gp")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals("unrelated-existing-file", File(nonAudioDir, "Record-8.3gp").readText())
        assertEquals(File(nonAudioDir, "Record-8-1.3gp").absolutePath, updated.captured)
    }

    @Test
    fun `a V1 trash file is moved into the companion directory`() {
        val source = recordFile("Record-9.m4a.del")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(File(nonAudioDir, "Record-9.m4a.del").absolutePath, updated.captured)
        assertTrue(audioDir.list()!!.isEmpty())
    }

    @Test
    fun `a file without an extension is moved into the companion directory`() {
        val source = recordFile("Record-10")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(File(nonAudioDir, "Record-10").absolutePath, updated.captured)
    }

    @Test
    fun `an audio file the audio directory refuses anyway is moved into the companion directory`() {
        val source = recordFile("Record-11.m4a")
        refuseCreatesIn(audioDir)
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        val target = File(nonAudioDir, "Record-11.m4a")
        assertEquals(target.absolutePath, updated.captured)
        assertEquals("audio-bytes", target.readText())
        assertFalse(source.exists())
        // Handled, so a breadcrumb, not a non-fatal.
        assertEquals(emptyList<Throwable>(), reported)
    }

    @Test
    fun `a record both directories refuse fails and stays where it is`() {
        val source = recordFile("Record-12.m4a")
        refuseCreatesIn(audioDir)
        refuseCreatesIn(nonAudioDir)

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.FAILED, outcome)
        assertEquals("audio-bytes", source.readText())
        verify(exactly = 0) { recordDao.updateRecordPath(any(), any(), any()) }
        assertTrue(audioDir.list()!!.isEmpty())
        assertTrue(nonAudioDir.list()!!.isEmpty())
        assertNull("nothing was copied, so nothing is left to clean up", journal.interrupted())
        // Unexpected once both refused: reported once, not once by createFile and again here.
        assertEquals(1, reported.size)
    }

    @Test
    fun `a name with characters shared storage refuses is moved under a name it takes`() {
        val source = recordFile("Meeting 10:30?.m4a")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(entity(path = source.absolutePath), destination, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(File(audioDir, "Meeting 10_30_.m4a").absolutePath, updated.captured)
        assertFalse(source.exists())
    }

    @Test
    fun `a move into private storage keeps the name as it is`() {
        val source = recordFile("Meeting 10:30?.m4a")
        val updated = slot<String>()
        every { recordDao.updateRecordPath(any(), any(), capture(updated)) } returns 1

        val outcome = mover.move(
            entity(path = source.absolutePath), RecordsDestination.Directory(audioDir), inFlightRecordId = -1L,
        )

        assertEquals(RecordsStorageMover.Outcome.MOVED, outcome)
        assertEquals(File(audioDir, "Meeting 10:30?.m4a").absolutePath, updated.captured)
    }
}
