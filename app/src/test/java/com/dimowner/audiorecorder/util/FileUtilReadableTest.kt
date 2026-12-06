package com.dimowner.audiorecorder.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** [FileUtil.isFileReadable] decides whether the legacy app plays a record on Android 10+. */
class FileUtilReadableTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `an existing readable file is readable`() {
        val file = tempFolder.newFile("Record-1.m4a")

        assertTrue(FileUtil.isFileReadable(file.absolutePath))
    }

    @Test
    fun `a missing file is not readable`() {
        assertFalse(FileUtil.isFileReadable(File(tempFolder.root, "missing.m4a").absolutePath))
    }

    @Test
    fun `a null path is not readable`() {
        assertFalse(FileUtil.isFileReadable(null))
    }
}
