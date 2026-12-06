package com.dimowner.audiorecorder.v2.data.model

/**
 * Where finished recordings are kept on the device.
 *
 * The distinction that matters to users is survivability: Android deletes everything under
 * `Android/data/<appId>/` when the app is uninstalled or its data is cleared, so recordings in
 * [Private] are gone for good in both cases. Recordings in [PublicRecordings] live in the device's
 * shared media storage and survive, and so do those in a [CustomFolder] the user picked.
 */
enum class StorageLocation(val value: String) {

    /**
     * App-specific external storage, `Android/data/<appId>/files/Music/records`.
     *
     * Invisible to other apps and reachable with no storage permission at any API level, but
     * **removed together with the app**. Kept as an opt-out for users who would rather their
     * recordings not appear in media apps and file browsers.
     */
    Private("private"),

    /**
     * A folder in shared media storage — `Recordings/AudioRecorder` on Android 12+, and
     * `Music/AudioRecorder` below that, since `Recordings/` only exists from API 31 onwards.
     *
     * Survives uninstall and "Clear data", which is the whole point. The trade-off is that the
     * recordings are visible to other apps, and that after a reinstall the app no longer owns the
     * files and has to ask for read access before it can list them again.
     */
    PublicRecordings("public_recordings"),

    /**
     * A folder the user picked through the Storage Access Framework, held as a persisted tree Uri
     * in [com.dimowner.audiorecorder.v2.data.PrefsV2.customStorageFolderUri]. Must be on the
     * device's own storage — internal, an SD card, a USB drive or Downloads. Cloud providers such
     * as Google Drive are rejected, see
     * [com.dimowner.audiorecorder.v2.data.RecordDocuments.isLocalFolder].
     *
     * A tree Uri cannot be turned into a `File`, while the recorders, the decoder, tag writing,
     * trimming and crash recovery all need one. So a recording is made in private storage as
     * usual and published into the folder once it is finished; from then on its `Record.path`
     * is a `content://` document Uri. See
     * [com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher].
     *
     * Survives uninstall, but the access grant does not: after a reinstall the user picks the same
     * folder again.
     */
    CustomFolder("custom_folder");

    /** Whether recordings in this location outlive an uninstall or a "Clear data". */
    val isDurable: Boolean
        get() = when (this) {
            Private -> false
            PublicRecordings -> true
            CustomFolder -> true
        }
}

fun String.convertToStorageLocation(): StorageLocation? {
    return if (this.equals(StorageLocation.Private.value, true)) StorageLocation.Private
    else if (this.equals(StorageLocation.PublicRecordings.value, true)) StorageLocation.PublicRecordings
    else if (this.equals(StorageLocation.CustomFolder.value, true)) StorageLocation.CustomFolder
    else null
}
