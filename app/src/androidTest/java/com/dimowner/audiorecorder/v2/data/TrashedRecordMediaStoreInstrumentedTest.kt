package com.dimowner.audiorecorder.v2.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dimowner.audiorecorder.v2.data.extensions.getPublicRecordsStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.dimowner.audiorecorder.v2.data.MediaStoreTestSupport.WAV_SIZE
import java.io.File
import java.util.UUID

/**
 * What a trashed recording looks like to other apps, as the app itself in the real public
 * recordings directory: renamed to its [trashedFileName], it must drop out of MediaStore's audio
 * collection, and it must come back when it is renamed back.
 *
 * This is the premise of hiding trashed recordings by renaming them, and it is platform behaviour
 * that differs with the API level: from Android 11 MediaProvider follows renames through FUSE,
 * before that it only hears of a file when told, and the legacy scanner has its own idea of what
 * is hidden. A JVM test cannot say anything about it.
 */
@RunWith(AndroidJUnit4::class)
class TrashedRecordMediaStoreInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val indexer = MediaStoreIndexer(context)
    private lateinit var sharedDir: File
    private val created = mutableListOf<File>()

    @Before
    fun setUp() {
        assumeTrue("shared storage is not writable", hasSharedStorageWritePermission(context))
        sharedDir = getPublicRecordsStorageDir() ?: run {
            assumeTrue("no public recordings directory", false)
            error("unreachable")
        }
    }

    @After
    fun tearDown() {
        created.forEach { file ->
            // Both names, whichever the test stopped at.
            file.delete()
            File(file.parentFile, trashedFileName(file.name)).delete()
            indexer.remove(file.absolutePath)
            indexer.remove(File(file.parentFile, trashedFileName(file.name)).absolutePath)
        }
    }

    @Test
    fun aVisibleRecordingIsInTheAudioCollection() {
        val file = newIndexedRecording()

        assertEquals("precondition: other apps see the recording", 1, audioRows(file.name))
    }

    @Test
    fun aRecordingRenamedToItsTrashedNameDisappearsFromTheAudioCollection() {
        val file = newIndexedRecording()
        val hidden = File(file.parentFile, trashedFileName(file.name))

        assertTrue("rename to the trashed name", file.renameTo(hidden))
        indexer.remove(file.absolutePath)

        assertTrue("the file itself must survive the cleanup of the old row", hidden.exists())
        assertTrue("no row for the old name", waitFor { audioRows(file.name) == 0 })
        assertTrue("no row for the trashed name", waitFor { audioRows(hidden.name) == 0 })
        assertEquals("the audio bytes are intact", WAV_SIZE, hidden.length().toInt())
    }

    @Test
    fun aScanOfTheTrashedFileDoesNotBringItBack() {
        val file = newIndexedRecording()
        val hidden = File(file.parentFile, trashedFileName(file.name))
        assertTrue(file.renameTo(hidden))
        indexer.remove(file.absolutePath)

        // What a later media scan of the folder would do to it.
        scan(hidden)

        assertTrue("no audio row for the trashed name", waitFor { audioRows(hidden.name) == 0 })
        assertEquals("nor for the original name", 0, audioRows(file.name))
    }

    @Test
    fun aRecordingRenamedBackIsInTheAudioCollectionAgain() {
        val file = newIndexedRecording()
        val hidden = File(file.parentFile, trashedFileName(file.name))
        assertTrue(file.renameTo(hidden))
        indexer.remove(file.absolutePath)
        assertTrue(waitFor { audioRows(file.name) == 0 })

        assertTrue("rename back", hidden.renameTo(file))
        indexer.reindex(hidden.absolutePath, file)

        assertTrue("other apps see it again", waitFor { audioRows(file.name) == 1 })
        assertEquals("and only once", 1, audioRows(file.name))
        assertFalse("no hidden leftover", hidden.exists())
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** A small valid WAV in the public recordings directory, scanned so MediaStore lists it. */
    private fun newIndexedRecording(): File {
        val file = File(sharedDir, "trash-hide-test-${UUID.randomUUID()}.wav")
        file.writeBytes(MediaStoreTestSupport.wav())
        created += file
        scan(file)
        assertTrue("MediaStore never listed ${file.name}", waitFor { audioRows(file.name) == 1 })
        return file
    }

    private fun scan(file: File) = MediaStoreTestSupport.scan(context, file)

    private fun audioRows(displayName: String): Int = MediaStoreTestSupport.audioRows(context, displayName)

    private fun waitFor(condition: () -> Boolean): Boolean = MediaStoreTestSupport.waitFor(condition = condition)
}
