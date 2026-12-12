/*
* Copyright 2024 Dmytro Ponomarenko
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
*     http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*/

package com.dimowner.audiorecorder.v2.data

import android.content.Context
import com.dimowner.audiorecorder.exception.CantCreateFileException
import java.io.File
import java.io.IOException

interface FileDataSource {

    /**
     * Directory finished recordings live in, resolved from
     * [com.dimowner.audiorecorder.v2.data.PrefsV2.storageLocation].
     *
     * The result is cached; call [invalidateRecordingDir] after changing the preference.
     */
    fun getRecordingDir(): File?

    /**
     * Where finished recordings belong. Equal to [getRecordingDir] except for a user-picked folder,
     * where recordings are made in [getRecordingDir] and published into the folder afterwards.
     *
     * Null when there is nowhere to put them right now — for a picked folder, when the app has lost
     * access to it or its volume is not mounted.
     */
    fun getRecordsDestination(): RecordsDestination?

    /**
     * Drops the cached recording directory so the next [getRecordingDir] resolves it again.
     * Call after changing the storage-location preference.
     */
    fun invalidateRecordingDir()

    /**
     * Whether [getRecordingDir] is private storage standing in for the shared folder the
     * preference names, because that folder could not be used when it was resolved: write
     * permission not granted, disk full, folder deleted or replaced. Recordings made meanwhile
     * are moved into the shared folder once it works again.
     */
    fun isUsingFallbackDirectory(): Boolean

    /**
     * Scratch directory for operations that rewrite [file] through a temporary sibling, or null
     * when [file] is in app-private storage and can be rewritten in place. Decided by where [file]
     * is, whatever the storage preference says now.
     *
     * Shared storage rejects such a sibling, since MediaProvider validates a new file's extension
     * against the collection it is created in; [ScratchDirProvider] is where that directory comes
     * from. Pass the result straight to
     * [com.dimowner.audiorecorder.v2.audio.writeTags] and
     * [com.dimowner.audiorecorder.v2.audio.writeCommentTag], which use it only for a format that
     * needs it: MP3, M4A, WAV and FLAC are edited in place, and copying one through scratch would
     * cost two full passes over the recording. Do not pass it for the private copy of a document
     * handed out by [useRecordAsFile] — that copy is already somewhere a sibling can be made.
     */
    fun getRewriteScratchDir(file: File): File?

    @Throws(CantCreateFileException::class)
    fun createRecordFile(fileName: String): File

    /**
     * Deletes a recording's file. [path] is a `Record.path`, which for a recording in a
     * user-picked folder is a document Uri; the same holds for every method below taking one.
     *
     * True when the file is gone afterwards, including when there was no file to begin with:
     * one deleted by another app must not make deleting its recording fail.
     */
    fun deleteRecordFile(path: String): Boolean

    /**
     * Whether the recording at [path] exists. For picked folders see [RecordDocuments.presence]:
     * one in a folder that is out of reach counts as existing, one in a folder that is gone does
     * not.
     */
    fun isRecordFileExists(path: String): Boolean

    /**
     * Whether the recording at [path] is in a picked folder the app cannot reach right now: an SD
     * card that is not mounted, a folder renamed or deleted outside the app, a grant that is gone.
     * Asked once [isRecordFileExists] has said yes, it means the folder is out of reach: the
     * recording is not offered as lost, but it cannot be opened either. A folder gone for good
     * makes [isRecordFileExists] say no first, see [RecordDocuments.presence]. Always false for a
     * plain file.
     */
    fun isRecordFolderUnreachable(path: String): Boolean

    /**
     * Whether the recording at [path] is there but the app may not open it. From API 30 that is a
     * file in shared storage the app no longer owns, such as one renamed in a file manager, while
     * [com.dimowner.audiorecorder.v2.data.extensions.sharedAudioReadPermission] is not granted (see
     * there). Asked once [isRecordFileExists] has said yes. Always false for a recording in a picked
     * folder, whose grant [isRecordFolderUnreachable] covers.
     */
    fun isRecordFileReadDenied(path: String): Boolean

    /**
     * Those of [paths] whose recording is gone, by the rule of [isRecordFileExists]. Use it for a
     * whole list of records: for picked folders it costs a few queries rather than two per record.
     */
    fun findMissingRecordFiles(paths: Collection<String>): Set<String> =
        paths.filterNotTo(HashSet()) { isRecordFileExists(it) }

    /** Size in bytes of the recording at [path], or 0 when it cannot be read. */
    fun getRecordFileSize(path: String): Long

    /**
     * Size in bytes of the recording at [path], or null when it is not known: a document whose
     * provider reports no size, or one that does not answer at all (gone, folder out of reach).
     * [getRecordFileSize] answers 0 in those cases, the same as for an empty file, which cannot
     * tell a recording that has audio in it from one that has none.
     */
    fun findRecordFileSize(path: String): Long?

    /** File name of the recording at [path], extension included, or null when unreadable. */
    fun getRecordFileName(path: String): String?

    /** Whether another file named [fileName] already sits next to the recording at [path]. */
    fun isRecordFileNameTaken(path: String, fileName: String): Boolean

    /**
     * Runs [block] on the recording at [path] as a real file, for the code that needs one —
     * jaudiotagger, `MediaExtractor` on a path.
     *
     * A filesystem path is handed over as it is. A document is copied into scratch storage first
     * and, when [writeBack] is true and [block] returns normally, copied back over the original.
     * The copy is deleted afterwards, unless writing it back failed: the original is then cut
     * short, and the copy is kept as a rescue copy that is put back at the next app start.
     *
     * @throws IOException when a document could not be copied in either direction.
     */
    @Throws(IOException::class)
    fun <T> useRecordAsFile(path: String, writeBack: Boolean = false, block: (File) -> T): T

    @Deprecated("Not used anymore as redundant complexity logic")
    fun markAsRecordDeleted(path: String): String?

    @Deprecated("Not used anymore as redundant complexity logic")
    fun unmarkRecordAsDeleted(path: String): String?

    /**
     * Renames the recording at [path] to [newName], keeping its extension.
     *
     * @return the recording's path after the rename, or null when it failed.
     */
    fun renameFile(path: String, newName: String): String?

    @Throws(IllegalArgumentException::class)
    fun getAvailableSpace(): Long

    fun requestSystemMoreMemory(context: Context, file: File, requiredSpace: Long)
}
