package com.dimowner.audiorecorder.v2.startup

import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.EnumMap

/**
 * Optional work the app does on its own at start, or on every resume, guarded by
 * [StartupJobGuard].
 *
 * @property id Names the job's state file and goes to analytics: never change it.
 */
enum class StartupJob(val id: String) {
    TAG_SCRATCH_CLEANUP("tag_scratch_cleanup"),
    TRASH_MAINTENANCE("trash_maintenance"),
    FOLDER_ACCESS_MAINTENANCE("folder_access_maintenance"),
    LOST_RECORDS_CHECK("lost_records_check"),
    RECORDS_PUBLISH("records_publish"),
}

/**
 * Keeps optional work that the app does on its own at every start from crashing it at every
 * start.
 *
 * Catching exceptions is not enough: an `OutOfMemoryError` or a `StackOverflowError` ends the
 * process, and the same work runs again at the next start, and crashes again. The guard notes
 * before each job that it is running, and clears the note when the job is over. An `Error` thrown
 * by the job's own code passes through the guard, which adds it to the note and leaves the note
 * there. At the next start such a note gets the job a strike if [ProcessExitClassifier] says the
 * process did end in a crash. A job with [MAX_STRIKES] strikes in one app version is not run again
 * until the next version, and that is reported once ([AnalyticsTracker.trackStartupJobDisabled]).
 *
 * Only the job's own `Error` is blamed on it. A crash elsewhere while the job ran, a native crash,
 * an ANR or a kill for resource use, leaves the note without one, and is no strike: the jobs run at
 * app start, when a crash of the app's start would come too, and none of them runs media code in
 * this process (media scanning and the documents providers run in other processes). Blaming every
 * job that was running would turn them off for a crash they had nothing to do with.
 *
 * The strikes are not taken back by a run that goes well in between: a job that crashed the app
 * twice is likely to again, and nothing it does is needed for the app to work.
 */
interface StartupJobGuard {

    /**
     * Runs [block] as [job], unless [job] is disabled for this app version. An exception from
     * [block] is logged and ends it like a normal return; cancellation is passed on. Anything else
     * thrown, an `Error`, is noted as the job's and passed on with the job still noted as running,
     * since it is about to end the process: the next start counts it.
     *
     * @return false when the job was skipped.
     */
    suspend fun run(job: StartupJob, block: suspend () -> Unit): Boolean

    companion object {
        /** Crashes of one app version a job's own code may have caused before it is skipped. */
        const val MAX_STRIKES = 2
    }
}

/**
 * [StartupJobGuard] keeping one small file per job in [dir], each synced to disk before the job
 * starts: a buffered write would be lost with the very crash it is there to note. Meant for
 * no-backup storage: a note restored onto another device would name a process that never ran
 * there.
 *
 * The notes left by the last process are judged once per process, before the first job runs.
 *
 * @param resolveDir The folder of the states, asked for at the first job, not when the guard is
 * made: finding no-backup storage touches the disk, and the guard is made on the main thread, when
 * `ARApplication` and `HomeActivity` are injected.
 * @param versionCode The app version: strikes of another version are dropped.
 * @param currentProcess This process. A parameter for tests.
 */
class FileStartupJobGuard(
    resolveDir: () -> File,
    private val versionCode: Int,
    private val classifier: ProcessExitClassifier,
    private val analyticsTracker: AnalyticsTracker,
    private val currentProcess: () -> ProcessMark = ProcessMark::current,
) : StartupJobGuard {

    /** What is known of a job: strikes of [versionCode], and whether it is running. */
    private data class JobState(
        val versionCode: Int,
        val strikes: Int = 0,
        /** [ProcessExit.label] of the last crash it caused. */
        val lastExit: String = ProcessExit.UNKNOWN.label,
        /** Whether it was reported as disabled. */
        val isReported: Boolean = false,
        /** The process that started it and has not finished it, or null when it is not running. */
        val running: ProcessMark? = null,
        /** The class of the `Error` its run in [running] threw, or null when it threw none. */
        val failure: String? = null,
    )

    private val dir: File by lazy(resolveDir)

    private val lock = Any()

    /** Loaded, and the last process's notes judged, at the first job of this process. */
    private var states: EnumMap<StartupJob, JobState>? = null

    /** Runs of each job under way in this process: the publisher can be asked to run twice at once. */
    private val runCounts = EnumMap<StartupJob, Int>(StartupJob::class.java)

    /** Jobs that ended in an `Error` in this process: their note stays, for the next start. */
    private val failedHard = HashSet<StartupJob>()

    /** Jobs whose skip was logged in this process. */
    private val loggedSkips = HashSet<StartupJob>()

    override suspend fun run(job: StartupJob, block: suspend () -> Unit): Boolean {
        if (!start(job)) return false
        var isOver = false
        try {
            block()
            isOver = true
        } catch (e: CancellationException) {
            isOver = true
            throw e
        } catch (e: Exception) {
            isOver = true
            Timber.e(e, "Startup job %s failed", job.id)
        } catch (e: Throwable) {
            noteFailure(job, e)
            throw e
        } finally {
            finish(job, isOver)
        }
        return true
    }

    /** Notes that [job] is running, or says to skip it. */
    private fun start(job: StartupJob): Boolean {
        var skipped: JobState? = null
        var report = false
        var log = false
        synchronized(lock) {
            val states = loadedStates()
            val state = states.getValue(job)
            if (state.strikes >= StartupJobGuard.MAX_STRIKES) {
                skipped = state
                report = !state.isReported
                if (report) save(states, job, state.copy(isReported = true))
                log = loggedSkips.add(job)
            } else {
                val count = runCounts[job] ?: 0
                runCounts[job] = count + 1
                if (count == 0) save(states, job, state.copy(running = currentProcess(), failure = null))
            }
        }
        val disabled = skipped ?: return true
        if (log) {
            Timber.w("Skipping %s: it was running when the app crashed at %d starts of this version, last in a %s",
                job.id, disabled.strikes, disabled.lastExit)
        }
        if (report) analyticsTracker.trackStartupJobDisabled(job.id, disabled.lastExit, disabled.strikes)
        return false
    }

    /**
     * Adds [error] to [job]'s note, which then stays: the job's own code threw it, and it is about
     * to end the process. Synced like the note, before the crash goes on.
     */
    private fun noteFailure(job: StartupJob, error: Throwable) {
        try {
            synchronized(lock) {
                failedHard += job
                val states = loadedStates()
                save(states, job, states.getValue(job).copy(failure = error.javaClass.name))
            }
        } catch (_: Throwable) {
            // The error must go on whatever happens here: unnoted, the job is just not blamed.
        }
    }

    /** Clears [job]'s note once no run of it is left, unless one ended in an `Error`. */
    private fun finish(job: StartupJob, isOver: Boolean) {
        synchronized(lock) {
            if (!isOver) failedHard += job
            val count = (runCounts[job] ?: 1) - 1
            runCounts[job] = count
            if (count == 0 && job !in failedHard) {
                val states = loadedStates()
                save(states, job, states.getValue(job).copy(running = null, failure = null))
            }
        }
    }

    private fun loadedStates(): EnumMap<StartupJob, JobState> = states ?: loadAndJudge().also { states = it }

    /**
     * Reads every job's state. A job of another app version starts over, note and strikes dropped:
     * the code that crashed may be fixed. A note left by the last process gets the job a strike if
     * the job's own code threw an `Error` and that process crashed, and is cleared either way.
     */
    private fun loadAndJudge(): EnumMap<StartupJob, JobState> {
        val states = EnumMap<StartupJob, JobState>(StartupJob::class.java)
        for (job in StartupJob.entries) {
            val stored = read(job)
            val state = when {
                stored == null -> JobState(versionCode)
                stored.versionCode != versionCode -> JobState(versionCode).also { write(job, it) }
                stored.running != null -> judge(job, stored, stored.running).also { write(job, it) }
                else -> stored
            }
            states[job] = state
        }
        return states
    }

    private fun judge(job: StartupJob, state: JobState, running: ProcessMark): JobState {
        val cleared = state.copy(running = null, failure = null)
        val failure = state.failure
        if (failure == null) {
            Timber.d("%s was running when the app ended, and threw nothing itself", job.id)
            return cleared
        }
        val exit = classifier.exitOf(running)
        return if (exit.isCrash) {
            val strikes = state.strikes + 1
            Timber.w("%s threw %s and the app ended in a %s, strike %d of %d",
                job.id, failure, exit.label, strikes, StartupJobGuard.MAX_STRIKES)
            cleared.copy(strikes = strikes, lastExit = exit.label)
        } else {
            Timber.d("%s threw %s, but the app ended (%s), not in a crash", job.id, failure, exit.label)
            cleared
        }
    }

    private fun save(states: EnumMap<StartupJob, JobState>, job: StartupJob, state: JobState) {
        states[job] = state
        write(job, state)
    }

    private fun fileOf(job: StartupJob) = File(dir, job.id)

    /** Null when there is no state, or it cannot be read: a job with no state runs. */
    private fun read(job: StartupJob): JobState? {
        val file = fileOf(job)
        val fields = try {
            if (!file.exists()) return null
            file.readLines().mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator > 0) line.substring(0, separator) to line.substring(separator + 1) else null
            }.toMap()
        } catch (e: IOException) {
            Timber.w(e, "Could not read the state of %s", job.id)
            return null
        }
        val version = fields[KEY_VERSION_CODE]?.toIntOrNull() ?: return null
        val pid = fields[KEY_PID]?.toIntOrNull()
        val startedAt = fields[KEY_STARTED_AT]?.toLongOrNull()
        return JobState(
            versionCode = version,
            strikes = fields[KEY_STRIKES]?.toIntOrNull() ?: 0,
            lastExit = fields[KEY_LAST_EXIT] ?: ProcessExit.UNKNOWN.label,
            isReported = fields[KEY_REPORTED].toBoolean(),
            running = if (pid != null && startedAt != null) ProcessMark(pid, startedAt) else null,
            failure = fields[KEY_FAILURE],
        )
    }

    /**
     * Best effort: a job is not worth skipping over a note that could not be written, it just goes
     * unguarded. Written next to the state and renamed over it, so a write cut short never leaves
     * half a state.
     */
    private fun write(job: StartupJob, state: JobState) {
        val text = buildString {
            append(KEY_VERSION_CODE).append('=').append(state.versionCode).append('\n')
            append(KEY_STRIKES).append('=').append(state.strikes).append('\n')
            append(KEY_LAST_EXIT).append('=').append(state.lastExit).append('\n')
            append(KEY_REPORTED).append('=').append(state.isReported).append('\n')
            state.running?.let { running ->
                append(KEY_PID).append('=').append(running.pid).append('\n')
                append(KEY_STARTED_AT).append('=').append(running.startMillis).append('\n')
                state.failure?.let { append(KEY_FAILURE).append('=').append(it).append('\n') }
            }
        }
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create ${dir.name}")
            val temp = File(dir, "${job.id}.tmp")
            FileOutputStream(temp).use { output ->
                output.write(text.toByteArray())
                output.fd.sync()
            }
            // Replacing the old state is the point here.
            if (!temp.renameTo(fileOf(job))) throw IOException("Could not replace the state of ${job.id}")
        } catch (e: IOException) {
            Timber.w(e, "Could not save the state of %s", job.id)
        }
    }

    private companion object {
        const val KEY_VERSION_CODE = "version_code"
        const val KEY_STRIKES = "strikes"
        const val KEY_LAST_EXIT = "last_exit"
        const val KEY_REPORTED = "reported"
        const val KEY_PID = "pid"
        const val KEY_STARTED_AT = "started_at"
        const val KEY_FAILURE = "failure"
    }
}
