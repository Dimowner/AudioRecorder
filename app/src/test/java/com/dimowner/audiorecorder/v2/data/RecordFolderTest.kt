package com.dimowner.audiorecorder.v2.data

import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.app.info.openFolderIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * [resolveRecordFolder] decides where a file manager is sent to show a recording, which has to
 * come out right for every way a `Record.path` can look: a plain path in shared storage, a
 * document Uri in a folder the user picked, and the app's own storage that the documents UI will
 * not browse.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [Build.VERSION_CODES.R])
class RecordFolderTest {

    private val primaryRoot = File("/storage/emulated/0")
    private val externalStorage = "content://com.android.externalstorage.documents"

    private fun resolve(path: String, sdkInt: Int = Build.VERSION_CODES.R) =
        resolveRecordFolder(path, sdkInt, primaryRoot)

    // ── Plain paths ────────────────────────────────────────────────────────────

    @Test
    fun `a recording in the public recordings folder opens that folder`() {
        val folder = resolve("/storage/emulated/0/Music/AudioRecorder/Record-1.m4a")!!

        assertEquals("$externalStorage/document/primary%3AMusic%2FAudioRecorder", folder.folderUri.toString())
        assertEquals(File("/storage/emulated/0/Music/AudioRecorder"), folder.folderDir)
        assertFalse(folder.needsGrant)
    }

    @Test
    fun `the sdcard alias names the same folder as the real path`() {
        val viaAlias = resolve("/sdcard/Music/AudioRecorder/Record-1.m4a")!!
        val viaRealPath = resolve("/storage/emulated/0/Music/AudioRecorder/Record-1.m4a")!!

        assertEquals(viaRealPath.folderUri, viaAlias.folderUri)
    }

    @Test
    fun `a recording on a removable volume opens a folder of that volume`() {
        val folder = resolve("/storage/1A2B-3C4D/Recordings/Record-1.m4a")!!

        assertEquals("$externalStorage/document/1A2B-3C4D%3ARecordings", folder.folderUri.toString())
    }

    @Test
    fun `a recording at the root of a volume opens the root`() {
        val folder = resolve("/storage/emulated/0/Record-1.m4a")!!

        assertEquals("$externalStorage/document/primary%3A", folder.folderUri.toString())
    }

    @Test
    fun `nothing outside shared storage can be shown`() {
        assertNull(resolve("/data/user/0/com.dimowner.audiorecorder/files/records/Record-1.m4a"))
        assertNull(resolve("/storage/emulated/Record-1.m4a"))
    }

    @Test
    fun `the app's own folder is refused from Android 11 on where the documents UI hides it`() {
        val path = "/storage/emulated/0/Android/data/com.dimowner.audiorecorder/files/Music/records/Record-1.m4a"

        assertNull(resolve(path, sdkInt = Build.VERSION_CODES.R))
        assertNull(resolve(path, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertNotNull("browsable before Android 11", resolve(path, sdkInt = Build.VERSION_CODES.Q))
    }

    @Test
    fun `a folder that merely starts like a restricted one is not restricted`() {
        assertNotNull(resolve("/storage/emulated/0/Android/dataset/Record-1.m4a"))
    }

    // ── Picked folder (SAF) ────────────────────────────────────────────────────

    private fun document(tree: String, documentId: String) =
        "$externalStorage/tree/$tree/document/$documentId"

    @Test
    fun `a recording in a picked folder opens that folder without needing a grant`() {
        val path = document("primary%3AAudioRecTest", "primary%3AAudioRecTest%2FRecord-23.opus")

        val folder = resolve(path)!!

        assertEquals("$externalStorage/document/primary%3AAudioRecTest", folder.folderUri.toString())
        assertEquals(File("/storage/emulated/0/AudioRecTest"), folder.folderDir)
        assertFalse("the documents UI reads this provider on its own authority", folder.needsGrant)
    }

    @Test
    fun `a recording in a subfolder of a picked folder opens the subfolder`() {
        val path = document("primary%3AMusic", "primary%3AMusic%2FRec%2F2026%2FRecord-1.m4a")

        val folder = resolve(path)!!

        assertEquals("$externalStorage/document/primary%3AMusic%2FRec%2F2026", folder.folderUri.toString())
        assertEquals(File("/storage/emulated/0/Music/Rec/2026"), folder.folderDir)
    }

    @Test
    fun `a recording directly in a picked volume root opens the root`() {
        val path = document("primary%3A", "primary%3ARecord-1.m4a")

        assertEquals("$externalStorage/document/primary%3A", resolve(path)!!.folderUri.toString())
    }

    @Test
    fun `a provider with opaque ids falls back to the picked folder, through the app's grant`() {
        val path = "content://com.example.cloud.documents/tree/root123/document/file456"

        val folder = resolve(path)!!

        assertEquals(
            "content://com.example.cloud.documents/tree/root123/document/root123",
            folder.folderUri.toString(),
        )
        assertNull("there is no filesystem folder to check", folder.folderDir)
        assertTrue(folder.needsGrant)
    }

    @Test
    fun `a content uri that is not a document is refused rather than crashing`() {
        assertNull(resolve("content://media/external/audio/media/42"))
    }

    // ── Intent ─────────────────────────────────────────────────────────────────

    @Test
    fun `the intent views the folder with the folder mime type`() {
        val folder = resolve("/storage/emulated/0/Music/AudioRecorder/Record-1.m4a")!!

        val intent = openFolderIntent(folder)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(folder.folderUri, intent.data)
        assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, intent.type)
    }

    @Test
    fun `access is handed over only when the folder is readable through the app's grant`() {
        val ownAuthority = openFolderIntent(resolve("/storage/emulated/0/Music/Record-1.m4a")!!)
        val viaGrant = openFolderIntent(
            resolve("content://com.example.cloud.documents/tree/root123/document/file456")!!
        )

        // Granting a Uri the app holds nothing for would make startActivity() throw.
        assertEquals(0, ownAuthority.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, viaGrant.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    // ── Id helpers ─────────────────────────────────────────────────────────────

    @Test
    fun `parentDocumentId drops the last segment`() {
        assertEquals("primary:Music/Rec", parentDocumentId("primary:Music/Rec/a.m4a"))
        assertEquals("primary:Music", parentDocumentId("primary:Music/Rec"))
        assertEquals("primary:", parentDocumentId("primary:Music"))
        assertEquals("primary:", parentDocumentId("primary:"))
    }

    @Test
    fun `fileToDocumentId maps the aliases of the primary volume and removable volumes`() {
        assertEquals("primary:Music/a.m4a", fileToDocumentId("/storage/emulated/0/Music/a.m4a", primaryRoot))
        assertEquals("primary:Music/a.m4a", fileToDocumentId("/sdcard/Music/a.m4a", primaryRoot))
        assertEquals("primary:Music/a.m4a", fileToDocumentId("/storage/self/primary/Music/a.m4a", primaryRoot))
        assertEquals("1A2B-3C4D:Music/a.m4a", fileToDocumentId("/storage/1A2B-3C4D/Music/a.m4a", primaryRoot))
        assertNull(fileToDocumentId("/data/data/pkg/a.m4a", primaryRoot))
        assertNull("sdcard-like names are not aliases", fileToDocumentId("/sdcard2/Music/a.m4a", primaryRoot))
    }
}
