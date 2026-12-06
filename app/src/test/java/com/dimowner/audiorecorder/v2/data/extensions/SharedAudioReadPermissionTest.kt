package com.dimowner.audiorecorder.v2.data.extensions

import android.Manifest
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * [isOpenedBySharedAudioReadPermission] decides whether a recording the app no longer owns is worth
 * asking [sharedAudioReadPermission] for. A wrong yes has the user grant a permission that still
 * leaves the recording closed: `READ_MEDIA_AUDIO` does not open a `.3gp`, which MediaProvider takes
 * for video.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class SharedAudioReadPermissionTest {

    @Before
    fun setUp() {
        // Robolectric's type maps lack some of these; devices have them, with these types.
        val map = shadowOf(MimeTypeMap.getSingleton())
        mapOf(
            "wav" to "audio/x-wav", "flac" to "audio/flac", "opus" to "audio/ogg", "ogg" to "audio/ogg",
            "3gp" to "video/3gpp",
        ).forEach { (extension, type) -> map.addExtensionMimeTypeMapping(extension, type) }
    }

    @Test
    fun `from API 33 the audio permission opens audio files`() {
        assertEquals(Manifest.permission.READ_MEDIA_AUDIO, sharedAudioReadPermission())
        listOf("m4a", "mp3", "wav", "flac", "opus", "ogg").forEach { extension ->
            assertTrue(extension, isOpenedBySharedAudioReadPermission("Record-1.$extension"))
        }
        assertTrue(isOpenedBySharedAudioReadPermission("Record-1.M4A"))
    }

    @Test
    fun `from API 33 the audio permission does not open a 3gp, which is video`() {
        assertFalse(isOpenedBySharedAudioReadPermission("Record-40.3gp"))
        assertFalse(isOpenedBySharedAudioReadPermission("Record-40.3GP"))
    }

    @Test
    @Config(sdk = [34])
    fun `on API 34 a 3gp is not opened either`() {
        assertFalse(isOpenedBySharedAudioReadPermission("Record-40.3gp"))
        assertTrue(isOpenedBySharedAudioReadPermission("Record-40.m4a"))
    }

    @Test
    fun `a file of no media type is opened by no read permission`() {
        assertFalse(isOpenedBySharedAudioReadPermission("Record-12.m4a.del"))
        assertFalse(isOpenedBySharedAudioReadPermission("Record-12"))
        assertFalse(isOpenedBySharedAudioReadPermission("Record-12."))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun `on API 30 the storage permission opens audio and video, a 3gp too`() {
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, sharedAudioReadPermission())
        assertTrue(isOpenedBySharedAudioReadPermission("Record-1.m4a"))
        assertTrue(isOpenedBySharedAudioReadPermission("Record-40.3gp"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun `on API 31 the storage permission opens no file of no media type`() {
        assertTrue(isOpenedBySharedAudioReadPermission("Record-40.3gp"))
        assertFalse(isOpenedBySharedAudioReadPermission("Record-12.m4a.del"))
        assertFalse(isOpenedBySharedAudioReadPermission("Record-12"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `below API 30 the storage permission opens any file`() {
        assertTrue(isOpenedBySharedAudioReadPermission("Record-40.3gp"))
        assertTrue(isOpenedBySharedAudioReadPermission("Record-12.m4a.del"))
        assertTrue(isOpenedBySharedAudioReadPermission("Record-12"))
    }
}
