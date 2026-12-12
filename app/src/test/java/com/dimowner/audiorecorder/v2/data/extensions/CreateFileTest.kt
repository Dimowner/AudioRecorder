package com.dimowner.audiorecorder.v2.data.extensions

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * [createFile] names a file around the ones already there and leaves reporting a failure to its
 * caller: shared storage refusing a name is expected in the storage move, where the mover falls
 * back to the companion directory, and logging it here as well made two non-fatals of each refusal.
 */
class CreateFileTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val logged = mutableListOf<Int>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logged += priority
        }
    }

    @Before
    fun setUp() {
        Timber.plant(tree)
    }

    @After
    fun tearDown() {
        Timber.uproot(tree)
    }

    @Test
    fun `a taken name gets a numeric suffix before the extension`() {
        val dir = tempFolder.newFolder("dir")
        File(dir, "Record-1.m4a").writeText("x")
        File(dir, "Record-1-1.m4a").writeText("x")

        assertEquals("Record-1-2.m4a", createFile(dir, "Record-1.m4a").name)
    }

    @Test
    fun `a taken name without an extension gets the suffix at the end`() {
        val dir = tempFolder.newFolder("dir")
        File(dir, "Record-1").writeText("x")

        // Was "Record-1-1.Record-1": the whole name taken for its extension.
        assertEquals("Record-1-1", createFile(dir, "Record-1").name)
    }

    @Test
    fun `a V1 trash name keeps its last extension`() {
        val dir = tempFolder.newFolder("dir")
        File(dir, "Record-1.m4a.del").writeText("x")

        assertEquals("Record-1.m4a-1.del", createFile(dir, "Record-1.m4a.del").name)
    }

    @Test
    fun `a refused create is thrown to the caller without being logged`() {
        val dir = tempFolder.newFolder("dir")
        assertTrue(dir.setWritable(false))
        val refusal = try {
            createFile(dir, "Record-1.m4a")
            null
        } catch (e: IOException) {
            e
        } finally {
            dir.setWritable(true)
        }

        if (refusal == null) fail("expected the create to be refused")

        assertEquals(emptyList<Int>(), logged)
    }

    @Test
    fun `a file without an extension is renamed without one`() {
        val dir = tempFolder.newFolder("dir")
        val file = File(dir, "Record-1").apply { writeText("x") }

        // Was "Other.": a trailing dot, which shared storage refuses.
        assertEquals("Other", renameFileWithExtension(file, "Other")?.name)
        assertTrue(File(dir, "Other").isFile)
    }
}
