package com.dimowner.audiorecorder.v2.data

import android.content.Context
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Settings names a picked folder by its full path, the way a file manager shows it and the way
 * [displayRecordPath] shows a recording in it, not by its path on the volume.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class RecordDocumentsFolderLabelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val recordDocuments = RecordDocuments(context)

    @Test
    fun `a folder on the device's storage is named by its full path, like a recording in it`() {
        val tree = tree("primary:Download/AudioRecorder/CustomMy1")
        val record = DocumentsContract.buildDocumentUriUsingTree(
            tree, "primary:Download/AudioRecorder/CustomMy1/Record-1.m4a"
        ).toString()

        val label = recordDocuments.folderLabel(tree.toString())!!

        assertTrue(label, label.startsWith("/"))
        assertTrue(label, label.endsWith("/Download/AudioRecorder/CustomMy1"))
        assertEquals("$label/Record-1.m4a", displayRecordPath(context, record))
    }

    @Test
    fun `the root of the device's storage is named by its full path`() {
        val label = recordDocuments.folderLabel(tree("primary:").toString())!!

        assertTrue(label, label.startsWith("/") && !label.endsWith("/"))
    }

    @Test
    fun `a folder on an SD card the system does not list is named under storage and the card's id`() {
        assertEquals("/storage/1A2B-3C4D/Rec", recordDocuments.folderLabel(tree("1A2B-3C4D:Rec").toString()))
    }

    @Test
    fun `a Downloads folder picked through the downloads provider is named by its path`() {
        val tree = DocumentsContract.buildTreeDocumentUri(
            "com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/Test1/Tttt"
        )
        assertEquals("/storage/emulated/0/Download/Test1/Tttt", recordDocuments.folderLabel(tree.toString()))
    }

    private fun tree(documentId: String) =
        DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", documentId)
}
