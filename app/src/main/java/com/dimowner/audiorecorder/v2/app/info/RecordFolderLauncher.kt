package com.dimowner.audiorecorder.v2.app.info

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import com.dimowner.audiorecorder.v2.data.RecordFolder
import com.dimowner.audiorecorder.v2.data.resolveRecordFolder
import timber.log.Timber

/** What came of asking a file manager to show a recording's folder. */
enum class OpenFolderResult {
    /** A file manager was started on the folder. */
    OPENED,

    /** The folder is not there any more. */
    FOLDER_MISSING,

    /** The folder exists but no file manager can show it, e.g. another app's data directory. */
    NOT_BROWSABLE,

    /** The device has no app that can show a folder. */
    NO_FILE_MANAGER,
}

/**
 * The intent that makes the system's documents UI — or any file manager that handles the same
 * folder mime type — open [folder].
 *
 * There is no intent that also selects a file in the folder: the platform offers none, so the
 * user lands on the folder and finds the recording by its name.
 */
internal fun openFolderIntent(folder: RecordFolder): Intent =
    Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(folder.folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
        if (folder.needsGrant) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

/**
 * Opens a file manager on the folder the recording at [path] (a `Record.path`) is in.
 *
 * Checks the folder first when it has a known place on the filesystem: asked for a folder that
 * does not exist, the documents UI quietly shows its start page instead, which reads as if the
 * recording were somewhere it is not.
 */
fun openRecordFolder(context: Context, path: String): OpenFolderResult {
    val folder = resolveRecordFolder(path) ?: return OpenFolderResult.NOT_BROWSABLE
    if (folder.folderDir?.isDirectory == false) return OpenFolderResult.FOLDER_MISSING
    val intent = openFolderIntent(folder)
    // Only an activity may start another one into its own task.
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        OpenFolderResult.OPENED
    } catch (e: ActivityNotFoundException) {
        Timber.w(e, "No file manager can show %s", folder.folderUri)
        OpenFolderResult.NO_FILE_MANAGER
    } catch (e: SecurityException) {
        Timber.w(e, "File manager was not allowed to show %s", folder.folderUri)
        OpenFolderResult.NOT_BROWSABLE
    }
}
