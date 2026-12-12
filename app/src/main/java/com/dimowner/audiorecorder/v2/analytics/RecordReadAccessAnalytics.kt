package com.dimowner.audiorecorder.v2.analytics

/**
 * What came of asking for the read permission that opens a recording the app no longer owns,
 * reported by [AnalyticsTracker.trackRecordReadPermissionAnswered]. Set against the
 * `playback_start_failed` events with [PlaybackStartFailureReason.READ_PERMISSION_NEEDED], it says
 * how many users the request brings back to their recordings.
 *
 * [label] is the value sent to the analytics backend: keep the labels stable, renaming one breaks
 * the history of its report in data already collected.
 */
enum class RecordReadPermissionOutcome(val label: String) {

    /** The user granted it, and the app plays the recording. */
    GRANTED("granted"),

    /** The system showed its dialog, and the user refused or closed it. */
    REFUSED("refused"),

    /**
     * Refused without the system showing its dialog, as it does once the user has refused for good;
     * the app offers its page in system settings instead. A user who closed the dialog without an
     * answer before, and closes it again, looks the same and is counted here too.
     */
    REFUSED_FOR_GOOD("refused_for_good"),
}
