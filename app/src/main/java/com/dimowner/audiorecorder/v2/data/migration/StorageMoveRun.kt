package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.analytics.ANALYTICS_VALUE_NONE
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.Outcome
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import timber.log.Timber
import java.util.EnumMap
import java.util.UUID

/**
 * The bookkeeping of one run of [RecordsStorageMigrationService]: what became of each record,
 * which failures count against it in [MoveFailureLedger], what analytics hear of them, and what
 * the user is told at the end.
 *
 * A run is one walk of the library towards one location. Starting one forgets the failures made
 * towards another location, see [MoveFailureLedger.beginRun].
 *
 * @param destinationKey the location the run moves to, see [moveDestinationKey].
 */
class StorageMoveRun(
    private val ledger: MoveFailureLedger,
    private val analytics: AnalyticsTracker,
    destinationKey: String,
    private val runId: String = UUID.randomUUID().toString(),
) {

    /** What to tell the user once the run is over, if anything. */
    enum class Notice {
        /** Some records wait for free space, as on every such run. */
        NO_SPACE,

        /** The run left records where they are for good: they failed in too many runs. */
        LEFT_BEHIND,

        /** A record failed for the first time; later runs try it again. */
        WILL_RETRY,
    }

    /**
     * How the run went.
     *
     * @property failed records whose move failed and that later runs try again.
     * @property parked records left where they are: parked before the run, or by it.
     * @property failedStageTop the stage most failed moves stopped at, or
     * [ANALYTICS_VALUE_NONE].
     */
    class Summary(
        val moved: Int,
        val skipped: Int,
        val deferred: Int,
        val noSpace: Int,
        val failed: Int,
        val parked: Int,
        val failedStageTop: String,
        val notice: Notice?,
    ) {
        /**
         * Nothing is left that a later run could move: the move counts as done, see
         * [com.dimowner.audiorecorder.v2.data.PrefsV2.isRecordsStorageMigrated]. Parked
         * records do not keep it from being done; that is what parking them is for.
         */
        val isDone: Boolean get() = deferred == 0 && failed == 0 && noSpace == 0
    }

    private val outcomes = EnumMap<Outcome, Int>(Outcome::class.java)
    private val failedStages = EnumMap<MoveStage, Int>(MoveStage::class.java)

    /** Records not moved by this run, for [MoveFailureLedger.retainOnly]. */
    private val leftoverIds = HashSet<Long>()
    private var parked = 0
    private var newlyParked = 0
    private var newlyFailed = 0

    init {
        ledger.beginRun(destinationKey)
    }

    /** A page of the walk has been read; its parked records stay where they are. */
    fun onPage(page: RecordsStorageMover.Page) {
        parked += page.parkedIds.size
        leftoverIds += page.parkedIds
    }

    /** [record] was moved, or not, as [result] says. */
    fun onResult(record: RecordEntity, result: RecordsStorageMover.MoveResult) {
        outcomes.merge(result.outcome, 1, Int::plus)
        when (result.outcome) {
            Outcome.MOVED, Outcome.SKIPPED -> ledger.forget(record.id)
            // Waiting for a later run: no fault of the record, so nothing counts against it.
            Outcome.DEFERRED, Outcome.NO_SPACE -> leftoverIds += record.id
            Outcome.PARKED -> {
                parked++
                leftoverIds += record.id
            }
            Outcome.FAILED -> onFailed(record, result.failure)
        }
    }

    private fun onFailed(record: RecordEntity, failure: MoveFailure?) {
        leftoverIds += record.id
        if (failure == null) return
        failedStages.merge(failure.stage, 1, Int::plus)
        val recorded = ledger.recordFailure(record.id, failure.stage, failure.errorText, runId)
        if (recorded.isFirst) newlyFailed++
        if (recorded.isReportDue) {
            analytics.trackStorageMoveRecordFailed(
                stage = failure.stage.label,
                error = failure.errorText,
                extension = failure.extension,
                destination = failure.target.label,
                // The ledger keeps the count the record had; a failure that does not count is no attempt.
                attempt = if (failure.stage.counts) recorded.attempt else 0,
            )
        }
        if (recorded.isNewlyParked) {
            Timber.w(
                "Record %d failed to move in %d runs, last at %s, leaving it where it is",
                record.id, recorded.attempt, failure.stage.label,
            )
            newlyParked++
            parked++
            analytics.trackStorageMoveRecordParked(
                reason = ParkReason.REPEATED_FAILURE.label,
                stage = failure.stage.label,
                extension = failure.extension,
            )
        }
    }

    /** Writes what the run counted so far, so a run cut short keeps it. */
    fun flush() = ledger.flush()

    /**
     * Ends the run.
     *
     * @param isWalkComplete whether the run walked the whole library. Only then does it know that
     * a record it did not see left over has nothing left to move (it was moved or deleted
     * meanwhile), and the ledger forgets it.
     */
    fun finish(isWalkComplete: Boolean): Summary {
        if (isWalkComplete) ledger.retainOnly(leftoverIds)
        ledger.flush()
        val noSpace = outcomes[Outcome.NO_SPACE] ?: 0
        return Summary(
            moved = outcomes[Outcome.MOVED] ?: 0,
            skipped = outcomes[Outcome.SKIPPED] ?: 0,
            deferred = outcomes[Outcome.DEFERRED] ?: 0,
            noSpace = noSpace,
            failed = (outcomes[Outcome.FAILED] ?: 0) - newlyParked,
            parked = parked,
            failedStageTop = failedStages.maxByOrNull { it.value }?.key?.label ?: ANALYTICS_VALUE_NONE,
            notice = when {
                noSpace > 0 -> Notice.NO_SPACE
                newlyParked > 0 -> Notice.LEFT_BEHIND
                newlyFailed > 0 -> Notice.WILL_RETRY
                else -> null
            },
        )
    }
}
