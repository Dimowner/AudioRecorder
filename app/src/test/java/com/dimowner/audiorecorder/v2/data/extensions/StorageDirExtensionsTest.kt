package com.dimowner.audiorecorder.v2.data.extensions

import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.data.model.convertToStorageLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Covers the writability probe that decides whether shared storage can actually be used, and the
 * preference round-trip for [StorageLocation].
 */
class StorageDirExtensionsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `canCreateFilesIn accepts a writable directory and leaves nothing behind`() {
        val dir = tempFolder.newFolder("writable")

        assertTrue(canCreateFilesIn(dir))
        assertEquals(
            "the probe file must not survive the check",
            emptyList<String>(),
            dir.list()!!.toList(),
        )
    }

    @Test
    fun `canCreateFilesIn rejects a directory that does not exist`() {
        val missing = File(tempFolder.root, "never-created")

        assertFalse(canCreateFilesIn(missing))
    }

    @Test
    fun `canCreateFilesIn clears a probe left behind by an interrupted run`() {
        val dir = tempFolder.newFolder("stale")
        // An earlier probe that never got to delete itself would otherwise fail createNewFile().
        File(dir, ".probe.m4a").writeText("leftover")

        assertTrue(canCreateFilesIn(dir))
        assertFalse(File(dir, ".probe.m4a").exists())
    }

    @Test
    fun `canCreateFilesIn rejects a read-only directory`() {
        val dir = tempFolder.newFolder("read-only")
        if (!dir.setWritable(false)) return
        // Where the test user can write regardless of the permission bits — running as root in a
        // container, say — the probe is right and the fixture is the thing that cannot be built.
        val fixtureIsReadOnly = try {
            !File(dir, "probe-check").createNewFile()
        } catch (e: IOException) {
            true
        }
        if (!fixtureIsReadOnly) {
            dir.setWritable(true)
            return
        }

        assertFalse(canCreateFilesIn(dir))

        dir.setWritable(true)
    }

    @Test
    fun `storage location survives the preference round-trip`() {
        StorageLocation.entries.forEach { location ->
            assertEquals(location, location.value.convertToStorageLocation())
        }
    }

    @Test
    fun `an unknown stored value falls back rather than crashing`() {
        assertNull("saved_to_the_cloud".convertToStorageLocation())
    }

    @Test
    fun `only shared storage is durable`() {
        assertTrue(StorageLocation.PublicRecordings.isDurable)
        assertFalse(StorageLocation.Private.isDurable)
    }
}
