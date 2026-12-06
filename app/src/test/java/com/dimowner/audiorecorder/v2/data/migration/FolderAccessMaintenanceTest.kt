package com.dimowner.audiorecorder.v2.data.migration

import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class FolderAccessMaintenanceTest {

    private val prefs = mockk<PrefsV2>()
    private val mover = mockk<RecordsStorageMover>()
    private val maintenance = FolderAccessMaintenance(prefs, mover)
    private val folderInUse = slot<() -> String?>()

    @Before
    fun setUp() {
        every { prefs.isDatabaseMigratedToRoom } returns true
        every { prefs.storageLocation } returns StorageLocation.Private
        every { prefs.customStorageFolderUri } returns null
        every { mover.releaseUnusedFolderAccess(capture(folderInUse)) } just runs
    }

    @Test
    fun `keeps the picked folder in use`() {
        every { prefs.storageLocation } returns StorageLocation.CustomFolder
        every { prefs.customStorageFolderUri } returns FOLDER

        maintenance.run()

        assertEquals(FOLDER, folderInUse.captured())
    }

    @Test
    fun `a picked folder no longer in use is not kept as the current one`() {
        // Switching away from a folder leaves its Uri in the prefs.
        every { prefs.customStorageFolderUri } returns FOLDER

        maintenance.run()

        assertEquals(null, folderInUse.captured())
    }

    @Test
    fun `the folder in use is read when the release asks, not when it is started`() {
        // The release may wait minutes for a copy, and the user may pick a folder meanwhile.
        maintenance.run()
        every { prefs.storageLocation } returns StorageLocation.CustomFolder
        every { prefs.customStorageFolderUri } returns FOLDER

        assertEquals(FOLDER, folderInUse.captured())
    }

    @Test
    fun `waits for the legacy database to be imported into Room`() {
        // Until then the folders of the records still to come would look unused.
        every { prefs.isDatabaseMigratedToRoom } returns false

        maintenance.run()

        verify(exactly = 0) { mover.releaseUnusedFolderAccess(any()) }
    }

    @Test
    fun `a failure does not reach app start`() {
        every { mover.releaseUnusedFolderAccess(any()) } throws IllegalStateException("boom")

        maintenance.runSafely()
    }

    private companion object {
        const val FOLDER = "content://com.android.externalstorage.documents/tree/primary%3AQA"
    }
}
