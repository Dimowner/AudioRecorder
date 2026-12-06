package com.dimowner.audiorecorder.v2.data

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.database.MatrixCursor
import android.net.Uri
import android.os.DeadObjectException
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import com.dimowner.audiorecorder.v2.data.RecordDocuments.Presence
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

/**
 * A recording in a picked folder is lost only when that is known: "Remove all" on the Missing
 * recordings screen deletes the rows of whatever it lists (NEW-1). A folder that cannot be asked
 * right now — an SD card that is out, a provider that fails, the folder in use — leaves its
 * recordings out of reach. One that is gone for good — no grant on it, or not there on a volume
 * that is mounted — makes them lost, or every storage move would fail them and they would never
 * be offered for removal.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class RecordDocumentsReachabilityTest {

    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, TREE_ID)
    private val folder: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, TREE_ID)
    private val children: Uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, TREE_ID)
    private val document: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DOCUMENT_ID)
    private val path = document.toString()

    private lateinit var resolver: ContentResolver
    private lateinit var client: ContentProviderClient
    private lateinit var recordDocuments: RecordDocuments

    /** Volumes [RecordDocuments.volumeState] was asked about, in order. */
    private val volumesAsked = mutableListOf<String>()

    @Before
    fun setUp() {
        resolver = mockk()
        client = resolver.answerThroughProviderClient()
        val context = mockk<Context> { every { contentResolver } returns resolver }
        recordDocuments = RecordDocuments(context)
        sdCardIsOut()
        grant(tree)
    }

    @Test
    fun `a folder the app holds no grant on is not asked, and its recordings are lost`() {
        every { resolver.persistedUriPermissions } returns emptyList()

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = null))
        assertFalse(recordDocuments.exists(path, folderInUse = null))
        assertFalse(recordDocuments.isFolderReachable(path))
        verify(exactly = 0) { resolver.query(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the folder in use without its grant is out of reach, not lost`() {
        // Settings warns about it, and picking it again takes the grant back.
        every { resolver.persistedUriPermissions } returns emptyList()

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = tree.toString()))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = tree.toString()))
        assertTrue(recordDocuments.exists(path, folderInUse = tree.toString()))
    }

    @Test
    fun `a folder on an SD card that is out does not make its recordings lost`() {
        folderIsGone()

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = null))
        assertTrue(recordDocuments.exists(path, folderInUse = null))
        assertFalse(recordDocuments.isFolderReachable(path))
    }

    @Test
    fun `an ejected SD card that the system still lists does not make its recordings lost`() {
        recordDocuments.volumeState = { Environment.MEDIA_UNMOUNTED }
        folderIsGone()

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = null))
    }

    @Test
    fun `a folder that is not there on a mounted volume is gone, and its recordings are lost`() {
        volumeIsMounted()
        folderIsGone()

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = null))
        assertFalse(recordDocuments.exists(path, folderInUse = null))
        assertFalse(recordDocuments.isFolderReachable(path))
        assertEquals(listOf(VOLUME_ID, VOLUME_ID, VOLUME_ID), volumesAsked)
    }

    @Test
    fun `a folder that gives no answer on a mounted volume is gone`() {
        // What the local storage provider answers for a folder renamed or deleted outside the app
        // (seen on a Pixel, API 30): DocumentsProvider.query catches its FileNotFoundException and
        // returns no cursor.
        volumeIsMounted()
        every { resolver.query(any(), any(), any(), any(), any()) } returns null

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = null))
    }

    @Test
    fun `a folder that answers as a file on a mounted volume is gone`() {
        volumeIsMounted()
        documentIsGone()
        every { resolver.query(children, any(), any(), any(), any()) } returns null
        every { resolver.query(folder, any(), any(), any(), any()) } returns
            MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE)).apply { addRow(arrayOf("audio/mp4")) }

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = null))
    }

    @Test
    fun `the folder in use that is not there is out of reach, not lost`() {
        volumeIsMounted()
        folderIsGone()

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = tree.toString()))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = tree.toString()))
    }

    @Test
    fun `a folder whose question fails is out of reach, even on a mounted volume`() {
        volumeIsMounted()
        documentIsGone()
        every { resolver.query(children, any(), any(), any(), any()) } throws IllegalStateException("provider died")
        every { resolver.query(folder, any(), any(), any(), any()) } throws IllegalStateException("provider died")

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = null))
    }

    @Test
    fun `a folder whose provider cannot be reached is out of reach, even on a mounted volume`() {
        // ContentResolver.query answers null here too, the same as a provider saying the folder is
        // not there: only the missing client tells this case apart.
        volumeIsMounted()
        every { resolver.query(any(), any(), any(), any(), any()) } returns null
        every { resolver.acquireUnstableContentProviderClient(any<Uri>()) } returns null

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = null))
        assertTrue(recordDocuments.exists(path, folderInUse = null))
    }

    @Test
    fun `a folder whose provider dies while it is asked is out of reach, even on a mounted volume`() {
        volumeIsMounted()
        every { resolver.query(any(), any(), any(), any(), any()) } returns null
        every { client.query(folder, any(), any(), any(), any()) } throws DeadObjectException()

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.OUT_OF_REACH, recordDocuments.presence(path, folderInUse = null))
    }

    @Test
    fun `the provider client is closed after the folder is asked`() {
        volumeIsMounted()
        folderIsGone()

        recordDocuments.presence(path, folderInUse = null)

        verify(exactly = 1) { client.close() }
    }

    @Test
    fun `a folder that is not there is asked once, not once per recording`() {
        folderIsGone()
        val paths = (1..50).map {
            DocumentsContract.buildDocumentUriUsingTree(tree, "$TREE_ID/Record-$it.m4a").toString()
        }

        assertEquals(emptySet<String>(), recordDocuments.missing(paths, folderInUse = null))
        verify(exactly = 0) { resolver.query(match { it != children && it != folder }, any(), any(), any(), any()) }
        assertEquals(listOf(VOLUME_ID), volumesAsked)
    }

    @Test
    fun `a gone folder's volume is read from the folder's id`() {
        volumeIsMounted()
        every { resolver.query(any(), any(), any(), any(), any()) } returns null
        val external = "com.android.externalstorage.documents"
        val downloads = "com.android.providers.downloads.documents"
        fun presenceIn(authority: String, treeId: String): Presence {
            val tree = DocumentsContract.buildTreeDocumentUri(authority, treeId)
            grant(tree)
            val document = DocumentsContract.buildDocumentUriUsingTree(tree, "$treeId/Record-1.m4a")
            return recordDocuments.presence(document.toString(), folderInUse = null)
        }

        assertEquals(Presence.MISSING, presenceIn(external, "primary:Music/Rec"))
        assertEquals(Presence.MISSING, presenceIn(external, "home:Rec"))
        assertEquals(Presence.MISSING, presenceIn(external, "1A2B-3C4D:Rec"))
        assertEquals(Presence.MISSING, presenceIn(downloads, "raw:/storage/emulated/0/Download/Rec"))
        assertEquals(Presence.MISSING, presenceIn(downloads, "raw:/storage/5E6F-7A8B/Download/Rec"))
        // Ids that do not name a volume: nothing to tell an SD card that is out by.
        assertEquals(Presence.OUT_OF_REACH, presenceIn(downloads, "msf:42"))
        assertEquals(Presence.OUT_OF_REACH, presenceIn("com.example.cloud", "folder-7"))

        assertEquals(listOf("primary", "primary", "1A2B-3C4D", "primary", "5E6F-7A8B"), volumesAsked)
    }

    @Test
    fun `a recording missing from a folder that is there is lost`() {
        folderAnswers(listedIds = listOf("$TREE_ID/other.m4a"))
        documentIsGone()

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = null))
        assertFalse(recordDocuments.exists(path, folderInUse = null))
        assertTrue(recordDocuments.isFolderReachable(path))
        assertEquals(emptyList<String>(), volumesAsked)
    }

    @Test
    fun `a recording missing from the folder in use is lost`() {
        folderAnswers(listedIds = emptyList())
        documentIsGone()

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = tree.toString()))
        assertEquals(Presence.MISSING, recordDocuments.presence(path, folderInUse = tree.toString()))
    }

    @Test
    fun `a folder that cannot be listed but answers still has its recordings looked up one by one`() {
        every { resolver.query(children, any(), any(), any(), any()) } throws IllegalStateException("busy")
        every { resolver.query(folder, any(), any(), any(), any()) } returns folderCursor()
        documentIsGone()

        assertEquals(setOf(path), recordDocuments.missing(listOf(path), folderInUse = null))
    }

    @Test
    fun `a recording listed in its folder is not lost`() {
        folderAnswers(listedIds = listOf(DOCUMENT_ID))

        assertEquals(emptySet<String>(), recordDocuments.missing(listOf(path), folderInUse = null))
    }

    @Test
    fun `a recording that answers costs no question to its folder`() {
        every { resolver.query(document, any(), any(), any(), any()) } returns
            MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)).apply { addRow(arrayOf(DOCUMENT_ID)) }

        assertEquals(Presence.PRESENT, recordDocuments.presence(path, folderInUse = null))
        assertTrue(recordDocuments.exists(path, folderInUse = null))
        verify(exactly = 0) { resolver.query(folder, any(), any(), any(), any()) }
    }

    @Test
    fun `a folder that answers as a file is not reachable`() {
        every { resolver.query(folder, any(), any(), any(), any()) } returns
            MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE)).apply { addRow(arrayOf("audio/mp4")) }

        assertFalse(recordDocuments.isFolderReachable(path))
    }

    @Test
    fun `a document whose uri names no folder counts as reachable`() {
        val plainDocument = DocumentsContract.buildDocumentUri(AUTHORITY, DOCUMENT_ID).toString()

        assertTrue(recordDocuments.isFolderReachable(plainDocument))
    }

    private fun grant(uri: Uri) {
        val permission = mockk<UriPermission> {
            every { this@mockk.uri } returns uri
            every { isReadPermission } returns true
            every { isWritePermission } returns true
        }
        every { resolver.persistedUriPermissions } returns listOf(permission)
    }

    /** The system does not list the volume: an SD card taken out. */
    private fun sdCardIsOut() {
        recordDocuments.volumeState = { volumesAsked += it; null }
    }

    private fun volumeIsMounted() {
        recordDocuments.volumeState = { volumesAsked += it; Environment.MEDIA_MOUNTED }
    }

    /**
     * What a folder that is not there looks like through the provider: one deleted or renamed, and
     * any folder on an SD card that is out. Only the volume tells them apart.
     */
    private fun folderIsGone() {
        every { resolver.query(any(), any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for $TREE_ID")
    }

    private fun folderAnswers(listedIds: List<String>) {
        every { resolver.query(folder, any(), any(), any(), any()) } returns folderCursor()
        every { resolver.query(children, any(), any(), any(), any()) } returns
            MatrixCursor(
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            ).apply { listedIds.forEach { addRow(arrayOf(it, it.substringAfterLast('/'))) } }
    }

    private fun documentIsGone() {
        every { resolver.query(document, any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for $DOCUMENT_ID")
    }

    private fun folderCursor() = MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE))
        .apply { addRow(arrayOf(DocumentsContract.Document.MIME_TYPE_DIR)) }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
        const val VOLUME_ID = "1A2B-3C4D"
        const val TREE_ID = "$VOLUME_ID:Rec"
        const val DOCUMENT_ID = "$VOLUME_ID:Rec/Record-1.m4a"
    }
}
