package com.dimowner.audiorecorder.v2.data

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.MediaStoreTestSupport.audioRows
import com.dimowner.audiorecorder.v2.data.MediaStoreTestSupport.waitFor
import com.dimowner.audiorecorder.v2.data.extensions.getPublicRecordsStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.getScratchDir
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import com.dimowner.audiorecorder.v2.data.migration.RecordHolds
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.AppDatabase
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The trash against the real thing, as the app: Room, the file operations of [FileDataSourceImpl],
 * MediaStore, and files in the public recordings directory that other apps read. What the JVM tests
 * cannot say is whether the platform lets the app do the renames the trash relies on, and what other
 * apps then see.
 */
@RunWith(AndroidJUnit4::class)
class RecordsTrashInstrumentedTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: AppDatabase
    private lateinit var recordDao: RecordDao
    private lateinit var trash: RecordsTrash
    private lateinit var sharedDir: File
    private val created = mutableListOf<File>()
    private val indexer = MediaStoreIndexer(context)

    @Before
    fun setUp() {
        assumeTrue("shared storage is not writable", hasSharedStorageWritePermission(context))
        sharedDir = getPublicRecordsStorageDir() ?: run {
            assumeTrue("no public recordings directory", false)
            error("unreachable")
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        recordDao = db.recordDao()
        val prefs = mockk<PrefsV2>(relaxed = true)
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        val fileDataSource = FileDataSourceImpl(context, prefs, ScratchDirProvider { getScratchDir(context) }, RecordDocuments(context))
        val tagScratchCleaner = mockk<TagScratchCleaner>()
        every { tagScratchCleaner.isRestorePending(any()) } returns false
        trash = RecordsTrash(recordDao, fileDataSource, indexer, RecordHolds(), tagScratchCleaner)
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        created.forEach { file ->
            listOf(file, File(file.parentFile, trashedFileName(file.name)), File(file.parentFile, "${file.nameWithoutExtension}-1.${file.extension}"))
                .forEach { candidate ->
                    candidate.delete()
                    indexer.remove(candidate.absolutePath)
                }
        }
    }

    @Test
    fun trashingHidesTheRecordingFromOtherAppsAndRestoringBringsItBack() {
        val file = newIndexedRecording()
        val id = recordDao.insertRecord(entity(file))

        assertTrue(trash.trash(recordDao.getRecordById(id)!!, canHideFile = true))

        val hidden = File(sharedDir, trashedFileName(file.name))
        assertTrue("the file is kept, under its hidden name", hidden.exists())
        assertEquals("the audio is untouched", MediaStoreTestSupport.WAV_SIZE.toLong(), hidden.length())
        assertFalse(file.exists())
        assertTrue("other apps no longer list it", waitFor { audioRows(context, file.name) == 0 })
        assertEquals(0, audioRows(context, hidden.name))
        val trashed = recordDao.getRecordById(id)!!
        assertTrue(trashed.isMovedToRecycle)
        assertEquals("the record follows its file", hidden.absolutePath, trashed.path)

        assertTrue(trash.restore(trashed))

        assertTrue(file.exists())
        assertFalse(hidden.exists())
        assertTrue("other apps list it again", waitFor { audioRows(context, file.name) == 1 })
        val restored = recordDao.getRecordById(id)!!
        assertFalse(restored.isMovedToRecycle)
        assertEquals(file.absolutePath, restored.path)
    }

    @Test
    fun theSweepHidesRecordingsThatWereTrashedBeforeFilesWereHidden() {
        val file = newIndexedRecording()
        // The flag alone, as every trashed recording was until now.
        val id = recordDao.insertRecord(entity(file).copy(isMovedToRecycle = true, removed = 1_000L))

        assertEquals(1, trash.hideAll())

        val hidden = File(sharedDir, trashedFileName(file.name))
        assertTrue(hidden.exists())
        assertTrue("other apps no longer list it", waitFor { audioRows(context, file.name) == 0 })
        assertEquals(hidden.absolutePath, recordDao.getRecordById(id)!!.path)
    }

    @Test
    fun aRecordingTrashedWhileInUseIsHiddenWhenItIsReleased() {
        val file = newIndexedRecording()
        val id = recordDao.insertRecord(entity(file))

        assertTrue(trash.trash(recordDao.getRecordById(id)!!, canHideFile = false))
        assertTrue("still where it was while in use", file.exists())

        assertTrue(trash.hideIfTrashed(id))

        assertFalse(file.exists())
        assertTrue(File(sharedDir, trashedFileName(file.name)).exists())
        assertTrue(waitFor { audioRows(context, file.name) == 0 })
    }

    @Test
    fun restoringNeverReplacesARecordingMadeSinceUnderTheSameName() {
        val file = newIndexedRecording()
        val id = recordDao.insertRecord(entity(file))
        trash.trash(recordDao.getRecordById(id)!!, canHideFile = true)
        // A new recording takes the name while the old one is in the trash.
        file.writeText("a newer recording")

        assertTrue(trash.restore(recordDao.getRecordById(id)!!))

        assertEquals("a newer recording", file.readText())
        val restored = File(recordDao.getRecordById(id)!!.path)
        assertEquals("${file.nameWithoutExtension}-1.${file.extension}", restored.name)
        assertEquals(MediaStoreTestSupport.WAV_SIZE.toLong(), restored.length())
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private fun newIndexedRecording(): File {
        val file = File(sharedDir, "trash-test-${UUID.randomUUID()}.wav")
        file.writeBytes(MediaStoreTestSupport.wav())
        created += file
        MediaStoreTestSupport.scan(context, file)
        assertTrue("MediaStore never listed ${file.name}", waitFor { audioRows(context, file.name) == 1 })
        return file
    }

    private fun entity(file: File) = RecordEntity(
        name = file.nameWithoutExtension,
        duration = 1000L,
        created = 1L,
        added = 1L,
        removed = Long.MAX_VALUE,
        path = file.absolutePath,
        format = "wav",
        size = file.length(),
        sampleRate = 8000,
        channelCount = 1,
        bitrate = 0,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = IntArray(4),
    )
}
