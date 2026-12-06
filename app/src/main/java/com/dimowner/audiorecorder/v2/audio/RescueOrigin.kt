package com.dimowner.audiorecorder.v2.audio

import java.io.File
import java.io.IOException

/** Name suffix of the note kept beside an `unrestored_*` copy, see [RescueOrigin]. */
internal const val ORIGIN_SUFFIX = ".origin"

/**
 * Where an `unrestored_*` copy came from, and what that file looked like once its write back had
 * failed. Kept in a small note beside the copy, named after it with [ORIGIN_SUFFIX].
 *
 * That is what lets [TagScratchCleaner] put the copy back later without guessing. A file name says
 * nothing about which folder it was in, and the same name can belong to two recordings. The path
 * says which file to write to, and the length and modification time say that it still is the cut
 * short file the failed write left: a recording that was made or edited there since differs in both
 * and is left alone.
 */
internal data class RescueOrigin(val path: String, val length: Long, val modified: Long) {

    /** Writes this next to [rescue], replacing an earlier note. */
    @Throws(IOException::class)
    fun saveBeside(rescue: File) {
        noteFor(rescue).writeText("$path\n$length\n$modified\n")
    }

    companion object {

        /** The note belonging to [rescue], whether it exists or not. */
        fun noteFor(rescue: File) = File(rescue.parentFile, rescue.name + ORIGIN_SUFFIX)

        /** [file] as it is now. */
        fun of(file: File) = RescueOrigin(file.absolutePath, file.length(), file.lastModified())

        /** The note beside [rescue], or null when there is none or it cannot be read. */
        fun readBeside(rescue: File): RescueOrigin? = try {
            val lines = noteFor(rescue).readLines()
            require(lines[0].isNotEmpty())
            RescueOrigin(lines[0], lines[1].toLong(), lines[2].toLong())
        } catch (e: Exception) {
            // Missing, cut short by a crash or hand-edited: all mean "do not restore from it".
            null
        }
    }
}
