package com.dimowner.audiorecorder.v2.data.extensions

import android.os.Build
import android.webkit.MimeTypeMap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * [isAcceptedInAudioCollection] decides which recordings can be created in the shared `Music/` or
 * `Recordings/` directory. Getting it wrong either way is costly: a miss makes the file's
 * `createNewFile()` fail with EPERM, and a false hit scatters ordinary recordings across two
 * directories.
 *
 * The expectations are what a Pixel 2 XL (API 30) and a Pixel 10 Pro AVD (API 37) did when the app
 * created each name there: every audio type was taken, everything else was refused.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [Build.VERSION_CODES.R, 36])
class AudioCollectionTest {

    private val audioDir = File("/storage/emulated/0/Recordings/AudioRecorder")
    private val nonAudioDir = File("/storage/emulated/0/Documents/AudioRecorder")
    private val shared = RecordsDestination.Directory(audioDir, nonAudioDir)

    @Before
    fun setUp() {
        // Robolectric's API 30 type map lacks these; both devices had them, with these types.
        val map = shadowOf(MimeTypeMap.getSingleton())
        mapOf(
            "wav" to "audio/x-wav", "flac" to "audio/flac", "opus" to "audio/ogg", "ogg" to "audio/ogg",
            "aac" to "audio/aac", "amr" to "audio/amr",
        ).forEach { (extension, type) -> map.addExtensionMimeTypeMapping(extension, type) }
    }

    @Test
    fun `every audio format the recorder produces is accepted`() {
        listOf("m4a", "wav", "mp3", "flac", "opus", "ogg", "aac", "amr").forEach { extension ->
            assertTrue("$extension must stay in the audio directory", isAcceptedInAudioCollection("Record-1.$extension"))
        }
    }

    @Test
    fun `3gp is video however much of it is audio`() {
        assertFalse(isAcceptedInAudioCollection("Record-40.3gp"))
        assertFalse(isAcceptedInAudioCollection("Record-41.3gpp"))
        assertFalse(isAcceptedInAudioCollection("Imported.mp4"))
    }

    @Test
    fun `a V1 trash file is refused, it has no type at all`() {
        assertFalse(isAcceptedInAudioCollection("Record-12.m4a.del"))
        assertFalse(isAcceptedInAudioCollection("Record-12.M4A.DEL"))
        assertFalse(isAcceptedInAudioCollection(".trash-Record-12.m4a.del"))
    }

    @Test
    fun `scratch-like and unknown extensions are refused`() {
        assertFalse(isAcceptedInAudioCollection("Record-1.tmp"))
        assertFalse(isAcceptedInAudioCollection("Record-1.pcm"))
        assertFalse(isAcceptedInAudioCollection("Record-1.txt"))
    }

    @Test
    fun `a name without an extension is refused`() {
        assertFalse(isAcceptedInAudioCollection("Record-1"))
        assertFalse(isAcceptedInAudioCollection("Record-1."))
    }

    @Test
    fun `the extension is matched without regard to case`() {
        assertTrue(isAcceptedInAudioCollection("Record-42.M4A"))
        assertFalse(isAcceptedInAudioCollection("Record-42.3GP"))
    }

    @Test
    fun `a trashed recording keeps its type`() {
        assertTrue(isAcceptedInAudioCollection(".trash-Record-1.m4a"))
    }

    @Test
    fun `only the last extension counts, not a dot in the middle of the name`() {
        assertTrue(isAcceptedInAudioCollection("Meeting 3.3gp.backup.m4a"))
        assertFalse(isAcceptedInAudioCollection("Meeting.m4a.3gp"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.Q])
    fun `everything is accepted below API 30 where MediaProvider does not vet the file`() {
        assertTrue(isAcceptedInAudioCollection("Record-40.3gp"))
        assertTrue(isAcceptedInAudioCollection("Record-12.m4a.del"))
        assertTrue(isAcceptedInAudioCollection("Record-1"))
    }

    @Test
    fun `dirFor sends every name the audio directory refuses to the companion directory`() {
        val toAudioDir = listOf(
            "a.m4a", "a.mp3", "a.wav", "a.flac", "a.opus", "a.ogg", "a.aac", "a.amr", "a.M4A", ".trash-a.m4a",
        )
        val toNonAudioDir = listOf("a.3gp", "a.mp4", "a.m4a.del", "a", "a.tmp", "a.pcm", "a.M4A.DEL", "a.")
        toAudioDir.forEach { assertEquals(it, audioDir, shared.dirFor(it)) }
        toNonAudioDir.forEach { assertEquals(it, nonAudioDir, shared.dirFor(it)) }
    }

    @Test
    fun `dirFor keeps everything in a destination without a companion directory`() {
        val private = RecordsDestination.Directory(audioDir)
        listOf("a.m4a", "a.3gp", "a.m4a.del", "a").forEach { assertEquals(it, audioDir, private.dirFor(it)) }
    }

    @Test
    fun `the companion directory sits outside the audio directory`() {
        val dir = getPublicNonAudioStorageDir()!!
        assertEquals("AudioRecorder", dir.name)
        assertEquals("Documents", dir.parentFile!!.name)
    }

    @Test
    fun `every character shared storage refuses is replaced, the rest are kept`() {
        assertEquals("a_b_c_d_e_f_g_h_i_.m4a", sharedStorageSafeName("a:b?c*d\"e|f<g>h\\i\u0001.m4a"))
        assertEquals("Meeting 10_30.m4a", sharedStorageSafeName("Meeting 10:30.m4a"))
        // Names shared storage took on both devices.
        listOf("a😀.m4a", "a%#'&.m4a", "a .m4a", "Запис 10.вересня.m4a", ".trash-a.m4a", "a.m4a.del").forEach {
            assertEquals(it, sharedStorageSafeName(it))
        }
    }

    @Test
    fun `a renamed record's file name has no character shared storage refuses, nor a slash`() {
        assertEquals("Meeting 10_30_2", recordFileBaseName("Meeting 10:30?2"))
        assertEquals("a_b_c_d_e_f_g_h_i_j_", recordFileBaseName("a:b?c*d\"e|f<g>h\\i/j\u0001"))
        listOf("Meeting 2", "Запис 10.вересня", "a😀 %#'&").forEach {
            assertEquals(it, recordFileBaseName(it))
        }
    }
}
