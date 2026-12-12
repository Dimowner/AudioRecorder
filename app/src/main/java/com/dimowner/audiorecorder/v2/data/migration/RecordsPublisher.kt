package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsChangeNotifier
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.RecordsTrash
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.startup.StartupJob
import com.dimowner.audiorecorder.v2.startup.StartupJobGuard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Records loaded at a time; each row carries its waveform, see [RecordsStorageMover]. */
private const val PAGE_SIZE = 50

/**
 * Publishes finished recordings into the folder the user picked
 * ([StorageLocation.CustomFolder]).
 *
 * Recording, editing and importing all need a real file, so with a picked folder they still
 * produce one in private storage. This moves such files into the folder once nothing is working on
 * them any more, through the same copy → verify → update → delete sequence the storage migration
 * uses, which makes an interrupted publish safe to retry.
 *
 * Runs only once [PrefsV2.isRecordsStorageMigrated] is set: until then the migration service is
 * moving the whole library, these recordings included.
 */
@Singleton
class RecordsPublisher @Inject constructor(
    private val prefs: PrefsV2,
    private val recordDao: RecordDao,
    private val fileDataSource: FileDataSource,
    private val mover: RecordsStorageMover,
    private val recordsChangeNotifier: RecordsChangeNotifier,
    private val recordsTrash: RecordsTrash,
    private val recordHolds: RecordHolds,
    private val startupJobGuard: StartupJobGuard,
    private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val mutex = Mutex()

    /**
     * Keeps the record [recordId] where it is until a matching [release]. For work that reads or
     * rewrites the file by its current path, such as finalizing a recording or decoding its
     * waveform: publishing or the storage migration would pull the file out from under it, or have
     * it write a stale path back into the database. Take it before reading the path; see
     * [RecordHolds].
     */
    fun hold(recordId: Long) = recordHolds.hold(recordId)

    /** Whether something is working on the record's file by its path, see [hold]. */
    fun isHeld(recordId: Long): Boolean = recordHolds.isHeld(recordId)

    /**
     * Ends a [hold], and publishes the record once no hold is left on it. A record that went to the
     * trash while it was held had its file left alone then, and gets it hidden now.
     */
    fun release(recordId: Long) {
        if (recordId < 0) return
        recordHolds.release(recordId)
        if (!recordHolds.isHeld(recordId)) {
            publishPendingAsync()
            hideTrashedFileAsync(recordId)
        }
    }

    private fun hideTrashedFileAsync(recordId: Long) {
        applicationScope.launch(ioDispatcher) {
            try {
                recordsTrash.hideIfTrashed(recordId)
            } catch (e: Exception) {
                Timber.e(e, "Hiding the file of trashed record %d failed", recordId)
            }
        }
    }

    /**
     * [publishPending] in the background; safe to call from anywhere, as often as needed.
     *
     * Home calls it on every resume, so a publish that crashes the app would do it again at every
     * start: it runs through [StartupJobGuard], and after two such crashes in one app version the
     * recordings stay in private storage, where they play, until the next version. The guard
     * syncs a note to disk before and after each run, so a call with nothing to publish, most of
     * them, stops before it.
     */
    fun publishPendingAsync() {
        if (prefs.storageLocation != StorageLocation.CustomFolder) return
        applicationScope.launch(ioDispatcher) {
            if (!isAnythingToPublish()) return@launch
            startupJobGuard.run(StartupJob.RECORDS_PUBLISH) {
                try {
                    publishPending()
                } catch (e: Exception) {
                    Timber.e(e, "Publishing recordings to the picked folder failed")
                }
            }
        }
    }

    /**
     * Whether [publishPending] may have a recording to move. False when that cannot be told: the
     * next call asks again.
     */
    private fun isAnythingToPublish(): Boolean = try {
        prefs.isRecordsStorageMigrated && recordDao.hasFileRecords()
    } catch (e: Exception) {
        Timber.e(e, "Checking for recordings to publish failed")
        false
    }

    /**
     * Moves every recording still kept as a file into the picked folder, skipping the one being
     * recorded, any [hold] and any record the storage migration left where it was for failing too
     * often (the mover checks all three; see [MoveFailureLedger]). Does nothing for other storage
     * locations, while the storage migration is pending, or while the folder is out of reach — the
     * recordings then stay in private storage and the next call picks them up.
     *
     * @return the number of recordings published.
     */
    suspend fun publishPending(): Int = mutex.withLock {
        if (prefs.storageLocation != StorageLocation.CustomFolder) return 0
        if (!prefs.isRecordsStorageMigrated) return 0
        val destination = fileDataSource.getRecordsDestination() as? RecordsDestination.DocumentTree
        if (destination == null) {
            Timber.w("Picked folder is out of reach, recordings stay in private storage for now")
            return 0
        }
        var published = 0
        var afterId = Long.MIN_VALUE
        walk@ while (true) {
            val page = recordDao.getFileRecordsPageAfterId(afterId, PAGE_SIZE)
            if (page.isEmpty()) break
            afterId = page.last().id
            for (record in page) {
                // The user may switch away mid-walk; the migration service takes over from there.
                if (prefs.storageLocation != StorageLocation.CustomFolder ||
                    prefs.customStorageFolderUri != destination.treeUri
                ) {
                    break@walk
                }
                // Only saves a call; the mover checks again where it counts, see [RecordHolds].
                if (recordHolds.isHeld(record.id)) continue
                when (mover.move(record, destination, inFlightRecordId = prefs.recordedRecordId)) {
                    RecordsStorageMover.Outcome.MOVED -> published++
                    RecordsStorageMover.Outcome.FAILED -> {
                        // Most likely the folder itself; the rest would fail the same way.
                        Timber.w("Could not publish record %d, retrying later", record.id)
                        break@walk
                    }
                    else -> Unit
                }
            }
            if (page.size < PAGE_SIZE) break
        }
        if (published > 0) {
            Timber.d("Published %d recordings to the picked folder", published)
            recordsChangeNotifier.notifyRecordsChanged()
        }
        published
    }
}
