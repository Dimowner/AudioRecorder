package com.dimowner.audiorecorder.v2.startup

import android.content.Context
import android.os.Build
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * Below API 30, [ProcessCrashRecord]'s uncaught exception handler is how the next start learns that
 * a process crashed, and [AndroidProcessExitClassifier] goes by it.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [29])
class ProcessCrashRecordTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var file: File
    private lateinit var record: ProcessCrashRecord
    private var defaultHandler: Thread.UncaughtExceptionHandler? = null

    /** Stands for a crash reporter's handler, or Android's own. */
    private val handedOn = mutableListOf<Throwable>()
    private val previous = Thread.UncaughtExceptionHandler { _, throwable -> handedOn += throwable }

    @Before
    fun setUp() {
        defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        file = File(tempFolder.root, "process-crashes")
        record = ProcessCrashRecord { file }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(defaultHandler)
    }

    private fun crashNow(throwable: Throwable = OutOfMemoryError("test")) {
        record.handlerChainingTo(previous).uncaughtException(Thread.currentThread(), throwable)
    }

    @Test
    fun `notes a crash of this process, then hands the crash on`() {
        val mark = ProcessMark.current()
        val error = StackOverflowError()

        crashNow(error)

        assertEquals(listOf<Throwable>(error), handedOn)
        assertTrue(ProcessCrashRecord { file }.crashed(mark))
        assertTrue(file.readText().contains(StackOverflowError::class.java.name))
    }

    @Test
    fun `the crash goes on when it cannot be noted`() {
        record = ProcessCrashRecord { File(tempFolder.root, "missing/process-crashes") }
        val error = IllegalStateException()

        crashNow(error)

        assertEquals(listOf<Throwable>(error), handedOn)
    }

    @Test
    fun `a crash of an earlier process with the pid is not the marked process's`() {
        record.record(ProcessMark(PID, 1_000L), IllegalStateException())

        assertFalse(record.crashed(ProcessMark(PID, 2_000L)))
    }

    @Test
    fun `a crash of another process is not the marked process's`() {
        record.record(ProcessMark(PID + 1, 2_000L), IllegalStateException())

        assertFalse(record.crashed(ProcessMark(PID, 2_000L)))
    }

    @Test
    fun `no record means no crash`() {
        assertFalse(record.crashed(ProcessMark(PID, 2_000L)))
    }

    @Test
    fun `lines that cannot be read are skipped`() {
        file.writeText("garbage\n\n$PID\n")
        record.record(ProcessMark(PID, 2_000L), IllegalStateException())

        assertTrue(record.crashed(ProcessMark(PID, 2_000L)))
    }

    @Test
    fun `a trim keeps the latest crashes only`() {
        for (i in 1..40) record.record(ProcessMark(i, i * 1_000L), IllegalStateException())

        record.trim()

        assertEquals(16, file.readLines().size)
        assertFalse(record.crashed(ProcessMark(24, 24_000L)))
        assertTrue(record.crashed(ProcessMark(25, 25_000L)))
        assertTrue(record.crashed(ProcessMark(40, 40_000L)))
    }

    @Test
    fun `a trim leaves a short record as it is`() {
        for (i in 1..3) record.record(ProcessMark(i, i * 1_000L), IllegalStateException())
        val before = file.readText()

        record.trim()

        assertEquals(before, file.readText())
    }

    @Test
    fun `a trim with no record does nothing`() {
        record.trim()

        assertFalse(file.exists())
    }

    @Test
    fun `a crash is found in a record grown long before any trim`() {
        file.writeText("garbage line that is long enough to matter\n".repeat(10_000))
        record.record(ProcessMark(PID, 2_000L), IllegalStateException())

        assertTrue(record.crashed(ProcessMark(PID, 2_000L)))
        // Reading reads no more than the end of the file, and leaves it as it is.
        assertTrue(file.length() > 100_000)

        record.trim()

        assertEquals(16, file.readLines().size)
        assertTrue(record.crashed(ProcessMark(PID, 2_000L)))
    }

    @Test
    fun `is installed in front of the handler before it below API 30`() {
        Thread.setDefaultUncaughtExceptionHandler(previous)

        record.installIfNeeded(Build.VERSION_CODES.Q)
        val installed = Thread.getDefaultUncaughtExceptionHandler()!!
        assertNotSame(previous, installed)

        val mark = ProcessMark.current()
        val error = IllegalStateException()
        installed.uncaughtException(Thread.currentThread(), error)
        assertEquals(listOf<Throwable>(error), handedOn)
        assertTrue(record.crashed(mark))
    }

    @Test
    fun `is not installed from API 30, where the system keeps track`() {
        Thread.setDefaultUncaughtExceptionHandler(previous)

        record.installIfNeeded(Build.VERSION_CODES.R)

        assertSame(previous, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun `below API 30 the classifier counts a noted crash, and nothing else`() {
        val classifier = AndroidProcessExitClassifier(
            ApplicationProvider.getApplicationContext<Context>(),
            record,
        )
        val crashed = ProcessMark(Process.myPid(), 1_000L)
        val other = ProcessMark(Process.myPid() + 1, 1_000L)
        record.record(crashed, OutOfMemoryError())

        assertEquals(ProcessExit.CRASH, classifier.exitOf(crashed))
        assertEquals(ProcessExit.UNKNOWN, classifier.exitOf(other))
    }

    @Test
    fun `a process keeps its mark when the clock is set`() {
        val mark = ProcessMark.current()

        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))

        assertEquals(mark, ProcessMark.current())
    }

    private companion object {
        const val PID = 4321
    }

    @Test
    fun `looks up its file at the first crash, not when it is made or installed`() {
        var lookups = 0
        record = ProcessCrashRecord { lookups++; file }

        record.installIfNeeded(sdkInt = Build.VERSION_CODES.Q)
        assertEquals(0, lookups)

        crashNow()

        assertEquals(1, lookups)
    }
}
