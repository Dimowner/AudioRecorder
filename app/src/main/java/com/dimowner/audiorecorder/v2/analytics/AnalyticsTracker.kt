/*
 * Copyright 2026 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dimowner.audiorecorder.v2.analytics

/**
 * Analytics abstraction for tracking key product events.
 *
 * Implementations should be thread-safe; call sites may invoke these methods
 * from background threads (e.g. [DatabaseMigrationService]).
 *
 * The default wiring provides a [NoOpAnalyticsTracker] so nothing is sent until
 * a real SDK is plugged in. To integrate an analytics provider:
 *  1. Create a class implementing this interface (e.g. `FirebaseAnalyticsTracker`).
 *  2. Replace the [NoOpAnalyticsTracker] binding in [AnalyticsModule] with the new class.
 */
interface AnalyticsTracker {

    // ── Database migration ───────────────────────────────────────────────────

    /**
     * Fired when the background migration service kicks off the SQLite → Room
     * data transfer. Useful for measuring how many users were in a "needs
     * migration" state versus fresh installs.
     */
    fun trackDbMigrationStarted()

    /**
     * Fired after every record (regular + trash) has been written to Room and
     * the migration-complete preference flag has been set.
     *
     * @param migratedRecordCount Total number of records (including trash items)
     *                            that were written to Room in this run.
     * @param durationMs          Wall-clock time the migration took, in milliseconds.
     */
    fun trackDbMigrationSuccess(migratedRecordCount: Int, durationMs: Long)

    /**
     * Fired when an unrecoverable exception interrupts the migration.
     * The service retries at most once per week (controlled by
     * [Prefs.getLastMigrationToRoomFailedTime]).
     *
     * @param error The exception that caused the failure.
     */
    fun trackDbMigrationFailed(error: Throwable)

    // ── Records storage migration ────────────────────────────────────────────

    /**
     * Fired when the background service starts moving existing recordings to the directory the
     * storage-location preference names — either the one-off move to shared storage after the
     * update, or a later move because the user changed the setting.
     *
     * @param target       Value of the destination [com.dimowner.audiorecorder.v2.data.model.StorageLocation].
     * @param recordCount  Size of the library the run walks, trash included. Records already at the
     *                     destination are part of it: the library is read a page at a time, so how
     *                     many actually need moving is only known once the run is over.
     */
    fun trackStorageMigrationStarted(target: String, recordCount: Int)

    /**
     * Fired once every record has been moved and the migration-complete preference flag is set.
     *
     * @param movedRecordCount   Records whose file was moved and whose path was rewritten.
     * @param skippedRecordCount Records left alone — already at the destination, or their file is
     *                           missing from disk.
     * @param durationMs         Wall-clock time the migration took, in milliseconds.
     */
    fun trackStorageMigrationSuccess(
        movedRecordCount: Int,
        skippedRecordCount: Int,
        durationMs: Long,
    )

    /**
     * Fired when the migration could not finish, or finished with records left where they were
     * because their move kept failing ([parkedCount]). Records already moved keep their new paths,
     * so a later run resumes rather than starting over.
     *
     * @param error            What stopped the run.
     * @param movedRecordCount Records successfully moved before the failure.
     * @param failedStageTop   The stage most of this run's failed moves stopped at (a
     *                         [com.dimowner.audiorecorder.v2.data.migration.MoveStage] label), or
     *                         [ANALYTICS_VALUE_NONE] when no move failed.
     * @param parkedCount      Records left where they are after the run, see
     *                         [trackStorageMoveRecordParked].
     */
    fun trackStorageMigrationFailed(
        error: Throwable,
        movedRecordCount: Int,
        failedStageTop: String = ANALYTICS_VALUE_NONE,
        parkedCount: Int = 0,
    )

    /**
     * Fired when the move of one record failed, once per record, stage and app version. The run
     * retries it, and leaves it where it is once it has failed in a few runs, see
     * [trackStorageMoveRecordParked]. Names the stage and the file type, never the file.
     *
     * @param stage       Where the move stopped, a
     *                    [com.dimowner.audiorecorder.v2.data.migration.MoveStage] label.
     * @param error       Exception class plus errno or message, without file names or paths; a
     *                    short description when nothing was thrown.
     * @param extension   Extension of the source file, lowercase: `none` when it has none, `del`
     *                    for a legacy trash file, `other` when it does not look like one.
     * @param destination Where the copy was going: `audio_dir`, `non_audio_dir` or `document_tree`.
     * @param attempt     Failed runs counted for the record, this one included. 0 for a failure
     *                    that does not count, such as a source folder out of reach.
     */
    fun trackStorageMoveRecordFailed(
        stage: String,
        error: String,
        extension: String,
        destination: String,
        attempt: Int,
    )

    /**
     * Fired when a record is left where it is for good, until the app is updated, the storage
     * location changes or the user taps "Try again" in Settings. It still plays from there.
     *
     * @param reason    `repeated_failure`: its move failed in several runs; `crash`: the app
     *                  crashed while moving it.
     * @param stage     The stage it last failed at.
     * @param extension Extension of the source file, as for [trackStorageMoveRecordFailed].
     */
    fun trackStorageMoveRecordParked(reason: String, stage: String, extension: String)

    // ── App start jobs ───────────────────────────────────────────────────────

    /**
     * Fired when an optional job the app runs on its own at start is skipped because it was
     * running when the app crashed at [strikes] starts of this app version, see
     * [com.dimowner.audiorecorder.v2.startup.StartupJobGuard]. Once per job per app version; the
     * job runs again after the next update.
     *
     * @param job        [com.dimowner.audiorecorder.v2.startup.StartupJob.id], e.g. "trash_maintenance".
     * @param exitReason How the last of those crashes ended the app:
     *                   [com.dimowner.audiorecorder.v2.startup.ProcessExit.label], e.g. "crash",
     *                   "native_crash", "anr".
     * @param strikes    Crashes the job was running at.
     */
    fun trackStartupJobDisabled(job: String, exitReason: String, strikes: Int)

    // ── App version switching ────────────────────────────────────────────────

    /**
     * Fired when the user deliberately switches from the legacy V1 app to V2
     * via the V1 settings screen ("Try New App" button).
     */
    fun trackSwitchToAppV2()

    /**
     * Fired when a V2 user switches back to the legacy V1 app via the V2
     * settings screen ("Switch to Legacy App" toggle).
     */
    fun trackSwitchToLegacyApp()

    // ── Broken record recovery ───────────────────────────────────────────────

    /**
     * Fired when one or more broken records are found at startup (i.e. recordings
     * that were interrupted by a crash or reboot before the recorder was properly stopped).
     *
     * @param format Audio format of the broken record shown to the user (e.g. "m4a", "wav", "3gp").
     * @param count  Total number of broken records found in this scan.
     */
    fun trackBrokenRecordDetected(format: String, count: Int)

    /**
     * Fired when a broken record is successfully repaired.
     *
     * @param format Audio format of the restored file.
     */
    fun trackBrokenRecordRestoreSuccess(format: String)

    /**
     * Fired when an attempt to repair a broken record fails.
     *
     * @param format Audio format of the file that could not be restored.
     */
    fun trackBrokenRecordRestoreFailed(format: String)

    // ── Lost records ─────────────────────────────────────────────────────────

    /**
     * Fired when records are found in the database whose audio files no longer
     * exist on disk (e.g. deleted externally, storage permission changed, SD card removed).
     *
     * @param count Number of lost records discovered in this scan.
     */
    fun trackLostRecordsDetected(count: Int)

    // ── Recording / playback start failures ──────────────────────────────────

    /**
     * Fired when a recording could not be started: the recorder failed to initialise, the output
     * file could not be created, or there was not enough free space left. It is *not* fired for
     * errors raised after the recording has begun.
     *
     * @param failure The reason plus the recording settings and the exception behind the failure.
     */
    fun trackRecordingStartFailed(failure: RecordingStartFailure)

    /**
     * Fired when a playback could not be started: the record file is gone, empty or unreadable,
     * or the player rejected it. It is *not* fired for errors raised mid-playback.
     *
     * @param failure The reason plus the details of the source and the exception behind the failure.
     */
    fun trackPlaybackStartFailed(failure: PlaybackStartFailure)

    /**
     * Fired when the user answered the request for the read permission that opens a recording the
     * app no longer owns, which follows a [trackPlaybackStartFailed] with
     * [PlaybackStartFailureReason.READ_PERMISSION_NEEDED]. Not fired when the user closed the app's
     * own dialog without asking ("Not now").
     *
     * @param outcome What came of the request.
     * @param format  Extension of the recording, as [PlaybackStartFailure.format].
     */
    fun trackRecordReadPermissionAnswered(outcome: RecordReadPermissionOutcome, format: String)

}
