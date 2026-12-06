package com.dimowner.audiorecorder.v2.startup

import android.os.Build
import android.os.Process
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.system.exitProcess

/** Crashes kept: enough to cover the processes between a marker and the start that reads it. */
private const val KEPT_CRASHES = 16

/**
 * The most of the record that is read: the end of the file, room for [KEPT_CRASHES] lines many
 * times over. Bounds what a read costs however long the file has grown before a [trim].
 */
private const val MAX_READ_BYTES = 8 * 1024

/**
 * Notes which processes of this app crashed, for [AndroidProcessExitClassifier] below API 30, where
 * the system does not tell an app how its last process ended.
 *
 * An uncaught exception handler appends the [ProcessMark] (pid and start) and the exception class
 * to a file, synced before the crash goes on, so the next start can tell a crash from any other end
 * of the process. A mark names one process, so no clock is compared: a crash counts for a marker
 * whose mark is the same.
 * Only crashes in Java or Kotlin code reach it: a native crash or an ANR goes unnoticed. Which work
 * was running is not its business: that is in the markers of whoever asks, such as
 * [StartupJobGuard]'s, and one record serves them all.
 *
 * The handler only appends: the file is cut back to the latest [KEPT_CRASHES] crashes by [trim], at
 * every start, so crashes that no marker asks about cannot grow it for ever.
 *
 * Meant for a file in no-backup storage: a record restored onto another device would name a
 * process that never ran there.
 *
 * @param resolveFile The record's file, asked for at the first read or write, not when the record
 * is made: finding no-backup storage touches the disk, and the record is made on the main thread,
 * in `Application.onCreate`.
 */
class ProcessCrashRecord(resolveFile: () -> File) {

    private val file: File by lazy(resolveFile)

    /**
     * Below API 30, makes the record the default uncaught exception handler, in front of the one
     * installed before it, which it hands each crash on to. From API 30 the system keeps track.
     *
     * Call once per process, in `Application.onCreate`. A crash reporter that installs its handler
     * from a content provider does so before that, so the record goes first and the reporter then
     * reports the crash and ends the process as it always does.
     */
    fun installIfNeeded(sdkInt: Int = Build.VERSION.SDK_INT) {
        if (sdkInt >= Build.VERSION_CODES.R) return
        Thread.setDefaultUncaughtExceptionHandler(
            handlerChainingTo(Thread.getDefaultUncaughtExceptionHandler()),
        )
    }

    /** Notes the crash, then hands it to [previous]. Nothing in the note can keep it from there. */
    internal fun handlerChainingTo(
        previous: Thread.UncaughtExceptionHandler?,
    ) = Thread.UncaughtExceptionHandler { thread, throwable ->
        try {
            record(ProcessMark.current(), throwable)
        } catch (_: Throwable) {
            // The crash must go on whatever happens here.
        }
        if (previous != null) {
            previous.uncaughtException(thread, throwable)
        } else {
            // What Android's own default handler does after reporting the crash.
            Process.killProcess(Process.myPid())
            exitProcess(10)
        }
    }

    /** Notes that the process [mark] names crashed with [throwable]. Synced to disk. */
    @Synchronized
    @Throws(IOException::class)
    fun record(mark: ProcessMark, throwable: Throwable) {
        FileOutputStream(file, true).use { output ->
            output.write("${mark.pid} ${mark.startMillis} ${throwable.javaClass.name}\n".toByteArray())
            output.fd.sync()
        }
    }

    /** Whether the process [mark] names crashed. False when the record cannot be read. */
    @Synchronized
    fun crashed(mark: ProcessMark): Boolean = readLatest().any { line -> parse(line) == mark }

    /**
     * Cuts the record back to the latest [KEPT_CRASHES] crashes. For every start, in the
     * background: the crash handler only appends, so that it does as little as it can. Best effort.
     */
    @Synchronized
    fun trim() {
        try {
            if (!file.exists()) return
            val kept = readLatest().joinToString("") { "$it\n" }.toByteArray()
            if (file.length() <= kept.size) return
            // Written next to the record and renamed over it: a trim cut short leaves the old one.
            val temp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(temp).use { output ->
                output.write(kept)
                output.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("Could not replace the crash record")
        } catch (e: IOException) {
            Timber.w(e, "Could not trim the crash record")
        }
    }

    /** The latest [KEPT_CRASHES] lines, read from no more than the last [MAX_READ_BYTES] of the file. */
    private fun readLatest(): List<String> = try {
        if (!file.exists()) {
            emptyList()
        } else {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                val start = maxOf(0L, length - MAX_READ_BYTES)
                val bytes = ByteArray((length - start).toInt())
                input.seek(start)
                input.readFully(bytes)
                val text = String(bytes)
                // A read that starts inside the file starts inside a line: that part is dropped.
                val whole = if (start > 0) text.substringAfter('\n', "") else text
                whole.split('\n').filter { it.isNotEmpty() }.takeLast(KEPT_CRASHES)
            }
        }
    } catch (e: IOException) {
        Timber.w(e, "Could not read the crash record")
        emptyList()
    }

    private fun parse(line: String): ProcessMark? {
        val fields = line.split(' ')
        val pid = fields.getOrNull(0)?.toIntOrNull() ?: return null
        val time = fields.getOrNull(1)?.toLongOrNull() ?: return null
        return ProcessMark(pid, time)
    }
}
