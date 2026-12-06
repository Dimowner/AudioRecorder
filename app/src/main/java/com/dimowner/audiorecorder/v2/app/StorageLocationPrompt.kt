package com.dimowner.audiorecorder.v2.app

import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.model.StorageLocation

/**
 * Whether Home opens on the storage location prompt: on an install updated from a version without
 * the setting, until the user answers it with Cancel or Apply. [isPostponed] is a Back press on the
 * prompt: it closes the prompt without answering it, until the app is opened again.
 */
internal fun isStorageLocationPromptDue(prefs: PrefsV2, isPostponed: Boolean): Boolean =
    !prefs.isFirstRun && !prefs.isStorageLocationChosen && !isPostponed

/**
 * Whether a Back press on the prompt still holds in a recreated activity. It does only in the
 * process it was made in, identified by its start time: a rotation keeps the prompt closed, while
 * a task restored after the process was killed is the app being opened again, and shows it.
 *
 * @param postponedInProcessStartedAt start time of the process the prompt was postponed in, or
 * null when it was not postponed.
 */
internal fun isStorageLocationPromptStillPostponed(
    postponedInProcessStartedAt: Long?,
    processStartedAt: Long,
): Boolean = postponedInProcessStartedAt == processStartedAt

/**
 * Whether Home asks for `WRITE_EXTERNAL_STORAGE` on its own: the Recordings folder is chosen, the
 * recordings have not been moved there yet, the permission is missing ([hasPermission] is always
 * true from API 30), and the app has never asked. Asked once, not on every launch, so a user who
 * refused is not met by the system dialog each time the app opens. They keep recording into the
 * app folder, and Settings shows why with an "Allow access" button.
 */
internal fun isSharedStoragePermissionRequestDue(prefs: PrefsV2, hasPermission: Boolean): Boolean =
    !prefs.isRecordsStorageMigrated &&
        prefs.storageLocation == StorageLocation.PublicRecordings &&
        !hasPermission &&
        !prefs.isSharedStoragePermissionRequested
