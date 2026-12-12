package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.migration.RecordHolds
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Records loaded from the database at a time; each row carries its waveform. */
private const val PAGE_SIZE = 50

/** `Record.removed` of a record that is not in the trash. */
private const val NOT_REMOVED = Long.MAX_VALUE

/** How many "-1", "-2"... variants of a taken name are tried before giving up. */
private const val MAX_NAME_ATTEMPTS = 100

/**
 * Puts recordings in the trash and takes them out again, keeping the file of a trashed recording
 * out of other apps' sight.
 *
 * A recording in the trash is a database flag, which only this app reads. Its file sits in the
 * same folder as before and, in the shared Recordings folder, in MediaStore, so every other app
 * could still list and play something the user had deleted. So a trashed recording's file is also
 * renamed to its [trashedFileName], which takes it out of MediaStore's audio collection, and
 * renamed back on restore. The row's path follows the file, so everything that reads a record's
 * file by its path, from playback to the storage migration, keeps working.
 *
 * **The flag is the truth, the rename is a best effort.** Trashing always succeeds once the flag is
 * set. A file that cannot be hidden, because its folder is out of reach or the app no longer owns
 * it, stays visible and is tried again by [hideAll] at the next app start. The order of the steps
 * is chosen so that a crash between any two leaves the recording where the user can find it, never
 * a row pointing at nothing it can recover from:
 * - trash: flag, rename, re-point the row. Cut short after the rename, the row still names the
 *   visible file that is not there; [hideAll] finds the hidden one beside it.
 * - restore: rename, then clear the flag and re-point the row in one statement. Cut short between,
 *   the row is still in the trash with its hidden name missing; [hideAll] puts the file back.
 *
 * Every rewrite of a path is guarded by the path it expects, like the storage migration's, so a
 * move made meanwhile is not undone.
 *
 * **A file is renamed only under [RecordHolds.ifNotHeld]**, with the row read again inside it. That
 * is the lock the storage mover re-points a row under and every hold is taken under, so the file is
 * never renamed from under work that holds the record and reads it by its path, and never while
 * the mover is between re-pointing the row and deleting the file it copied from. A held record is
 * left visible; [hideIfTrashed] hides it when the hold ends. Nor is a file renamed while a rescue
 * copy waits to be written back over it ([TagScratchCleaner.isRestorePending]): the copy knows its
 * recording only by path.
 */
@Singleton
class RecordsTrash @Inject constructor(
    private val recordDao: RecordDao,
    private val fileDataSource: FileDataSource,
    private val mediaStoreIndexer: MediaStoreIndexer,
    private val recordHolds: RecordHolds,
    private val tagScratchCleaner: TagScratchCleaner,
) {

    /** Serializes everything here: the user, the app-start sweep and a released hold can overlap. */
    private val lock = Any()

    /**
     * Moves [record] to the trash.
     *
     * @param canHideFile false while something is working on the file by its path — the recording
     * in progress, or one being finalized or decoded. Renaming it then would pull it from under
     * that work; [hideIfTrashed] finishes the job once the work is over.
     * @return whether the record is in the trash now. True even when its file could not be hidden.
     */
    fun trash(record: RecordEntity, canHideFile: Boolean, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) {
            if (recordDao.markRecordTrashed(record.id, now) == 0) return false
            if (canHideFile) {
                try {
                    withUnheldRecord(record.id) { current -> hideFile(current) }
                } catch (e: Exception) {
                    Timber.e(e, "Could not hide the file of trashed record %d", record.id)
                }
            }
            true
        }

    /**
     * Takes [record] out of the trash, giving its file back the name it had.
     *
     * @return false when the file could not be renamed back or the record changed meanwhile; the
     * record is then still in the trash, so the user can try again. So it is when the file needs
     * renaming back while something holds the record. A record whose file is already gone is
     * restored all the same, as before.
     */
    fun restore(record: RecordEntity): Boolean = synchronized(lock) {
        try {
            val restored = recordHolds.ifNotHeld(record.id) {
                val current = recordDao.getRecordById(record.id) ?: return@ifNotHeld Renamed.NONE
                restoreFile(current, canRename = true)
            } ?: restoreFile(record, canRename = false)
            if (restored.from != null && restored.to != null && !isDocumentPath(restored.from)) {
                mediaStoreIndexer.reindex(restored.from, File(restored.to))
            }
            restored.isDone
        } catch (e: Exception) {
            Timber.e(e, "Could not restore record %d", record.id)
            false
        }
    }

    /**
     * [restore] for [record] as read under the hold lock, or, with [canRename] false, for a record
     * that is held: then only one whose file needs no renaming back can be restored.
     */
    private fun restoreFile(record: RecordEntity, canRename: Boolean): Renamed {
        val trashedPath = record.path
        val name = fileDataSource.getRecordFileName(trashedPath)
        val needsRename = name != null && isTrashedFileName(name) && fileDataSource.isRecordFileExists(trashedPath)
        if (needsRename && !canRename) {
            Timber.w("Record %d is in use, cannot rename its file back now", record.id)
            return Renamed.NONE
        }
        val restoredPath = if (needsRename) {
            renameToFreeName(trashedPath, restoredFileName(name!!)) ?: return Renamed.NONE
        } else {
            trashedPath
        }
        if (recordDao.markRecordRestored(record.id, trashedPath, restoredPath, NOT_REMOVED) == 0) {
            Timber.w("Record %d changed while it was restored, putting its file back", record.id)
            if (restoredPath != trashedPath) renameToFreeName(restoredPath, name!!)
            return Renamed.NONE
        }
        return if (restoredPath != trashedPath) Renamed(trashedPath, restoredPath) else Renamed.DONE
    }

    /**
     * Hides the file of every trashed record that still shows, and mends the ones a crash left
     * half done. For app start: it is what hides the recordings that were in the trash before this
     * existed, and the ones that could not be hidden when they were trashed.
     *
     * @return how many records were dealt with.
     */
    fun hideAll(): Int = synchronized(lock) {
        var dealtWith = 0
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = recordDao.getTrashedRecordsPageAfterId(afterId, PAGE_SIZE)
            if (page.isEmpty()) break
            afterId = page.last().id
            for (record in page) {
                try {
                    if (withUnheldRecord(record.id) { current -> hideOrMend(current) }) dealtWith++
                } catch (e: Exception) {
                    Timber.e(e, "Could not hide the file of trashed record %d", record.id)
                }
            }
            if (page.size < PAGE_SIZE) break
        }
        if (dealtWith > 0) Timber.d("Hid or mended the files of %d trashed records", dealtWith)
        dealtWith
    }

    /** [hideAll] for the one record [recordId], if it is in the trash. For when a hold on it ends. */
    fun hideIfTrashed(recordId: Long): Boolean = synchronized(lock) {
        try {
            withUnheldRecord(recordId) { current -> hideOrMend(current) }
        } catch (e: Exception) {
            Timber.e(e, "Could not hide the file of trashed record %d", recordId)
            false
        }
    }

    /**
     * Runs [block] on the record [recordId] as it is now, if it is in the trash and not held, with
     * no hold able to start and no move able to re-point it until [block] is over, then tells
     * MediaStore about a file [block] took out of its sight.
     *
     * @return whether [block] renamed or re-pointed anything.
     */
    private fun withUnheldRecord(recordId: Long, block: (RecordEntity) -> Renamed): Boolean {
        val renamed = recordHolds.ifNotHeld(recordId) {
            val current = recordDao.getRecordById(recordId)
                ?.takeIf { it.isMovedToRecycle } ?: return@ifNotHeld Renamed.NONE
            block(current)
        }
        if (renamed == null) {
            Timber.d("Record %d is in use, its file is hidden once that is over", recordId)
            return false
        }
        if (renamed.from != null && !isDocumentPath(renamed.from)) mediaStoreIndexer.remove(renamed.from)
        return renamed.isDone
    }

    private fun hideOrMend(record: RecordEntity): Renamed {
        val name = fileDataSource.getRecordFileName(record.path) ?: return Renamed.NONE
        if (fileDataSource.isRecordFileExists(record.path)) {
            return if (isTrashedFileName(name)) Renamed.NONE else hideFile(record)
        }
        // The file is not where the row says. A crash can have left it under the other name.
        // A document has no sibling that can be named without asking the provider, so those wait.
        if (isDocumentPath(record.path)) return Renamed.NONE
        return mend(record, name)
    }

    /**
     * Renames the file of [record], as read under the hold lock, to its trashed name and re-points
     * the record at it.
     *
     * @return [Renamed.NONE] when it could not be done, leaving the file where it was.
     */
    private fun hideFile(record: RecordEntity): Renamed {
        val path = record.path
        val name = fileDataSource.getRecordFileName(path) ?: return Renamed.NONE
        if (isTrashedFileName(name)) return Renamed.NONE
        if (!fileDataSource.isRecordFileExists(path)) return Renamed.NONE
        if (tagScratchCleaner.isRestorePending(path)) {
            Timber.w("Record %d waits for a rescue copy to be written back, not hiding it yet", record.id)
            return Renamed.NONE
        }
        val hiddenPath = renameToFreeName(path, trashedFileName(name)) ?: return Renamed.NONE
        if (recordDao.updateRecordPath(record.id, path, hiddenPath) == 0) {
            // Cannot happen while the hold lock is held, which every re-pointing of a row takes;
            // kept so a path rewritten some other way is never left pointing at nothing.
            Timber.w("Record %d changed while its file was hidden, putting the file back", record.id)
            renameToFreeName(hiddenPath, name)
            return Renamed.NONE
        }
        return Renamed(path, hiddenPath)
    }

    /**
     * Finds the file of a trashed record that is missing at its path under the name it would have
     * had if a crash had come between the rename and the update of the row, and puts the two back
     * in step.
     *
     * Only the plain name is looked for, not a "-1" variant, and only a file no other record points
     * at: renaming a recording that belongs to someone else would be worse than leaving this one.
     */
    private fun mend(record: RecordEntity, name: String): Renamed {
        val file = File(record.path)
        val dir = file.parentFile ?: return Renamed.NONE
        if (isTrashedFileName(name)) {
            // A restore was cut short after the file was renamed back, before the row was.
            val visible = File(dir, restoredFileName(name))
            if (!visible.exists() || recordDao.countRecordsAtPath(visible.absolutePath) > 0) return Renamed.NONE
            if (tagScratchCleaner.isRestorePending(visible.absolutePath)) return Renamed.NONE
            val back = fileDataSource.renameFile(visible.absolutePath, file.nameWithoutExtension) ?: return Renamed.NONE
            Timber.w("Put %s back in the trash after a restore that was cut short", back)
            return Renamed(visible.absolutePath, back)
        }
        // A trash was cut short after the file was renamed, before the row was re-pointed.
        val hidden = File(dir, trashedFileName(name))
        if (!hidden.exists() || recordDao.countRecordsAtPath(hidden.absolutePath) > 0) return Renamed.NONE
        val isRepointed = recordDao.updateRecordPath(record.id, record.path, hidden.absolutePath) == 1
        if (!isRepointed) return Renamed.NONE
        Timber.w("Re-pointed record %d at %s after a trash that was cut short", record.id, hidden.name)
        return Renamed.DONE
    }

    /**
     * What a step did. [from] and [to] are the file's path before and after a rename, if it made
     * one; [isDone] is whether it changed anything at all, a row included.
     */
    private class Renamed(val from: String?, val to: String?, val isDone: Boolean = true) {
        companion object {
            /** Nothing done. */
            val NONE = Renamed(null, null, isDone = false)

            /** A row changed, no file renamed. */
            val DONE = Renamed(null, null)
        }
    }

    /**
     * Renames the file at [path] to [newName], extension included — or, if that name is taken, to
     * the first free "-1", "-2"... variant of it.
     *
     * Never to a name that is taken: renaming onto an existing file replaces it without a word, and
     * a trashed recording may be restored under the name of one made since.
     *
     * @return the file's path after the rename, or null if it failed.
     */
    private fun renameToFreeName(path: String, newName: String): String? {
        if ('.' !in newName) return null
        val base = newName.substringBeforeLast('.')
        val extension = newName.substringAfterLast('.')
        var candidate = newName
        var suffix = 1
        while (fileDataSource.isRecordFileNameTaken(path, candidate)) {
            if (suffix > MAX_NAME_ATTEMPTS) return null
            candidate = "$base-$suffix.$extension"
            suffix++
        }
        return fileDataSource.renameFile(path, candidate.substringBeforeLast('.'))
    }
}
