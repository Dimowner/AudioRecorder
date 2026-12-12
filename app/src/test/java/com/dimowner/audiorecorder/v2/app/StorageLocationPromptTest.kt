package com.dimowner.audiorecorder.v2.app

import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageLocationPromptTest {

    private fun updatedInstall(
        isStorageLocationChosen: Boolean = false,
        storageLocation: StorageLocation = StorageLocation.PublicRecordings,
        isRecordsStorageMigrated: Boolean = false,
        isSharedStoragePermissionRequested: Boolean = false,
    ): PrefsV2 = mockk {
        every { isFirstRun } returns false
        every { this@mockk.isStorageLocationChosen } returns isStorageLocationChosen
        every { this@mockk.storageLocation } returns storageLocation
        every { this@mockk.isRecordsStorageMigrated } returns isRecordsStorageMigrated
        every { this@mockk.isSharedStoragePermissionRequested } returns isSharedStoragePermissionRequested
    }

    @Test
    fun prompt_isDueOnUpdatedInstallUntilAnswered() {
        assertTrue(isStorageLocationPromptDue(updatedInstall(), isPostponed = false))
        assertFalse(isStorageLocationPromptDue(updatedInstall(isStorageLocationChosen = true), isPostponed = false))
    }

    @Test
    fun prompt_isNotDueOnFreshInstall() {
        val prefs = mockk<PrefsV2> {
            every { isFirstRun } returns true
            every { isStorageLocationChosen } returns false
        }

        assertFalse(isStorageLocationPromptDue(prefs, isPostponed = false))
    }

    @Test
    fun prompt_backPostponesItWithoutAnsweringIt() {
        val prefs = updatedInstall()

        // Closed by Back: not shown again in the same activity...
        assertFalse(isStorageLocationPromptDue(prefs, isPostponed = true))
        // ...and back the next time the app opens, since the location is still not chosen.
        assertTrue(isStorageLocationPromptDue(prefs, isPostponed = false))
    }

    @Test
    fun prompt_postponementHoldsOnlyInTheProcessItWasMadeIn() {
        val processStartedAt = 1_000L

        // A rotation: same process, the prompt stays closed.
        assertTrue(isStorageLocationPromptStillPostponed(processStartedAt, processStartedAt))
        // A task restored after the process was killed: the app is opened again.
        assertFalse(isStorageLocationPromptStillPostponed(processStartedAt, processStartedAt = 5_000L))
        // Never postponed.
        assertFalse(isStorageLocationPromptStillPostponed(null, processStartedAt))
    }

    @Test
    fun permission_isAskedWhileRecordingsFolderWaitsForIt() {
        assertTrue(isSharedStoragePermissionRequestDue(updatedInstall(), hasPermission = false))
    }

    @Test
    fun permission_isAskedOnlyOnce() {
        // Refused once: asking again would open every launch on the system dialog.
        val prefs = updatedInstall(isSharedStoragePermissionRequested = true)

        assertFalse(isSharedStoragePermissionRequestDue(prefs, hasPermission = false))
    }

    @Test
    fun permission_isNotAskedWhenNotNeeded() {
        assertFalse(isSharedStoragePermissionRequestDue(updatedInstall(), hasPermission = true))
        assertFalse(
            isSharedStoragePermissionRequestDue(
                updatedInstall(storageLocation = StorageLocation.Private),
                hasPermission = false,
            )
        )
        assertFalse(
            isSharedStoragePermissionRequestDue(
                updatedInstall(storageLocation = StorageLocation.CustomFolder),
                hasPermission = false,
            )
        )
        assertFalse(
            isSharedStoragePermissionRequestDue(
                updatedInstall(isRecordsStorageMigrated = true),
                hasPermission = false,
            )
        )
    }
}
