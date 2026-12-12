package com.dimowner.audiorecorder.util

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

// Share and "Open with" crashed for recordings in filesDir.
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class AndroidUtilsShareTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val authority = "${app.packageName}.app_file_provider"

    /** A secondary SD card: no root in provider_paths.xml covers it. */
    private val unknownRootPath = "/storage/E789-775C/AudioRecorder/Record-19.wav"

    @Before
    fun clearFileProviderCache() {
        // FileProvider caches each authority's roots in a static map, while Robolectric gives every
        // test a new filesDir: roots cached by an earlier test would match no file of this one.
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (cache.get(null) as MutableMap<*, *>).clear()
    }

    private fun assertProviderUri(uri: Uri?) {
        assertNotNull(uri)
        assertEquals(ContentResolver.SCHEME_CONTENT, uri!!.scheme)
        assertEquals(authority, uri.authority)
    }

    @Test
    fun `a recording in filesDir records gets a Uri`() {
        // Where private storage falls back to when getExternalFilesDir() is null.
        val file = File(app.filesDir, "records/Record-802.m4a")
        assertProviderUri(AndroidUtils.toShareableUri(app, file.absolutePath))
    }

    @Test
    fun `a recording at the root of filesDir gets a Uri`() {
        // Where old V1 builds left some recordings.
        val file = File(app.filesDir, "última  llamada a don Carlos.m4a")
        assertProviderUri(AndroidUtils.toShareableUri(app, file.absolutePath))
    }

    @Test
    fun `a recording in external app storage still gets a Uri`() {
        val dir = app.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        val file = File(dir, "records/Record-1.m4a")
        assertProviderUri(AndroidUtils.toShareableUri(app, file.absolutePath))
    }

    @Test
    fun `a document Uri is passed on as it is`() {
        val path = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FRecord-1.m4a"
        assertEquals(Uri.parse(path), AndroidUtils.toShareableUri(app, path))
    }

    @Test
    fun `a path under no root gives null instead of throwing`() {
        assertNull(AndroidUtils.toShareableUri(app, unknownRootPath))
    }

    @Test
    fun `share of an unshareable recording shows a message and starts nothing`() {
        AndroidUtils.shareAudioFile(app, unknownRootPath, "Record-19", "wav")

        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(app.getString(R.string.msg_cannot_share_record), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `open with of an unshareable recording shows a message and starts nothing`() {
        AndroidUtils.openAudioFile(app, unknownRootPath, "Record-19")

        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(app.getString(R.string.msg_cannot_share_record), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `share of a recording in filesDir starts the chooser`() {
        val file = File(app.filesDir, "records/Record-802.m4a")
        AndroidUtils.shareAudioFile(app, file.absolutePath, "Record-802", "m4a")

        val chooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val share = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        assertProviderUri(IntentCompat.getParcelableExtra(share, Intent.EXTRA_STREAM, Uri::class.java))
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `multi-share skips an unshareable recording, shares the rest and says so`() {
        val good = File(app.filesDir, "records/jcar_bootlid_close.wav").absolutePath
        AndroidUtils.shareAudioFiles(app, listOf(good, unknownRootPath))

        val chooser = shadowOf(app).nextStartedActivity
        val share = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        val uris = IntentCompat.getParcelableArrayListExtra(share, Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals(1, uris.size)
        assertProviderUri(uris[0])
        assertEquals(app.getString(R.string.msg_cannot_share_record), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `multi-share with nothing shareable starts nothing`() {
        AndroidUtils.shareAudioFiles(app, listOf(unknownRootPath))

        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(app.getString(R.string.msg_cannot_share_record), ShadowToast.getTextOfLatestToast())
    }
}
