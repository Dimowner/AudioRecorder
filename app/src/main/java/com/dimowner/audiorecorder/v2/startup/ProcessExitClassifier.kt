package com.dimowner.audiorecorder.v2.startup

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject

/**
 * How a process of this app ended, as far as can be told from the next one.
 *
 * @property label What analytics get.
 * @property isCrash Whether the process crashed: a crash, a native crash, an ANR or the system's
 *   kill for excessive resource use. A low-memory kill, the user swiping the app away or
 *   force-stopping it, an update and the like are not. [StartupJobGuard] blames a crash on a job
 *   only when the job's own code threw the `Error`.
 */
enum class ProcessExit(val label: String, val isCrash: Boolean) {
    /** An uncaught exception or error in Java or Kotlin code. */
    CRASH("crash", true),

    /** A fatal signal: SIGSEGV, SIGABRT and the like, in a codec, a library or the app's own native code. */
    NATIVE_CRASH("native_crash", true),

    /** The app stopped responding and the system killed it. */
    ANR("anr", true),

    /** The system killed the app for using too much CPU or memory. */
    EXCESSIVE_RESOURCE_USAGE("excessive_resource_usage", true),

    /** Ended in a way the system knows of that is not a crash. */
    NOT_A_CRASH("not_a_crash", false),

    /**
     * Nothing says how it ended. Below API 30 that is every end but a crash [ProcessCrashRecord]
     * noted; from API 30 the system has no record of that process, not yet or not any more.
     */
    UNKNOWN("unknown", false),
}

/**
 * A process of this app: all [ProcessExitClassifier] needs to tell, in a later process, how that
 * one ended. Kept with a marker that work is under way, see [StartupJobGuard].
 *
 * @property pid The process id.
 * @property startMillis When the process started, as wall clock time ([System.currentTimeMillis]).
 *   Worked out once per process, so that every mark of one process carries the same value however
 *   the clock is set meanwhile: with the pid, that names the process, see [ProcessCrashRecord].
 */
data class ProcessMark(val pid: Int, val startMillis: Long) {
    companion object {
        private val currentStartMillis: Long by lazy {
            System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
        }

        /** This process. */
        fun current(): ProcessMark = ProcessMark(Process.myPid(), currentStartMillis)
    }
}

/**
 * Tells how an earlier process of this app ended, to decide whether the work it was doing is to be
 * blamed for a crash.
 *
 * Usage: write [ProcessMark.current] next to a marker before the work, synced to disk, and clear
 * the marker when the work is over. A marker still there at the next start belongs to a process
 * that ended during the work, and [exitOf] says how it ended.
 */
interface ProcessExitClassifier {

    /**
     * How the process [mark] names ended. [ProcessExit.UNKNOWN] for one still running, this one
     * included.
     *
     * Reads a file or asks the system: not on the main thread.
     */
    fun exitOf(mark: ProcessMark): ProcessExit
}

/**
 * From API 30, [ActivityManager.getHistoricalProcessExitReasons], which knows every way a process
 * ends. Below, only what [ProcessCrashRecord] noted: a crash in Java or Kotlin code. A native crash
 * or an ANR below API 30 is [ProcessExit.UNKNOWN].
 *
 * The system records when a process ended by the wall clock, and nothing of when it started, so
 * from API 30 the marked process is the first with its pid to end after [ProcessMark.startMillis],
 * give or take [CLOCK_SLACK_MILLIS]: the clock can be set back while a process runs, by a time sync
 * soon after boot, and an end it then records before the start must still count. Another process
 * with the pid within that slack is taken for it only if the pid came round again in those minutes.
 */
class AndroidProcessExitClassifier @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val crashRecord: ProcessCrashRecord,
) : ProcessExitClassifier {

    override fun exitOf(mark: ProcessMark): ProcessExit =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fromSystem(mark)
        } else if (crashRecord.crashed(mark)) {
            ProcessExit.CRASH
        } else {
            ProcessExit.UNKNOWN
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun fromSystem(mark: ProcessMark): ProcessExit {
        val exits = try {
            val activityManager = context.getSystemService(ActivityManager::class.java)
                ?: return ProcessExit.UNKNOWN
            activityManager.getHistoricalProcessExitReasons(context.packageName, mark.pid, 0)
        } catch (e: RuntimeException) {
            Timber.w(e, "Could not read how process %d ended", mark.pid)
            return ProcessExit.UNKNOWN
        }
        // A pid is reused over time: the first process with it to end after the mark started is the one.
        val exit = exits
            .filter { it.pid == mark.pid && it.timestamp >= mark.startMillis - CLOCK_SLACK_MILLIS }
            .minByOrNull { it.timestamp }
            ?: return ProcessExit.UNKNOWN
        return classify(exit.reason, exit.status).also {
            Timber.d("Process %d ended: %s (reason %d, status %d, %s)",
                mark.pid, it.label, exit.reason, exit.status, exit.description)
        }
    }

    companion object {

        /** How far the clock may have been set back while the marked process ran. */
        internal const val CLOCK_SLACK_MILLIS = 10 * 60 * 1000L

        /**
         * Signals that end a process in a native crash. A native crash is normally reported as
         * [ApplicationExitInfo.REASON_CRASH_NATIVE]; these are for one the system saw only as a
         * signal. Not SIGKILL or SIGTERM, which come from outside: the system, a task killer.
         */
        private val FATAL_SIGNALS = setOf(
            4, // SIGILL
            5, // SIGTRAP
            6, // SIGABRT
            7, // SIGBUS
            8, // SIGFPE
            11, // SIGSEGV
            31, // SIGSYS
        )

        /** [ApplicationExitInfo.getReason] and [ApplicationExitInfo.getStatus] as a [ProcessExit]. */
        internal fun classify(reason: Int, status: Int): ProcessExit = when (reason) {
            ApplicationExitInfo.REASON_CRASH -> ProcessExit.CRASH
            ApplicationExitInfo.REASON_CRASH_NATIVE -> ProcessExit.NATIVE_CRASH
            ApplicationExitInfo.REASON_ANR -> ProcessExit.ANR
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> ProcessExit.EXCESSIVE_RESOURCE_USAGE
            ApplicationExitInfo.REASON_SIGNALED ->
                if (status in FATAL_SIGNALS) ProcessExit.NATIVE_CRASH else ProcessExit.NOT_A_CRASH
            else -> ProcessExit.NOT_A_CRASH
        }
    }
}
