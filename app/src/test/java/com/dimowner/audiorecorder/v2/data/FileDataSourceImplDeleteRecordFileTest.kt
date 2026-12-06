package com.dimowner.audiorecorder.v2.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * [FileDataSourceImpl.deleteRecordFile] for plain files: a file that is already gone counts as
 * deleted, so deleting a recording whose file another app removed does not fail (NEW-3).
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class FileDataSourceImplDeleteRecordFileTest {

    private lateinit var fileDataSource: FileDataSourceImpl
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        dir = File(context.cacheDir, "delete_record_file_test").apply { mkdirs() }
        fileDataSource = FileDataSourceImpl(
            context = context,
            prefs = mockk(relaxed = true),
            scratchDirProvider = ScratchDirProvider { null },
            recordDocuments = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        dir.setWritable(true)
        dir.deleteRecursively()
    }

    @Test
    fun `an existing file is deleted`() {
        val file = File(dir, "Record-1.m4a").apply { writeText("audio") }

        assertTrue(fileDataSource.deleteRecordFile(file.absolutePath))
        assertFalse(file.exists())
    }

    @Test
    fun `a file that is already gone counts as deleted`() {
        val file = File(dir, "Record-2.m4a")

        assertTrue(fileDataSource.deleteRecordFile(file.absolutePath))
    }

    @Test
    fun `a file that cannot be deleted is a failure`() {
        val file = File(dir, "Record-3.m4a").apply { writeText("audio") }
        // Without write permission on its folder the file cannot be unlinked.
        assertTrue(dir.setWritable(false))

        assertFalse(fileDataSource.deleteRecordFile(file.absolutePath))
        assertTrue(file.exists())
    }
}
