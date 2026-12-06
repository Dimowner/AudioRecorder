package com.dimowner.audiorecorder.v2.data

import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure, Uri-free helpers that tell a document `Record.path` from a file path. */
class RecordDocumentsPathTest {

    private val primaryDocument =
        "content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRec" +
            "/document/primary%3AMusic%2FRec%2FMy%20Record.m4a"

    @Test
    fun `a content uri is a document path, a file path is not`() {
        assertTrue(isDocumentPath(primaryDocument))
        assertFalse(isDocumentPath("/storage/emulated/0/Recordings/AudioRecorder/a.m4a"))
        assertFalse(isDocumentPath(""))
    }

    @Test
    fun `a file path is displayed as it is`() {
        val path = "/storage/emulated/0/Recordings/AudioRecorder/a.m4a"
        assertEquals(path, displayRecordPath(path))
    }

    @Test
    fun `without volume directories a primary document is shown as its path on the volume`() {
        assertEquals("Music/Rec/My Record.m4a", displayRecordPath(primaryDocument))
        assertEquals("Music/Rec/My Record.m4a", displayRecordPath(primaryDocument) { null })
    }

    @Test
    fun `a primary document is shown as its full path, as a file manager shows it`() {
        val asked = mutableListOf<String>()
        val shown = displayRecordPath(primaryDocument) { asked.add(it); "/storage/emulated/0" }
        assertEquals("/storage/emulated/0/Music/Rec/My Record.m4a", shown)
        assertEquals(listOf("primary"), asked)
    }

    private val sdCardDocument = "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3ARec" +
        "/document/1A2B-3C4D%3ARec%2Fa.m4a"

    @Test
    fun `without volume directories a document on another volume keeps its volume id`() {
        assertEquals("1A2B-3C4D:Rec/a.m4a", displayRecordPath(sdCardDocument))
        assertEquals("1A2B-3C4D:Rec/a.m4a", displayRecordPath(sdCardDocument) { "" })
    }

    @Test
    fun `a document on another volume is shown under the volume's mount point`() {
        val asked = mutableListOf<String>()
        val shown = displayRecordPath(sdCardDocument) { asked.add(it); "/storage/1A2B-3C4D/" }
        assertEquals("/storage/1A2B-3C4D/Rec/a.m4a", shown)
        assertEquals(listOf("1A2B-3C4D"), asked)
    }

    @Test
    fun `the root of a volume is shown as its mount point`() {
        val root = "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3A" +
            "/document/1A2B-3C4D%3A"
        assertEquals("/storage/1A2B-3C4D", displayRecordPath(root) { "/storage/$it" })
    }

    @Test
    fun `volume directories are not asked for a file path or another provider`() {
        val asked = mutableListOf<String>()
        val directory: (String) -> String? = { asked.add(it); "/storage/$it" }
        assertEquals("/storage/1A2B-3C4D/Rec/a.m4a", displayRecordPath("/storage/1A2B-3C4D/Rec/a.m4a", directory))
        val otherProvider = "content://com.example.docs/tree/abc%3Adef/document/abc%3Adef%2Fa.m4a"
        assertEquals("abc:def/a.m4a", displayRecordPath(otherProvider, directory))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a document in a Downloads folder picked through the downloads provider is shown as its path`() {
        val downloads = "content://com.android.providers.downloads.documents/tree/" +
            "raw%3A%2Fstorage%2Femulated%2F0%2FDownload%2FTest1%2FTttt" +
            "/document/raw%3A%2Fstorage%2Femulated%2F0%2FDownload%2FTest1%2FTttt%2FRecord-8.mp3"
        assertEquals("/storage/emulated/0/Download/Test1/Tttt/Record-8.mp3", displayRecordPath(downloads))
    }

    @Test
    fun `an opaque downloads provider id is shown decoded but unchanged`() {
        val downloads = "content://com.android.providers.downloads.documents/tree/msf%3A12" +
            "/document/msf%3A34"
        assertEquals("msf:34", displayRecordPath(downloads))
    }

    @Test
    fun `a uri without a document id is displayed as it is`() {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        assertEquals(tree, displayRecordPath(tree))
    }

    @Test
    fun `isLocalFolder accepts external storage and downloads and rejects cloud providers`() {
        val recordDocuments = RecordDocuments(mockk(relaxed = true))
        val externalUri = mockk<Uri> { every { authority } returns "com.android.externalstorage.documents" }
        val downloadsUri = mockk<Uri> { every { authority } returns "com.android.providers.downloads.documents" }
        val driveUri = mockk<Uri> { every { authority } returns "com.google.android.apps.docs.storage" }

        assertTrue(recordDocuments.isLocalFolder(externalUri))
        assertTrue(recordDocuments.isLocalFolder(downloadsUri))
        assertFalse(recordDocuments.isLocalFolder(driveUri))
    }
}
