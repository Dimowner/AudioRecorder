package com.dimowner.audiorecorder.v2.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** The least time between two checks of the whole library: a week. */
internal const val LOST_RECORDS_CHECK_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

/**
 * Looks for records whose file is gone across the whole library, for app start, and no more than
 * once a week.
 *
 * The Records screen only ever looks at the records it has loaded, which is the newest page, so a
 * recording deleted or moved from outside the app long ago went unnoticed for good. Looking at
 * every record on each visit to that screen would cost far more than it is worth, so the whole
 * library is walked here instead, rarely, and what it finds waits in [pendingLostRecordIds] for the
 * Records screen to offer the user the same dialog it uses for the loaded records.
 *
 * What is found is kept in memory only. If the app is killed before the user opens the Records
 * screen, the next look is a week away, which is what the rest of the library gets anyway.
 *
 * Runs after the work that settles where files are at app start (a rescue copy put back, the
 * trash hiding files), so a file in the middle of being moved is not mistaken for a lost one; the
 * storage migration moving records meanwhile is handled by [RecordsDataSource.getLostRecordIds].
 */
@Singleton
class LostRecordsCheck @Inject constructor(
    private val recordsDataSource: RecordsDataSource,
    private val prefs: PrefsV2,
) {

    @Volatile
    private var found: List<Long> = emptyList()

    /**
     * Ids of the records the last check found lost and the user has not been shown yet. Empty
     * when it found none, or once [clearPending] was called.
     */
    val pendingLostRecordIds: List<Long> get() = found

    /**
     * Records the user has dismissed in the lost-records dialog since the app started. Kept so the
     * dialog does not come back on every visit to the Records or Home screen for a file the user
     * already knows about, often one they deleted themselves in a file manager. Memory only: the
     * next app start offers them again, as the dialog is the only reminder they are still listed.
     */
    private val dismissed: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Forgets what the last check found: the user has been shown it. */
    fun clearPending() {
        found = emptyList()
    }

    @Volatile
    private var reviewing: List<Long> = emptyList()

    /**
     * Ids the user last chose to review on the lost-records screen. Handed over here rather than in
     * the navigation route: a lost SD card can mean hundreds of ids. Memory only, so empty after the
     * process was killed; the screen then walks the library itself.
     */
    val idsToReview: List<Long> get() = reviewing

    /**
     * The user has seen [ids] in the lost-records dialog: stop offering them until the next start.
     * Only these leave what the weekly check found: the Home screen's dialog shows just the active
     * record, and the others the check found must still be offered on the Records screen.
     */
    fun dismiss(ids: Collection<Long>) {
        dismissed.addAll(ids)
        found = found.filter { it !in dismissed }
    }

    /** The user chose to look at [ids] on the lost-records screen; they count as dismissed too. */
    fun review(ids: List<Long>) {
        reviewing = ids
        dismiss(ids)
    }

    /**
     * A fresher look found the files of [ids] where they belong: drop them from what the weekly
     * check found, so they are not offered on a later visit that does not load them. Not counted as
     * dismissed: should one go missing again, it is offered.
     */
    fun forget(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val present = ids.toHashSet()
        found = found.filter { it !in present }
    }

    /** Those of [ids] the user has not dismissed since the app started, in the same order. */
    fun notDismissed(ids: List<Long>): List<Long> = ids.filter { it !in dismissed }

    /** [checkIfDue], logging a failure instead of throwing it. Cancellation still propagates. */
    suspend fun runSafely(now: Long = System.currentTimeMillis()) {
        try {
            checkIfDue(now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Check for lost records failed")
        }
    }

    /**
     * Walks the library if the last walk was a week or more ago, or there was none.
     *
     * The time is stored when the walk is over, not when it starts, so one that is cut short is
     * tried again at the next start. A clock set back since the last walk counts as due: the stored
     * time would otherwise hold the next one off until the clock caught up.
     *
     * Not before the legacy database has been imported into Room: MainActivity starts that import
     * in the background after this has been scheduled, and a walk over an empty or half-filled
     * library would be stored as a whole one, leaving the rest unchecked for a week. Tried again at
     * the next start.
     *
     * @return whether a walk was made.
     */
    suspend fun checkIfDue(now: Long = System.currentTimeMillis()): Boolean {
        if (!prefs.isDatabaseMigratedToRoom) {
            Timber.d("Database migration to Room not finished yet, postponing the lost records check")
            return false
        }
        val last = prefs.lastLostRecordsCheckTime
        val isDue = last <= 0 || now < last || now - last >= LOST_RECORDS_CHECK_INTERVAL_MS
        if (!isDue) return false
        val lostIds = recordsDataSource.getLostRecordIds()
        // A walk that returned after it was cancelled is not stored as complete.
        currentCoroutineContext().ensureActive()
        prefs.lastLostRecordsCheckTime = now
        found = lostIds
        if (lostIds.isNotEmpty()) Timber.d("Found %d records whose file is gone", lostIds.size)
        return true
    }
}
