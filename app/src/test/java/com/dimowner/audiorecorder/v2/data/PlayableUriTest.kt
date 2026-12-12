package com.dimowner.audiorecorder.v2.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

// A recording whose name holds a `:` could not be played,
// because the part of its path before the colon was taken for a Uri scheme.
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class PlayableUriTest {

    @Test
    fun `a file path with a colon in the name is a file uri of that path`() {
        val path = "/storage/emulated/0/Music/LA SIFRI: MIS INTIMIDADES.m4a"
        val uri = path.toPlayableUri()!!
        assertEquals("file", uri.scheme)
        assertEquals(path, uri.path)
    }

    @Test
    fun `a file path with a colon in a folder name is a file uri of that path`() {
        val path = "/storage/emulated/0/Rec: 2026/a.m4a"
        val uri = path.toPlayableUri()!!
        assertEquals("file", uri.scheme)
        assertEquals(path, uri.path)
    }

    @Test
    fun `a file path with characters that have a meaning in a uri keeps them in its path`() {
        val path = "/storage/emulated/0/Music/Take #2? 100%.m4a"
        val uri = path.toPlayableUri()!!
        assertEquals("file", uri.scheme)
        assertEquals(path, uri.path)
    }

    @Test
    fun `a plain file path is a file uri`() {
        val path = "/storage/emulated/0/Recordings/AudioRecorder/Record-1.m4a"
        val uri = path.toPlayableUri()!!
        assertEquals("file", uri.scheme)
        assertEquals(path, uri.path)
    }

    @Test
    fun `a document uri stays as it is`() {
        val path = "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRec" +
            "/document/primary%3AMusic%2FRec%2FA%3A%20B.m4a"
        val uri = path.toPlayableUri()!!
        assertEquals("content", uri.scheme)
        assertEquals(path, uri.toString())
    }

    @Test
    fun `an empty path has no uri`() {
        assertNull("".toPlayableUri())
    }
}
