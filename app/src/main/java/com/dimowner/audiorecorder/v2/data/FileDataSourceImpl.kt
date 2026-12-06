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

import android.annotation.SuppressLint
import android.content.Context
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.exception.CantCreateFileException
import com.dimowner.audiorecorder.v2.audio.RescueOrigin
import com.dimowner.audiorecorder.v2.audio.keepRescueCopy
import com.dimowner.audiorecorder.v2.data.extensions.canCreateFilesIn
import com.dimowner.audiorecorder.v2.data.extensions.createFile
import com.dimowner.audiorecorder.v2.data.extensions.deleteFileAndChildren
import com.dimowner.audiorecorder.v2.data.extensions.getPrivateMusicStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.getPublicNonAudioStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.getPublicRecordsStorageDir
import com.dimowner.audiorecorder.v2.data.extensions.hasSharedStorageWritePermission
import com.dimowner.audiorecorder.v2.data.extensions.isReadAccessDenied
import com.dimowner.audiorecorder.v2.data.extensions.markFileAsDeleted
import com.dimowner.audiorecorder.v2.data.extensions.renameFileWithExtension
import com.dimowner.audiorecorder.v2.data.extensions.requestAllocateSpace
import com.dimowner.audiorecorder.v2.data.extensions.unmarkFileAsDeleted
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FileDataSourceImpl @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val prefs: PrefsV2,
    private val scratchDirProvider: ScratchDirProvider,
    private val recordDocuments: RecordDocuments,
): FileDataSource {

    /**
     * Cached result of [resolveRecordingDir]. Resolving touches the filesystem and, for shared
     * storage, writes a probe file, so it is not something to redo on every record. Invalidated
     * through [invalidateRecordingDir] when the storage-location preference changes, and here when
     * the directory turns out to have stopped working. One field, so that a reader never pairs a
     * directory with the fallback flag of another.
     */
    @Volatile
    private var resolved: ResolvedDir? = null

    override fun getRecordingDir(): File? = resolve()?.dir

    private fun resolve(): ResolvedDir? {
        resolved?.let { return it }
        return synchronized(this) {
            resolved ?: resolveRecordingDir()?.also { resolved = it }
        }
    }

    override fun isUsingFallbackDirectory(): Boolean = resolve()?.isFallback == true

    override fun getRecordsDestination(): RecordsDestination? {
        val current = resolve()
        val dir = current?.dir
        return if (prefs.storageLocation == StorageLocation.CustomFolder) {
            prefs.customStorageFolderUri
                ?.takeIf { recordDocuments.isWritable(it) }
                ?.let { RecordsDestination.DocumentTree(it) }
        } else if (current?.isFallback == true) {
            // Shared storage is chosen but unusable right now. Moving every recording into private
            // storage, where an uninstall destroys them, is no answer to a full disk; the move
            // waits until the shared folder works again.
            null
        } else {
            dir?.let { directoryDestination(it) }
        }
    }

    /**
     * [dir] as a destination, with the companion directory for files shared storage refuses next
     * to audio — any type but audio, `.3gp` above all, see [RecordsDestination.Directory.nonAudioDir].
     * Private storage takes any file, and so does a picked folder, which recordings are published
     * into.
     */
    private fun directoryDestination(dir: File) = RecordsDestination.Directory(
        dir = dir,
        nonAudioDir = if (prefs.storageLocation == StorageLocation.PublicRecordings) {
            getPublicNonAudioStorageDir()
        } else {
            null
        },
    )

    override fun invalidateRecordingDir() {
        synchronized(this) { resolved = null }
    }

    override fun getRewriteScratchDir(file: File): File? =
        if (isInAppStorage(file)) null else scratchDirProvider.get()

    /**
     * Whether [file] sits in storage only this app owns, where a sibling of any name can be made.
     * Decided by the file's own location, not the preference: after a switch of location, records
     * awaiting the storage migration still live where the previous one put them.
     */
    private fun isInAppStorage(file: File): Boolean {
        val roots = buildList {
            add(context.filesDir.parentFile)
            context.getExternalFilesDirs(null).forEach { add(it?.parentFile) }
        }.filterNotNull()
        val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        return roots.any { root ->
            val rootPath = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
            path.startsWith(rootPath + File.separator)
        }
    }

    /**
     * The recording directory, and whether it is private storage standing in for a shared folder
     * that could not be used when it was resolved. A fallback is not a place recordings belong,
     * see [getRecordsDestination].
     */
    private data class ResolvedDir(val dir: File, val isFallback: Boolean)

    /**
     * Resolves the recording directory for the current preference, falling back to private
     * storage when shared storage is unavailable.
     *
     * A storage-location preference must never cost the user a recording, so a public directory
     * that cannot be created or written to is not an error: recordings go to private storage
     * meanwhile. The preference is kept. The probe cannot tell a lasting failure from a passing
     * one (a full disk, a MediaProvider hiccup), and dropping the user's choice over a passing one
     * would leave their recordings where an uninstall destroys them. The migration is scheduled
     * again instead, so recordings made during the fallback reach the shared folder once it
     * works; until then [getRecordsDestination] has nowhere to move them. The cached fallback is
     * retried whenever the directory is invalidated, which [com.dimowner.audiorecorder.v2.app.HomeActivity]
     * does on every resume while [isUsingFallbackDirectory].
     *
     * A shared folder that stops working after it was resolved — deleted, replaced by a file,
     * write access gone — is caught by [getAvailableSpace] and [createRecordFile], which resolve
     * again once: the folder is recreated if it can be, and the fallback is taken if not.
     *
     * A user-picked folder resolves to private storage: a recording is made there, as a real file,
     * and published into the folder once finished. A folder the app lost access to therefore
     * never fails a recording either — it just stays in private storage until access is back.
     */
    private fun resolveRecordingDir(): ResolvedDir? {
        val privateDir = getPrivateMusicStorageDir(context, AppConstants.RECORDS_DIR)
        if (prefs.storageLocation != StorageLocation.PublicRecordings) {
            return privateDir?.let { ResolvedDir(it, isFallback = false) }
        }
        val publicDir = getPublicRecordsStorageDir()
        if (publicDir != null && canCreateFilesIn(publicDir)) {
            return ResolvedDir(publicDir, isFallback = false)
        }
        if (!hasSharedStorageWritePermission(context)) {
            // Up to API 29 the user has not been asked yet, or said no and may still change
            // their mind; granting it later takes effect without re-picking the location.
            Timber.d("Shared storage needs a permission that is not granted yet")
        } else {
            Timber.w("Public records dir unavailable, falling back to private storage for now")
        }
        // Whatever is recorded meanwhile lands in private storage and has to be moved later.
        prefs.isRecordsStorageMigrated = false
        return privateDir?.let { ResolvedDir(it, isFallback = true) }
    }

    override fun createRecordFile(fileName: String): File {
        resolve()?.let { recordingDir ->
            try {
                return createRecordFileIn(recordingDir, fileName)
            } catch (e: IOException) {
                Timber.w(e, "Failed to create %s in %s, resolving the directory again", fileName, recordingDir.dir)
            }
        }
        // Resolved earlier and stopped working since. Resolved again, a shared folder is recreated
        // if it can be, and recording falls back to private storage if not, rather than failing.
        invalidateRecordingDir()
        val recordingDir = resolve() ?: throw CantCreateFileException()
        try {
            return createRecordFileIn(recordingDir, fileName)
        } catch (e: IOException) {
            Timber.e(e, "Failed to create record file with name: $fileName in directory: ${recordingDir.dir.absolutePath}")
            throw CantCreateFileException()
        }
    }

    @Throws(IOException::class)
    private fun createRecordFileIn(recordingDir: ResolvedDir, fileName: String): File {
        // Per file: a .3gp recording, or an imported file that is not an audio type, cannot go where
        // the others do, see directoryDestination(). Every other format the app records in is an
        // audio type. A fallback is private storage, which takes any file: the companion directory
        // is shared storage too, and is likely out of reach for the same reason the audio one is.
        val dir = if (recordingDir.isFallback) {
            recordingDir.dir
        } else {
            directoryDestination(recordingDir.dir).dirFor(fileName)
        }
        return createFile(dir, fileName)
    }

    override fun deleteRecordFile(path: String): Boolean {
        if (isDocumentPath(path)) return recordDocuments.delete(path)
        val file = File(path)
        // A file that is already gone counts as deleted, as a document does in RecordDocuments.delete.
        return deleteFileAndChildren(file) || !file.exists()
    }

    override fun isRecordFileExists(path: String): Boolean {
        if (isDocumentPath(path)) return recordDocuments.exists(path, folderInUse())
        return File(path).exists()
    }

    override fun isRecordFolderUnreachable(path: String): Boolean =
        isDocumentPath(path) && !recordDocuments.isFolderReachable(path)

    override fun isRecordFileReadDenied(path: String): Boolean =
        !isDocumentPath(path) && isReadAccessDenied(File(path))

    override fun findMissingRecordFiles(paths: Collection<String>): Set<String> {
        val (documents, files) = paths.partition { isDocumentPath(it) }
        return recordDocuments.missing(documents, folderInUse()) + files.filterNot { File(it).exists() }
    }

    /** The picked folder recordings go to now, which is never called gone, see [RecordDocuments.presence]. */
    private fun folderInUse(): String? =
        if (prefs.storageLocation == StorageLocation.CustomFolder) prefs.customStorageFolderUri else null

    override fun getRecordFileSize(path: String): Long {
        if (isDocumentPath(path)) return recordDocuments.length(path).coerceAtLeast(0)
        return File(path).length()
    }

    override fun findRecordFileSize(path: String): Long? {
        if (isDocumentPath(path)) return recordDocuments.length(path).takeIf { it >= 0 }
        return File(path).length()
    }

    override fun getRecordFileName(path: String): String? {
        if (isDocumentPath(path)) return recordDocuments.name(path)
        return File(path).name
    }

    override fun isRecordFileNameTaken(path: String, fileName: String): Boolean {
        if (isDocumentPath(path)) return recordDocuments.siblingExists(path, fileName)
        return File(File(path).parentFile, fileName).exists()
    }

    override fun <T> useRecordAsFile(path: String, writeBack: Boolean, block: (File) -> T): T {
        if (!isDocumentPath(path)) return block(File(path))
        val scratchDir = scratchDirProvider.get()
        val base = scratchDir ?: context.cacheDir
        // A folder of its own keeps the document's real name, extension included: jaudiotagger
        // and the decoders pick the container format from it.
        val workDir = File(base, "document_${System.nanoTime()}")
        if (!workDir.mkdirs()) throw IOException("Could not create ${workDir.absolutePath}")
        return try {
            val name = recordDocuments.name(path) ?: throw IOException("Could not read the name of $path")
            val local = File(workDir, name)
            recordDocuments.copyTo(path, local)
            val result = block(local)
            if (writeBack) writeBackDocument(path, local, scratchDir)
            result
        } finally {
            workDir.deleteRecursively()
        }
    }

    /**
     * Copies [local] back over the document at [path]. The write truncates the document first, so a
     * failure part-way — the volume filling up, an SD card pulled — leaves it cut short, with [local]
     * the only complete version. It is therefore tried twice, and a copy that could still not be
     * written back is kept in [scratchDir] for [com.dimowner.audiorecorder.v2.audio.TagScratchCleaner]
     * to put back at the next start, as tagging a shared file does.
     */
    @Throws(IOException::class)
    private fun writeBackDocument(path: String, local: File, scratchDir: File?) {
        val firstFailure = try {
            recordDocuments.overwriteWith(path, local)
            return
        } catch (e: IOException) {
            Timber.e(e, "Failed to write %s back, retrying", local.name)
            e
        }
        try {
            recordDocuments.overwriteWith(path, local)
            return
        } catch (e: IOException) {
            e.addSuppressed(firstFailure)
            if (scratchDir != null) {
                keepRescueCopy(local, scratchDir, local.name) {
                    RescueOrigin(path, recordDocuments.length(path), recordDocuments.lastModified(path))
                }
            } else {
                Timber.e("No scratch storage to keep the only complete copy of %s in", local.name)
            }
            throw e
        }
    }

    override fun markAsRecordDeleted(path: String): String? {
        return markFileAsDeleted(File(path))?.absolutePath
    }

    override fun unmarkRecordAsDeleted(path: String): String? {
        return unmarkFileAsDeleted(File(path))?.absolutePath
    }

    override fun renameFile(path: String, newName: String): String? {
        if (isDocumentPath(path)) {
            val extension = recordDocuments.name(path)?.substringAfterLast('.', missingDelimiterValue = "")
                ?: return null
            val displayName = if (extension.isEmpty()) newName else "$newName.$extension"
            return recordDocuments.rename(path, displayName)
        }
        return renameFileWithExtension(File(path), newName)?.absolutePath
    }

    @SuppressLint("UsableSpace")
    override fun getAvailableSpace(): Long {
        val dir = getRecordingDir() ?: return 0
        if (dir.isDirectory) return dir.usableSpace
        // Deleted or replaced by a file since it was resolved: a missing directory has no usable
        // space, and recording would be refused as if the disk were full. Resolved again, it is
        // recreated, or recording falls back to private storage.
        Timber.w("Recording dir %s is gone, resolving it again", dir)
        invalidateRecordingDir()
        return getRecordingDir()?.usableSpace ?: 0
    }

    override fun requestSystemMoreMemory(context: Context, file: File, requiredSpace: Long) {
        requestAllocateSpace(context, file, requiredSpace)
    }
}
