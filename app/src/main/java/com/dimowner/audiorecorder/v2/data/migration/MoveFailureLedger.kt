package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Runs a record may fail in before it is left where it is. */
const val PARK_AFTER_FAILED_RUNS = 3

/** Why a record was left where it is. [label] is sent to analytics: keep the labels stable. */
enum class ParkReason(val label: String) {
    /** Its move failed in [PARK_AFTER_FAILED_RUNS] different runs. */
    REPEATED_FAILURE("repeated_failure"),

    /** Runs that were moving it ended with the app crashing. */
    CRASH("crash");

    companion object {
        fun fromLabel(label: String): ParkReason? = entries.firstOrNull { it.label == label }
    }
}

/** What [MoveFailureLedger.recordFailure] made of a failure. */
data class RecordedFailure(
    /** The record had nothing on record before: its first failure since it last moved. */
    val isFirst: Boolean,
    /** This failure left the record parked. */
    val isNewlyParked: Boolean,
    /**
     * Failures counted for the record so far, this one included: the attempt it failed at. A
     * failure that does not count ([MoveStage.counts]) leaves it as it was, 0 for a first one.
     */
    val attempt: Int,
    /**
     * Nothing failed at this stage for this record before, under this app version: the failure
     * is to be reported. The ledger takes it as reported from here on.
     */
    val isReportDue: Boolean,
)

/**
 * Remembers which records the storage move failed to move, so a record that always fails is
 * tried a few times and then left where it is ("parked") instead of on every run.
 *
 * A record is parked once its move failed in [PARK_AFTER_FAILED_RUNS] different runs: several
 * failures in one run count once. Failures that are no fault of the record do not count, see
 * [MoveStage.counts], and neither do the outcomes that wait for a later run (deferred, no space),
 * which are never recorded here. A parked record stays where it is and still plays;
 * [RecordsStorageMover] skips it.
 *
 * Everything is forgotten, and parked records are tried again, when the app version changes, when
 * a run heads for another storage location ([beginRun]), and when the user asks to try again
 * ([clear]).
 *
 * Changes are made in memory and written by [flush], so a run that fails hundreds of records
 * writes once per page rather than once per record. What is not flushed is lost with the process:
 * a run cut short counts as no run.
 */
interface MoveFailureLedger {

    /**
     * Starts the bookkeeping of a run towards the location [destinationKey] names (see
     * [moveDestinationKey]). Failures made towards another location are forgotten.
     */
    fun beginRun(destinationKey: String)

    fun isParked(recordId: Long): Boolean

    /** Ids of the records parked towards [destinationKey]; none when the ledger is for another. */
    fun parkedRecordIds(destinationKey: String): Set<Long>

    /**
     * Records that the move of [recordId] failed at [stage] in the run [runId], and parks the
     * record when that makes [PARK_AFTER_FAILED_RUNS] runs.
     *
     * @param error what went wrong, as [MoveFailure.errorText] gives it: no file name or path.
     */
    fun recordFailure(recordId: Long, stage: MoveStage, error: String, runId: String): RecordedFailure

    /**
     * Parks [recordId] whatever its count, for [reason]. For a run that ended with the app
     * crashing while it moved the record, which no [recordFailure] could record.
     *
     * @return true when the record was not parked before.
     */
    fun park(recordId: Long, reason: ParkReason, stage: MoveStage, error: String): Boolean

    /** Forgets [recordId]: it moved, or there is nothing left of it to move. */
    fun forget(recordId: Long)

    /** Forgets every record but [recordIds]: for after a run that walked the whole library. */
    fun retainOnly(recordIds: Set<Long>)

    /** Forgets everything: parked records are tried again by the next run. */
    fun clear()

    /** Writes the changes made since the last flush, synced to disk. */
    fun flush()
}

/**
 * Names the location a move heads for, for [MoveFailureLedger.beginRun]: another location, or
 * another picked folder, starts the ledger afresh.
 */
fun moveDestinationKey(location: StorageLocation, customFolderUri: String?): String =
    if (location == StorageLocation.CustomFolder) "${location.value} $customFolderUri" else location.value

/**
 * [MoveFailureLedger] kept in one small file, one line per record.
 *
 * Written whole, to a temporary file that is synced and then renamed over the old one, so a kill
 * mid-write leaves the previous version rather than half a file. A file that cannot be read, or
 * was written under another [versionCode], counts as empty: a new app version may move what the
 * old one could not. Meant for a directory that is not backed up, like [FileMoveJournal]: its ids
 * mean other records on another device.
 *
 * @param resolveFile the ledger's file, asked for at first use: looking up no-backup storage
 * creates the folder, and the ledger is made on the main thread, when Home or Settings is injected.
 * @param versionCode the app's version code.
 */
class FileMoveFailureLedger(
    resolveFile: () -> File,
    private val versionCode: Int,
) : MoveFailureLedger {

    constructor(file: File, versionCode: Int) : this({ file }, versionCode)

    private val file by lazy(resolveFile)

    private class Entry(
        val failures: Int,
        val lastRunId: String,
        val stage: MoveStage,
        val error: String,
        val parkReason: ParkReason?,
        val reportedStages: Set<MoveStage>,
    )

    private val lock = Any()

    /** Guarded by [lock], like everything below. Null until loaded. */
    private var entries: MutableMap<Long, Entry>? = null
    private var destinationKey: String? = null
    private var isDirty = false

    override fun beginRun(destinationKey: String) = synchronized(lock) {
        val entries = loaded()
        if (this.destinationKey != destinationKey) {
            if (entries.isNotEmpty()) {
                Timber.d("Storage location changed, forgetting %d failed records", entries.size)
            }
            entries.clear()
            this.destinationKey = destinationKey
            isDirty = true
        }
    }

    override fun isParked(recordId: Long): Boolean = synchronized(lock) {
        loaded()[recordId]?.parkReason != null
    }

    override fun parkedRecordIds(destinationKey: String): Set<Long> = synchronized(lock) {
        val entries = loaded()
        if (this.destinationKey != destinationKey) return@synchronized emptySet()
        entries.filterValues { it.parkReason != null }.keys.toSet()
    }

    override fun recordFailure(
        recordId: Long,
        stage: MoveStage,
        error: String,
        runId: String,
    ): RecordedFailure = synchronized(lock) {
        val entries = loaded()
        val previous = entries[recordId]
        val isCounted = stage.counts && previous?.lastRunId != runId
        val failures = (previous?.failures ?: 0) + if (isCounted) 1 else 0
        val parkReason = previous?.parkReason
            ?: ParkReason.REPEATED_FAILURE.takeIf { failures >= PARK_AFTER_FAILED_RUNS }
        val reported = previous?.reportedStages.orEmpty()
        entries[recordId] = Entry(
            failures = failures,
            lastRunId = if (isCounted) runId else previous?.lastRunId.orEmpty(),
            stage = stage,
            error = error.sanitized(),
            parkReason = parkReason,
            reportedStages = reported + stage,
        )
        isDirty = true
        RecordedFailure(
            isFirst = previous == null,
            isNewlyParked = previous?.parkReason == null && parkReason != null,
            attempt = failures,
            isReportDue = stage !in reported,
        )
    }

    override fun park(recordId: Long, reason: ParkReason, stage: MoveStage, error: String): Boolean =
        synchronized(lock) {
            val entries = loaded()
            val previous = entries[recordId]
            if (previous?.parkReason != null) return@synchronized false
            entries[recordId] = Entry(
                failures = previous?.failures ?: 0,
                lastRunId = previous?.lastRunId.orEmpty(),
                stage = stage,
                error = error.sanitized(),
                parkReason = reason,
                reportedStages = previous?.reportedStages.orEmpty(),
            )
            isDirty = true
            true
        }

    override fun forget(recordId: Long) = synchronized(lock) {
        if (loaded().remove(recordId) != null) isDirty = true
    }

    override fun retainOnly(recordIds: Set<Long>) = synchronized(lock) {
        if (loaded().keys.retainAll(recordIds)) isDirty = true
    }

    override fun clear() = synchronized(lock) {
        loaded().clear()
        destinationKey = null
        isDirty = true
    }

    override fun flush() = synchronized(lock) {
        val entries = entries
        if (!isDirty || entries == null) return@synchronized
        val text = buildString {
            append(FORMAT).append('\t').append(versionCode).append('\t').append(destinationKey.orEmpty()).append('\n')
            for ((id, entry) in entries) {
                append(id).append('\t')
                    .append(entry.failures).append('\t')
                    .append(entry.lastRunId).append('\t')
                    .append(entry.stage.label).append('\t')
                    .append(entry.parkReason?.label ?: NONE).append('\t')
                    .append(entry.reportedStages.joinToString(",") { it.label }.ifEmpty { NONE }).append('\t')
                    .append(entry.error).append('\n')
            }
        }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray())
                output.fd.sync()
            }
            if (!temporary.renameTo(file)) throw IOException("Could not replace ${file.name}")
            isDirty = false
        } catch (e: IOException) {
            // Kept in memory: the failures still count in this process, and a later flush retries.
            Timber.w(e, "Could not write the move failure ledger")
            temporary.delete()
        }
    }

    /** The entries, read from [file] on first use. */
    private fun loaded(): MutableMap<Long, Entry> {
        entries?.let { return it }
        val read = LinkedHashMap<Long, Entry>()
        try {
            if (file.exists()) {
                val lines = file.readLines()
                val header = lines.firstOrNull()?.split('\t', limit = 3)
                if (header?.getOrNull(0) == FORMAT && header.getOrNull(1)?.toIntOrNull() == versionCode) {
                    destinationKey = header.getOrNull(2)?.takeIf { it.isNotEmpty() }
                    lines.drop(1).forEach { line -> parse(line)?.let { (id, entry) -> read[id] = entry } }
                } else if (lines.isNotEmpty()) {
                    // Another app version, or not a ledger at all: what failed then is tried again.
                    Timber.d("Move failure ledger is from another app version, starting afresh")
                    isDirty = true
                }
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not read the move failure ledger, starting afresh")
            read.clear()
            destinationKey = null
        }
        entries = read
        return read
    }

    private fun parse(line: String): Pair<Long, Entry>? {
        val fields = line.split('\t', limit = 7)
        if (fields.size < 7) return null
        val id = fields[0].toLongOrNull() ?: return null
        val failures = fields[1].toIntOrNull() ?: return null
        val stage = MoveStage.fromLabel(fields[3]) ?: return null
        val parkReason = if (fields[4] == NONE) null else ParkReason.fromLabel(fields[4]) ?: return null
        val reported = if (fields[5] == NONE) {
            emptySet()
        } else {
            fields[5].split(',').mapNotNullTo(HashSet()) { MoveStage.fromLabel(it) }
        }
        return id to Entry(failures, fields[2], stage, fields[6], parkReason, reported)
    }

    private fun String.sanitized(): String =
        replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(MAX_MOVE_ERROR_LENGTH)

    private companion object {
        /** First field of the file; another value means another format, read as empty. */
        const val FORMAT = "ledger1"
        const val NONE = "-"
    }
}
