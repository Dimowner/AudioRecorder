package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gives up the grant on picked folders that no record points into any more, at the end of a
 * storage move and at app start.
 *
 * The end of a move is not the only time the last records in a folder go: the lost-records "Delete
 * all", deleting from the trash, the trash's own purge of what it held too long, and the same
 * screens in V1. Without the run at app start, such a folder would keep its grant until the next
 * storage move, which may never come, and the system caps how many grants an app may hold.
 */
@Singleton
class FolderAccessMaintenance @Inject constructor(
    private val prefs: PrefsV2,
    private val mover: RecordsStorageMover,
) {

    /** [run], logging a failure instead of throwing it. */
    fun runSafely() {
        try {
            run()
        } catch (e: Exception) {
            Timber.e(e, "Releasing unused folder access failed")
        }
    }

    /**
     * Not before the legacy database has been imported into Room. Until then Room may hold only
     * some of the records, and the folders the rest point into would be taken for unused.
     */
    fun run() {
        if (!prefs.isDatabaseMigratedToRoom) return
        mover.releaseUnusedFolderAccess(::folderInUse)
    }

    /** Read when the release runs, see [RecordsStorageMover.releaseUnusedFolderAccess]. */
    private fun folderInUse(): String? = if (prefs.storageLocation == StorageLocation.CustomFolder) {
        prefs.customStorageFolderUri
    } else {
        null
    }
}
