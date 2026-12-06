package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.MoveResult
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.Outcome
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.Page
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException

/**
 * One run of the storage move: which outcomes count against a record, when a run counts as done
 * with records parked, what the user is told and what analytics hear.
 */
class StorageMoveRunTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val analytics = mockk<AnalyticsTracker>(relaxed = true)
    private lateinit var ledger: MoveFailureLedger
    private var runCount = 0

    private val shared = moveDestinationKey(StorageLocation.PublicRecordings, null)

    @Before
    fun setUp() {
        ledger = FileMoveFailureLedger(File(tempFolder.root, "move-failures"), versionCode = 954)
    }

    private fun newRun(destinationKey: String = shared) =
        StorageMoveRun(ledger, analytics, destinationKey, runId = "run-${++runCount}")

    /** One run in which [record] ends as [result]: the page holding it, then the record. */
    private fun runWith(
        record: RecordEntity,
        result: MoveResult,
        isWalkComplete: Boolean = true,
    ): StorageMoveRun.Summary = newRun().run {
        onPage(Page(scannedCount = 1, pending = listOf(record)))
        onResult(record, result)
        finish(isWalkComplete)
    }

    private fun failure(
        stage: MoveStage = MoveStage.CREATE,
        error: String = "IOException: Operation not permitted",
        extension: String = "del",
    ) = MoveResult(Outcome.FAILED, MoveFailure(stage, extension, MoveTargetKind.AUDIO_DIR, error))

    @Test
    fun `a record that fails is retried, and parked in its third run`() {
        val record = entity(1L)

        val first = runWith(record, failure())
        val second = runWith(record, failure())
        val third = runWith(record, failure())

        assertEquals(StorageMoveRun.Notice.WILL_RETRY, first.notice)
        assertFalse("a failure is left to retry", first.isDone)
        assertNull("the same failure again is not news", second.notice)
        assertFalse(second.isDone)
        assertEquals(StorageMoveRun.Notice.LEFT_BEHIND, third.notice)
        assertEquals(1, third.parked)
        assertEquals(0, third.failed)
        assertTrue("only a parked record is left: the move is done", third.isDone)
        assertTrue(ledger.isParked(1L))
    }

    @Test
    fun `a run whose only leftovers were parked before counts as done`() {
        repeat(PARK_AFTER_FAILED_RUNS) { runWith(entity(1L), failure()) }

        val summary = newRun().run {
            onPage(Page(scannedCount = 2, pending = listOf(entity(2L)), parkedIds = listOf(1L)))
            onResult(entity(2L), MoveResult(Outcome.MOVED))
            finish(isWalkComplete = true)
        }

        assertTrue(summary.isDone)
        assertEquals(1, summary.parked)
        assertEquals(1, summary.moved)
        assertNull(summary.notice)
        assertTrue("kept by the run that saw it left behind", ledger.isParked(1L))
    }

    @Test
    fun `waiting for a later run never counts against a record`() {
        repeat(5) {
            runWith(entity(1L), MoveResult(Outcome.DEFERRED))
            runWith(entity(2L), MoveResult(Outcome.NO_SPACE))
        }

        assertFalse(ledger.isParked(1L))
        assertFalse(ledger.isParked(2L))
        verify(exactly = 0) { analytics.trackStorageMoveRecordFailed(any(), any(), any(), any(), any()) }
        assertFalse(runWith(entity(1L), MoveResult(Outcome.DEFERRED)).isDone)
        assertEquals(StorageMoveRun.Notice.NO_SPACE, runWith(entity(2L), MoveResult(Outcome.NO_SPACE)).notice)
    }

    @Test
    fun `a source folder out of reach never parks its record and keeps the move unfinished`() {
        val summaries = (1..5).map { runWith(entity(1L), failure(stage = MoveStage.UNREACHABLE_FOLDER)) }

        assertFalse(ledger.isParked(1L))
        assertTrue(summaries.none { it.isDone })
        assertEquals(StorageMoveRun.Notice.WILL_RETRY, summaries.first().notice)
        assertTrue(summaries.drop(1).all { it.notice == null })
    }

    @Test
    fun `a record that moves is forgotten`() {
        runWith(entity(1L), failure())
        runWith(entity(1L), failure())

        runWith(entity(1L), MoveResult(Outcome.MOVED))
        runWith(entity(1L), failure())

        assertFalse("counted from scratch after the move", ledger.isParked(1L))
    }

    @Test
    fun `a record the whole walk did not see left over is forgotten`() {
        repeat(PARK_AFTER_FAILED_RUNS) { runWith(entity(1L), failure()) }

        // Deleted, or moved by something else: it is in no page any more.
        newRun().run {
            onPage(Page(scannedCount = 0, pending = emptyList()))
            finish(isWalkComplete = false)
        }
        assertTrue("a walk cut short cannot tell", ledger.isParked(1L))

        newRun().run {
            onPage(Page(scannedCount = 0, pending = emptyList()))
            finish(isWalkComplete = true)
        }
        assertFalse(ledger.isParked(1L))
    }

    @Test
    fun `each record's failure is reported once per stage, and its parking once`() {
        repeat(4) { runWith(entity(1L), failure(stage = MoveStage.CREATE)) }
        runWith(entity(2L), failure(stage = MoveStage.COPY))

        verify(exactly = 1) {
            analytics.trackStorageMoveRecordFailed("create", any(), "del", "audio_dir", attempt = 1)
        }
        verify(exactly = 1) {
            analytics.trackStorageMoveRecordFailed("copy", any(), any(), any(), attempt = 1)
        }
        verify(exactly = 1) {
            analytics.trackStorageMoveRecordParked(reason = "repeated_failure", stage = "create", extension = "del")
        }
    }

    @Test
    fun `a failure that does not count is reported as no attempt, after counted ones too`() {
        repeat(2) { runWith(entity(1L), failure(stage = MoveStage.COPY)) }

        runWith(entity(1L), failure(stage = MoveStage.UNREACHABLE_FOLDER))

        verify(exactly = 1) {
            analytics.trackStorageMoveRecordFailed("unreachable_folder", any(), any(), any(), attempt = 0)
        }
    }

    @Test
    fun `no path reaches the per-record event`() {
        val error = FileNotFoundException(
            "/storage/emulated/0/Recordings/AudioRecorder/Anna's birthday.m4a: open failed: EPERM (Operation not permitted)",
        )
        val sent = slot<String>()
        val result = MoveResult(
            Outcome.FAILED,
            MoveFailure(MoveStage.COPY, "m4a", MoveTargetKind.AUDIO_DIR, describeMoveError(error), error),
        )

        runWith(entity(1L), result)

        verify { analytics.trackStorageMoveRecordFailed(any(), capture(sent), any(), any(), any()) }
        assertEquals("FileNotFoundException: open failed: EPERM (Operation not permitted)", sent.captured)
    }

    @Test
    fun `the top stage is the one most failures stopped at`() {
        val summary = newRun().run {
            val records = (1L..3L).map { entity(it) }
            onPage(Page(scannedCount = 3, pending = records))
            onResult(records[0], failure(stage = MoveStage.COPY))
            onResult(records[1], failure(stage = MoveStage.CREATE))
            onResult(records[2], failure(stage = MoveStage.CREATE))
            finish(isWalkComplete = true)
        }

        assertEquals("create", summary.failedStageTop)
        assertEquals(3, summary.failed)
        assertEquals("none", runWith(entity(9L), MoveResult(Outcome.MOVED)).failedStageTop)
    }

    @Test
    fun `a run towards another location tries parked records again`() {
        repeat(PARK_AFTER_FAILED_RUNS) { runWith(entity(1L), failure()) }

        newRun(destinationKey = moveDestinationKey(StorageLocation.Private, null))

        assertFalse(ledger.isParked(1L))
    }

    private fun entity(id: Long) = RecordEntity(
        id = id,
        name = "Record-$id",
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = "/data/user/0/app/files/Music/records/Record-$id.m4a.del",
        format = "m4a",
        size = 10,
        sampleRate = 44100,
        channelCount = 2,
        bitrate = 128000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = true,
        amps = intArrayOf(1, 2, 3),
    )
}
