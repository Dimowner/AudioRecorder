package com.dimowner.audiorecorder.v2.audio

import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.Tag
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Tells whether jaudiotagger can tag an MP4 container (M4A) without corrupting its audio.
 *
 * Android's MediaMuxer lays an M4A out as `ftyp`, `moov`, a small `free` atom, then `mdat`, and
 * records where each chunk of audio sits in `moov`'s `co64` atom. A tag that fits the free space is
 * written without touching `mdat`. One that does not makes jaudiotagger shift `mdat` further down
 * to make room — and it only rewrites `stco` offsets, never `co64`. The file is then left with
 * every offset pointing at where the audio used to be, which plays as noise or not at all, and
 * nothing reports it: jaudiotagger's own check after the write passes.
 *
 * So a write that would shift `mdat` of such a file has to be skipped. Rather than copy
 * jaudiotagger's rules for when it does that — they differ for a missing `udta`, a missing `meta`,
 * a tag that shrank by a few bytes and more — [canTagSafely] asks jaudiotagger itself, by making
 * the same edit to a copy of the file's headers whose audio is a stub, and seeing whether `mdat`
 * moved. The copy is a few kilobytes however long the recording is.
 */
internal object Mp4TagGuard {

    /** Everything jaudiotagger looks at when tagging is in front of `mdat`; this much is copied. */
    private const val MAX_HEADERS_SIZE = 128L * 1024 * 1024

    /** Atoms after `mdat`, normally none. They decide where jaudiotagger finds free space. */
    private const val MAX_TRAILER_SIZE = 1L * 1024 * 1024

    /** Payload of the stand-in `mdat`. Its content is never read. */
    private const val STUB_AUDIO_SIZE = 8

    /** The `moov` children that lead to `stbl`, where a track keeps its chunk offsets. */
    private val OFFSET_TABLE_PARENTS = setOf("trak", "mdia", "minf", "stbl")

    private class Box(val type: String, val position: Long, val headerSize: Int, val size: Long) {
        val payload get() = position + headerSize
        val end get() = position + size
    }

    /**
     * Whether applying [edit] to the tag of [file] leaves its audio where [file]'s offsets say it
     * is. False also when that cannot be established, so that a doubtful write is skipped.
     *
     * [edit] must change nothing but the [Tag] it is given: it is run on the copy first.
     *
     * @param workDir where the copy is made, which must be somewhere a sibling file may be created.
     */
    fun canTagSafely(file: File, workDir: File, edit: (Tag) -> Unit): Boolean = try {
        val boxes = topLevelBoxes(file)
        val moov = boxes?.firstOrNull { it.type == "moov" }
        val mdat = boxes?.firstOrNull { it.type == "mdat" }
        when {
            moov == null || mdat == null -> {
                Timber.w("%s has no moov or no mdat atom, not tagging it", file.name)
                false
            }
            // Tags are written into moov, which then ends the file: nothing is moved.
            mdat.position < moov.position -> true
            // jaudiotagger updates stco itself.
            !hasChunkOffsets64(file, moov) -> true
            else -> !isAudioMovedBy(file, mdat, workDir, edit)
        }
    } catch (e: Exception) {
        Timber.w(e, "Could not tell whether %s can be tagged safely", file.name)
        false
    }

    /** Applies [edit] to a copy of [file]'s headers and says whether its `mdat` ended up elsewhere. */
    private fun isAudioMovedBy(file: File, mdat: Box, workDir: File, edit: (Tag) -> Unit): Boolean {
        val trailerSize = file.length() - mdat.end
        if (mdat.position > MAX_HEADERS_SIZE || trailerSize > MAX_TRAILER_SIZE) {
            throw IOException("Headers of ${file.name} are too large to check")
        }
        val copy = File.createTempFile("mp4-tag-check", ".m4a", workDir)
        try {
            RandomAccessFile(file, "r").use { source ->
                copy.outputStream().buffered().use { out ->
                    out.copyFrom(source, 0, mdat.position)
                    out.writeStubMdatHeader(mdat.headerSize)
                    out.write(ByteArray(STUB_AUDIO_SIZE))
                    out.copyFrom(source, mdat.end, trailerSize)
                }
            }
            val audioFile = AudioFileIO.read(copy)
            edit(audioFile.tagOrCreateAndSetDefault)
            AudioFileIO.write(audioFile)
            val movedTo = topLevelBoxes(copy)?.firstOrNull { it.type == "mdat" }?.position
            return movedTo != mdat.position
        } finally {
            copy.delete()
        }
    }

    /** The top-level atoms of [file], or null when they do not add up to the file's length. */
    private fun topLevelBoxes(file: File): List<Box>? = RandomAccessFile(file, "r").use { raf ->
        val boxes = mutableListOf<Box>()
        var position = 0L
        while (position + 8 <= raf.length()) {
            raf.seek(position)
            val declaredSize = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = raf.readType()
            val headerSize = if (declaredSize == 1L) 16 else 8
            val size = when (declaredSize) {
                0L -> raf.length() - position // runs to the end of the file
                1L -> raf.readLong() // 64-bit size, which MediaMuxer gives mdat
                else -> declaredSize
            }
            // Not `position + size > length`: a corrupt 64-bit size near Long.MAX_VALUE would overflow.
            if (size < headerSize || size > raf.length() - position) return null
            boxes += Box(type, position, headerSize, size)
            position += size
        }
        boxes
    }

    /** Whether a track of [moov] keeps its chunk offsets in a `co64` atom. Doubt counts as yes. */
    private fun hasChunkOffsets64(file: File, moov: Box): Boolean = RandomAccessFile(file, "r").use { raf ->
        containsCo64(raf, moov.payload, moov.end)
    }

    private fun containsCo64(raf: RandomAccessFile, start: Long, end: Long): Boolean {
        var position = start
        while (position + 8 <= end) {
            raf.seek(position)
            val size = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = raf.readType()
            if (size < 8 || size > end - position) return true
            if (type == "co64") return true
            if (type in OFFSET_TABLE_PARENTS && containsCo64(raf, position + 8, position + size)) return true
            position += size
        }
        return false
    }

    private fun RandomAccessFile.readType(): String =
        ByteArray(4).also { readFully(it) }.toString(Charsets.ISO_8859_1)

    private fun OutputStream.copyFrom(source: RandomAccessFile, from: Long, length: Long) {
        source.seek(from)
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("Unexpected end of file")
            write(buffer, 0, count)
            remaining -= count
        }
    }

    /** An `mdat` header, in the same form as the real one, declaring the stub as its whole payload. */
    private fun OutputStream.writeStubMdatHeader(headerSize: Int) {
        val header = ByteBuffer.allocate(headerSize)
        if (headerSize == 16) {
            header.putInt(1).put("mdat".toByteArray(Charsets.ISO_8859_1)).putLong((headerSize + STUB_AUDIO_SIZE).toLong())
        } else {
            header.putInt(headerSize + STUB_AUDIO_SIZE).put("mdat".toByteArray(Charsets.ISO_8859_1))
        }
        write(header.array())
    }
}
