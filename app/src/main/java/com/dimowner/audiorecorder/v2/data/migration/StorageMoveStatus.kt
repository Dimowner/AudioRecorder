package com.dimowner.audiorecorder.v2.data.migration

import android.os.Parcelable
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import kotlinx.parcelize.Parcelize
import javax.inject.Inject
import javax.inject.Singleton

/** Ids asked for at a time: SQLite takes at most 999 parameters in one query. */
private const val ID_QUERY_CHUNK = 500

/**
 * How the move of existing recordings into the storage location stands, as Settings shows it
 * under the location. The folder itself is fine in every case; what Settings says about the
 * folder is separate.
 */
sealed interface StorageMoveStatus : Parcelable {

    /** Nothing to report: everything moved, or the move is still under way. */
    @Parcelize
    data object Ok : StorageMoveStatus

    /**
     * [count] recordings could not be moved after several tries and stay where they were, see
     * [MoveFailureLedger]. They still play; "Try again" moves them if it can.
     */
    @Parcelize
    data class RecordsLeftBehind(val count: Int) : StorageMoveStatus
}

/** Reads [StorageMoveStatus], and starts it afresh for "Try again". */
@Singleton
class StorageMoveStatusSource @Inject constructor(
    private val ledger: MoveFailureLedger,
    private val recordDao: RecordDao,
    private val prefs: PrefsV2,
) {

    /** Reads the ledger and the database: IO. */
    fun current(): StorageMoveStatus {
        val key = moveDestinationKey(prefs.storageLocation, prefs.customStorageFolderUri)
        val parked = ledger.parkedRecordIds(key)
        if (parked.isEmpty()) return StorageMoveStatus.Ok
        // A record deleted since it was parked has nothing left to move. The ledger forgets it at
        // the end of the next run, but no run may come for a long time once the move is done.
        val count = parked.chunked(ID_QUERY_CHUNK).sumOf { recordDao.getExistingRecordIds(it).size }
        return if (count > 0) StorageMoveStatus.RecordsLeftBehind(count) else StorageMoveStatus.Ok
    }

    /**
     * Forgets every failure, so the records left where they were are tried again, and marks the
     * move as not done. IO. The caller then starts [RecordsStorageMigrationService], as for a
     * change of location: this is the user asking, not an automatic start.
     *
     * A run may be under way meanwhile, having counted the parked records before they were
     * forgotten. [PrefsV2.requestRecordsStorageMoveRetry] supersedes it, so it stops and starts
     * over rather than marking the move done. The ledger is cleared first: a run that starts
     * after the request must not find the parked records still in it.
     */
    fun retry() {
        ledger.clear()
        ledger.flush()
        prefs.requestRecordsStorageMoveRetry()
    }
}
