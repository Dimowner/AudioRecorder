package com.dimowner.audiorecorder.v2.audio

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Runs the real jaudiotagger — no mocks — to pin down what [writeTags] and [writeCommentTag] rely
 * on: that it edits MP3 and WAV recordings where they are, never creating a temporary sibling.
 *
 * That is why these formats need no copy through scratch, which for a multi-gigabyte recording would
 * cost two full passes and as much free space as the recording. A sibling would also be refused by
 * shared storage, so the first assertion in each test, that the directory holds nothing but the
 * recording while a scratch dir is on offer, is what keeps the in-place route valid there.
 */
class RecordTagInPlaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `wav is tagged in place and its audio is untouched`() {
        val dir = tempFolder.newFolder("shared")
        val scratchDir = tempFolder.newFolder("scratch")
        val pcm = Random(1).nextBytes(256 * 1024)
        val file = File(dir, "record.wav").apply { writeBytes(wavOf(pcm)) }

        file.writeTags("Meeting", "Jane Doe", scratchDir)
        file.writeCommentTag("Notes from the office", scratchDir)

        assertEquals("no sibling was made next to the recording", listOf("record.wav"), dir.list()!!.toList())
        assertEquals("nothing went through scratch", 0, scratchDir.list()!!.size)
        val tag = AudioFileIO.read(file).tag
        assertEquals("Meeting", tag.getFirst(FieldKey.TITLE))
        assertEquals("Jane Doe", tag.getFirst(FieldKey.ARTIST))
        assertEquals("Notes from the office", file.readDescription())
        assertArrayEquals("the audio chunk is as it was", pcm, file.readBytes().copyOfRange(WAV_HEADER_SIZE, WAV_HEADER_SIZE + pcm.size))
    }

    @Test
    fun `wav comment can be replaced and removed in place`() {
        val dir = tempFolder.newFolder("shared")
        val scratchDir = tempFolder.newFolder("scratch")
        val pcm = Random(2).nextBytes(64 * 1024)
        val file = File(dir, "record.wav").apply { writeBytes(wavOf(pcm)) }

        file.writeCommentTag("First", scratchDir)
        file.writeCommentTag("A much longer second description than the first one", scratchDir)
        assertEquals("A much longer second description than the first one", file.readDescription())

        file.writeCommentTag("", scratchDir)

        assertEquals("", file.readDescription())
        assertEquals(listOf("record.wav"), dir.list()!!.toList())
        assertEquals(0, scratchDir.list()!!.size)
        assertArrayEquals(pcm, file.readBytes().copyOfRange(WAV_HEADER_SIZE, WAV_HEADER_SIZE + pcm.size))
    }

    @Test
    fun `mp3 without tags is tagged in place and its frames are preserved`() {
        val dir = tempFolder.newFolder("shared")
        val scratchDir = tempFolder.newFolder("scratch")
        // Larger than jaudiotagger's write chunk, so shifting the audio to make room for the new
        // tag takes more than one chunk.
        val frames = mp3Frames(count = 8_000)
        val file = File(dir, "record.mp3").apply { writeBytes(frames) }

        file.writeTags("Meeting", "Jane Doe", scratchDir)
        file.writeCommentTag("Notes from the office", scratchDir)

        assertEquals("no sibling was made next to the recording", listOf("record.mp3"), dir.list()!!.toList())
        assertEquals("nothing went through scratch", 0, scratchDir.list()!!.size)
        val tag = AudioFileIO.read(file).tag
        assertEquals("Meeting", tag.getFirst(FieldKey.TITLE))
        assertEquals("Jane Doe", tag.getFirst(FieldKey.ARTIST))
        assertEquals("Notes from the office", file.readDescription())
        val written = file.readBytes()
        val framesEnd = written.size - id3v1Size(written)
        assertArrayEquals(
            "the audio frames follow the tag unchanged",
            frames,
            written.copyOfRange(framesEnd - frames.size, framesEnd),
        )
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** A PCM 16-bit mono 8 kHz WAV: the canonical 44-byte header followed by [pcm]. */
    private fun wavOf(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        header.putInt(8000).putInt(8000 * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(pcm.size)
        return header.array() + pcm
    }

    /** [count] identical MPEG-1 Layer III frames, 128 kbps at 44.1 kHz, which are 417 bytes each. */
    private fun mp3Frames(count: Int): ByteArray {
        val out = ByteArrayOutputStream(count * MP3_FRAME_SIZE)
        val frame = ByteArray(MP3_FRAME_SIZE)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0x90.toByte()
        frame[3] = 0x00
        repeat(count) { out.write(frame) }
        return out.toByteArray()
    }

    /** jaudiotagger may also append a 128 byte ID3v1 tag; skip it when comparing the frames. */
    private fun id3v1Size(bytes: ByteArray): Int {
        val start = bytes.size - ID3V1_SIZE
        val isV1 = start >= 0 && bytes[start] == 'T'.code.toByte() &&
            bytes[start + 1] == 'A'.code.toByte() && bytes[start + 2] == 'G'.code.toByte()
        return if (isV1) ID3V1_SIZE else 0
    }

    private companion object {
        const val WAV_HEADER_SIZE = 44
        const val MP3_FRAME_SIZE = 417
        const val ID3V1_SIZE = 128
    }
}
