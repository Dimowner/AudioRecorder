package com.dimowner.audiorecorder.v2.data

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaScannerConnection
import java.io.File

/**
 * Which MediaStore rows [MediaStoreIndexer.remove] drops. Up to API 29 the scanner files a `.3gp`
 * as video, so a removal from the audio collection left a trashed, deleted, renamed or moved
 * `.3gp` listed in other apps (NEW-4). Deleting a row deletes its file as well, so a path where a
 * file still is must be left alone.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [29])
class MediaStoreIndexerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val resolver = mockk<ContentResolver>(relaxed = true)
    private lateinit var indexer: MediaStoreIndexer

    @Before
    fun setUp() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getContentResolver(): ContentResolver = resolver
        }
        indexer = MediaStoreIndexer(context)
    }

    @Test
    fun `remove deletes the row from the Files collection, which holds every media type`() {
        val path = File(tmp.root, "Record-1.3gp").absolutePath

        indexer.remove(path)

        verify(exactly = 1) {
            resolver.delete(FILES_URI, "${MediaStore.MediaColumns.DATA} = ?", arrayOf(path))
        }
        verify(exactly = 0) { resolver.delete(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, any(), any()) }
    }

    @Test
    fun `the Files collection is the whole external volume, not the audio collection`() {
        assertEquals(Uri.parse("content://media/external/file"), FILES_URI)
    }

    @Test
    fun `remove leaves the row alone while a file is still at the path`() {
        val file = tmp.newFile("Record-1.m4a")

        indexer.remove(file.absolutePath)

        verify(exactly = 0) { resolver.delete(any(), any(), any()) }
    }

    @Test
    fun `remove swallows a refusal, since indexing is best-effort`() {
        every { resolver.delete(any(), any(), any()) } throws SecurityException("not the owner")

        indexer.remove(File(tmp.root, "Record-1.3gp").absolutePath)
    }

    @Test
    fun `reindex drops the old row from the Files collection and scans the new file`() {
        val oldPath = File(tmp.root, ".trash-Record-1.3gp").absolutePath
        val newFile = tmp.newFile("Record-1.3gp")

        indexer.reindex(oldPath, newFile)

        verify(exactly = 1) {
            resolver.delete(FILES_URI, "${MediaStore.MediaColumns.DATA} = ?", arrayOf(oldPath))
        }
        assertEquals(listOf(newFile.absolutePath), ShadowMediaScannerConnection.getSavedPaths().toList())
    }

    private companion object {
        val FILES_URI: Uri = MediaStore.Files.getContentUri("external")
    }
}
