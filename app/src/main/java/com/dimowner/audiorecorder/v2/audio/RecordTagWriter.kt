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

import com.dimowner.audiorecorder.v2.DefaultValues
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Writes ARTIST and TITLE metadata tags to the recorded audio file.
 *
 * @receiver The recorded audio file to tag.
 * @param recordName The name of the record to set as the title tag.
 * @param authorName The author/artist name to set as the artist tag. Defaults to "Audio Recorder".
 * @param scratchDir Private directory to rewrite the file through, or null to tag in place. Only
 *                   a format that needs a temporary sibling uses it, see [scratchDirFor].
 */
fun File.writeTags(
    recordName: String,
    authorName: String = DefaultValues.DEFAULT_RECORD_AUTHOR_NAME,
    scratchDir: File? = null,
) {
    tagThroughScratch(scratchDirFor(scratchDir)) { target ->
        try {
            val isWritten = target.saveTag(scratchDir) { tag ->
                tag.setField(FieldKey.ARTIST, authorName)
                tag.setField(FieldKey.TITLE, recordName)
            }
            if (isWritten) Timber.d("Tags written successfully for file: ${name}, title: $recordName, artist: $authorName")
            isWritten
        } catch (e: Exception) {
            Timber.e(e, "Failed to write tags for file: ${name}")
            false
        }
    }
}

/** The containers jaudiotagger reads with its MP4 reader, which are the ones [Mp4TagGuard] covers. */
private fun File.isMp4(): Boolean = extension.lowercase() in setOf("m4a", "mp4", "m4b", "m4p")

/**
 * Applies [edit] to this file's tag with jaudiotagger and saves it where the file is.
 *
 * An MP4 container is first checked with [Mp4TagGuard], and the write is skipped, returning false,
 * when the new tag would not fit the space the file has for it: jaudiotagger would then shift the
 * audio and leave a MediaMuxer file with offsets that no longer match. The tag is not lost with it,
 * as a description is kept in the database as well.
 *
 * @param workDir where [Mp4TagGuard] may create a small file, or null for this file's own folder,
 * which is right for a recording in app-private storage.
 */
private fun File.saveTag(workDir: File?, edit: (Tag) -> Unit): Boolean {
    if (isMp4() && !Mp4TagGuard.canTagSafely(this, workDir ?: absoluteFile.parentFile, edit)) {
        Timber.w("Not writing tags to %s: they do not fit the space it has for them", name)
        return false
    }
    val audioFile = AudioFileIO.read(this)
    edit(audioFile.tagOrCreateAndSetDefault)
    AudioFileIO.write(audioFile)
    return true
}

/**
 * The scratch directory tagging this file must go through: [scratchDir] for a format whose writer
 * needs a temporary sibling, null for one that edits the file where it is.
 *
 * No format this app records needs one. jaudiotagger 3.0.1 edits MP3, M4A, WAV and FLAC in place
 * through a `FileChannel`, shifting the audio only when a tag outgrows its padding; it creates a
 * temporary sibling solely for OGG and ASF, which this app does not record. Copying such a file
 * through scratch would cost two full passes over the recording and as much free space as the
 * recording itself, to change a few hundred bytes — most noticeably for a WAV, whose tag sits at
 * the very end of the file and is rewritten in milliseconds in place.
 *
 * One limit applies with or without scratch: an M4A written by MediaMuxer keeps its chunk offsets in
 * a `co64` atom, which jaudiotagger does not update. A tag that fits the `free` atom after `moov`
 * (about 2 KB) is fine; one that outgrows it would make jaudiotagger shift the audio and leave the
 * file reading from the wrong offsets, so [saveTag] skips that write, see [Mp4TagGuard].
 */
@Suppress("UNUSED_PARAMETER", "UnusedReceiverParameter")
private fun File.scratchDirFor(scratchDir: File?): File? = null

/** Name prefix of the copy a file is tagged through, which is deleted when the tagging is over. */
internal const val TAGGING_PREFIX = "tagging_"

/** Name prefix of a tagged copy that could not be written back, see [tagThroughScratch]. */
internal const val UNRESTORED_PREFIX = "unrestored_"

/**
 * Runs [tag] against a copy of this file in [scratchDir], then writes the result back over the
 * original. When [scratchDir] is null the file is tagged in place.
 *
 * A writer that produces its output in a temporary sibling of the file it is rewriting cannot work
 * in shared storage: MediaProvider validates a new file's extension against the collection it is
 * created in, and `.tmp` is not audio. Such a file is rewritten privately and copied back, while a
 * recording in app-private storage, and every format that jaudiotagger edits in place (see
 * [scratchDirFor]), is tagged where it is. Callers signal
 * shared storage by passing [com.dimowner.audiorecorder.v2.data.FileDataSource.getRewriteScratchDir]
 * to [writeTags] or [writeCommentTag], which decide whether the format needs it.
 *
 * The result is streamed into the existing file rather than replacing it, so the recording keeps
 * its MediaStore row — and with it the app's ownership of the file.
 *
 * [tag] returns whether it tagged the copy. When it did not, the copy is identical to the original
 * and is not written back: the write truncates the original first, so it could only put the
 * recording at risk for nothing.
 *
 * The copy back is the one step that must not fail without a way out. A failure part-way leaves
 * the original cut short, with the copy as the only complete version of the recording. So it is
 * tried twice, the second time starting over from the copy, and a copy that could not be written
 * back is kept as `unrestored_*` in [scratchDir] rather than deleted, with a note of where it
 * belongs. [TagScratchCleaner] puts it back the next time the app starts, and deletes it if that
 * does not work out for long enough.
 *
 * @param overwrite writes the copy (first) over the original (second), throwing [IOException] on
 * failure. A parameter so tests can make the write fail.
 */
internal fun File.tagThroughScratch(
    scratchDir: File?,
    overwrite: (source: File, target: File) -> Unit = ::streamOver,
    tag: (File) -> Boolean,
) {
    if (scratchDir == null) {
        tag(this)
        return
    }
    val working = File(scratchDir, "$TAGGING_PREFIX$name")
    var isRescueNeeded = false
    try {
        copyTo(working, overwrite = true)
        if (!tag(working)) return
        // Set before the first attempt rather than after both fail: whatever escapes from the
        // writes, the copy must not be deleted on its way out.
        isRescueNeeded = true
        if (writeBack(working, overwrite) || writeBack(working, overwrite)) isRescueNeeded = false
    } catch (e: IOException) {
        Timber.e(e, "Failed to write tags through scratch storage for file: $name")
    } finally {
        if (isRescueNeeded) keepRescueCopy(this, working, scratchDir) else working.delete()
    }
}

/** Writes [working] over this file with [overwrite]; false, not an exception, when it fails. */
private fun File.writeBack(working: File, overwrite: (source: File, target: File) -> Unit): Boolean = try {
    overwrite(working, this)
    true
} catch (e: IOException) {
    Timber.e(e, "Failed to write the tagged copy back over file: $name")
    false
}

/**
 * Keeps [working] — now the only complete version of [original] — under a name of its own, so the
 * next tagging of a file by the same name does not overwrite it.
 */
private fun keepRescueCopy(original: File, working: File, scratchDir: File) {
    keepRescueCopy(working, scratchDir, original.name) { RescueOrigin.of(original) }
}

/**
 * Keeps [working], the only complete version of the recording called [originalName], in
 * [scratchDir] as `unrestored_*`, with a note of [origin] beside it so that [TagScratchCleaner] can
 * put it back. Also for a recording that is a document, whose [RescueOrigin.path] is its Uri.
 *
 * @return where the copy is kept; [working] itself when it could not be renamed.
 */
internal fun keepRescueCopy(
    working: File,
    scratchDir: File,
    originalName: String,
    origin: () -> RescueOrigin,
): File {
    val rescue = File(scratchDir, "$UNRESTORED_PREFIX${System.currentTimeMillis()}_$originalName")
    val kept = if (working.renameTo(rescue)) rescue else working
    if (kept == rescue) {
        // What the failed write left behind, so that the copy can be put back later, see RescueOrigin.
        try {
            origin().saveBeside(rescue)
        } catch (e: IOException) {
            Timber.e(e, "Could not note where %s came from", rescue.name)
        }
    }
    Timber.e("Could not restore %s after tagging, a complete copy is kept at %s", originalName, kept.absolutePath)
    return kept
}

/** Streams [source] over [target], truncating [target] first. */
@Throws(IOException::class)
internal fun streamOver(source: File, target: File) {
    source.inputStream().buffered().use { input ->
        FileOutputStream(target).buffered().use { output -> input.copyTo(output) }
    }
}

/**
 * Writes or removes the COMMENT metadata tag on an audio file.
 * When [description] is empty the COMMENT field is deleted from the file;
 * otherwise it is set to [description].
 *
 * @receiver The audio file to tag.
 * @param description The description text to store as the COMMENT tag, or empty to remove it.
 * @param scratchDir Private directory to rewrite the file through, or null to tag in place. Only
 *                   a format that needs a temporary sibling uses it, see [scratchDirFor].
 */
fun File.writeCommentTag(description: String, scratchDir: File? = null) {
    tagThroughScratch(scratchDirFor(scratchDir)) { target ->
        try {
            val isWritten = target.saveTag(scratchDir) { tag ->
                if (description.isBlank()) {
                    tag.deleteField(FieldKey.COMMENT)
                } else {
                    tag.setField(FieldKey.COMMENT, description)
                }
            }
            if (isWritten) Timber.d("Comment tag written successfully for file: $name")
            isWritten
        } catch (e: Exception) {
            Timber.e(e, "Failed to write comment tag for file: $name")
            false
        }
    }
}
