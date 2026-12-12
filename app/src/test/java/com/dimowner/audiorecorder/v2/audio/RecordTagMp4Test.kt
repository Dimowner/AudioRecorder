package com.dimowner.audiorecorder.v2.audio

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

/**
 * Tags a real MediaMuxer M4A, `mediamuxer-aac.m4a`: `ftyp`, `moov`, a 2 KB `free` atom and `mdat`,
 * with the chunk offsets in `co64`.
 *
 * jaudiotagger moves `mdat` when a tag does not fit the free space, and does not update `co64` when
 * it does, which leaves the audio unreadable. The tests pin down that such a write is skipped,
 * with the file untouched, that every other write goes through, and that the audio never moves.
 */
class RecordTagMp4Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val original: ByteArray = javaClass.classLoader!!
        .getResourceAsStream("mediamuxer-aac.m4a")!!.use { it.readBytes() }

    private val hugeComment = "x".repeat(64 * 1024)

    private fun recording(bytes: ByteArray = original, name: String = "record.m4a"): File =
        File(tempFolder.newFolder(), name).apply { writeBytes(bytes) }

    /** Top-level atoms as type to position. */
    private fun atoms(bytes: ByteArray): Map<String, Int> {
        val found = linkedMapOf<String, Int>()
        val buffer = ByteBuffer.wrap(bytes)
        var position = 0
        while (position + 8 <= bytes.size) {
            val size = buffer.getInt(position).toLong() and 0xFFFFFFFFL
            val type = String(bytes, position + 4, 4, Charsets.ISO_8859_1)
            found.putIfAbsent(type, position)
            val length = if (size == 1L) buffer.getLong(position + 8) else size
            position += length.toInt()
        }
        return found
    }

    private fun mdatPosition(bytes: ByteArray) = atoms(bytes).getValue("mdat")

    /** Everything from the `mdat` atom on: the audio and where its offsets point. */
    private fun audioOf(bytes: ByteArray) = bytes.copyOfRange(mdatPosition(bytes), bytes.size)

    // ── a tag that fits ───────────────────────────────────────────────────────

    @Test
    fun `tags that fit the free space are written and the audio is not moved`() {
        val file = recording()
        // Two bytes a character, as the longest description a user can enter.
        val notes = "Привіт, світе! ".repeat(40).take(500)

        file.writeTags("Зустріч", "Jane Doe")
        file.writeCommentTag(notes)

        assertEquals("Jane Doe", file.readAuthorName())
        assertEquals(notes, file.readDescription())
        assertEquals("Зустріч", AudioFileIO.read(file).tag.getFirst(FieldKey.TITLE))
        val written = file.readBytes()
        assertEquals("mdat stays where the co64 offsets expect it", mdatPosition(original), mdatPosition(written))
        assertArrayEquals(audioOf(original), audioOf(written))
    }

    @Test
    fun `a write that fits still goes through after one that did not`() {
        val file = recording()
        file.writeCommentTag(hugeComment)

        file.writeCommentTag("Short notes")

        assertEquals("Short notes", file.readDescription())
        assertEquals("mdat stays where the co64 offsets expect it", mdatPosition(original), mdatPosition(file.readBytes()))
        assertArrayEquals(audioOf(original), audioOf(file.readBytes()))
    }

    // ── a tag that does not fit ───────────────────────────────────────────────

    @Test
    fun `a tag that outgrows the free space is skipped and the file is left as it was`() {
        val file = recording()

        file.writeCommentTag(hugeComment)

        assertArrayEquals(original, file.readBytes())
        assertEquals("", file.readDescription())
    }

    @Test
    fun `a skipped write leaves nothing behind in the folder or in scratch`() {
        val file = recording()
        val scratchDir = tempFolder.newFolder("scratch")

        file.writeCommentTag(hugeComment, scratchDir)
        file.writeTags("Meeting", "Jane Doe", scratchDir)

        assertEquals(listOf("record.m4a"), file.parentFile.list()!!.toList())
        assertEquals(0, scratchDir.list()!!.size)
    }

    @Test
    fun `replacing a comment by a slightly shorter one is skipped when it would move the audio`() {
        // Shrinking by up to eight bytes with no free atom after ilst makes jaudiotagger close the
        // gap by moving everything after moov up, which it does not do for co64.
        val file = recording()
        file.writeCommentTag("comment with twelve")
        val before = file.readBytes()

        file.writeCommentTag("comment with 8")

        assertEquals(mdatPosition(before), mdatPosition(file.readBytes()))
        assertArrayEquals(audioOf(before), audioOf(file.readBytes()))
    }

    @Test
    fun `an M4A that is not a valid MP4 is left alone`() {
        val file = recording(bytes = ByteArray(2048) { it.toByte() })

        file.writeCommentTag("Notes")

        assertArrayEquals(ByteArray(2048) { it.toByte() }, file.readBytes())
    }

    @Test
    fun `an atom declaring a 64-bit size past the end of the file is left alone`() {
        // Long.MAX_VALUE: position + size wraps around to a negative number.
        val corrupt = original + ByteBuffer.allocate(16)
            .putInt(1).put("junk".toByteArray(Charsets.ISO_8859_1)).putLong(Long.MAX_VALUE).array()
        val file = recording(corrupt)

        file.writeCommentTag("Notes")

        assertArrayEquals(corrupt, file.readBytes())
    }

    // ── layouts where jaudiotagger is safe ────────────────────────────────────

    @Test
    fun `a tag of any size is written when moov comes after mdat`() {
        val atoms = atoms(original)
        val ftyp = original.copyOfRange(atoms.getValue("ftyp"), atoms.getValue("moov"))
        val moov = original.copyOfRange(atoms.getValue("moov"), atoms.getValue("free"))
        val mdat = original.copyOfRange(atoms.getValue("mdat"), original.size)
        val file = recording(ftyp + mdat + moov)

        file.writeCommentTag(hugeComment)

        assertEquals(hugeComment, file.readDescription())
        assertArrayEquals("the audio did not move", mdat, file.readBytes().copyOfRange(ftyp.size, ftyp.size + mdat.size))
    }

    @Test
    fun `a tag of any size is written to a file with stco offsets, which jaudiotagger updates`() {
        val stco = String(original, Charsets.ISO_8859_1).replace("co64", "stco").toByteArray(Charsets.ISO_8859_1)
        val file = recording(stco)

        file.writeCommentTag(hugeComment)

        assertEquals(hugeComment, file.readDescription())
        assertNotEquals("the audio was shifted to make room", mdatPosition(stco), mdatPosition(file.readBytes()))
        assertTrue(file.length() > original.size)
    }
}
