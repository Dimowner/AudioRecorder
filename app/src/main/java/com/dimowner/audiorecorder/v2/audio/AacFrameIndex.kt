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

import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Sidecar sample table for an in-progress `.m4a` recording.
 *
 * An MPEG-4 container keeps its sample table (`stsz`) in the `moov` atom, which `MediaMuxer`
 * only writes when the recording is stopped. If the process is killed first, the `mdat` atom
 * still holds every encoded AAC access unit, but nothing on disk says where one ends and the
 * next begins — and raw AAC-LC frames carry no sync word, so those boundaries cannot be
 * recovered from the bitstream afterwards. Without them the payload is undecodable.
 *
 * [AacCodecRecorderV2] therefore mirrors the sample sizes into this sidecar as it muxes, which
 * lets [BrokenRecordRestorer] rebuild an exact container after a force-kill. The file is deleted
 * as soon as the recording finishes normally, so it only ever exists while a recording is live.
 *
 * File layout (big-endian, matching `DataOutputStream`):
 * ```
 * "AACIDX" + version(1) + reserved(1)   8 bytes
 * sampleRate                            int32
 * channelCount                          int32
 * csd0Length                            int32
 * csd0 (AudioSpecificConfig)            csd0Length bytes
 * frameSize per access unit             uint16, repeated to EOF
 * ```
 * An access unit larger than the `uint16` entry ([MAX_FRAME_SIZE]) cannot be described, so the
 * index ends there rather than dropping the entry and shifting every boundary after it.
 */
internal object AacFrameIndex {

    /** File-format marker; [VERSION] is bumped if the layout below ever changes. */
    private val MAGIC = "AACIDX".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    private const val RESERVED = 0

    /** Suffix appended to the recording's own file name, prefixed with a dot to stay hidden. */
    private const val SIDECAR_SUFFIX = ".aacidx"

    /** Name prefix of a sidecar [claim]ed by a record, see [recordSidecarFile]. */
    private const val RECORD_SIDECAR_PREFIX = ".record-"

    /** For the record id of the lookups below: no record, so only the file name counts. */
    const val NO_RECORD = -1L

    /** Largest access unit representable by the sidecar's `uint16` frame-size entry. */
    const val MAX_FRAME_SIZE = 0xFFFF

    /**
     * The sidecar that belongs to [mediaFile], e.g. `Record-75.m4a` -> `.Record-75.m4a.aacidx`.
     *
     * [scratchDir] is the app's private scratch directory. The sidecar cannot live next to the
     * recording once recordings are in shared storage: MediaProvider validates each new file's
     * extension against the collection it is created in and rejects `.aacidx`. Passing null keeps
     * the old behaviour of writing alongside the recording, which is only correct for files in
     * app-private storage.
     *
     * Every entry point takes the same directory so that a sidecar written while recording is
     * still found by the restorer after a force-kill — resolve it once, from
     * [com.dimowner.audiorecorder.v2.data.extensions.getScratchDir], and pass it everywhere.
     */
    fun sidecarFile(mediaFile: File, scratchDir: File?): File =
        File(scratchDir ?: mediaFile.parentFile, ".${mediaFile.name}$SIDECAR_SUFFIX")

    /**
     * The sidecar of the record [recordId] once it has been [claim]ed, e.g. `.record-75.aacidx`.
     *
     * The recorder names a sidecar after the file it writes, which is all it knows. That name
     * stops describing the recording once the file is moved under another one: published into a
     * picked folder that already holds that name (it gets a `-1` suffix), or moved by the storage
     * migration. A later recording may then be given the old name and overwrite the sidecar, or
     * have its own sidecar read as this one's, which rebuilds this recording from the wrong frame
     * sizes. Keyed by the record, the sidecar belongs to one recording whatever its file is called.
     */
    fun recordSidecarFile(recordId: Long, scratchDir: File): File =
        File(scratchDir, "$RECORD_SIDECAR_PREFIX$recordId$SIDECAR_SUFFIX")

    /**
     * Where a sidecar of [mediaFile] may be, in the order to look: the one the record [recordId]
     * claimed, then [sidecarFile], then next to the recording. Recordings interrupted before
     * sidecars moved to scratch storage still have theirs beside the media file, and without it
     * their raw AAC frames cannot be recovered.
     *
     * @param matchByName false leaves out the two found by the file name, for a caller that knows
     *   the name may belong to another recording.
     */
    private fun sidecarCandidates(
        mediaFile: File,
        scratchDir: File?,
        recordId: Long = NO_RECORD,
        matchByName: Boolean = true,
    ): List<File> = buildList {
        if (recordId >= 0 && scratchDir != null) add(recordSidecarFile(recordId, scratchDir))
        if (matchByName) {
            add(sidecarFile(mediaFile, scratchDir))
            add(sidecarFile(mediaFile, null))
        }
    }.distinct()

    /**
     * The sidecar of [mediaFile] that exists, if any, in the order of [sidecarCandidates].
     */
    fun find(
        mediaFile: File,
        scratchDir: File?,
        recordId: Long = NO_RECORD,
        matchByName: Boolean = true,
    ): File? = sidecarCandidates(mediaFile, scratchDir, recordId, matchByName).firstOrNull { it.exists() }

    /**
     * Removes any sidecar of [mediaFile] left over, wherever it is, including the one the record
     * [recordId] claimed. Never throws.
     *
     * @param matchByName as for [find]: false leaves a sidecar found only by the file name alone.
     */
    fun delete(
        mediaFile: File,
        scratchDir: File?,
        recordId: Long = NO_RECORD,
        matchByName: Boolean = true,
    ) {
        for (sidecar in sidecarCandidates(mediaFile, scratchDir, recordId, matchByName)) {
            runCatching { if (sidecar.exists()) sidecar.delete() }
                .onFailure { Timber.w(it, "Failed to delete AAC frame index for ${mediaFile.name}") }
        }
    }

    /**
     * Hands the sidecar found by the name of [mediaFile] to the record [recordId], see
     * [recordSidecarFile]. For a recording that never stopped (it still needs the sidecar), once its
     * file is no longer called [mediaFile]: call it after moving the file, never while it is being
     * recorded, since the recorder deletes the sidecar by name when it stops. Does nothing when
     * there is no such sidecar or no scratch storage, or when the record already has one. Never
     * throws.
     */
    fun claim(mediaFile: File, scratchDir: File?, recordId: Long) {
        if (scratchDir == null || recordId < 0) return
        val target = recordSidecarFile(recordId, scratchDir)
        if (target.exists()) {
            Timber.w("Record %d already has an AAC frame index, leaving the one of %s", recordId, mediaFile.name)
            return
        }
        val sidecar = sidecarCandidates(mediaFile, scratchDir).firstOrNull { it.exists() } ?: return
        try {
            // A sidecar next to the recording can be on another volume, where renameTo fails.
            if (!sidecar.renameTo(target)) {
                sidecar.copyTo(target)
                sidecar.delete()
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not hand the AAC frame index of %s to record %d", mediaFile.name, recordId)
            runCatching { if (sidecar.exists()) target.delete() }
        }
    }

    /**
     * Starts a sidecar for [mediaFile]. Returns null if it cannot be created — indexing is a
     * recovery aid, so a failure here must never stop the recording it belongs to.
     *
     * @param csd0 the encoder's `csd-0` (AudioSpecificConfig), replayed verbatim into the
     *             rebuilt track so the restored file decodes with the original configuration.
     */
    fun openWriter(
        mediaFile: File,
        scratchDir: File?,
        sampleRate: Int,
        channelCount: Int,
        csd0: ByteArray,
    ): Writer? {
        return try {
            val sidecar = sidecarFile(mediaFile, scratchDir)
            val out = DataOutputStream(BufferedOutputStream(FileOutputStream(sidecar)))
            out.write(MAGIC)
            out.writeByte(VERSION)
            out.writeByte(RESERVED)
            out.writeInt(sampleRate)
            out.writeInt(channelCount)
            out.writeInt(csd0.size)
            out.write(csd0)
            out.flush()
            Writer(out)
        } catch (e: IOException) {
            Timber.w(e, "Could not open AAC frame index for ${mediaFile.name}")
            null
        }
    }

    /**
     * Opens the sidecar of [mediaFile] for reading, or returns null when it is absent, truncated
     * or written by an incompatible version. Looks for the one [recordId] claimed first, then in
     * [scratchDir], then next to the recording, see [sidecarCandidates].
     */
    fun openReader(
        mediaFile: File,
        scratchDir: File?,
        recordId: Long = NO_RECORD,
        matchByName: Boolean = true,
    ): Reader? {
        val sidecar = find(mediaFile, scratchDir, recordId, matchByName) ?: return null
        return readSidecar(mediaFile, sidecar)
    }

    private fun readSidecar(mediaFile: File, sidecar: File): Reader? {
        var input: DataInputStream? = null
        return try {
            input = DataInputStream(FileInputStream(sidecar).buffered())
            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)
            val version = input.readUnsignedByte()
            input.readUnsignedByte() // reserved
            if (!magic.contentEquals(MAGIC) || version != VERSION) {
                Timber.w("AAC frame index of ${mediaFile.name} has an unexpected header")
                input.close()
                return null
            }
            val sampleRate = input.readInt()
            val channelCount = input.readInt()
            val csd0Length = input.readInt()
            if (sampleRate <= 0 || channelCount <= 0 || csd0Length !in 1..MAX_CSD0_SIZE) {
                Timber.w("AAC frame index of ${mediaFile.name} carries an implausible header")
                input.close()
                return null
            }
            val csd0 = ByteArray(csd0Length)
            input.readFully(csd0)
            Reader(input, sampleRate, channelCount, csd0)
        } catch (e: IOException) {
            // A force-kill can land between creating the sidecar and finishing its header.
            Timber.d("AAC frame index of ${mediaFile.name} is unreadable: ${e.message}")
            runCatching { input?.close() }
            null
        }
    }

    /** Sanity bound on `csd-0`; an AudioSpecificConfig for AAC-LC is a handful of bytes. */
    private const val MAX_CSD0_SIZE = 1024

    /**
     * Appends one entry per muxed access unit.
     *
     * Entries are flushed every [FLUSH_INTERVAL_FRAMES] frames so that at most a fraction of a
     * second of index is lost when the process dies. Losing the tail is harmless anyway — the
     * muxer buffers `mdat` writes too, so the restorer stops at whichever of the two runs out
     * first — but an index that lags the payload would throw away recorded audio.
     */
    class Writer(private val out: DataOutputStream) {

        private var pendingFrames = 0
        private var truncated = false

        fun append(frameSize: Int) {
            if (truncated) return
            // An empty sample adds nothing to `mdat`, so leaving it out keeps the index aligned.
            if (frameSize <= 0) return
            if (frameSize > MAX_FRAME_SIZE) {
                // This one cannot be stored, and omitting it would misplace every boundary that
                // follows. Ending the index here keeps the frames written so far recoverable.
                Timber.w("AAC access unit of $frameSize bytes exceeds the frame index entry; ending the index")
                truncated = true
                runCatching { out.flush() }
                return
            }
            try {
                out.writeShort(frameSize)
                if (++pendingFrames >= FLUSH_INTERVAL_FRAMES) {
                    out.flush()
                    pendingFrames = 0
                }
            } catch (e: IOException) {
                Timber.w(e, "Failed to append to the AAC frame index")
            }
        }

        fun close() {
            runCatching { out.close() }
        }

        private companion object {
            /** ~0.75 s of audio at 44.1 kHz: 64 bytes of index per flush. */
            const val FLUSH_INTERVAL_FRAMES = 32
        }
    }

    /** Streams the sidecar back: header fields plus the frame sizes in muxing order. */
    class Reader(
        private val input: DataInputStream,
        val sampleRate: Int,
        val channelCount: Int,
        val csd0: ByteArray,
    ) {
        /** Size of the next access unit, or -1 at the end of the index. */
        fun nextFrameSize(): Int = try {
            val size = input.readUnsignedShort()
            if (size > 0) size else -1
        } catch (_: IOException) {
            -1
        }

        fun close() {
            runCatching { input.close() }
        }
    }
}
