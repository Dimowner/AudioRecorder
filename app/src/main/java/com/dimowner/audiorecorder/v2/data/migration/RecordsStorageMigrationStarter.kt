package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.app.AppRecorderImpl
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * HomeActivity's check whether recordings are waiting to be moved into the storage location the
 * user chose — on an updated install that is the answer to the storage location prompt, never a
 * silent move — and its start of [RecordsStorageMigrationService].
 *
 * Checked on every resume and after the user acts on Home, but started on its own only once per
 * process, see [RecordsStorageMigrationGate]. Checking the location is IO: for shared storage it
 * resolves the recordings folder, which writes a probe file, and for a picked folder it asks the
 * system for the app's grants. Done on the main thread on every resume, a slow SD card or provider
 * could keep Home from responding, so it runs on [ioDispatcher]; one check at a time, see [ioLock].
 */
@Singleton
class RecordsStorageMigrationStarter @Inject constructor(
    private val prefs: PrefsV2,
    private val fileDataSource: FileDataSource,
    private val recordDocuments: RecordDocuments,
    private val gate: RecordsStorageMigrationGate,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * Held for a whole check, so that two checks never probe or invalidate the recordings folder
     * at once, and each reads the gate as the one before left it. Cancelling a check does not stop
     * its IO: withContext returns only once its blocking body has, so a check that replaced a
     * cancelled one, or the check of an activity recreated meanwhile, waits here for it. Kept in
     * the singleton for the latter.
     */
    private val ioLock = Mutex()

    /** What the IO part of the check found about the location the move would go to. */
    private enum class Destination {
        /** Usable. */
        READY,

        /** Not usable right now; the move waits for it. */
        UNREACHABLE,

        /** Shared storage, usable again after recordings fell back to private storage. */
        BACK_FROM_FALLBACK,

        /** Not checked: nothing could start the move. */
        UNCHECKED,
    }

    /**
     * Starts the move if it is due. Called on the main thread; suspends while the location is
     * checked on [ioDispatcher], and starts the service back on the caller's thread.
     *
     * @param isExplicit the user asked for it, so the start bypasses [RecordsStorageMigrationGate]:
     * a location chosen in the storage prompt, a folder picked, the storage permission granted.
     * False on a resume. A request that cannot start now is kept for the next check.
     * @param canStart read right before the start: whether the activity is still at least started,
     * since Android 8+ refuses to start a service from the background.
     * @param start starts [RecordsStorageMigrationService], passing `isAutomatic` on to it.
     */
    suspend fun startIfDue(
        isExplicit: Boolean,
        canStart: () -> Boolean,
        start: (isAutomatic: Boolean) -> Unit,
    ) {
        // Before waiting for the lock: a request is kept even if this check is cancelled there.
        if (isExplicit) gate.requestExplicitStart()
        ioLock.withLock { startIfDueLocked(canStart, start) }
    }

    private suspend fun startIfDueLocked(
        canStart: () -> Boolean,
        start: (isAutomatic: Boolean) -> Unit,
    ) {
        if (prefs.isRecordsStorageMigrated) {
            gate.clearExplicitStartRequest()
            return
        }
        // A fresh install has nothing to move, so it is marked done rather than starting a service
        // that would find an empty library — the same shortcut the database migration takes.
        if (prefs.isFirstRun) {
            prefs.isRecordsStorageMigrated = true
            gate.clearExplicitStartRequest()
            return
        }
        if (!prefs.isStorageLocationChosen) {
            Timber.d("Storage location not chosen yet, postponing storage migration")
            return
        }
        // MainActivity, the launcher, starts the database migration in the background and hands
        // over to HomeActivity straight away. Checked again on every resume until that one is done.
        if (!prefs.isDatabaseMigratedToRoom) {
            Timber.d("Database migration to Room not finished yet, postponing storage migration")
            return
        }
        // The service would stop straight away: the move never takes a file V1 is still writing.
        // Checked here so that the process' automatic start is not spent on that.
        if (AppRecorderImpl.isRecordingInProgress()) {
            Timber.d("Legacy recording in progress, postponing storage migration")
            return
        }
        val isRequested = gate.isExplicitStartRequested()
        val isAutomaticAllowed = gate.isAutomaticStartAllowed()
        val location = prefs.storageLocation
        // Nothing can start the move now, short of shared storage working again, see check().
        if (!isRequested && !isAutomaticAllowed && location != StorageLocation.PublicRecordings) return
        val folderUri = prefs.customStorageFolderUri
        val destination = withContext(ioDispatcher) {
            check(location, folderUri, canStartWhenReady = isRequested || isAutomaticAllowed)
        }
        if (destination == Destination.UNREACHABLE || destination == Destination.UNCHECKED) return
        val isForReason = isRequested || destination == Destination.BACK_FROM_FALLBACK
        // A start for a reason that cannot be made now is already kept in the gate for the next
        // resume: a request since the top of this call, shared storage back from a fallback since
        // check() found it.
        if (!canStart()) return
        if (isForReason) {
            // Before the start, not when the service gets to it: a resume in between must not
            // take the automatic start as well, and a run that fails in milliseconds would be
            // over by the time that second start reached the service.
            gate.onRunStarted()
            start(false)
        } else if (gate.tryClaimAutomaticStart()) {
            start(true)
        }
    }

    /**
     * Whether the move can go to [location] now. IO: provider calls for a picked folder, a probe
     * file for shared storage.
     *
     * @param canStartWhenReady false when only shared storage working again after a fallback can
     * start the move; anything else is then not checked.
     */
    private fun check(
        location: StorageLocation,
        folderUri: String?,
        canStartWhenReady: Boolean,
    ): Destination = when (location) {
        // A picked folder the app lost access to — or whose SD card is out — would only have the
        // service flash its notification and stop again, and spend the process' automatic start:
        // the card put back in could not start the move. The grant alone does not tell, it is kept
        // while the card is out; the folder has to answer, as the service's destination requires.
        StorageLocation.CustomFolder -> if (folderUri != null && recordDocuments.isWritable(folderUri)) {
            Destination.READY
        } else {
            Timber.d("Picked folder is not reachable, postponing storage migration")
            Destination.UNREACHABLE
        }
        // Likewise shared storage that cannot be written right now (disk full, permission not
        // granted, folder deleted or replaced): recording falls back to private storage, and the
        // move waits for it to work. The fallback is cached, so it is tried again here, on every
        // resume while it lasts; never otherwise, since resolving writes a probe file. Working
        // again, it is a reason to start: recordings made meanwhile wait in private storage.
        StorageLocation.PublicRecordings -> {
            val wasFallback = fileDataSource.isUsingFallbackDirectory()
            if (wasFallback) fileDataSource.invalidateRecordingDir()
            when {
                !wasFallback && !canStartWhenReady -> Destination.UNCHECKED
                fileDataSource.getRecordsDestination() == null -> {
                    Timber.d("Shared storage is not usable right now, postponing storage migration")
                    Destination.UNREACHABLE
                }
                wasFallback -> {
                    // Kept in the gate here, before the caller gets the answer: resolving cached
                    // shared storage as working, so no later check can tell it was not. Should the
                    // caller be cancelled meanwhile (Home destroyed, a newer check), withContext
                    // drops the answer, and the move would wait for the next app start.
                    gate.requestExplicitStart()
                    Destination.BACK_FROM_FALLBACK
                }
                else -> Destination.READY
            }
        }
        StorageLocation.Private -> Destination.READY
    }
}
