package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [FileMoveFailureLedger]: a record that always fails to move is tried in a few runs and then left
 * where it is, instead of on every app start, and what resets that.
 */
class FileMoveFailureLedgerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val shared = moveDestinationKey(StorageLocation.PublicRecordings, null)

    private fun file() = File(tempFolder.root, "move-failures")

    private fun ledger(versionCode: Int = VERSION) = FileMoveFailureLedger(file(), versionCode).apply {
        beginRun(shared)
    }

    private fun MoveFailureLedger.fail(id: Long, run: String, stage: MoveStage = MoveStage.CREATE) =
        recordFailure(id, stage, "IOException: Operation not permitted", run)

    @Test
    fun `a fresh ledger parks nothing`() {
        val ledger = ledger()

        assertFalse(ledger.isParked(1L))
        assertTrue(ledger.parkedRecordIds(shared).isEmpty())
    }

    @Test
    fun `failures in one run count once and do not park`() {
        val ledger = ledger()

        repeat(5) { ledger.fail(1L, run = "run-1") }

        assertFalse(ledger.isParked(1L))
        assertEquals(1, ledger.fail(1L, run = "run-1").attempt)
    }

    @Test
    fun `a record is parked by its failure in the third run`() {
        val ledger = ledger()

        val first = ledger.fail(1L, run = "run-1")
        val second = ledger.fail(1L, run = "run-2")
        val third = ledger.fail(1L, run = "run-3")

        assertTrue(first.isFirst)
        assertFalse(second.isFirst)
        assertEquals(listOf(1, 2, 3), listOf(first.attempt, second.attempt, third.attempt))
        assertEquals(listOf(false, false, true), listOf(first, second, third).map { it.isNewlyParked })
        assertTrue(ledger.isParked(1L))
        assertEquals(setOf(1L), ledger.parkedRecordIds(shared))
        // Parked once: a later failure is not news.
        assertFalse(ledger.fail(1L, run = "run-4").isNewlyParked)
    }

    @Test
    fun `a folder out of reach never counts and never parks`() {
        val ledger = ledger()

        val results = (1..5).map { ledger.fail(1L, run = "run-$it", stage = MoveStage.UNREACHABLE_FOLDER) }

        assertFalse(ledger.isParked(1L))
        assertTrue(results.all { it.attempt == 0 })
        assertTrue("the first one is still news to the user", results.first().isFirst)
        assertFalse(results[1].isFirst)
    }

    @Test
    fun `a failure out of reach between two that count does not reset the count`() {
        val ledger = ledger()

        ledger.fail(1L, run = "run-1")
        ledger.fail(1L, run = "run-2", stage = MoveStage.UNREACHABLE_FOLDER)
        ledger.fail(1L, run = "run-3")
        ledger.fail(1L, run = "run-4")

        assertTrue(ledger.isParked(1L))
    }

    @Test
    fun `a failure is due to be reported once per record and stage`() {
        val ledger = ledger()

        val reports = listOf(
            ledger.fail(1L, run = "run-1"),
            ledger.fail(1L, run = "run-2"),
            ledger.fail(1L, run = "run-3", stage = MoveStage.COPY),
            ledger.fail(2L, run = "run-3"),
        ).map { it.isReportDue }

        assertEquals(listOf(true, false, true, true), reports)
    }

    @Test
    fun `what was flushed outlives the instance that wrote it`() {
        ledger().apply {
            fail(1L, run = "run-1")
            fail(1L, run = "run-2")
            fail(1L, run = "run-3")
            fail(2L, run = "run-3")
            flush()
        }

        val reread = ledger()

        assertTrue(reread.isParked(1L))
        assertFalse(reread.isParked(2L))
        // The count and the run carried over: run-3 again does not count, run-4 does.
        assertEquals(1, reread.fail(2L, run = "run-3").attempt)
        assertEquals(2, reread.fail(2L, run = "run-4").attempt)
        assertFalse("reported before the restart", reread.fail(1L, run = "run-5").isReportDue)
        assertFalse("no temporary file is left", File(tempFolder.root, "move-failures.tmp").exists())
    }

    @Test
    fun `what was not flushed is lost with the process`() {
        ledger().apply {
            fail(1L, run = "run-1")
            fail(1L, run = "run-2")
            fail(1L, run = "run-3")
        }

        assertFalse(ledger().isParked(1L))
    }

    @Test
    fun `a new app version tries parked records again`() {
        parkRecordOne(ledger(versionCode = VERSION))

        val updated = ledger(versionCode = VERSION + 1)

        assertFalse(updated.isParked(1L))
        val again = updated.fail(1L, run = "run-9")
        assertEquals("counted from scratch", 1, again.attempt)
        assertTrue("reported again under the new version", again.isReportDue)
    }

    @Test
    fun `a run towards another location tries parked records again`() {
        val ledger = ledger()
        parkRecordOne(ledger)

        ledger.beginRun(moveDestinationKey(StorageLocation.Private, null))

        assertFalse(ledger.isParked(1L))
    }

    @Test
    fun `another picked folder is another location`() {
        val ledger = FileMoveFailureLedger(file(), VERSION)
        val folderA = moveDestinationKey(StorageLocation.CustomFolder, "content://tree/a")
        val folderB = moveDestinationKey(StorageLocation.CustomFolder, "content://tree/b")
        ledger.beginRun(folderA)
        parkRecordOne(ledger)

        assertEquals(setOf(1L), ledger.parkedRecordIds(folderA))
        assertTrue("asked for another folder", ledger.parkedRecordIds(folderB).isEmpty())

        ledger.beginRun(folderB)

        assertFalse(ledger.isParked(1L))
    }

    @Test
    fun `try again forgets everything, also on disk`() {
        val ledger = ledger()
        parkRecordOne(ledger)
        ledger.flush()

        ledger.clear()
        ledger.flush()

        assertFalse(ledger.isParked(1L))
        assertFalse(ledger().isParked(1L))
    }

    @Test
    fun `forget and retainOnly drop records`() {
        val ledger = ledger()
        listOf(1L, 2L, 3L).forEach { id -> repeat(3) { ledger.fail(id, run = "run-$it") } }

        ledger.forget(1L)
        ledger.retainOnly(setOf(3L))

        assertEquals(setOf(3L), ledger.parkedRecordIds(shared))
    }

    @Test
    fun `a crash parks a record whatever its count`() {
        val ledger = ledger()

        assertTrue(ledger.park(1L, ParkReason.CRASH, MoveStage.COPY, "crash"))
        assertFalse("already parked", ledger.park(1L, ParkReason.CRASH, MoveStage.COPY, "crash"))
        ledger.flush()

        assertTrue(ledger().isParked(1L))
    }

    @Test
    fun `an unreadable file is an empty ledger, not a crash`() {
        file().writeBytes(byteArrayOf(0, -1, 10, 13, 9, 9, 9, 65, 10))

        val ledger = ledger()

        assertFalse(ledger.isParked(1L))
        parkRecordOne(ledger)
        ledger.flush()
        assertTrue(ledger().isParked(1L))
    }

    @Test
    fun `a damaged line is skipped and the others are kept`() {
        parkRecordOne(ledger().also { it.fail(2L, run = "run-1") }).flush()
        file().appendText("garbage\tline\n7\tx\t\tcreate\t-\t-\terror\n")

        val reread = ledger()

        assertTrue(reread.isParked(1L))
        assertEquals(2, reread.fail(2L, run = "run-2").attempt)
        assertFalse(reread.isParked(7L))
    }

    @Test
    fun `a directory that cannot be written does not fail the run`() {
        val ledger = FileMoveFailureLedger(File(tempFolder.root, "no-such-dir/move-failures"), VERSION)
        ledger.beginRun(shared)
        parkRecordOne(ledger)

        ledger.flush()

        assertTrue("still counted in this process", ledger.isParked(1L))
    }

    @Test
    fun `an error with tabs and line breaks does not break the file`() {
        ledger().apply {
            recordFailure(1L, MoveStage.COPY, "IOException:\tbad\nline", "run-1")
            recordFailure(1L, MoveStage.COPY, "x".repeat(500), "run-2")
            recordFailure(1L, MoveStage.COPY, "IOException:\tbad\nline", "run-3")
            flush()
        }

        assertTrue(ledger().isParked(1L))
        assertTrue(file().readLines().all { it.length < 200 })
    }

    private fun parkRecordOne(ledger: MoveFailureLedger): MoveFailureLedger = ledger.apply {
        repeat(PARK_AFTER_FAILED_RUNS) { fail(1L, run = "park-$it") }
        assertTrue(isParked(1L))
    }

    private companion object {
        const val VERSION = 954
    }
}
