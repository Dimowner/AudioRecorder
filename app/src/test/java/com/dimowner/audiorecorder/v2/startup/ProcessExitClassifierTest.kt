package com.dimowner.audiorecorder.v2.startup

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.io.File

/** From API 30, [AndroidProcessExitClassifier] goes by what the system recorded of each exit. */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [30])
class ProcessExitClassifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var crashRecord: ProcessCrashRecord
    private lateinit var classifier: AndroidProcessExitClassifier

    @Before
    fun setUp() {
        crashRecord = ProcessCrashRecord { File(tempFolder.root, "process-crashes") }
        classifier = AndroidProcessExitClassifier(context, crashRecord)
    }

    /** The system records that process [pid] ended at [timestamp] for [reason]. */
    private fun exited(pid: Int, timestamp: Long, reason: Int, status: Int = 0) {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        shadowOf(activityManager).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder()
                .setProcessName(context.packageName)
                .setPid(pid)
                .setTimestamp(timestamp)
                .setReason(reason)
                .setStatus(status)
                .build(),
        )
    }

    private fun exitOf(pid: Int = PID) = classifier.exitOf(ProcessMark(pid, MARKED_AT))

    @Test
    fun `a crash, a native crash, an ANR and excessive resource use are crashes`() {
        for ((reason, expected) in listOf(
            ApplicationExitInfo.REASON_CRASH to ProcessExit.CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE to ProcessExit.NATIVE_CRASH,
            ApplicationExitInfo.REASON_ANR to ProcessExit.ANR,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to ProcessExit.EXCESSIVE_RESOURCE_USAGE,
        )) {
            val exit = AndroidProcessExitClassifier.classify(reason, 0)
            assertEquals(expected, exit)
            assertTrue(exit.isCrash)
        }
    }

    @Test
    fun `low memory, the user, the app itself and an update are not crashes`() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED,
            ApplicationExitInfo.REASON_OTHER,
            ApplicationExitInfo.REASON_UNKNOWN,
        )) {
            val exit = AndroidProcessExitClassifier.classify(reason, 0)
            assertEquals("reason $reason", ProcessExit.NOT_A_CRASH, exit)
            assertFalse(exit.isCrash)
        }
    }

    @Test
    fun `a fatal signal is a native crash, a kill is not`() {
        assertEquals(ProcessExit.NATIVE_CRASH, AndroidProcessExitClassifier.classify(ApplicationExitInfo.REASON_SIGNALED, 11))
        assertEquals(ProcessExit.NATIVE_CRASH, AndroidProcessExitClassifier.classify(ApplicationExitInfo.REASON_SIGNALED, 6))
        assertEquals(ProcessExit.NOT_A_CRASH, AndroidProcessExitClassifier.classify(ApplicationExitInfo.REASON_SIGNALED, 9))
        assertEquals(ProcessExit.NOT_A_CRASH, AndroidProcessExitClassifier.classify(ApplicationExitInfo.REASON_SIGNALED, 15))
    }

    @Test
    fun `reads how the marked process ended`() {
        exited(PID, MARKED_AT + 5_000, ApplicationExitInfo.REASON_CRASH_NATIVE)

        assertEquals(ProcessExit.NATIVE_CRASH, exitOf())
    }

    @Test
    fun `a low-memory kill of the marked process is not a crash`() {
        exited(PID, MARKED_AT + 5_000, ApplicationExitInfo.REASON_LOW_MEMORY)

        assertEquals(ProcessExit.NOT_A_CRASH, exitOf())
    }

    @Test
    fun `an exit of another process says nothing of the marked one`() {
        exited(PID + 1, MARKED_AT + 5_000, ApplicationExitInfo.REASON_CRASH)

        assertEquals(ProcessExit.UNKNOWN, exitOf())
    }

    @Test
    fun `an earlier process with the same pid is not the marked one`() {
        exited(PID, MARKED_AT - AndroidProcessExitClassifier.CLOCK_SLACK_MILLIS - 60_000, ApplicationExitInfo.REASON_CRASH)

        assertEquals(ProcessExit.UNKNOWN, exitOf())
    }

    @Test
    fun `an end recorded before the start still counts when the clock was set back meanwhile`() {
        exited(PID, MARKED_AT - 2 * 60_000, ApplicationExitInfo.REASON_CRASH)

        assertEquals(ProcessExit.CRASH, exitOf())
    }

    @Test
    fun `a later process with the same pid is not the marked one either`() {
        exited(PID, MARKED_AT + 5_000, ApplicationExitInfo.REASON_USER_REQUESTED)
        exited(PID, MARKED_AT + 600_000, ApplicationExitInfo.REASON_CRASH)

        assertEquals(ProcessExit.NOT_A_CRASH, exitOf())
    }

    @Test
    fun `no exit recorded is unknown`() {
        assertEquals(ProcessExit.UNKNOWN, exitOf())
    }

    @Test
    fun `from API 30 the crash record is not used`() {
        crashRecord.record(ProcessMark(PID, MARKED_AT), IllegalStateException())

        assertEquals(ProcessExit.UNKNOWN, exitOf())
    }

    private companion object {
        const val PID = 4321
        const val MARKED_AT = 1_800_000_000_000L
    }
}
