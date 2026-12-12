package com.dimowner.audiorecorder.v2.data.extensions

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [isReadAccessDenied] tells a file that is there but may not be opened (a recording in shared
 * storage the app no longer owns) from one that opens and one that is gone.
 */
class ReadAccessDeniedTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a file that opens is not denied`() {
        val file = folder.newFile("Record-16.m4a").apply { writeBytes(ByteArray(16)) }

        assertFalse(isReadAccessDenied(file))
    }

    @Test
    fun `a file that is gone is not denied`() {
        assertFalse(isReadAccessDenied(File(folder.root, "Record-16.m4a")))
    }

    @Test
    fun `a file the process may not read is denied`() {
        val file = folder.newFile("Record-16.m4a").apply { writeBytes(ByteArray(16)) }
        assumeFalse("root reads any file", System.getProperty("user.name") == "root")
        // Not every filesystem takes the change, and on one that does not there is nothing to test.
        assumeFalse(!file.setReadable(false, false) || file.canRead())
        try {
            assertTrue(isReadAccessDenied(file))
        } finally {
            file.setReadable(true, false)
        }
    }
}
