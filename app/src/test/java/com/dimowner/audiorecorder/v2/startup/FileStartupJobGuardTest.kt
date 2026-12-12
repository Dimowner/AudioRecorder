package com.dimowner.audiorecorder.v2.startup

import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [FileStartupJobGuard]: each guard instance stands for one process, all of them sharing the state
 * directory as the processes of one install do.
 */
class FileStartupJobGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var dir: File
    private val analytics = mockk<AnalyticsTracker>(relaxed = true)

    /** How each process ended, by pid; any other is [ProcessExit.UNKNOWN]. */
    private val exits = HashMap<Int, ProcessExit>()
    private val asked = mutableListOf<ProcessMark>()
    private val classifier = object : ProcessExitClassifier {
        override fun exitOf(mark: ProcessMark): ProcessExit {
            asked += mark
            return exits[mark.pid] ?: ProcessExit.UNKNOWN
        }
    }

    @Before
    fun setUp() {
        dir = File(tempFolder.root, "startup-jobs")
    }

    private fun process(pid: Int, versionCode: Int = VERSION) = FileStartupJobGuard(
        resolveDir = { dir },
        versionCode = versionCode,
        classifier = classifier,
        analyticsTracker = analytics,
        currentProcess = { ProcessMark(pid, pid * 1000L) },
    )

    private fun state(job: StartupJob = JOB) = File(dir, job.id).takeIf { it.exists() }?.readText().orEmpty()

    /** Runs [JOB] in a process that its code ends with an error: the way [exit] says. */
    private fun interruptedRun(pid: Int, exit: ProcessExit, versionCode: Int = VERSION) = runBlocking {
        exits[pid] = exit
        try {
            process(pid, versionCode).run(JOB) { throw TestError() }
            fail("The error was swallowed")
        } catch (_: TestError) {
        }
    }

    /**
     * Starts [JOB] in a process that something else ends while the job waits, the way [exit] says:
     * the job throws nothing, and never finishes.
     */
    private fun abandonedRun(pid: Int, exit: ProcessExit) {
        exits[pid] = exit
        CoroutineScope(Dispatchers.Unconfined).launch {
            process(pid).run(JOB) { CompletableDeferred<Unit>().await() }
        }
    }

    private fun runs(guard: StartupJobGuard, job: StartupJob = JOB): Boolean = runBlocking {
        var ran = false
        val result = guard.run(job) { ran = true }
        assertEquals(ran, result)
        ran
    }

    @Test
    fun `notes the job before it runs and clears the note once it is over`() = runBlocking {
        var during = ""

        val result = process(100).run(JOB) { during = state() }

        assertTrue(result)
        assertTrue(during, during.contains("pid=100"))
        assertTrue(during, during.contains("started_at=100000"))
        assertFalse(state(), state().contains("pid="))
    }

    @Test
    fun `an exception ends the job like a return, and is not passed on`() = runBlocking {
        val result = process(100).run(JOB) { throw IllegalStateException("provider went away") }

        assertTrue(result)
        assertFalse(state().contains("pid="))
    }

    @Test
    fun `cancellation is passed on and clears the note`() = runBlocking {
        try {
            process(100).run(JOB) { throw CancellationException("scope cancelled") }
            fail("Cancellation was swallowed")
        } catch (_: CancellationException) {
        }
        assertFalse(state().contains("pid="))
    }

    @Test
    fun `an error is passed on and leaves the note for the next start, naming it`() {
        interruptedRun(100, ProcessExit.CRASH)

        assertTrue(state().contains("pid=100"))
        assertTrue(state(), state().contains("failure=${TestError::class.java.name}"))
    }

    @Test
    fun `an error is passed on when it cannot be noted`() {
        // A file where the directory should be: interruptedRun fails if the error is lost.
        dir.writeText("")

        interruptedRun(100, ProcessExit.CRASH)
    }

    @Test
    fun `asks how the process that left the note ended`() {
        interruptedRun(100, ProcessExit.CRASH)

        runs(process(200))

        assertEquals(listOf(ProcessMark(100, 100_000L)), asked)
    }

    @Test
    fun `a job that was running at one crash still runs`() {
        interruptedRun(100, ProcessExit.CRASH)

        assertTrue(runs(process(200)))
        verify(exactly = 0) { analytics.trackStartupJobDisabled(any(), any(), any()) }
    }

    @Test
    fun `a job whose error crashed the app twice is skipped, and reported once`() {
        interruptedRun(100, ProcessExit.CRASH)
        interruptedRun(200, ProcessExit.CRASH)

        val third = process(300)
        assertFalse(runs(third))
        assertFalse(runs(third))
        assertFalse(runs(process(400)))

        verify(exactly = 1) { analytics.trackStartupJobDisabled("trash_maintenance", "crash", 2) }
    }

    @Test
    fun `a crash elsewhere while the job ran is no strike, whatever kind`() {
        abandonedRun(100, ProcessExit.CRASH)
        abandonedRun(200, ProcessExit.NATIVE_CRASH)
        abandonedRun(300, ProcessExit.ANR)
        abandonedRun(400, ProcessExit.EXCESSIVE_RESOURCE_USAGE)

        assertTrue(runs(process(500)))
        verify(exactly = 0) { analytics.trackStartupJobDisabled(any(), any(), any()) }
    }

    @Test
    fun `a note with no error of the job's is cleared without asking how the process ended`() {
        abandonedRun(100, ProcessExit.CRASH)
        assertTrue(state().contains("pid=100"))

        runs(process(200))

        assertEquals(emptyList<ProcessMark>(), asked)
        assertFalse(state().contains("pid="))
    }

    @Test
    fun `of two jobs running at a crash, only the one whose error it was gets the strike`() {
        for (pid in listOf(100, 200)) {
            exits[pid] = ProcessExit.CRASH
            val guard = process(pid)
            CoroutineScope(Dispatchers.Unconfined).launch {
                guard.run(StartupJob.RECORDS_PUBLISH) { CompletableDeferred<Unit>().await() }
            }
            try {
                runBlocking { guard.run(JOB) { throw TestError() } }
                fail("The error was swallowed")
            } catch (_: TestError) {
            }
            assertTrue(state(StartupJob.RECORDS_PUBLISH).contains("pid=$pid"))
        }

        val third = process(300)
        assertFalse(runs(third, JOB))
        assertTrue(runs(third, StartupJob.RECORDS_PUBLISH))
    }

    @Test
    fun `an end that is not a crash is no strike`() {
        interruptedRun(100, ProcessExit.NOT_A_CRASH)
        interruptedRun(200, ProcessExit.NOT_A_CRASH)
        interruptedRun(300, ProcessExit.NOT_A_CRASH)

        assertTrue(runs(process(400)))
    }

    @Test
    fun `an end nothing can tell is no strike`() {
        interruptedRun(100, ProcessExit.UNKNOWN)
        interruptedRun(200, ProcessExit.UNKNOWN)

        assertTrue(runs(process(300)))
    }

    @Test
    fun `a run that goes well in between does not take a strike back`() {
        interruptedRun(100, ProcessExit.CRASH)
        assertTrue(runs(process(200)))
        interruptedRun(300, ProcessExit.CRASH)

        assertFalse(runs(process(400)))
    }

    @Test
    fun `a new app version runs a skipped job again, with no strikes left`() {
        interruptedRun(100, ProcessExit.CRASH)
        interruptedRun(200, ProcessExit.CRASH)
        assertFalse(runs(process(300)))

        assertTrue(runs(process(400, versionCode = VERSION + 1)))
        interruptedRun(500, ProcessExit.CRASH, versionCode = VERSION + 1)
        assertTrue(runs(process(600, versionCode = VERSION + 1)))
    }

    @Test
    fun `a crash of the last version is not counted in the new one`() {
        interruptedRun(100, ProcessExit.CRASH)
        interruptedRun(200, ProcessExit.CRASH, versionCode = VERSION + 1)

        assertTrue(runs(process(300, versionCode = VERSION + 1)))
    }

    @Test
    fun `only the job that was running gets the strike, and a skipped job holds up no other`() {
        interruptedRun(100, ProcessExit.CRASH)
        interruptedRun(200, ProcessExit.CRASH)

        val third = process(300)
        assertFalse(runs(third, JOB))
        assertTrue(runs(third, StartupJob.LOST_RECORDS_CHECK))
    }

    @Test
    fun `the note of an error in this process is not judged by this process`() = runBlocking {
        exits[100] = ProcessExit.CRASH
        val guard = process(100)
        try {
            guard.run(JOB) { throw TestError() }
        } catch (_: TestError) {
        }

        assertTrue(runs(guard))
        assertTrue(runs(guard))
        assertEquals(emptyList<ProcessMark>(), asked)
    }

    @Test
    fun `two runs at once keep the note until the last one is over`() = runBlocking {
        val guard = process(100)
        val release = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            guard.run(JOB) { release.await() }
        }

        guard.run(JOB) {}
        assertTrue(state().contains("pid=100"))

        release.complete(Unit)
        first.join()
        assertFalse(state().contains("pid="))
    }

    @Test
    fun `a state that cannot be read means no strikes`() {
        interruptedRun(100, ProcessExit.CRASH)
        interruptedRun(200, ProcessExit.CRASH)
        File(dir, JOB.id).writeText("\u0000garbage")

        assertTrue(runs(process(300)))
    }

    @Test
    fun `a job runs when its state cannot be written`() {
        // A file where the directory should be.
        dir.writeText("")

        assertTrue(runs(process(100)))
    }

    private class TestError : Error()

    private companion object {
        val JOB = StartupJob.TRASH_MAINTENANCE
        const val VERSION = 954
    }

    @Test
    fun `looks up its folder at the first job, not when it is made`() = runBlocking {
        var lookups = 0
        val guard = FileStartupJobGuard(
            resolveDir = { lookups++; dir },
            versionCode = VERSION,
            classifier = classifier,
            analyticsTracker = analytics,
            currentProcess = { ProcessMark(1, 1000L) },
        )
        assertEquals(0, lookups)

        guard.run(JOB) {}
        guard.run(JOB) {}

        assertEquals(1, lookups)
    }
}
