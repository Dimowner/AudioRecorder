package com.dimowner.audiorecorder.v2.data

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps MediaStore's view of the recordings directory in step with what is actually on disk.
 *
 * From Android 11 onwards MediaProvider's FUSE layer indexes files as they are created, so this is
 * strictly required only up to API 29. It runs on every API level anyway, because indexing at
 * creation time records the duration and size of an *empty* file — the recording has not been made
 * yet. Re-scanning once the file is closed is what makes other apps show the real length.
 *
 * Every method is best-effort. Indexing is how other apps discover a recording; it is never what
 * makes the recording itself valid, so a failure here is logged and swallowed.
 */
@Singleton
class MediaStoreIndexer @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    /**
     * Indexes [file] so that other apps and the system file browser can see it.
     *
     * Call only once the file is complete and closed. Scanning a file that is still being written
     * publishes the metadata of a partial recording, and nothing re-reads it afterwards.
     */
    fun index(file: File) {
        if (!file.exists()) return
        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        } catch (e: Exception) {
            Timber.w(e, "Failed to index %s in MediaStore", file.name)
        }
    }

    /**
     * Drops the MediaStore row pointing at [path], which must already have been deleted from disk.
     *
     * Without this the entry lingers on API 29 and below and other apps keep offering a recording
     * that no longer exists. Fails harmlessly when the app does not own the row — after a reinstall
     * the user has to grant access again before the app may modify its own old recordings.
     *
     * The row is looked for in the Files collection, which holds every media type: the scanner of
     * API 29 and below files a `.3gp` as video, so the audio collection never matched it and a
     * trashed, deleted, renamed or moved `.3gp` stayed listed in other apps.
     *
     * Does nothing while a file is still at [path]: deleting a row makes MediaProvider delete the
     * file too. Shared storage compares names case-insensitively, so after a rename that changed
     * only the case of a name, the old row's path names the renamed recording itself. A moved
     * recording whose source could not be deleted keeps its row the same way.
     */
    fun remove(path: String) {
        if (File(path).exists()) {
            Timber.w("Not removing the MediaStore row for %s: the file is still there", path)
            return
        }
        try {
            val deleted = context.contentResolver.delete(
                MediaStore.Files.getContentUri(EXTERNAL_VOLUME),
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(path),
            )
            if (deleted == 0) {
                // Nothing matched, which is the normal case on API 30+: MediaProvider already
                // noticed the deletion through FUSE.
                Timber.d("No MediaStore row for %s", path)
            }
        } catch (e: SecurityException) {
            Timber.w(e, "Not allowed to remove the MediaStore row for %s", path)
        } catch (e: Exception) {
            Timber.w(e, "Failed to remove the MediaStore row for %s", path)
        }
    }

    /**
     * Moves the index entry from [oldPath] to [newFile] after a rename on disk.
     *
     * On API 30+ FUSE has already re-pointed the existing row, so the removal matches nothing and
     * the scan is a no-op; below that, neither happens by itself.
     */
    fun reindex(oldPath: String, newFile: File) {
        remove(oldPath)
        index(newFile)
    }

    private companion object {
        /** `MediaStore.VOLUME_EXTERNAL`, which exists only from API 29. */
        const val EXTERNAL_VOLUME = "external"
    }
}
