package com.dimowner.audiorecorder.v2.data

import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the trash needs done now and then, for app start.
 *
 * - **Deleting what has been in the trash too long.** [AppConstants.RECORD_IN_TRASH_MAX_DURATION]
 *   after a recording went to the trash, it and its file are deleted for good. This used to run
 *   only when Settings was opened, so a recording stayed far longer than that for anyone who
 *   rarely did, and in the shared Recordings folder that meant staying visible to other apps.
 * - **Hiding the files of trashed recordings** that are still showing, see [RecordsTrash].
 *
 * The hiding goes first: it also mends a path a crash left stale, and the deletion works by path.
 */
@Singleton
class TrashMaintenance @Inject constructor(
    private val recordsTrash: RecordsTrash,
    private val recordsDataSource: RecordsDataSource,
    private val recordDao: RecordDao,
    private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** [run] in the background; safe to call from anywhere. */
    fun runInBackground() {
        applicationScope.launch(ioDispatcher) { runSafely() }
    }

    /** [run], logging a failure instead of throwing it. Cancellation is passed on. */
    suspend fun runSafely() {
        try {
            run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Trash maintenance failed")
        }
    }

    suspend fun run(now: Long = System.currentTimeMillis()) {
        recordsTrash.hideAll()
        purgeExpired(now)
    }

    /** Deletes the records, and their files, that went to the trash more than the maximum ago. */
    suspend fun purgeExpired(now: Long = System.currentTimeMillis()): Int {
        val cutoff = now - AppConstants.RECORD_IN_TRASH_MAX_DURATION
        var purged = 0
        for (id in recordDao.getTrashedRecordIdsRemovedBefore(cutoff)) {
            if (recordsDataSource.deleteRecordAndFileForever(id)) purged++
        }
        if (purged > 0) Timber.d("Deleted %d recordings that were in the trash too long", purged)
        return purged
    }
}
