package com.dimowner.audiorecorder.v2.data

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * The shared Recordings folder stopping working while the app runs. The resolved directory is
 * cached, and before NEW-2 nothing resolved it again: a folder replaced by a file failed every
 * recording, a deleted one had them refused as if the disk were full, and a fallback stayed in
 * place, recordings unmoved, until the app was restarted.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class FileDataSourceImplRecordingDirTest {

    private lateinit var prefs: PrefsV2
    private lateinit var fileDataSource: FileDataSourceImpl
    private lateinit var sharedDir: File

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = mockk(relaxed = true)
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        fileDataSource = FileDataSourceImpl(
            context = context,
            prefs = prefs,
            scratchDirProvider = ScratchDirProvider { null },
            recordDocuments = mockk(relaxed = true),
        )
        sharedDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_RECORDINGS),
            "AudioRecorder",
        )
    }

    @After
    fun tearDown() {
        sharedDir.deleteRecursively()
    }

    @Test
    fun `a working shared folder is used as it is`() {
        assertEquals(sharedDir, fileDataSource.getRecordingDir())
        assertFalse(fileDataSource.isUsingFallbackDirectory())

        val file = fileDataSource.createRecordFile("Record-1.m4a")

        assertEquals(sharedDir, file.parentFile)
    }

    @Test
    fun `a shared folder replaced by a file falls back to the app folder instead of failing`() {
        assertEquals(sharedDir, fileDataSource.getRecordingDir())
        replaceWithFile(sharedDir)

        val file = fileDataSource.createRecordFile("Record-1.m4a")

        assertTrue(file.exists())
        assertNotEquals(sharedDir, file.parentFile)
        assertTrue(fileDataSource.isUsingFallbackDirectory())
        // What is recorded meanwhile has to be moved into the shared folder once it works.
        verify { prefs.isRecordsStorageMigrated = false }
        assertEquals(null, fileDataSource.getRecordsDestination())
    }

    @Test
    fun `the space check sees a shared folder replaced by a file and falls back`() {
        assertEquals(sharedDir, fileDataSource.getRecordingDir())
        replaceWithFile(sharedDir)

        assertTrue(fileDataSource.getAvailableSpace() > 0)
        assertTrue(fileDataSource.isUsingFallbackDirectory())
    }

    @Test
    fun `a deleted shared folder is recreated, not reported as a full disk`() {
        assertEquals(sharedDir, fileDataSource.getRecordingDir())
        assertTrue(sharedDir.deleteRecursively())

        assertTrue(fileDataSource.getAvailableSpace() > 0)
        assertTrue(sharedDir.isDirectory)
        assertFalse(fileDataSource.isUsingFallbackDirectory())
        assertEquals(sharedDir, fileDataSource.createRecordFile("Record-1.m4a").parentFile)
    }

    @Test
    fun `a fallback resolved again once the shared folder works goes back to it`() {
        assertEquals(sharedDir, fileDataSource.getRecordingDir())
        replaceWithFile(sharedDir)
        fileDataSource.createRecordFile("Record-1.m4a")
        assertTrue(fileDataSource.isUsingFallbackDirectory())

        assertTrue(sharedDir.delete())
        // What HomeActivity does on resume while the fallback lasts.
        fileDataSource.invalidateRecordingDir()

        assertFalse(fileDataSource.isUsingFallbackDirectory())
        val destination = fileDataSource.getRecordsDestination() as RecordsDestination.Directory
        assertEquals(sharedDir, destination.dir)
    }

    @Test
    fun `every recording format lands where it did before routing by audio type`() {
        val nonAudioDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "AudioRecorder",
        )
        try {
            listOf("m4a", "wav", "mp3", "flac", "opus").forEach { extension ->
                val file = fileDataSource.createRecordFile("Record-1.$extension")
                assertEquals(extension, sharedDir, file.parentFile)
            }
            assertEquals(nonAudioDir, fileDataSource.createRecordFile("Record-1.3gp").parentFile)
        } finally {
            nonAudioDir.deleteRecursively()
        }
    }

    @Test
    fun `while the app folder stands in for shared storage it takes every name`() {
        val nonAudioDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "AudioRecorder",
        )
        try {
            // Neither shared folder can take a file: the companion one must not be tried.
            sharedDir.mkdirs()
            replaceWithFile(sharedDir)
            nonAudioDir.mkdirs()
            replaceWithFile(nonAudioDir)

            listOf("Imported", "Imported.mp4", "Record-1.3gp", "Record-1.m4a").forEach { name ->
                val file = fileDataSource.createRecordFile(name)
                assertTrue(name, fileDataSource.isUsingFallbackDirectory())
                assertEquals(name, fileDataSource.getRecordingDir(), file.parentFile)
                assertTrue(name, file.isFile)
            }
        } finally {
            nonAudioDir.deleteRecursively()
        }
    }

    @Test
    fun `a record moved into the companion directory is not lost`() {
        val nonAudioDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "AudioRecorder",
        )
        try {
            val destination = fileDataSource.getRecordsDestination() as RecordsDestination.Directory
            assertEquals(nonAudioDir, destination.nonAudioDir)
            val moved = File(destination.dirFor("Record-12.m4a.del"), "Record-12.m4a.del")
            assertEquals(nonAudioDir, moved.parentFile)
            moved.parentFile!!.mkdirs()
            moved.writeText("x")

            assertEquals(emptySet<String>(), fileDataSource.findMissingRecordFiles(listOf(moved.absolutePath)))
        } finally {
            nonAudioDir.deleteRecursively()
        }
    }

    private fun replaceWithFile(dir: File) {
        assertTrue(dir.deleteRecursively())
        assertTrue(dir.createNewFile())
    }
}
