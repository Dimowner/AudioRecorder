package com.dimowner.audiorecorder.v2.startup

import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.TrashMaintenance
import com.dimowner.audiorecorder.v2.data.migration.FolderAccessMaintenance
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AppStartJobsTest {

    private val guard = FakeStartupJobGuard()
    private val processCrashRecord = mockk<ProcessCrashRecord>(relaxed = true)
    private val tagScratchCleaner = mockk<TagScratchCleaner>(relaxed = true)
    private val trashMaintenance = mockk<TrashMaintenance>(relaxed = true)
    private val folderAccessMaintenance = mockk<FolderAccessMaintenance>(relaxed = true)
    private val lostRecordsCheck = mockk<LostRecordsCheck>(relaxed = true)

    private val jobs = AppStartJobs(
        guard = guard,
        processCrashRecord = processCrashRecord,
        tagScratchCleaner = tagScratchCleaner,
        trashMaintenance = trashMaintenance,
        folderAccessMaintenance = folderAccessMaintenance,
        lostRecordsCheck = lostRecordsCheck,
        applicationScope = CoroutineScope(Dispatchers.Unconfined),
        ioDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun `runs every job through the guard, in order`() {
        jobs.startInBackground()

        assertEquals(
            listOf(
                StartupJob.TAG_SCRATCH_CLEANUP,
                StartupJob.TRASH_MAINTENANCE,
                StartupJob.FOLDER_ACCESS_MAINTENANCE,
                StartupJob.LOST_RECORDS_CHECK,
            ),
            guard.asked,
        )
        coVerifyOrder {
            processCrashRecord.trim()
            tagScratchCleaner.cleanUpSafely()
            trashMaintenance.runSafely()
            folderAccessMaintenance.runSafely()
            lostRecordsCheck.runSafely(any())
        }
    }

    @Test
    fun `a skipped job holds up none of the others`() = runBlocking {
        guard.disabled = setOf(StartupJob.TAG_SCRATCH_CLEANUP, StartupJob.TRASH_MAINTENANCE)

        jobs.run()

        verify(exactly = 1) { processCrashRecord.trim() }
        verify(exactly = 0) { tagScratchCleaner.cleanUpSafely() }
        coVerify(exactly = 0) { trashMaintenance.runSafely() }
        verify(exactly = 1) { folderAccessMaintenance.runSafely() }
        coVerify(exactly = 1) { lostRecordsCheck.runSafely(any()) }
    }
}
