/*
 * Copyright 2026 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dimowner.audiorecorder.v2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Covers [tagThroughScratch], which tags a shared-storage recording by working on a private copy.
 *
 * Writing the copy back truncates the original before the first byte lands, so these tests are
 * about what is left behind when a step fails: the original must stay whole while the copy is
 * only being tagged, and the copy must outlive a failed write back, being then the only complete
 * version of the recording.
 */
class RecordTagScratchTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scratchDir: File
    private lateinit var recording: File

    @Before
    fun setUp() {
        scratchDir = tempFolder.newFolder("scratch")
        recording = File(tempFolder.newFolder("shared"), "Record-1.m4a").apply { writeText(ORIGINAL) }
    }

    /** A tag step that succeeds, standing in for jaudiotagger. */
    private fun tagSuccessfully(target: File): Boolean {
        target.writeText(TAGGED)
        return true
    }

    /** A write back that cuts the target short, then fails, as a part-way I/O error would. */
    private fun failMidway(@Suppress("UNUSED_PARAMETER") source: File, target: File) {
        target.writeText("")
        throw IOException("write failed")
    }

    private fun scratchFiles(): List<String> = scratchDir.list()!!.sorted()

    /** The `unrestored_*` copy, without the note kept beside it. */
    private fun keptCopy(): String = scratchFiles().single { !it.endsWith(ORIGIN_SUFFIX) }

    @Test
    fun `tags a copy and writes it back, leaving nothing in scratch`() {
        var seenWhileTagging: String? = null
        var taggedFile: File? = null

        recording.tagThroughScratch(scratchDir) { target ->
            taggedFile = target
            seenWhileTagging = recording.readText()
            tagSuccessfully(target)
        }

        assertEquals("the original is not touched while its copy is tagged", ORIGINAL, seenWhileTagging)
        assertEquals("the tag step works on a copy in scratch", scratchDir, taggedFile!!.parentFile)
        assertEquals(TAGGED, recording.readText())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `tags the file itself when there is no scratch dir`() {
        var taggedFile: File? = null

        recording.tagThroughScratch(null) { target ->
            taggedFile = target
            tagSuccessfully(target)
        }

        assertEquals(recording, taggedFile)
        assertEquals(TAGGED, recording.readText())
    }

    @Test
    fun `does not write back when tagging failed`() {
        val longAgo = 1_000_000_000_000L
        recording.setLastModified(longAgo)
        val modifiedBefore = recording.lastModified()
        var writes = 0

        recording.tagThroughScratch(scratchDir, overwrite = { _, _ -> writes++ }) { false }

        assertEquals("rewriting an untagged copy would only risk the original", 0, writes)
        assertEquals(ORIGINAL, recording.readText())
        assertEquals(modifiedBefore, recording.lastModified())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `leaves the original whole and cleans up when the copy into scratch fails`() {
        // A file where the directory should be: the copy cannot be created, on any platform.
        val notADirectory = tempFolder.newFile("scratch-file")
        var isTagged = false
        var writes = 0

        recording.tagThroughScratch(notADirectory, overwrite = { _, _ -> writes++ }) {
            isTagged = true
            true
        }

        assertFalse(isTagged)
        assertEquals(0, writes)
        assertEquals(ORIGINAL, recording.readText())
    }

    @Test
    fun `starts over from the copy when the first write back fails midway`() {
        var attempts = 0

        recording.tagThroughScratch(
            scratchDir,
            overwrite = { source, target ->
                attempts++
                if (attempts == 1) failMidway(source, target)
                source.copyTo(target, overwrite = true)
            },
            tag = ::tagSuccessfully,
        )

        assertEquals(2, attempts)
        assertEquals("the retry restores the recording, tags included", TAGGED, recording.readText())
        assertTrue(scratchFiles().isEmpty())
    }

    @Test
    fun `keeps the copy when the write back fails twice`() {
        var attempts = 0

        recording.tagThroughScratch(
            scratchDir,
            overwrite = { source, target ->
                attempts++
                failMidway(source, target)
            },
            tag = ::tagSuccessfully,
        )

        assertEquals(2, attempts)
        assertEquals("the original is the damaged one now", "", recording.readText())
        val kept = keptCopy()
        assertTrue("kept under a name the next tagging will not reuse: $kept", kept.startsWith("unrestored_"))
        assertTrue(kept.endsWith("_Record-1.m4a"))
        assertEquals("the kept copy is complete", TAGGED, File(scratchDir, kept).readText())
        assertEquals(
            "a note says what the failed write left of the original",
            RescueOrigin(recording.absolutePath, 0, recording.lastModified()),
            RescueOrigin.readBeside(File(scratchDir, kept)),
        )
    }

    @Test
    fun `keeps the copy when the write back fails with something other than an IOException`() {
        assertThrows(IllegalStateException::class.java) {
            recording.tagThroughScratch(
                scratchDir,
                overwrite = { _, target ->
                    target.writeText("")
                    throw IllegalStateException("provider went away")
                },
                tag = ::tagSuccessfully,
            )
        }

        val kept = keptCopy()
        assertTrue(kept.startsWith("unrestored_"))
        assertEquals(TAGGED, File(scratchDir, kept).readText())
    }

    private companion object {
        const val ORIGINAL = "original-audio"
        const val TAGGED = "original-audio+tags"
    }
}
