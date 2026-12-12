package com.dimowner.audiorecorder.v2.data.migration

import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.database.sqlite.SQLiteDiskIOException
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.v2.app.settings.TestARApplication
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import com.dimowner.audiorecorder.v2.data.answerThroughProviderClient
import com.dimowner.audiorecorder.v2.data.room.AppDatabase
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

/**
 * Which folder grants survive a storage move. A record whose file was already gone stays in the
 * folder the user moved away from, and must keep that folder's grant, as must every record still
 * waiting to be moved: a record in a folder the app holds no grant on counts as lost (see
 * [RecordDocuments.presence]), so a grant given up too early makes a recording that is fine lost.
 * And what a move makes of a record in a folder that is gone for good, which earlier releases
 * left behind.
 *
 * Real database and real [RecordDocuments]; only the system's grants, the provider and the state
 * of the storage volumes are faked.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class RecordsStorageMoverFolderAccessTest {

    private val oldFolder = tree("primary:QA_Old")
    private val otherFolder = tree("primary:QA_Other")
    private val currentFolder = tree("primary:QA_Current")

    private lateinit var db: AppDatabase
    private lateinit var resolver: ContentResolver
    private lateinit var moveJournal: MoveJournal
    private lateinit var recordDocuments: RecordDocuments
    private lateinit var mover: RecordsStorageMover

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java
        ).allowMainThreadQueries().build()
        resolver = mockk()
        resolver.answerThroughProviderClient()
        every { resolver.releasePersistableUriPermission(any(), any()) } just runs
        moveJournal = mockk(relaxed = true)
        every { moveJournal.interrupted() } returns null
        mover = mover(db.recordDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `a folder a record still points into keeps its grant`() {
        insert("/storage/emulated/0/Android/data/app/files/Music/records/Record-1.m4a")
        insert(document(oldFolder, "primary:QA_Old/Record-2.m4a"))
        grant(oldFolder, otherFolder, currentFolder)

        mover.releaseUnusedFolderAccess { currentFolder.toString() }

        verify(exactly = 1) { resolver.releasePersistableUriPermission(otherFolder, any()) }
        verify(exactly = 0) { resolver.releasePersistableUriPermission(oldFolder, any()) }
        verify(exactly = 0) { resolver.releasePersistableUriPermission(currentFolder, any()) }
    }

    @Test
    fun `a record in the trash keeps its folder's grant too`() {
        // Its file is still the user's until the trash is emptied.
        insert(document(oldFolder, "primary:QA_Old/.trash-Record-2.m4a"), isTrashed = true)
        grant(oldFolder)

        mover.releaseUnusedFolderAccess { null }

        verify(exactly = 0) { resolver.releasePersistableUriPermission(any(), any()) }
    }

    @Test
    fun `folders no record points into lose their grant`() {
        insert("/storage/emulated/0/Recordings/AudioRecorder/Record-1.m4a")
        grant(oldFolder, otherFolder)

        mover.releaseUnusedFolderAccess { null }

        verify(exactly = 1) { resolver.releasePersistableUriPermission(oldFolder, any()) }
        verify(exactly = 1) { resolver.releasePersistableUriPermission(otherFolder, any()) }
    }

    @Test
    fun `the folder in use keeps its grant before any record is in it`() {
        grant(currentFolder)

        mover.releaseUnusedFolderAccess { currentFolder.toString() }

        verify(exactly = 0) { resolver.releasePersistableUriPermission(any(), any()) }
    }

    @Test
    fun `a release waits for a move still copying, and keeps the folder that move points into`() {
        // A publish into the old folder, still copying when the run that moved away from it ends.
        val privatePath = "/storage/emulated/0/Android/data/app/files/Music/records/Record-1.m4a"
        val publishedPath = document(oldFolder, "primary:QA_Old/Record-1.m4a")
        val id = insert(privatePath)
        grant(oldFolder)
        val isCopying = CountDownLatch(1)
        val finishCopy = CountDownLatch(1)
        // The first thing a move does under the lock, so it stands in for the whole copy.
        every { moveJournal.interrupted() } answers {
            isCopying.countDown()
            finishCopy.await(5, SECONDS)
            // A publish re-points the row only once its copy is complete.
            db.recordDao().updateRecordPath(id, privatePath, publishedPath)
            null
        } andThen null
        val record = db.recordDao().getRecordById(id)!!
        val move = thread {
            mover.move(record, RecordsDestination.Directory(File("/unused")), inFlightRecordId = -1)
        }
        assertTrue(isCopying.await(5, SECONDS))

        val release = thread { mover.releaseUnusedFolderAccess { null } }
        release.join(200)
        assertTrue("The release ran while a move was still copying", release.isAlive)
        finishCopy.countDown()
        move.join(5_000)
        release.join(5_000)

        verify(exactly = 0) { resolver.releasePersistableUriPermission(oldFolder, any()) }
    }

    @Test
    fun `a database that cannot be read keeps every grant`() {
        val recordDao = mockk<RecordDao> {
            every { getOneDocumentPathPerFolder() } throws SQLiteDiskIOException("disk I/O error")
        }
        grant(oldFolder, otherFolder)

        // Does not throw: the run has already moved everything and been marked done.
        mover(recordDao).releaseUnusedFolderAccess { null }

        verify(exactly = 0) { resolver.releasePersistableUriPermission(any(), any()) }
    }

    @Test
    fun `a copy a killed move left in a folder is removed before that folder's grant goes`() {
        // Once the grant is gone the copy cannot be deleted, and it stays in the user's folder.
        val leftover = document(oldFolder, "primary:QA_Old/Record-1.m4a")
        journalNames(leftover)
        every { resolver.call(any<String>(), any(), any(), any()) } returns null
        grant(oldFolder)

        mover.releaseUnusedFolderAccess { null }

        verifyOrder {
            resolver.call(AUTHORITY, any(), any(), any())
            moveJournal.clear()
            resolver.releasePersistableUriPermission(oldFolder, any())
        }
    }

    @Test
    fun `a copy that could not be deleted stays in the journal, and its folder keeps its grant`() {
        // A provider that fails for a moment: the next move or app start tries again.
        val leftover = document(oldFolder, "primary:QA_Old/Record-1.m4a")
        journalNames(leftover)
        every { resolver.call(any<String>(), any(), any(), any()) } throws IllegalStateException("gone")
        grant(oldFolder)

        mover.releaseUnusedFolderAccess { null }

        verify(exactly = 1) { resolver.call(AUTHORITY, any(), any(), any()) }
        verify(exactly = 0) { moveJournal.clear() }
        verify(exactly = 0) { resolver.releasePersistableUriPermission(any(), any()) }
    }

    @Test
    fun `a copy in a folder the app has no grant on any more is forgotten`() {
        // No try could ever delete it, and each would fail and be reported.
        journalNames(document(oldFolder, "primary:QA_Old/Record-1.m4a"))
        grant(otherFolder)

        mover.releaseUnusedFolderAccess { null }

        verify(exactly = 0) { resolver.call(any<String>(), any(), any(), any()) }
        verify(exactly = 1) { moveJournal.clear() }
    }

    @Test
    fun `the folder in use is asked for once the lock is held, not before`() {
        // The user picks another folder while a long copy holds the lock. Its grant is old by the
        // time the release runs, so only being the folder in use keeps it.
        grant(oldFolder, currentFolder)
        var folderInUse = oldFolder.toString()
        val isCopying = CountDownLatch(1)
        val finishCopy = CountDownLatch(1)
        every { moveJournal.interrupted() } answers {
            isCopying.countDown()
            finishCopy.await(5, SECONDS)
            null
        } andThen null
        val record = db.recordDao().getRecordById(insert("/storage/emulated/0/Music/Record-1.m4a"))!!
        val move = thread {
            mover.move(record, RecordsDestination.Directory(File("/unused")), inFlightRecordId = -1)
        }
        assertTrue(isCopying.await(5, SECONDS))

        val release = thread { mover.releaseUnusedFolderAccess { folderInUse } }
        release.join(200)
        folderInUse = currentFolder.toString()
        finishCopy.countDown()
        move.join(5_000)
        release.join(5_000)

        verify(exactly = 0) { resolver.releasePersistableUriPermission(currentFolder, any()) }
        verify(exactly = 1) { resolver.releasePersistableUriPermission(oldFolder, any()) }
    }

    @Test
    fun `a grant taken moments ago is kept, the folder may have just been picked`() {
        // Settings takes the grant before it switches the storage location to the folder.
        grant(oldFolder)
        grant(otherFolder, persistedTime = System.currentTimeMillis(), append = true)

        mover.releaseUnusedFolderAccess { null }

        verify(exactly = 1) { resolver.releasePersistableUriPermission(oldFolder, any()) }
        verify(exactly = 0) { resolver.releasePersistableUriPermission(otherFolder, any()) }
    }

    @Test
    fun `a record in a folder whose grant an older version gave up is skipped, so the move can finish`() {
        // 2.5.x gave the grant up after a clean run found this record's file gone. Failing it
        // would keep the move unfinished for good, with a toast on every resume.
        val id = insert(document(oldFolder, "primary:QA_Old/Record-1.m4a"))
        grant(currentFolder)

        val outcome = mover.move(db.recordDao().getRecordById(id)!!, privateDir, inFlightRecordId = -1L)

        assertEquals(RecordsStorageMover.Outcome.SKIPPED, outcome)
        verify(exactly = 0) { resolver.query(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a record in a folder deleted outside the app is skipped, one on an SD card that is out fails`() {
        val id = insert(document(oldFolder, "primary:QA_Old/Record-1.m4a"))
        grant(oldFolder)
        every { resolver.query(any(), any(), any(), any(), any()) } throws
            FileNotFoundException("Missing file for primary:QA_Old")
        val record = db.recordDao().getRecordById(id)!!

        recordDocuments.volumeState = { if (it == "primary") Environment.MEDIA_MOUNTED else null }
        assertEquals(RecordsStorageMover.Outcome.SKIPPED, mover.move(record, privateDir, inFlightRecordId = -1L))

        // The same answer from a folder whose volume is not mounted: it may well come back.
        recordDocuments.volumeState = { null }
        assertEquals(RecordsStorageMover.Outcome.FAILED, mover.move(record, privateDir, inFlightRecordId = -1L))
    }

    @Test
    fun `content paths with no document segment are each read, not collapsed into one`() {
        // Grouped by the empty prefix, only one of them would come back.
        insert("content://media/external/audio/media/5")
        insert(oldFolder.toString())
        insert(document(currentFolder, "primary:QA_Current/Record-1.m4a"))

        val paths = db.recordDao().getOneDocumentPathPerFolder()

        assertEquals(3, paths.size)
        val recordDocuments = RecordDocuments(mockk())
        assertEquals(
            setOf(currentFolder.toString(), oldFolder.toString()),
            paths.mapNotNull { recordDocuments.folderOf(it) }.toSet(),
        )
    }

    @Test
    fun `the folders are read as one path per folder, however many records each holds`() {
        repeat(50) { insert(document(currentFolder, "primary:QA_Current/Record-$it.m4a")) }
        insert(document(oldFolder, "primary:QA_Old/Record-1.m4a"))
        insert(document(oldFolder, "primary:QA_Old/Sub/Record-2.m4a"), isTrashed = true)
        insert("/storage/emulated/0/Recordings/AudioRecorder/Record-1.m4a")

        val paths = db.recordDao().getOneDocumentPathPerFolder()

        assertEquals(2, paths.size)
        val recordDocuments = RecordDocuments(mockk())
        assertEquals(
            setOf(currentFolder.toString(), oldFolder.toString()),
            paths.mapNotNull { recordDocuments.folderOf(it) }.toSet(),
        )
    }

    private fun mover(recordDao: RecordDao): RecordsStorageMover {
        val context = mockk<Context> { every { contentResolver } returns resolver }
        recordDocuments = RecordDocuments(context).apply { volumeState = { null } }
        return RecordsStorageMover(
            recordDao, mockk(relaxed = true), recordDocuments, moveJournal,
            mockk(relaxed = true), mockk(relaxed = true), ScratchDirProvider { null },
            mockk(relaxed = true),
        )
    }

    private fun tree(treeId: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, treeId)

    /** Where the moves above head; never reached, as each ends before it copies. */
    private val privateDir = RecordsDestination.Directory(File("/data/user/0/app/files/Music/records"))

    private fun document(tree: Uri, documentId: String): String =
        DocumentsContract.buildDocumentUriUsingTree(tree, documentId).toString()

    /** The journal names [path] until it is cleared, as the real one does. */
    private fun journalNames(path: String) {
        var entry: String? = path
        every { moveJournal.interrupted() } answers { entry }
        every { moveJournal.clear() } answers { entry = null }
    }

    private val grants = mutableListOf<UriPermission>()

    /** Grants on [trees], taken at [persistedTime], long ago by default. */
    private fun grant(vararg trees: Uri, persistedTime: Long = 0, append: Boolean = false) {
        if (!append) grants.clear()
        grants += trees.map { tree ->
            mockk<UriPermission> {
                every { uri } returns tree
                every { isReadPermission } returns true
                every { isWritePermission } returns true
                every { this@mockk.persistedTime } returns persistedTime
            }
        }
        every { resolver.persistedUriPermissions } returns grants.toList()
    }

    private fun insert(path: String, isTrashed: Boolean = false): Long =
        db.recordDao().insertRecord(
            RecordEntity(
                name = path.substringAfterLast("%2F").substringAfterLast('/'),
                duration = 1000,
                created = 0,
                added = 0,
                removed = if (isTrashed) 1 else Long.MAX_VALUE,
                path = path,
                format = "m4a",
                size = 1,
                sampleRate = 44100,
                channelCount = 1,
                bitrate = 128000,
                isBookmarked = false,
                isWaveformProcessed = true,
                isMovedToRecycle = isTrashed,
                amps = intArrayOf(),
            )
        )

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
    }
}
