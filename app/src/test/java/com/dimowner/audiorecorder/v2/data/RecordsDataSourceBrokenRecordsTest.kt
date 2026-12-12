package com.dimowner.audiorecorder.v2.data

import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.app.info.RecordInfo
import com.dimowner.audiorecorder.audio.AudioDecoder
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import com.dimowner.audiorecorder.v2.audio.AacFrameIndex
import com.dimowner.audiorecorder.v2.audio.BrokenRecordRestorer
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Interrupted recordings in [RecordsDataSourceImpl.getBrokenRecords] and
 * [RecordsDataSourceImpl.restoreBrokenRecord], through the real [FileDataSourceImpl] and
 * [RecordDocuments] over a stubbed provider.
 *
 * A recording kept in a folder the user picked has a document Uri for a path, which has no File.
 * Checked with File, an interrupted recording there was never offered for restore.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class RecordsDataSourceBrokenRecordsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, TREE_ID)
    private val folder: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, TREE_ID)
    private val document: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DOCUMENT_ID)
    private val documentPath = document.toString()

    private lateinit var resolver: ContentResolver
    /** The file data source's: which picked folder is in use. */
    private val prefs = mockk<PrefsV2>(relaxed = true)
    private lateinit var recordDao: RecordDao
    private lateinit var restorer: BrokenRecordRestorer
    private lateinit var mediaStoreIndexer: MediaStoreIndexer
    private lateinit var fileDataSource: FileDataSourceImpl
    private lateinit var dataSource: RecordsDataSourceImpl
    private lateinit var tagScratchCleaner: TagScratchCleaner
    private lateinit var scratch: File

    /** What the document at [documentPath] holds, as the provider would serve it. */
    private var documentContent = ByteArray(400) { 1 }
    private var documentWrites = 0

    /** Whether the provider reports the document's size; some answer null for COLUMN_SIZE. */
    private var reportsSize = true

    @Before
    fun setUp() {
        resolver = mockk()
        resolver.answerThroughProviderClient()
        val context = mockk<Context> { every { contentResolver } returns resolver }
        val recordDocuments = RecordDocuments(context)
        scratch = tempFolder.newFolder("scratch")
        fileDataSource = FileDataSourceImpl(
            context = context,
            prefs = prefs,
            scratchDirProvider = ScratchDirProvider { scratch },
            recordDocuments = recordDocuments,
        )
        recordDao = mockk()
        restorer = mockk()
        mediaStoreIndexer = mockk(relaxed = true)
        tagScratchCleaner = TagScratchCleaner(
            ScratchDirProvider { scratch },
            mediaStoreIndexer,
            recordDocuments,
        )
        dataSource = RecordsDataSourceImpl(
            prefs = mockk(relaxed = true),
            recordDao = recordDao,
            fileDataSource = fileDataSource,
            brokenRecordRestorer = restorer,
            mediaStoreIndexer = mediaStoreIndexer,
            scratchDirProvider = ScratchDirProvider { scratch },
            recordsTrash = mockk(),
            recordsPublisher = mockk(),
            tagScratchCleaner = tagScratchCleaner,
        )
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        givenBroken()
        grantHeld(true)
        folderIsThere()
        documentIsThere()
        mockkStatic(AudioDecoder::class)
        every { AudioDecoder.readRecordInfo(any()) } answers {
            val file = firstArg<File>()
            RecordInfo(file.name, "m4a", 12_000_000L, file.length(), file.path, 0L, 44100, 1, 128000, false)
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(AudioDecoder::class)
    }

    // ── Which interrupted recordings are offered ───────────────────────────────

    @Test
    fun `an interrupted recording in a plain file is offered`() = runBlocking {
        val file = tempFolder.newFile("Record-1.m4a").apply { writeBytes(ByteArray(400)) }
        givenBroken(brokenEntity(1, file.absolutePath))

        assertEquals(listOf(1L), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording whose plain file is empty or gone is not offered`() = runBlocking {
        val empty = tempFolder.newFile("Record-1.m4a")
        val gone = File(tempFolder.root, "Record-2.m4a")
        givenBroken(brokenEntity(1, empty.absolutePath), brokenEntity(2, gone.absolutePath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording in a picked folder is offered`() = runBlocking {
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(listOf(1L), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording whose document is gone from a folder that answers is not offered`() = runBlocking {
        every { resolver.query(document, any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for $DOCUMENT_ID")
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording whose document is empty is not offered`() = runBlocking {
        documentContent = ByteArray(0)
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording in a folder the app holds no grant on is lost, and not offered`() = runBlocking {
        grantHeld(false)
        every { resolver.query(any(), any(), any(), any(), any()) } throws SecurityException("no grant")
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
        // Not the folder in use: without the grant the file can never be opened again.
        assertFalse(fileDataSource.isRecordFileExists(documentPath))
    }

    @Test
    fun `an interrupted recording in the folder in use whose grant is gone waits, and is not lost`() = runBlocking {
        every { prefs.storageLocation } returns StorageLocation.CustomFolder
        every { prefs.customStorageFolderUri } returns tree.toString()
        grantHeld(false)
        every { resolver.query(any(), any(), any(), any(), any()) } throws SecurityException("no grant")
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
        // Out of reach is not gone: the lost-records checks must keep counting it as present.
        assertTrue(fileDataSource.isRecordFileExists(documentPath))
        assertTrue(fileDataSource.isRecordFolderUnreachable(documentPath))
    }

    @Test
    fun `an interrupted recording on an unmounted SD card waits, and is offered once it is back`() = runBlocking {
        every { resolver.query(any(), any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for $TREE_ID")
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
        assertTrue(fileDataSource.isRecordFileExists(documentPath))

        folderIsThere()
        documentIsThere()

        assertEquals(listOf(1L), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording in a picked folder whose provider reports no size is offered`() = runBlocking {
        reportsSize = false
        givenBroken(brokenEntity(1, documentPath))

        assertEquals(listOf(1L), dataSource.getBrokenRecords().map { it.id })
    }

    @Test
    fun `an interrupted recording cut short by a failed write-back waits for its rescue copy`() = runBlocking {
        val restoredAudio = ByteArray(520) { 7 }
        every { restorer.restoreFile(any(), any(), any(), any(), any(), any()) } answers {
            File(firstArg<String>()).writeBytes(restoredAudio)
            BrokenRecordRestorer.RestoreResult.Success(12_000_000L)
        }
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)
        givenBroken(brokenEntity(1, documentPath))
        // "wt" truncates the document before the write fails, as a volume filling up does.
        every { resolver.openOutputStream(document, "wt") } answers {
            documentContent = documentContent.copyOf(100)
            throw IOException("No space left on device")
        }
        assertFalse(dataSource.restoreBrokenRecord(1))

        // The cut short document still holds audio, but the rescue copy is its only complete version.
        assertEquals(emptyList<Long>(), dataSource.getBrokenRecords().map { it.id })
        assertFalse(dataSource.restoreBrokenRecord(1))
        verify(exactly = 1) { restorer.restoreFile(any(), any(), any(), any(), any(), any()) }
        assertEquals(100, documentContent.size)

        // Once the copy is back over the document, the recording is offered again.
        documentIsThere()
        assertEquals(1, tagScratchCleaner.restoreUnrestored())
        assertArrayEquals(restoredAudio, documentContent)
        assertEquals(listOf(1L), dataSource.getBrokenRecords().map { it.id })
    }

    // ── Restoring one ──────────────────────────────────────────────────────────

    @Test
    fun `an interrupted recording in a picked folder is restored on a copy written back over the document`() =
        runBlocking {
            val restoredAudio = ByteArray(520) { 7 }
            val restoredPath = slot<String>()
            val frameIndex = givenFrameIndex()
            var frameIndexKeptWhileRestoring = false
            every { restorer.restoreFile(capture(restoredPath), any(), any(), any(), any(), any()) } answers {
                File(firstArg<String>()).writeBytes(restoredAudio)
                frameIndexKeptWhileRestoring = frameIndex.exists()
                BrokenRecordRestorer.RestoreResult.Success(12_000_000L)
            }
            every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)
            val saved = slot<RecordEntity>()
            every { recordDao.updateRecord(capture(saved)) } returns 1

            assertTrue(dataSource.restoreBrokenRecord(1))

            // The restorer worked on a real file named like the document, not on the Uri.
            assertTrue(restoredPath.captured.endsWith("/Record-1.m4a"))
            assertFalse(restoredPath.captured.startsWith("content://"))
            // Tags are best effort and cannot be written into this fake audio, so it is unchanged.
            assertArrayEquals(restoredAudio, documentContent)
            assertEquals(1, documentWrites)
            assertEquals(12_000L, saved.captured.duration)
            assertEquals(520L, saved.captured.size)
            assertEquals(documentPath, saved.captured.path)
            // MediaStore knows the document, not the private copy.
            verify(exactly = 0) { mediaStoreIndexer.index(any()) }
            // The restorer only repaired the copy, so it was told to keep the frame index, which
            // goes once the document itself has been written back.
            verify(exactly = 1) { restorer.restoreFile(any(), any(), any(), keepFrameIndex = true, recordId = 1L, matchFrameIndexByName = true) }
            assertTrue(frameIndexKeptWhileRestoring)
            assertFalse(frameIndex.exists())
        }

    @Test
    fun `the frame index of a document is kept when the restored copy cannot be written back`() = runBlocking {
        val frameIndex = givenFrameIndex()
        every { restorer.restoreFile(any(), any(), any(), any(), any(), any()) } answers {
            File(firstArg<String>()).writeBytes(ByteArray(520) { 7 })
            BrokenRecordRestorer.RestoreResult.Success(12_000_000L)
        }
        every { resolver.openOutputStream(document, "wt") } throws IOException("No space left on device")
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)

        assertFalse(dataSource.restoreBrokenRecord(1))

        // The document is still broken: the index is the only exact way to rebuild it later.
        assertTrue(frameIndex.exists())
        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun `a recording in a picked folder that cannot be restored is not written back`() = runBlocking {
        val original = documentContent.copyOf()
        val frameIndex = givenFrameIndex()
        every { restorer.restoreFile(any(), any(), any(), any(), any(), any()) } answers {
            File(firstArg<String>()).writeBytes(ByteArray(3))
            BrokenRecordRestorer.RestoreResult.Failed("no audio")
        }
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)

        assertFalse(dataSource.restoreBrokenRecord(1))

        assertEquals(0, documentWrites)
        assertArrayEquals(original, documentContent)
        verify(exactly = 0) { recordDao.updateRecord(any()) }
        assertTrue(frameIndex.exists())
    }

    @Test
    fun `a recording in a folder out of reach is not restored`() = runBlocking {
        every { resolver.query(any(), any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for $TREE_ID")
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)

        assertFalse(dataSource.restoreBrokenRecord(1))

        verify(exactly = 0) { restorer.restoreFile(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun `an interrupted recording in a picked folder whose provider reports no size is restored`() = runBlocking {
        reportsSize = false
        every { restorer.restoreFile(any(), any(), any(), any(), any(), any()) } answers {
            File(firstArg<String>()).writeBytes(ByteArray(520) { 7 })
            BrokenRecordRestorer.RestoreResult.Success(12_000_000L)
        }
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)
        val saved = slot<RecordEntity>()
        every { recordDao.updateRecord(capture(saved)) } returns 1

        assertTrue(dataSource.restoreBrokenRecord(1))

        assertEquals(1, documentWrites)
        // The size of the copy written back, not the provider's unknown one.
        assertEquals(520L, saved.captured.size)
    }

    @Test
    fun `an empty document whose provider reports no size is not restored`() = runBlocking {
        reportsSize = false
        documentContent = ByteArray(0)
        every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)

        assertFalse(dataSource.restoreBrokenRecord(1))

        verify(exactly = 0) { restorer.restoreFile(any(), any(), any(), any(), any(), any()) }
        assertEquals(0, documentWrites)
        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun `a document is restored from the frame index its record claimed, not one a local recording owns`() =
        runBlocking {
            every { restorer.restoreFile(any(), any(), any(), any(), any(), any()) } answers {
                File(firstArg<String>()).writeBytes(ByteArray(520) { 7 })
                BrokenRecordRestorer.RestoreResult.Success(12_000_000L)
            }
            every { recordDao.getRecordById(1) } returns brokenEntity(1, documentPath)
            every { recordDao.updateRecord(any()) } returns 1
            // Another unfinished recording, still a private file, is called what the document is.
            val local = tempFolder.newFile("Record-1.m4a").apply { writeBytes(ByteArray(400)) }
            givenBroken(brokenEntity(1, documentPath), brokenEntity(2, local.absolutePath))
            val othersIndex = givenFrameIndex()
            val claimed = AacFrameIndex.recordSidecarFile(1L, scratch).apply { writeBytes(ByteArray(16)) }

            assertTrue(dataSource.restoreBrokenRecord(1))

            verify(exactly = 1) {
                restorer.restoreFile(any(), any(), any(), keepFrameIndex = true, recordId = 1L, matchFrameIndexByName = false)
            }
            assertFalse(claimed.exists())
            assertTrue("the other recording still needs its index", othersIndex.exists())
        }

    // ── Fixtures ───────────────────────────────────────────────────────────────

    /** The AAC frame index the recorder left in scratch storage for the document's recording. */
    private fun givenFrameIndex(): File =
        AacFrameIndex.sidecarFile(File(scratch, "Record-1.m4a"), scratch).apply { writeBytes(ByteArray(16)) }

    private fun givenBroken(vararg entities: RecordEntity) {
        every { recordDao.getBrokenRecords() } returns entities.toList()
    }

    private fun brokenEntity(id: Long, path: String) = RecordEntity(
        id = id,
        name = "Record-$id",
        duration = 0,
        created = 100500,
        added = 500100,
        removed = -1,
        path = path,
        format = "m4a",
        size = 0,
        sampleRate = 44100,
        channelCount = 1,
        bitrate = 128000,
        isBookmarked = false,
        isWaveformProcessed = false,
        isMovedToRecycle = false,
        amps = IntArray(0),
    )

    private fun grantHeld(held: Boolean) {
        val permission = mockk<UriPermission> {
            every { uri } returns tree
            every { isReadPermission } returns true
            every { isWritePermission } returns true
        }
        every { resolver.persistedUriPermissions } returns if (held) listOf(permission) else emptyList()
    }

    private fun folderIsThere() {
        every { resolver.query(folder, any(), any(), any(), any()) } returns
            MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE))
                .apply { addRow(arrayOf(DocumentsContract.Document.MIME_TYPE_DIR)) }
    }

    /** The document answers queries for its id, name and size, and can be read and overwritten. */
    private fun documentIsThere() {
        every { resolver.query(document, any(), any(), any(), any()) } answers {
            val projection = secondArg<Array<String>>()
            MatrixCursor(projection).apply {
                addRow(projection.map<String, Any?> { column ->
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> DOCUMENT_ID
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "Record-1.m4a"
                        DocumentsContract.Document.COLUMN_SIZE -> documentContent.size.toLong().takeIf { reportsSize }
                        else -> null
                    }
                }.toTypedArray())
            }
        }
        every { resolver.openInputStream(document) } answers { ByteArrayInputStream(documentContent) }
        every { resolver.openOutputStream(document, "wt") } answers {
            object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    documentContent = toByteArray()
                    documentWrites++
                }
            }
        }
    }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
        const val TREE_ID = "1A2B-3C4D:Rec"
        const val DOCUMENT_ID = "1A2B-3C4D:Rec/Record-1.m4a"
    }
}
