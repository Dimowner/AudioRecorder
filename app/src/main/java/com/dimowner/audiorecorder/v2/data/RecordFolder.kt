package com.dimowner.audiorecorder.v2.data

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.io.File

/** Authority of the system's local storage provider, whose document ids are volume paths. */
private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

private const val PRIMARY_VOLUME = "primary"

/**
 * Document-id prefixes of the folders that the system's file manager refuses to browse from
 * Android 11 on: other apps' data and media directories, this app's own included.
 */
private val RESTRICTED_APP_DIRS = listOf("Android/data", "Android/obb")

/**
 * Where a file manager is to be pointed to show the folder a recording is in.
 *
 * @property folderUri Document Uri of the folder, in the form the system's documents UI opens.
 * @property folderDir The same folder as a directory on the filesystem, or null when it has none
 * that is known; lets the caller tell a folder that is gone from one that merely cannot be shown.
 * @property needsGrant Whether [folderUri] is readable only through the app's own grant on the
 * folder the user picked, so the file manager has to be handed that access along with it.
 */
class RecordFolder(val folderUri: Uri, val folderDir: File?, val needsGrant: Boolean)

/**
 * The folder holding the recording at [path], a `Record.path`, or null when no file manager can
 * show it: it is outside shared storage, or in an app's data directory that the documents UI hides
 * from Android 11 on ([sdkInt]).
 *
 * @param primaryRoot Root of the primary shared storage volume.
 */
fun resolveRecordFolder(
    path: String,
    sdkInt: Int = Build.VERSION.SDK_INT,
    primaryRoot: File = Environment.getExternalStorageDirectory(),
): RecordFolder? =
    if (isDocumentPath(path)) documentFolder(path, primaryRoot) else fileFolder(path, sdkInt, primaryRoot)

/** A recording in a folder the user picked: its document Uri says where it sits. */
private fun documentFolder(path: String, primaryRoot: File): RecordFolder? {
    val uri = path.toUri()
    val authority = uri.authority ?: return null
    val documentId = try {
        DocumentsContract.getDocumentId(uri)
    } catch (e: IllegalArgumentException) {
        return null
    }
    if (authority == EXTERNAL_STORAGE_AUTHORITY) {
        val folderId = parentDocumentId(documentId)
        return RecordFolder(
            folderUri = DocumentsContract.buildDocumentUri(authority, folderId),
            folderDir = documentIdToFile(folderId, primaryRoot),
            needsGrant = false,
        )
    }
    // Other providers build opaque ids, so the parent cannot be derived; the picked folder itself
    // is the nearest one that is known.
    val treeUri = try {
        DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(uri))
    } catch (e: IllegalArgumentException) {
        return null
    }
    return RecordFolder(
        folderUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        ),
        folderDir = null,
        needsGrant = true,
    )
}

/** A recording at an absolute path. */
private fun fileFolder(path: String, sdkInt: Int, primaryRoot: File): RecordFolder? {
    val documentId = fileToDocumentId(path, primaryRoot) ?: return null
    val folderId = parentDocumentId(documentId)
    if (sdkInt >= Build.VERSION_CODES.R && isRestrictedAppDir(folderId)) return null
    return RecordFolder(
        folderUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, folderId),
        folderDir = File(path).parentFile,
        needsGrant = false,
    )
}

/** `primary:Music/Rec/a.m4a` → `primary:Music/Rec`; a file at the volume root → `primary:`. */
internal fun parentDocumentId(documentId: String): String {
    val volume = documentId.substringBefore(':')
    val relative = documentId.substringAfter(':', missingDelimiterValue = "")
    return "$volume:${relative.substringBeforeLast('/', missingDelimiterValue = "")}"
}

internal fun isRestrictedAppDir(documentId: String): Boolean {
    val relative = documentId.substringAfter(':', missingDelimiterValue = "")
    return RESTRICTED_APP_DIRS.any { relative == it || relative.startsWith("$it/") }
}

/**
 * The document id the system's local storage provider gives the file at [path]: the volume, a
 * colon, then the path on that volume. Null for a path outside shared storage.
 */
internal fun fileToDocumentId(path: String, primaryRoot: File): String? {
    val root = primaryRoot.path.trimEnd('/')
    // /sdcard, /storage/self/primary and the like are aliases of the primary volume's root.
    val primaryAliases = listOf(root, "/sdcard", "/mnt/sdcard", "/storage/self/primary", "/storage/emulated/0")
    primaryAliases.firstOrNull { path == it || path.startsWith("$it/") }?.let { alias ->
        return "$PRIMARY_VOLUME:${path.removePrefix(alias).trim('/')}"
    }
    // A removable volume: /storage/<volume id>/...
    val match = Regex("^/storage/([A-Za-z0-9-]+)(?:/(.*))?$").matchEntire(path) ?: return null
    val volume = match.groupValues[1]
    if (volume == "emulated" || volume == "self") return null
    return "$volume:${match.groupValues[2].trim('/')}"
}

/** Inverse of [fileToDocumentId], for a folder; null for a volume it does not know the mount of. */
internal fun documentIdToFile(documentId: String, primaryRoot: File): File? {
    val volume = documentId.substringBefore(':')
    val relative = documentId.substringAfter(':', missingDelimiterValue = "")
    val root = if (volume == PRIMARY_VOLUME) primaryRoot else File("/storage/$volume")
    return if (relative.isEmpty()) root else File(root, relative)
}
