package com.dimowner.audiorecorder.v2.audio

import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import com.dimowner.audiorecorder.v2.data.isDocumentPath
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Deals with the copies that tagging a recording through scratch leaves behind, see
 * [tagThroughScratch]. Two kinds are left, both as large as the recording they were made from:
 * - `unrestored_*`, a tagged copy that could not be written back. The recording was cut short by
 *   the failed write, so this is its only complete version. The recording is a file, or a
 *   document in a picked folder (see [com.dimowner.audiorecorder.v2.data.FileDataSource.useRecordAsFile]).
 * - `tagging_*`, the working copy of a process that died mid-tagging.
 *
 * The first is put back by [restoreUnrestored], which is what the failed write back should have
 * done. Whatever is still there [MAX_AGE_MILLIS] later is deleted by [deleteStale]: scratch lives
 * outside the cache, so nothing else ever would. Everything else in scratch belongs to other
 * features and is left alone.
 */
class TagScratchCleaner @Inject constructor(
    private val scratchDirProvider: ScratchDirProvider,
    private val mediaStoreIndexer: MediaStoreIndexer,
    private val recordDocuments: RecordDocuments,
) {

    /**
     * [cleanUp], logging a failure instead of throwing it. For app start, before the work that
     * renames or moves recordings, so that never runs while a copy is being written back over one
     * of them (see [com.dimowner.audiorecorder.v2.startup.AppStartJobs]).
     */
    fun cleanUpSafely() {
        try {
            cleanUp()
        } catch (e: Exception) {
            Timber.e(e, "Cleaning up tag scratch files failed")
        }
    }

    /**
     * Whether an `unrestored_*` copy is waiting to be written back over the recording at [path],
     * a `Record.path`: it is the cut short file the failed write left, and [restoreUnrestored]
     * would put the copy back over it.
     *
     * The copy only knows its recording by path. Renaming the file in the meantime (the trash)
     * or moving it (the storage migration) would lose the recording's only complete version, so
     * both leave such a file where it is until it has been restored.
     */
    fun isRestorePending(path: String): Boolean {
        val scratchDir = scratchDirProvider.get() ?: return false
        val notes = scratchDir.listFiles { file -> file.isFile && file.isOriginNote() } ?: return false
        return notes.any { note ->
            val copy = File(note.parentFile, note.name.removeSuffix(ORIGIN_SUFFIX))
            val origin = RescueOrigin.readBeside(copy)
            if (origin == null || origin.path != path || !copy.isFile) return@any false
            // The same test restore() applies: a recording changed since is never overwritten.
            val recording = recordingAt(origin.path, ::streamOver)
            recording.exists() && recording.origin() == origin && origin.length < copy.length()
        }
    }

    /**
     * [restoreUnrestored] first: a copy old enough to be deleted may still be the only complete
     * version of a recording.
     */
    fun cleanUp(now: Long = System.currentTimeMillis(), overwrite: (source: File, target: File) -> Unit = ::streamOver) {
        restoreUnrestored(overwrite)
        deleteStale(now)
    }

    /**
     * Writes each `unrestored_*` copy back over the recording it came from, if that is still the
     * cut short file the failed write left, and deletes the copy once the recording is whole.
     * Returns how many copies were dealt with this way.
     *
     * A copy is left where it is, to be tried again at the next start or deleted when it is old
     * enough, whenever it is not clear that the recording is the one it belongs to: there is no
     * note of its origin, the file is gone, or it has changed since the failure. Overwriting a
     * recording the user made or edited since would lose that one instead.
     *
     * @param overwrite writes the copy (first) over the recording (second), throwing [IOException]
     * on failure. A parameter so tests can make the write fail.
     */
    fun restoreUnrestored(overwrite: (source: File, target: File) -> Unit = ::streamOver): Int {
        val scratchDir = scratchDirProvider.get() ?: return 0
        val copies = scratchDir.listFiles { file ->
            file.isFile && file.name.startsWith(UNRESTORED_PREFIX) && !file.isOriginNote()
        } ?: return 0
        return copies.count { restore(it, overwrite) }
    }

    private fun restore(copy: File, overwrite: (source: File, target: File) -> Unit): Boolean {
        val origin = RescueOrigin.readBeside(copy)
        if (origin == null) {
            Timber.w("%s has no note of where it came from, not restoring it", copy.name)
            return false
        }
        val recording = recordingAt(origin.path, overwrite)
        if (!recording.exists()) {
            Timber.w("%s is gone, not restoring %s over it", recording.name, copy.name)
            return false
        }
        if (recording.origin() != origin) {
            Timber.w("%s changed after %s was kept, not restoring over it", recording.name, copy.name)
            return false
        }
        if (origin.length >= copy.length()) {
            // The write back failed before it cut the recording short; nothing is missing but the tags.
            Timber.w("%s is whole, deleting %s", recording.name, copy.name)
            discard(copy)
            return true
        }
        try {
            recording.overwriteWith(copy)
        } catch (e: IOException) {
            Timber.e(e, "Failed to restore %s from %s", recording.name, copy.name)
        }
        if (recording.length() == copy.length()) {
            Timber.w("Restored %s from %s", recording.name, copy.name)
            recording.onRestored()
            discard(copy)
            return true
        }
        // Cut short again, further or not. Note how, or the next start would see a changed
        // recording and leave the copy alone for good.
        try {
            recording.origin().saveBeside(copy)
        } catch (e: IOException) {
            Timber.e(e, "Could not note the state %s was left in", recording.name)
        }
        return false
    }

    private fun recordingAt(path: String, overwrite: (source: File, target: File) -> Unit): Recording =
        if (isDocumentPath(path)) DocumentRecording(path) else FileRecording(File(path), overwrite)

    /** The recording a rescue copy belongs to: a file, or a document in a picked folder. */
    private interface Recording {
        val name: String
        fun exists(): Boolean
        fun length(): Long
        fun origin(): RescueOrigin

        @Throws(IOException::class)
        fun overwriteWith(copy: File)
        fun onRestored()
    }

    private inner class FileRecording(
        private val file: File,
        private val overwrite: (source: File, target: File) -> Unit,
    ) : Recording {
        override val name: String get() = file.name
        override fun exists() = file.isFile
        override fun length() = file.length()
        override fun origin() = RescueOrigin.of(file)
        override fun overwriteWith(copy: File) = overwrite(copy, file)
        override fun onRestored() = mediaStoreIndexer.index(file)
    }

    private inner class DocumentRecording(private val path: String) : Recording {
        override val name: String get() = recordDocuments.name(path) ?: path

        // Not RecordDocuments.exists(), which calls a document in a folder out of reach existing.
        override fun exists() = recordDocuments.length(path) >= 0
        override fun length() = recordDocuments.length(path)
        override fun origin() = RescueOrigin(path, length(), recordDocuments.lastModified(path))
        override fun overwriteWith(copy: File) = recordDocuments.overwriteWith(path, copy)

        // A picked folder's provider indexes its documents itself, if at all.
        override fun onRestored() = Unit
    }

    private fun discard(copy: File) {
        copy.delete()
        RescueOrigin.noteFor(copy).delete()
    }

    /**
     * Deletes every `unrestored_*` and `tagging_*` file in scratch that was last written more than
     * [MAX_AGE_MILLIS] before [now], and any note whose copy is gone. Returns how many copies were
     * deleted.
     */
    fun deleteStale(now: Long = System.currentTimeMillis()): Int {
        val scratchDir = scratchDirProvider.get() ?: return 0
        val leftovers = scratchDir.listFiles { file -> file.isFile && file.isTagLeftover() } ?: return 0
        var deleted = 0
        for (file in leftovers) {
            if (file.isOriginNote()) {
                if (!File(file.parentFile, file.name.removeSuffix(ORIGIN_SUFFIX)).exists()) file.delete()
            } else if (now - file.lastModified() > MAX_AGE_MILLIS) {
                val size = file.length()
                val ageDays = TimeUnit.MILLISECONDS.toDays(now - file.lastModified())
                if (file.delete()) {
                    RescueOrigin.noteFor(file).delete()
                    Timber.w("Deleted %s, %d bytes, left over from tagging %d days ago", file.name, size, ageDays)
                    deleted++
                } else {
                    Timber.w("Could not delete %s", file.name)
                }
            }
        }
        return deleted
    }

    private fun File.isTagLeftover() = name.startsWith(UNRESTORED_PREFIX) || name.startsWith(TAGGING_PREFIX)

    private fun File.isOriginNote() = name.startsWith(UNRESTORED_PREFIX) && name.endsWith(ORIGIN_SUFFIX)

    companion object {
        /** How long a leftover is kept. Measured from when it was last written. */
        val MAX_AGE_MILLIS = TimeUnit.DAYS.toMillis(30)
    }
}
