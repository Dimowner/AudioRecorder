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

package com.dimowner.audiorecorder.v2.data.extensions

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.v2.DefaultValues.DELETED_RECORD_MARK
import timber.log.Timber
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

private const val RETRY_COUNT = 3

/** Name of the private sub-directory used for intermediate files, see [getScratchDir]. */
private const val SCRATCH_DIR = "scratch"

/**
 * Create a file.
 * Also create parent directories if they are not exist.
 * If file with specified name already exists, add suffix (-1 or -2 or -3...) to the file name.
 *
 * Does not log a failure. Shared storage refusing a name is expected in some places (see
 * [isAcceptedInAudioCollection]) and a fault in others, so the caller decides how to report it.
 *
 * @param directory Path to directory.
 * @param fileName File name.
 */
@Throws(IOException::class)
fun createFile(directory: File, fileName: String): File {
    if (!directory.exists()) {
        directory.mkdirs() // Create the directory if it doesn't exist
    }

    val baseName = fileName.substringBeforeLast('.')
    val extension = fileName.substringAfterLast('.', missingDelimiterValue = "")
    var newFileName = fileName
    var suffix = 1

    // Check if the file with the same name already exists. In shared storage this also sees a file
    // the app cannot read, such as one an earlier install left, so such a name is skipped as well.
    while (File(directory, newFileName).exists()) {
        // Append a numeric suffix to the file name
        newFileName = if (extension.isEmpty()) "$baseName-$suffix" else "$baseName-$suffix.$extension"
        suffix++
    }

    val file = File(directory, newFileName)
    val isCreated = file.createNewFile()
    try {
        file.verifyCanReadWrite()
    } catch (e: IOException) {
        // An empty file nobody can use would only push the next try to a -1 suffix.
        if (isCreated) file.delete()
        throw e
    }
    return file
}

@Throws(IOException::class)
fun File.verifyCanReadWrite() {
    if (!this.canRead()) {
        throw IOException("Can't read file")
    } else if (!this.canWrite()) {
        throw IOException("Can't write file")
    }
}

fun deleteFileAndChildren(file: File): Boolean {
    if (!file.exists()) {
        // File doesn't exist, so nothing to delete
        return false
    }

    if (file.isDirectory) {
        // Recursively delete all files and subdirectories
        file.listFiles()?.forEach { child ->
            if (!deleteFileAndChildren(child)) {
                // Failed to delete a child file or directory
                return false
            }
        }
    }

    // Delete the current file or empty directory
    return file.delete()
}

/**
 * Rename a file
 * Example:
 * fileToRename: /data/Files/FileName.txt newName: RenamedFile
 * return: /data/Files/RenamedFile.txt
 * @param fileToRename File that needs to be renamed.
 * @param newName New file name
 * @return Renamed file
 */
fun renameFileWithExtension(fileToRename: File, newName: String): File? {
    if (!fileToRename.exists() || fileToRename.nameWithoutExtension == newName) {
        // Source file doesn't exist
        return null
    }

    // Keep the original extension; a name without one stays without one, rather than getting a
    // trailing dot.
    val originalExtension = fileToRename.extension
    val newFileName = if (originalExtension.isEmpty()) newName else "${newName}.$originalExtension"
    val newFile = File(fileToRename.parentFile, newFileName)

    // Try renaming the file up to 3 times
    repeat(RETRY_COUNT) {
        if (fileToRename.renameTo(newFile)) {
            return newFile
        }
    }
    return null
}

fun markFileAsDeleted(file: File): File? {
    if (!file.exists()) {
        // File doesn't exist, so nothing to mark as deleted
        return null
    }

    val trashSuffix = DELETED_RECORD_MARK
    val originalName = file.name
    val trashName = "${originalName.removeSuffix(trashSuffix)}$trashSuffix"

    val trashFile = File(file.parentFile, trashName)

    // Rename the file to move it to the trash
    repeat(RETRY_COUNT) {
        if (file.renameTo(trashFile)) {
            return trashFile
        }
    }
    return null
}

fun unmarkFileAsDeleted(trashFile: File): File? {
    if (!trashFile.exists()) {
        // Trash file doesn't exist, nothing to unmark
        return null
    }

    val trashSuffix = DELETED_RECORD_MARK
    val originalName = trashFile.name.removeSuffix(trashSuffix)
    val restoredFile = File(trashFile.parentFile, originalName)

    // Rename the trash file back to its original name
    if (!trashFile.renameTo(restoredFile)) {
        if (!trashFile.renameTo(restoredFile)) {
            return if (trashFile.renameTo(restoredFile)) {
                restoredFile
            } else {
                null
            }
        }
    }
    return restoredFile
}

@SuppressLint("SdCardPath")
fun getPrivateMusicStorageDir(context: Context, directoryName: String): File? {
    // Get the app-specific directory for music files
    val musicDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        ?: context.filesDir // Fallback to internal storage if external storage is not available

    val directory = File(musicDir, directoryName)
    // Create the directory if it doesn't exist
    val result: File? = if (!directory.exists() && !directory.mkdirs()) {
        //App dir now is not available.
        //If nothing helped then hardcode recording dir
        val lastResortDirectory = File("/data/data/${context.packageName}/files/$directoryName")
        if (!lastResortDirectory.exists() && !lastResortDirectory.mkdirs()) {
            null
        } else {
            lastResortDirectory
        }
    } else {
        directory
    }
    return result
}

/**
 * The shared-storage directory recordings are written to for
 * [com.dimowner.audiorecorder.v2.data.model.StorageLocation.PublicRecordings].
 *
 * Unlike [getPrivateMusicStorageDir] this directory is not part of the app's installation, so its
 * contents survive an uninstall and a "Clear data". `Recordings/` only exists from API 31 onwards,
 * so below that the app's folder goes under `Music/`.
 *
 * Returns null when the directory could not be created — the caller is expected to fall back to
 * private storage rather than fail the recording.
 */
@Suppress("DEPRECATION")
fun getPublicRecordsStorageDir(): File? {
    val baseType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Environment.DIRECTORY_RECORDINGS
    } else {
        Environment.DIRECTORY_MUSIC
    }
    val base = try {
        Environment.getExternalStoragePublicDirectory(baseType)
    } catch (e: IllegalArgumentException) {
        Timber.e(e, "Unknown public storage directory type: %s", baseType)
        null
    } ?: return null

    val directory = File(base, AppConstants.APPLICATION_NAME)
    if (!directory.exists() && !directory.mkdirs()) {
        Timber.w("Failed to create public records dir: %s", directory.absolutePath)
        return null
    }
    return directory
}

/**
 * Companion to [getPublicRecordsStorageDir] for recordings that directory cannot hold, see
 * [isAcceptedInAudioCollection]. `Documents/` accepts any file type and, like `Recordings/`,
 * outlives an uninstall.
 *
 * Unlike [getPublicRecordsStorageDir] this does not create the directory: most users never record
 * a file that needs it, and an empty folder in their file browser would be noise. [createFile]
 * creates it on first use.
 */
@Suppress("DEPRECATION")
fun getPublicNonAudioStorageDir(): File? {
    val base = try {
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
    } catch (e: IllegalArgumentException) {
        Timber.e(e, "Unknown public storage directory type: %s", Environment.DIRECTORY_DOCUMENTS)
        null
    } ?: return null
    return File(base, AppConstants.APPLICATION_NAME)
}

/**
 * Whether shared storage takes a file called [fileName] in the audio directory, `Music/` or
 * `Recordings/` ([getPublicRecordsStorageDir]), going by its extension.
 *
 * From API 30 MediaProvider vets every file created in shared storage, and the audio directories
 * take audio types only: anything else fails with `EPERM` ("Operation not permitted") from
 * `createNewFile()`. That covers video (`.3gp`, which is `video/3gpp` however much of it is audio,
 * `.3gpp`, `.mp4`), an extension Android has no type for (V1's trash name `<name>.m4a.del`, `.tmp`)
 * and a name without an extension. Such files belong in [getPublicNonAudioStorageDir] instead.
 *
 * Asks [MimeTypeMap] rather than keeping a list of extensions, because that is what MediaProvider
 * asks, so the two cannot disagree on a device. Always true below API 30, where the file is
 * created without MediaProvider's say-so.
 */
fun isAcceptedInAudioCollection(fileName: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
    return sharedStorageMimeType(fileName)?.startsWith("audio/") == true
}

/**
 * The type MediaProvider gives a file called [fileName], going by its extension as it does, or
 * null for a name without an extension or with one Android has no type for.
 */
private fun sharedStorageMimeType(fileName: String): String? {
    val extension = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    if (extension.isEmpty()) return null
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
}

/**
 * Characters shared storage refuses in a file name, in every folder: those FAT cannot hold, and
 * control characters. A `/` cannot be part of a name anywhere.
 */
private val SHARED_STORAGE_REFUSED_CHARS = Regex("[\"*:<>?\\\\|\\u0000-\\u001F\\u007F]")

/**
 * [fileName] with every character shared storage refuses (`" * : < > ? \ |` and control
 * characters) replaced by `_`.
 *
 * From API 30 MediaProvider refuses such a name with `EPERM`, in `Documents/` as much as in the
 * audio directories, while the app's private storage takes it. A recording renamed to
 * `Meeting 10:30?` while it was there could otherwise never be moved into shared storage.
 */
fun sharedStorageSafeName(fileName: String): String =
    fileName.replace(SHARED_STORAGE_REFUSED_CHARS, "_")

/**
 * The file name, without its extension, of a record the user renames to [name]: the name as
 * typed, with every character [sharedStorageSafeName] replaces and `/` put as `_`. The record's
 * `name` keeps what was typed.
 *
 * The rename dialog takes any character, and shared storage refuses a file name with one of
 * those from API 30, so "Meeting 10:30?" could not be given to a recording there. Private storage
 * takes it, but the file would then need another name when it is moved into shared storage, so
 * every location gets the same file name.
 */
fun recordFileBaseName(name: String): String =
    sharedStorageSafeName(name).replace('/', '_')

/**
 * Probes whether the app can really create and delete files in [directory].
 *
 * `mkdirs()` returning true is not sufficient on shared storage: the directory can already exist
 * while writes are still refused — Android 10 without legacy storage, a revoked permission, a
 * read-only volume, or a device whose MediaProvider rejects the location. Recording would then fail
 * at the worst possible moment, so the location is verified before it is handed out.
 *
 * The probe name is dot-prefixed to keep it out of media scans and carries an audio extension
 * because MediaProvider validates a file's extension against the collection it is created in.
 */
fun canCreateFilesIn(directory: File): Boolean {
    val probe = File(directory, ".probe.m4a")
    return try {
        if (probe.exists()) {
            // Left behind by an interrupted probe; a stale file would fail createNewFile() below.
            probe.delete()
        }
        probe.createNewFile() && probe.canRead() && probe.canWrite()
    } catch (e: IOException) {
        Timber.w(e, "Directory is not writable: %s", directory.absolutePath)
        false
    } catch (e: SecurityException) {
        Timber.w(e, "Not allowed to write into: %s", directory.absolutePath)
        false
    } finally {
        probe.delete()
    }
}

/**
 * Whether the app holds the permission needed to write into shared storage on this API level.
 *
 * Up to API 29 a public folder is unreachable without `WRITE_EXTERNAL_STORAGE`; from API 30
 * MediaProvider grants an app write access to the files it creates itself and the permission
 * stopped conferring anything. Always true there, so callers need no version check of their own.
 */
fun hasSharedStorageWritePermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) return true
    @Suppress("DEPRECATION")
    return ContextCompat.checkSelfPermission(
        context, Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED
}

/**
 * The permission that lets the app read audio files in shared storage that it does not own:
 * `READ_MEDIA_AUDIO` from API 33, `READ_EXTERNAL_STORAGE` below.
 *
 * From API 30 MediaProvider lets an app open the files it created itself and no others. A file
 * stops being the app's own when its MediaStore row is made again by someone else: a scan of it
 * leaves the row without an owner, another app copying it over makes that app the owner. On a
 * Pixel on Android 11, renaming it in Files by Google makes Files its owner; on Android 12
 * (Samsung) a rename in the documents UI keeps the owner. The recording is still in its place, and only this
 * permission opens it, for the file types it covers: see [isOpenedBySharedAudioReadPermission].
 */
fun sharedAudioReadPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

/** Whether the app holds [sharedAudioReadPermission]. */
fun hasSharedAudioReadPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, sharedAudioReadPermission()) == PackageManager.PERMISSION_GRANTED

/**
 * Whether [sharedAudioReadPermission] lets the app open a file called [fileName] in shared storage
 * that it does not own. MediaProvider goes by the file's type, which it takes from the extension
 * (see [isAcceptedInAudioCollection]). From API 33 `READ_MEDIA_AUDIO` opens audio files only, not a
 * `.3gp`, which is video to MediaProvider; only `READ_MEDIA_VIDEO` would, and an audio recorder
 * does not ask for that. On API 30 to 32 `READ_EXTERNAL_STORAGE` opens audio, video and images,
 * and no other file: not `.m4a.del`, not a name without an extension. Below API 30 it opens any
 * file.
 */
fun isOpenedBySharedAudioReadPermission(fileName: String): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
    val mimeType = sharedStorageMimeType(fileName) ?: return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        mimeType.startsWith("audio/")
    } else {
        mimeType.startsWith("audio/") || mimeType.startsWith("video/") || mimeType.startsWith("image/")
    }
}

/**
 * Whether [file] is there but the app may not open it: opening it for reading fails with
 * `EACCES`. That is what MediaProvider answers for a file in shared storage the app does not own
 * and has no read permission for, see [sharedAudioReadPermission]; [File.exists] still says yes.
 * False for a file that opens, and for one that is not there.
 */
fun isReadAccessDenied(file: File): Boolean =
    try {
        FileInputStream(file).close()
        false
    } catch (e: FileNotFoundException) {
        // Android: "<path>: open failed: EACCES (Permission denied)", the JVM: "<path> (Permission denied)".
        val message = e.message.orEmpty()
        message.contains("EACCES") || message.contains("(Permission denied)")
    } catch (e: SecurityException) {
        Timber.w(e, "Not allowed to read %s", file.name)
        true
    } catch (e: IOException) {
        // Opened, so it can be read; only closing it failed.
        false
    }

/**
 * Private directory for intermediate files: PCM buffers, tag-rewrite temporaries, AAC frame index
 * sidecars and crash-recovery scratch files.
 *
 * These deliberately do **not** live next to the recording. Once recordings are in shared storage,
 * MediaProvider validates each new file's extension against the collection it is created in and
 * rejects anything that is not audio, which covers `.pcm`, `.aacidx` and `.tmp`. Scratch files are
 * also pure implementation detail and have no business showing up in the user's file browser.
 *
 * Kept on external storage rather than in `cacheDir` so that large PCM intermediates land on the
 * same, roomier volume as the recordings, and so the system does not reclaim them mid-operation.
 */
fun getScratchDir(context: Context): File? {
    val base = context.getExternalFilesDir(null) ?: context.filesDir ?: return null
    val directory = File(base, SCRATCH_DIR)
    if (!directory.exists() && !directory.mkdirs()) {
        Timber.w("Failed to create scratch dir: %s", directory.absolutePath)
        return null
    }
    return directory
}

/**
 * Request system for free space. Call this function request system clear cached files
 * belonging to other apps (as needed) to meet request.
 * */
fun requestAllocateSpace(context: Context, file: File, requiredSpace: Long) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val parcelFileDescriptor: ParcelFileDescriptor? =
            context.contentResolver.openFileDescriptor(file.toUri(), "r")
        try {
            storageManager.allocateBytes(parcelFileDescriptor?.fileDescriptor, requiredSpace)
        } catch (e: IOException) {
            Timber.e(e)
        }
        parcelFileDescriptor?.close()
    }
}

/**
 * Copies [fileToCopy] into [newFile], returning `true` when any bytes were written.
 *
 * Propagates [IOException] (e.g. an out-of-space `ENOSPC` failure) so the caller can react to it
 * instead of it being silently reported as an empty copy.
 *
 * @param fileToCopy The source FileDescriptor to copy from.
 * @param newFile The destination File to copy to.
 * @return true if the copy was successful and bytes were copied, false otherwise.
 */
@Throws(IOException::class)
fun copyFile(fileToCopy: FileDescriptor, newFile: File): Boolean {
    return FileInputStream(fileToCopy).use { inputStream ->
        FileOutputStream(newFile).use { outputStream ->
            val bytesCopied = inputStream.copyTo(outputStream)
            bytesCopied > 0
        }
    }
}

fun isFileExists(path: String): Boolean {
    return File(path).exists()
}
