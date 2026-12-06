package com.dimowner.audiorecorder.v2.data.migration

import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decides whether the storage move may start on its own, for the life of the process.
 *
 * HomeActivity checks on every resume whether recordings are still waiting to be moved. Before
 * this gate it started [RecordsStorageMigrationService] on each of those resumes, so a record that
 * always fails restarted the service, its notification and its "could not be moved" toast every
 * time the user came back to Home. Now the move starts on its own once per process
 * ([tryClaimAutomaticStart]), and not at all once any run has started in it ([onRunStarted]):
 * what that run left behind waits for the next app start.
 *
 * Starts for a reason bypass the gate: the user choosing a location (the storage prompt,
 * Settings), the storage permission granted, a folder picked, shared storage working again after
 * a fallback, and Settings' "Try again". They call [RecordsStorageMigrationService.startService],
 * whose default is such a start, or, from HomeActivity, [requestExplicitStart] through
 * [RecordsStorageMigrationStarter].
 */
@Singleton
class RecordsStorageMigrationGate @Inject constructor() {

    private val isRunStarted = AtomicBoolean(false)
    private val isExplicitStartRequested = AtomicBoolean(false)

    /**
     * Whether HomeActivity may start the move without a reason: no run has started in this process
     * yet. The one place to add anything else that holds automatic moves back.
     */
    fun isAutomaticStartAllowed(): Boolean = !isRunStarted.get()

    /**
     * Takes this process' automatic start. True at most once per process, and only while
     * [isAutomaticStartAllowed]; the caller starts the service only when it gets true.
     */
    fun tryClaimAutomaticStart(): Boolean =
        isAutomaticStartAllowed() && isRunStarted.compareAndSet(false, true)

    /**
     * A run started, for whatever reason: called by the service as each run begins, and by
     * HomeActivity as it starts one for a reason. No automatic start follows in this process, and
     * a pending [requestExplicitStart] is settled: the run reads the location as it is now.
     */
    fun onRunStarted() {
        isRunStarted.set(true)
        isExplicitStartRequested.set(false)
    }

    /**
     * HomeActivity was asked to start the move for a reason, which bypasses the gate. Kept until a
     * run starts or the move turns out to be done, so a request is not lost when the move cannot
     * start straight away: the activity went to the background during the check, or the folder
     * cannot be reached yet. The next check, at the latest on the next resume, honours it.
     */
    fun requestExplicitStart() {
        isExplicitStartRequested.set(true)
    }

    /** Whether a [requestExplicitStart] is still waiting for a run. */
    fun isExplicitStartRequested(): Boolean = isExplicitStartRequested.get()

    /** Drops a pending [requestExplicitStart]: the move is done, there is nothing to start. */
    fun clearExplicitStartRequest() {
        isExplicitStartRequested.set(false)
    }
}
