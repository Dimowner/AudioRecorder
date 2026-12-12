package com.dimowner.audiorecorder.v2.startup

import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.TrashMaintenance
import com.dimowner.audiorecorder.v2.data.migration.FolderAccessMaintenance
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The optional work `ARApplication` starts in the background at every app start, each job through
 * [StartupJobGuard], so that none can crash the app at every start.
 *
 * One after the other: a rescue copy goes back over its recording before the trash renames or
 * deletes any file, folder grants are given up once the trash has deleted what it held too long,
 * and the weekly look for lost recordings comes last, once every file is where it is going to be.
 * A job that is skipped does not hold up the next: each one is optional, and the order is only
 * about not working on the same files at once. The trash and the storage move leave a recording
 * whose rescue copy is still waiting alone themselves ([TagScratchCleaner.isRestorePending]).
 *
 * First of all the [ProcessCrashRecord] is trimmed: it is the guard's own bookkeeping, not a job,
 * and is trimmed at every start whether or not a job was left running.
 */
class AppStartJobs @Inject constructor(
    private val guard: StartupJobGuard,
    private val processCrashRecord: ProcessCrashRecord,
    private val tagScratchCleaner: TagScratchCleaner,
    private val trashMaintenance: TrashMaintenance,
    private val folderAccessMaintenance: FolderAccessMaintenance,
    private val lostRecordsCheck: LostRecordsCheck,
    private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /** [run] in the background. */
    fun startInBackground() {
        applicationScope.launch(ioDispatcher) { run() }
    }

    suspend fun run() {
        processCrashRecord.trim()
        guard.run(StartupJob.TAG_SCRATCH_CLEANUP) { tagScratchCleaner.cleanUpSafely() }
        guard.run(StartupJob.TRASH_MAINTENANCE) { trashMaintenance.runSafely() }
        guard.run(StartupJob.FOLDER_ACCESS_MAINTENANCE) { folderAccessMaintenance.runSafely() }
        guard.run(StartupJob.LOST_RECORDS_CHECK) { lostRecordsCheck.runSafely() }
    }
}
