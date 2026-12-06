package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.app.AppRecorderImpl
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers when HomeActivity starts the storage move ([RecordsStorageMigrationStarter]): on its own
 * once per process, for a reason whenever it has work to do, and never with IO on the caller's
 * thread.
 */
class RecordsStorageMigrationStarterTest {

    private companion object {
        const val IO_THREAD = "test-io"
        const val TREE_URI = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    }

    private val sharedDestination = RecordsDestination.Directory(File("/storage/emulated/0/Music/AudioRecorder"))

    private val prefs = mockk<PrefsV2>(relaxed = true)
    private val fileDataSource = mockk<FileDataSource>()
    private val recordDocuments = mockk<RecordDocuments>()
    private val gate = RecordsStorageMigrationGate()

    private val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    /** IO calls made by the check, and the threads they were made on. */
    private val ioCalls = Collections.synchronizedList(mutableListOf<String>())
    private val ioThreads = Collections.synchronizedSet(mutableSetOf<String>())

    /** `isAutomatic` of each service start, and the threads they were made on. */
    private val starts = mutableListOf<Boolean>()
    private val startThreads = mutableSetOf<String>()

    private var canStart = true

    /** Shared storage: recordings fell back to private storage when it was last resolved. */
    @Volatile
    private var isFallback = false

    /** Shared storage: whether it can be written when it is resolved again. */
    @Volatile
    private var isSharedStorageUsable = true

    /** Picked folder: whether the app still holds its grant. Kept while its SD card is out. */
    @Volatile
    private var hasFolderAccess = true

    /** Picked folder: whether it answers and accepts new documents, which needs the grant too. */
    @Volatile
    private var isFolderAnswering = true

    /** Set to hold [FileDataSource.getRecordsDestination] on the IO thread: entered, then release. */
    @Volatile
    private var holdDestination: Pair<CountDownLatch, CountDownLatch>? = null

    /** [FileDataSource.getRecordsDestination] calls in progress, and the most seen at once. */
    private val destinationsInFlight = AtomicInteger()
    private val maxDestinationsInFlight = AtomicInteger()

    private lateinit var starter: RecordsStorageMigrationStarter

    @Before
    fun setUp() {
        every { prefs.isRecordsStorageMigrated } returns false
        every { prefs.isFirstRun } returns false
        every { prefs.isStorageLocationChosen } returns true
        every { prefs.isDatabaseMigratedToRoom } returns true
        every { prefs.storageLocation } returns StorageLocation.PublicRecordings
        every { prefs.customStorageFolderUri } returns null
        every { fileDataSource.isUsingFallbackDirectory() } answers {
            ioCall("isUsingFallbackDirectory")
            isFallback
        }
        every { fileDataSource.invalidateRecordingDir() } answers {
            ioCall("invalidateRecordingDir")
            isFallback = !isSharedStorageUsable
        }
        every { fileDataSource.getRecordsDestination() } answers {
            ioCall("getRecordsDestination")
            maxDestinationsInFlight.accumulateAndGet(destinationsInFlight.incrementAndGet(), ::maxOf)
            try {
                holdDestination?.let { (entered, release) ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                if (isFallback) null else sharedDestination
            } finally {
                destinationsInFlight.decrementAndGet()
            }
        }
        every { recordDocuments.hasAccess(TREE_URI) } answers {
            ioCall("hasAccess")
            hasFolderAccess
        }
        every { recordDocuments.isWritable(TREE_URI) } answers {
            ioCall("isWritable")
            hasFolderAccess && isFolderAnswering
        }
        starter = RecordsStorageMigrationStarter(prefs, fileDataSource, recordDocuments, gate, ioDispatcher)
    }

    @After
    fun tearDown() {
        ioExecutor.shutdownNow()
    }

    private fun ioCall(name: String) {
        ioCalls += name
        ioThreads += Thread.currentThread().name
    }

    private suspend fun resume() = check(isExplicit = false)

    private suspend fun check(isExplicit: Boolean) = starter.startIfDue(
        isExplicit = isExplicit,
        canStart = { canStart },
        start = { isAutomatic ->
            starts += isAutomatic
            startThreads += Thread.currentThread().name
        },
    )

    private fun givenPickedFolder() {
        every { prefs.storageLocation } returns StorageLocation.CustomFolder
        every { prefs.customStorageFolderUri } returns TREE_URI
    }

    @Test
    fun `starts on its own once per process however often Home resumes`() = runTest {
        repeat(5) { resume() }

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `shared storage is checked on the IO dispatcher and the service started on the caller's thread`() = runTest {
        isFallback = true
        val callerThread = Thread.currentThread().name

        resume()

        assertEquals(
            listOf("isUsingFallbackDirectory", "invalidateRecordingDir", "getRecordsDestination"),
            ioCalls,
        )
        assertEquals(setOf(IO_THREAD), ioThreads)
        assertEquals(setOf(callerThread), startThreads)
        assertNotEquals(IO_THREAD, callerThread)
    }

    @Test
    fun `a picked folder is checked on the IO dispatcher and the service started on the caller's thread`() = runTest {
        givenPickedFolder()
        val callerThread = Thread.currentThread().name

        resume()

        assertEquals(listOf("isWritable"), ioCalls)
        assertEquals(setOf(IO_THREAD), ioThreads)
        assertEquals(listOf(true), starts)
        assertEquals(setOf(callerThread), startThreads)
    }

    @Test
    fun `a start for a reason bypasses the spent automatic start`() = runTest {
        resume()
        check(isExplicit = true)
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `no automatic start after a start for a reason`() = runTest {
        check(isExplicit = true)
        repeat(3) { resume() }

        assertEquals(listOf(false), starts)
    }

    @Test
    fun `once the automatic start is spent a picked folder is not checked on resume`() = runTest {
        givenPickedFolder()
        resume()
        ioCalls.clear()

        repeat(3) { resume() }

        assertEquals(emptyList<String>(), ioCalls)
        assertEquals(listOf(true), starts)
    }

    @Test
    fun `once the automatic start is spent the app folder is not checked on resume`() = runTest {
        every { prefs.storageLocation } returns StorageLocation.Private
        resume()
        ioCalls.clear()

        repeat(3) { resume() }

        assertEquals(emptyList<String>(), ioCalls)
        assertEquals(listOf(true), starts)
    }

    @Test
    fun `once the automatic start is spent working shared storage is not probed on resume`() = runTest {
        resume()
        ioCalls.clear()

        repeat(3) { resume() }

        // Read from the cache, never resolved again: resolving writes a probe file.
        assertTrue(ioCalls.all { it == "isUsingFallbackDirectory" })
        verify(exactly = 1) { fileDataSource.getRecordsDestination() }
        assertEquals(listOf(true), starts)
    }

    @Test
    fun `shared storage working again after a fallback starts the move after the automatic start`() = runTest {
        resume()
        // A recording found the folder gone and fell back to private storage.
        isFallback = true
        isSharedStorageUsable = false

        resume()
        assertEquals(listOf(true), starts)

        isSharedStorageUsable = true
        resume()
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `shared storage not usable does not spend the automatic start`() = runTest {
        isFallback = true
        isSharedStorageUsable = false

        resume()
        assertTrue(starts.isEmpty())
        assertTrue(gate.isAutomaticStartAllowed())

        isSharedStorageUsable = true
        resume()

        // The gate was still open: the process' automatic start, now taken.
        assertEquals(listOf(false), starts)
        assertFalse(gate.isAutomaticStartAllowed())
    }

    @Test
    fun `a check that ends with Home in the background starts nothing and keeps the automatic start`() = runTest {
        canStart = false
        resume()
        assertTrue(starts.isEmpty())
        assertTrue(gate.isAutomaticStartAllowed())

        canStart = true
        resume()

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `a start for a reason that ends with Home in the background is made on the next resume`() = runTest {
        resume()
        canStart = false
        check(isExplicit = true)
        assertEquals(listOf(true), starts)

        canStart = true
        resume()
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `shared storage back from a fallback with Home in the background is started on the next resume`() = runTest {
        resume()
        isFallback = true
        canStart = false
        resume()
        assertEquals(listOf(true), starts)

        canStart = true
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `a start for a reason waits for the picked folder to be reachable`() = runTest {
        givenPickedFolder()
        resume()
        hasFolderAccess = false
        check(isExplicit = true)
        resume()
        assertEquals(listOf(true), starts)

        hasFolderAccess = true
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `a picked folder out of reach does not spend the automatic start`() = runTest {
        givenPickedFolder()
        hasFolderAccess = false
        resume()
        assertTrue(starts.isEmpty())

        hasFolderAccess = true
        resume()

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `a picked folder whose SD card is out does not spend the automatic start though its grant is held`() = runTest {
        givenPickedFolder()
        isFolderAnswering = false
        resume()
        assertTrue(starts.isEmpty())
        assertTrue(gate.isAutomaticStartAllowed())

        // The card is put back in.
        isFolderAnswering = true
        resume()

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `shared storage back from a fallback is kept when the check is cancelled during the IO`() = runTest {
        resume()
        isFallback = true
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        holdDestination = entered to release

        // Home destroyed, by a rotation say, while the check resolves shared storage again.
        val check = launch(start = CoroutineStart.UNDISPATCHED) { resume() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        check.cancel()
        release.countDown()
        check.join()
        holdDestination = null
        assertEquals(listOf(true), starts)

        // The recreated activity's check finds shared storage cached as working.
        resume()

        assertEquals(listOf(true, false), starts)
    }

    @Test
    fun `a finished move starts nothing and drops a request`() = runTest {
        every { prefs.isRecordsStorageMigrated } returns true

        check(isExplicit = true)

        assertTrue(starts.isEmpty())
        assertTrue(ioCalls.isEmpty())
        assertFalse(gate.isExplicitStartRequested())
        assertTrue(gate.isAutomaticStartAllowed())
    }

    @Test
    fun `a fresh install is marked done without a start`() = runTest {
        every { prefs.isFirstRun } returns true

        resume()

        verify { prefs.isRecordsStorageMigrated = true }
        assertTrue(starts.isEmpty())
        assertTrue(ioCalls.isEmpty())
    }

    @Test
    fun `a fresh install drops a request`() = runTest {
        every { prefs.isFirstRun } returns true

        check(isExplicit = true)

        assertTrue(starts.isEmpty())
        assertFalse(gate.isExplicitStartRequested())
    }

    @Test
    fun `a check waits for the IO of the cancelled check it replaced`() = runTest {
        // Two IO threads: on one, the second check's IO would wait for the first's anyway.
        val ioPool = Executors.newFixedThreadPool(2) { Thread(it, IO_THREAD) }
        starter = RecordsStorageMigrationStarter(
            prefs, fileDataSource, recordDocuments, gate, ioPool.asCoroutineDispatcher(),
        )
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            holdDestination = entered to release
            val first = launch(start = CoroutineStart.UNDISPATCHED) { check(isExplicit = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // The user picks a location while the first check is still resolving.
            first.cancel()
            val second = launch(start = CoroutineStart.UNDISPATCHED) { check(isExplicit = true) }
            // Time for the second check to reach the free IO thread, were it not held back.
            Thread.sleep(200)
            release.countDown()
            first.join()
            second.join()

            assertEquals(1, maxDestinationsInFlight.get())
            assertEquals(listOf(false), starts)
        } finally {
            ioPool.shutdownNow()
        }
    }

    @Test
    fun `waits for the location to be chosen without spending the automatic start`() = runTest {
        every { prefs.isStorageLocationChosen } returns false
        resume()
        assertTrue(starts.isEmpty())
        assertTrue(ioCalls.isEmpty())

        every { prefs.isStorageLocationChosen } returns true
        resume()

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `waits for the database import without spending the automatic start`() = runTest {
        every { prefs.isDatabaseMigratedToRoom } returns false
        resume()
        assertTrue(starts.isEmpty())

        every { prefs.isDatabaseMigratedToRoom } returns true
        resume()

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `waits for a legacy recording to end without spending the automatic start`() = runTest {
        mockkStatic(AppRecorderImpl::class)
        try {
            every { AppRecorderImpl.isRecordingInProgress() } returns true
            resume()
            assertTrue(starts.isEmpty())

            every { AppRecorderImpl.isRecordingInProgress() } returns false
            resume()
        } finally {
            unmockkStatic(AppRecorderImpl::class)
        }

        assertEquals(listOf(true), starts)
    }

    @Test
    fun `a run started by the service closes the gate for HomeActivity`() = runTest {
        // Settings starts the service itself; the service marks the run as it begins.
        gate.onRunStarted()

        resume()

        assertTrue(starts.isEmpty())
    }
}
