package com.dimowner.audiorecorder.v2.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dimowner.audiorecorder.AppConstantsV2.RECORD_DESCRIPTION_MAX_LENGTH
import com.dimowner.audiorecorder.v2.data.extensions.createFile
import com.dimowner.audiorecorder.v2.data.extensions.getPublicRecordsStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.getScratchDir
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.sin
import kotlin.random.Random

/**
 * Tags recordings in the app's public recordings directory as the app itself, with a scratch dir
 * on offer, which is what happens to every recording in shared storage.
 *
 * These recordings are tagged where they are rather than through a copy in scratch. What a JVM test
 * cannot show, and this one does, is that shared storage allows it: the app opens a file it owns
 * for read and write through FUSE, jaudiotagger makes no sibling that MediaProvider would refuse,
 * and the audio comes out of a tag edit — including one that has to shift it — unchanged.
 *
 * An M4A is the exception to "edits in place": MediaMuxer writes `co64` chunk offsets, which
 * jaudiotagger does not update when a tag outgrows the free atom after `moov` and it shifts the
 * audio. [Mp4TagGuard] skips such a write, and the last M4A test here shows it on a real device.
 */
@RunWith(AndroidJUnit4::class)
class SharedStorageTaggingInstrumentedTest {

    private lateinit var sharedDir: File
    private lateinit var scratchDir: File
    private val created = mutableListOf<File>()

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("shared storage is not writable", hasSharedStorageWritePermission(context))
        val publicDir = getPublicRecordsStorageDir()
        assumeTrue("no public recordings directory", publicDir != null)
        sharedDir = publicDir!!
        scratchDir = requireNotNull(getScratchDir(context)) { "no scratch dir" }
    }

    @After
    fun tearDown() {
        created.forEach { it.delete() }
    }

    @Test
    fun m4aIsTaggedInPlaceAndKeepsItsAudio() {
        val file = newRecording("m4a").also { encodeAac(it, seconds = 4) }
        val audioBefore = sampleDigest(file)
        val before = snapshot()

        file.writeTags("Meeting", "Jane Doe", scratchDir)
        file.writeCommentTag("Notes from the office", scratchDir)

        assertEquals("no sibling, no copy in scratch", before, snapshot())
        assertEquals("Jane Doe", file.readAuthorName())
        assertEquals("Notes from the office", file.readDescription())
        assertEquals("the AAC samples are as they were", audioBefore, sampleDigest(file))
    }

    @Test
    fun m4aStaysIntactWithTheLongestDescription() {
        val file = newRecording("m4a").also { encodeAac(it, seconds = 4) }
        val audioBefore = sampleDigest(file)
        val before = snapshot()
        // Two bytes a character in the tag, which has to fit the free atom MediaMuxer leaves after
        // the moov atom.
        val longestNotes = "Привіт, світе! ".repeat(RECORD_DESCRIPTION_MAX_LENGTH).take(RECORD_DESCRIPTION_MAX_LENGTH)

        file.writeTags("Зустріч", "Jane Doe", scratchDir)
        file.writeCommentTag(longestNotes, scratchDir)

        assertEquals("no sibling, no copy in scratch", before, snapshot())
        assertEquals(longestNotes, file.readDescription())
        assertEquals("the AAC samples are as they were", audioBefore, sampleDigest(file))
    }

    @Test
    fun m4aTagThatDoesNotFitIsSkippedAndTheFileIsUntouched() {
        val file = newRecording("m4a").also { encodeAac(it, seconds = 4) }
        val bytesBefore = file.readBytes()
        val audioBefore = sampleDigest(file)
        val before = snapshot()

        file.writeCommentTag("x".repeat(64 * 1024), scratchDir)

        assertEquals("no sibling, no copy in scratch", before, snapshot())
        assertTrue("the file is as it was", bytesBefore.contentEquals(file.readBytes()))
        assertEquals("", file.readDescription())
        assertEquals("the AAC samples are as they were", audioBefore, sampleDigest(file))
    }

    @Test
    fun mp3IsTaggedInPlaceAndItsFramesAreShiftedIntact() {
        val frames = mp3Frames(count = 5_000)
        val file = newRecording("mp3").also { it.writeBytes(frames) }
        val before = snapshot()

        file.writeTags("Meeting", "Jane Doe", scratchDir)
        file.writeCommentTag("Notes from the office", scratchDir)

        assertEquals("no sibling, no copy in scratch", before, snapshot())
        assertEquals("Jane Doe", file.readAuthorName())
        assertEquals("Notes from the office", file.readDescription())
        val written = file.readBytes()
        val framesEnd = written.size - if (hasId3v1(written)) 128 else 0
        assertTrue(frames.contentEquals(written.copyOfRange(framesEnd - frames.size, framesEnd)))
    }

    @Test
    fun largeWavIsTaggedInMillisecondsWithoutAnyCopy() {
        val pcmSize = 256 * 1024 * 1024
        assumeTrue("not enough free space", sharedDir.usableSpace > 2L * pcmSize)
        val file = newRecording("wav")
        RandomAccessFile(file, "rw").use { raf ->
            raf.write(wavHeader(pcmSize))
            val chunk = Random(5).nextBytes(1024 * 1024)
            repeat(pcmSize / chunk.size) { raf.write(chunk) }
        }
        val audioBefore = crc(file, WAV_HEADER_SIZE.toLong(), pcmSize.toLong())
        val before = snapshot()

        val startedAt = System.nanoTime()
        file.writeTags("Meeting", "Jane Doe", scratchDir)
        file.writeCommentTag("Notes from the office", scratchDir)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        Log.i(TAG, "tagged a ${pcmSize / (1024 * 1024)} MiB wav in place in $elapsedMs ms")

        assertEquals("no sibling, no copy in scratch", before, snapshot())
        assertEquals("Notes from the office", file.readDescription())
        assertEquals("the PCM is as it was", audioBefore, crc(file, WAV_HEADER_SIZE.toLong(), pcmSize.toLong()))
        // Copying 256 MiB through scratch takes seconds even on fast storage.
        assertTrue("took $elapsedMs ms", elapsedMs < 2_000)
    }



    // ── helpers ───────────────────────────────────────────────────────────────

    /** An empty recording of this test's own in the public directory, removed in [tearDown]. */
    private fun newRecording(extension: String): File =
        createFile(sharedDir, "tagging-test-${UUID.randomUUID()}.$extension").also { created += it }

    /** Everything that exists in the recordings directory and in scratch, to spot a stray file. */
    private fun snapshot(): Pair<Set<String>, Set<String>> =
        (sharedDir.list()?.toSet() ?: emptySet()) to (scratchDir.list()?.toSet() ?: emptySet())

    private fun crc(file: File, offset: Long, length: Long): Long {
        val crc = CRC32()
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buffer = ByteArray(1024 * 1024)
            var remaining = length
            while (remaining > 0) {
                val count = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                check(count > 0) { "file ended early" }
                crc.update(buffer, 0, count)
                remaining -= count
            }
        }
        return crc.value
    }

    private fun wavHeader(pcmSize: Int): ByteArray {
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcmSize).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        header.putInt(8000).putInt(8000 * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(pcmSize)
        return header.array()
    }

    /** [count] identical MPEG-1 Layer III frames, 128 kbps at 44.1 kHz, which are 417 bytes each. */
    private fun mp3Frames(count: Int): ByteArray {
        val frame = ByteArray(417)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0x90.toByte()
        return ByteArray(count * frame.size).also { out ->
            repeat(count) { frame.copyInto(out, it * frame.size) }
        }
    }

    private fun hasId3v1(bytes: ByteArray): Boolean {
        val start = bytes.size - 128
        return start >= 0 && bytes[start] == 'T'.code.toByte() &&
            bytes[start + 1] == 'A'.code.toByte() && bytes[start + 2] == 'G'.code.toByte()
    }

    /** Hash of every sample of the first track with its timestamp, plus how many there are. */
    private fun sampleDigest(file: File): String {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(0)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(64 * 1024)
            var count = 0
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                digest.update(buffer.array(), 0, size)
                digest.update(extractor.sampleTime.toString().toByteArray())
                count++
                extractor.advance()
            }
            assertTrue("the file has no samples", count > 0)
            return "$count:" + digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            extractor.release()
        }
    }

    /** Encodes [seconds] of a tone to AAC-LC and muxes it into [target], as the recorder does. */
    private fun encodeAac(target: File, seconds: Int) {
        val sampleRate = 44_100
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxerStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val total = sampleRate.toLong() * seconds
            var fed = 0L
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)!!.apply { clear() }
                        val samples = minOf(1024L, total - fed).toInt()
                        val pts = fed * 1_000_000L / sampleRate
                        if (samples <= 0) {
                            codec.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pcm = input.order(ByteOrder.nativeOrder()).asShortBuffer()
                            repeat(samples) { i ->
                                pcm.put((sin((fed + i) * 2.0 * Math.PI * 440.0 / sampleRate) * 8000).toInt().toShort())
                            }
                            codec.queueInputBuffer(index, 0, samples * 2, pts, 0)
                            fed += samples
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    out >= 0 -> {
                        val encoded = codec.getOutputBuffer(out)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxerStarted) {
                            encoded.position(info.offset).limit(info.offset + info.size)
                            muxer.writeSampleData(track, encoded, info)
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
        assertTrue("encoding produced nothing", target.length() > 0)
    }

    private companion object {
        const val TAG = "SharedStorageTagging"
        const val WAV_HEADER_SIZE = 44
    }
}
