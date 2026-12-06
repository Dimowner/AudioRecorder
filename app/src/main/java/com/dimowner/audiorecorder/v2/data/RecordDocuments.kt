package com.dimowner.audiorecorder.v2.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

/** Prefix of a `Record.path` that holds a SAF document Uri rather than a filesystem path. */
private const val CONTENT_PREFIX = "${ContentResolver.SCHEME_CONTENT}://"

/** Path segment that introduces the document id in a SAF document Uri. */
private const val DOCUMENT_SEGMENT = "/document/"

/** Authority of the system's local storage provider, whose ids are volume paths. */
private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

/** Authority of the system's downloads provider. */
private const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"

/**
 * Prefix of a downloads provider document id that is a filesystem path, which it uses for a
 * folder inside Downloads: `raw:/storage/emulated/0/Download/Rec`.
 */
private const val RAW_DOCUMENT_PREFIX = "raw:"

/** Volume part of a local storage provider's document id for the device's own storage. */
private const val PRIMARY_VOLUME = "primary"

/** Volume part of the local storage provider's id for the Documents root, on the device's own storage. */
private const val HOME_VOLUME = "home"

/** Highest `-N` suffix tried before giving up on finding a free name in a folder. */
private const val MAX_NAME_ATTEMPTS = 1000

/** Read and write — what the app needs, and asks to keep, on a picked folder. */
private const val TREE_PERMISSION_FLAGS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** How long a folder grant just taken is kept, see [RecordDocuments.releaseAccessExcept]. */
private const val RECENT_GRANT_MILLIS = 5 * 60 * 1000L

/**
 * Whether [path] — a `Record.path` — is a SAF document Uri, i.e. a recording kept in a folder the
 * user picked, rather than an absolute filesystem path.
 */
fun isDocumentPath(path: String): Boolean = path.startsWith(CONTENT_PREFIX)

/**
 * The Uri to open the recording at this `Record.path` with: a `file` Uri for an absolute
 * filesystem path, the Uri itself for a document Uri. Null for an empty path.
 *
 * Decided by the shape of the string, never by parsing it first: `Uri.parse` takes everything
 * before the first `:` as the scheme, so `/storage/…/Song: Live.m4a` would come out with the
 * scheme `/storage/…/Song`, and ExoPlayer would hand it to its HTTP source.
 */
fun String.toPlayableUri(): Uri? = when {
    isEmpty() -> null
    startsWith("/") -> Uri.fromFile(File(this))
    else -> toUri()
}

/**
 * Human-readable form of a `Record.path`, for the info and lost-records screens.
 *
 * A filesystem path is returned as-is. A document Uri is reduced to its document id, which the
 * system's local storage provider builds from the volume and the path on it:
 * `primary:Music/Rec/a.m4a` for the device's own storage, `1A2B-3C4D:Rec/a.m4a` for an SD card.
 * When [volumeDirectory] knows where that volume is mounted, the result is the full path a file
 * manager shows — `/storage/emulated/0/Music/Rec/a.m4a`, `/storage/1A2B-3C4D/Rec/a.m4a`. Without
 * it the device's own storage is left out (`Music/Rec/a.m4a`) and another volume keeps its id.
 * A folder inside Downloads picked through the downloads provider has the full path for an id
 * (`raw:/storage/emulated/0/Download/Rec/a.m4a`), shown without its `raw:` prefix. Other providers
 * use opaque ids; they are shown decoded but unchanged. Pure string handling, so that it stays
 * usable from plain JVM tests.
 */
fun displayRecordPath(path: String, volumeDirectory: (volumeId: String) -> String? = { null }): String {
    if (!isDocumentPath(path)) return path
    val documentId = path.substringAfterLast(DOCUMENT_SEGMENT, missingDelimiterValue = "")
        .ifEmpty { return path }
    val decoded = try {
        URLDecoder.decode(documentId, Charsets.UTF_8.name())
    } catch (e: IllegalArgumentException) {
        return path
    }
    if (path.startsWith("$CONTENT_PREFIX$DOWNLOADS_AUTHORITY/")) rawPathOf(decoded)?.let { return it }
    val primaryPath = decoded.takeIf { it.startsWith("$PRIMARY_VOLUME:") }
        ?.removePrefix("$PRIMARY_VOLUME:")
    if (!path.startsWith("$CONTENT_PREFIX$EXTERNAL_STORAGE_AUTHORITY/")) return primaryPath ?: decoded
    return pathUnderVolume(decoded, volumeDirectory) ?: primaryPath ?: decoded
}

/** The filesystem path in the downloads provider's `raw:` document id [documentId]; null for others. */
private fun rawPathOf(documentId: String): String? =
    documentId.takeIf { it.startsWith(RAW_DOCUMENT_PREFIX) }
        ?.removePrefix(RAW_DOCUMENT_PREFIX)
        ?.takeIf { it.startsWith("/") }

/**
 * The local storage provider's document id [documentId] (`volume:path on it`) as a full path under
 * the volume's directory; null when it names no volume or [volumeDirectory] does not know it.
 */
private fun pathUnderVolume(documentId: String, volumeDirectory: (volumeId: String) -> String?): String? {
    val volumeId = documentId.substringBefore(':', missingDelimiterValue = "")
    if (volumeId.isEmpty() || '/' in volumeId) return null
    val directory = volumeDirectory(volumeId)?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
    val pathOnVolume = documentId.substringAfter(':')
    return if (pathOnVolume.isEmpty()) directory else "$directory/$pathOnVolume"
}

/**
 * [displayRecordPath] as the full path a file manager shows: `/storage/emulated/0/…` for the
 * device's own storage, `/storage/1A2B-3C4D/…` for an SD card or USB drive, also when it is not
 * inserted.
 */
fun displayRecordPath(context: Context, path: String): String =
    displayRecordPath(path) { volumeId -> storageVolumeDirectory(context, volumeId) }

/**
 * Where the storage volume [volumeId] (`primary`, or a volume's uuid) is mounted. Asks the system
 * on API 30+; when it does not list the volume, or fails, falls back to where Android mounts it:
 * the external storage directory for `primary`, `/storage/<uuid>` for another volume.
 */
@Suppress("DEPRECATION")
private fun storageVolumeDirectory(context: Context, volumeId: String): String {
    val listed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        try {
            val storageManager = context.getSystemService(StorageManager::class.java)
            val volume = if (volumeId == PRIMARY_VOLUME) {
                storageManager?.primaryStorageVolume
            } else {
                storageManager?.storageVolumes?.firstOrNull { it.uuid.equals(volumeId, ignoreCase = true) }
            }
            volume?.directory?.path
        } catch (e: Exception) {
            Timber.w(e, "Could not find where storage volume %s is mounted", volumeId)
            null
        }
    } else null
    return listed ?: if (volumeId == PRIMARY_VOLUME) {
        Environment.getExternalStorageDirectory().path
    } else {
        "/storage/$volumeId"
    }
}

/**
 * Storage Access Framework operations on recordings kept in a user-picked folder
 * ([com.dimowner.audiorecorder.v2.data.model.StorageLocation.CustomFolder]).
 *
 * Such a recording's `Record.path` is a document Uri built under the folder's tree Uri, so the
 * folder it belongs to can always be read back from the path itself — see [treeUriOf]. Every
 * method is safe to call with a revoked grant or an unmounted volume: it reports failure rather
 * than throwing, since a missing SD card is not a programming error.
 */
@Singleton
class RecordDocuments @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    /** Whether a recording in a picked folder is there, see [presence]. */
    enum class Presence {
        /** The document answers. */
        PRESENT,

        /** Gone: its folder answers without it, or the folder itself is gone. A lost recording. */
        MISSING,

        /**
         * Its folder cannot be asked right now, and the recording is very likely still there. Not
         * lost, but it cannot be opened either.
         */
        OUT_OF_REACH,
    }

    /** What a folder with the grant held said when asked for itself, see [askFolder]. */
    private enum class FolderAnswer {
        /** It answered, as a folder. */
        FOLDER,

        /** The provider has no folder there: no answer, or one that is not a folder. */
        NOT_FOUND,

        /** The question failed; nothing is known. */
        FAILED,
    }

    private val resolver: ContentResolver get() = context.contentResolver

    /**
     * The state of the storage volume [volumeId] (`primary`, or a volume's uuid) as an
     * [Environment] `MEDIA_*` value, or null when the system does not list it. A seam, so tests
     * can take an SD card out.
     */
    internal var volumeState: (volumeId: String) -> String? = { readVolumeState(it) }

    /**
     * Keeps read and write access to [treeUri] across restarts. Must be called with the Uri the
     * folder picker just returned; a grant not taken then is gone once the activity finishes.
     *
     * @return false when the provider refused to persist the grant.
     */
    fun takePersistableAccess(treeUri: Uri): Boolean = try {
        resolver.takePersistableUriPermission(treeUri, TREE_PERMISSION_FLAGS)
        true
    } catch (e: SecurityException) {
        Timber.w(e, "Could not persist access to %s", treeUri)
        false
    }

    /**
     * Gives up every persisted folder grant except those on the folders in [keep], tree Uris as
     * strings. The system caps how many an app may hold, and one left over from a folder the user
     * moved away from serves no purpose. The caller keeps every folder a record still points into,
     * see [com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.releaseUnusedFolderAccess].
     *
     * A grant taken in the last [RECENT_GRANT_MILLIS] is kept too. Settings and the storage
     * location prompt take the grant on a picked folder first, check it, and only then switch the
     * storage location to it. A release in between would not know that folder as the one in use.
     * A clock set back counts as recent, which keeps the grant.
     */
    fun releaseAccessExcept(keep: Set<String>) {
        val now = System.currentTimeMillis()
        for (permission in resolver.persistedUriPermissions) {
            val uri = permission.uri
            if (uri.toString() in keep || !DocumentsContract.isTreeUri(uri)) continue
            if (now - permission.persistedTime < RECENT_GRANT_MILLIS) continue
            try {
                resolver.releasePersistableUriPermission(uri, TREE_PERMISSION_FLAGS)
            } catch (e: SecurityException) {
                Timber.w(e, "Could not release access to %s", uri)
            }
        }
    }

    /**
     * Whether [treeUri] is on the device's own storage (internal, SD card, USB, Downloads). Cloud
     * providers such as Google Drive are rejected: they upload every recording on the spot, which
     * is far too slow to record to or play back from, and they can go offline.
     */
    fun isLocalFolder(treeUri: Uri): Boolean =
        treeUri.authority == EXTERNAL_STORAGE_AUTHORITY ||
            treeUri.authority == DOWNLOADS_AUTHORITY

    /** Whether the app still holds a persisted read and write grant on [treeUri]. */
    fun hasAccess(treeUri: String): Boolean = resolver.persistedUriPermissions.any {
        it.uri.toString() == treeUri && it.isReadPermission && it.isWritePermission
    }

    /**
     * Whether recordings can be published into [treeUri] right now: the grant is still held and
     * the folder exists and accepts new documents. Does not create anything.
     */
    fun isWritable(treeUri: String): Boolean {
        if (!hasAccess(treeUri)) return false
        return try {
            val folder = DocumentFile.fromTreeUri(context, treeUri.toUri())
            folder != null && folder.isDirectory && folder.canWrite()
        } catch (e: Exception) {
            Timber.w(e, "Could not query folder %s", treeUri)
            false
        }
    }

    /**
     * How Settings and the move notification name the folder [treeUri]; null when unreadable. A
     * folder on the device's storage or an SD card is named by its full path, the way a file
     * manager shows it and the way [displayRecordPath] shows a recording in it:
     * `/storage/emulated/0/Download/AudioRecorder/CustomMy1`. So is a folder inside Downloads picked
     * through the downloads provider, whose id is its path. Other providers' folders by their name.
     */
    fun folderLabel(treeUri: String): String? {
        val uri = treeUri.toUri()
        val documentId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: IllegalArgumentException) {
            return null
        }
        // A folder inside Downloads, picked through the downloads provider, has its path for an id.
        if (uri.authority == DOWNLOADS_AUTHORITY) rawPathOf(documentId)?.let { return it }
        // The local storage provider's ids are paths on the volume: the most telling label.
        if (uri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            pathUnderVolume(documentId) { storageVolumeDirectory(context, it) }?.let { return it }
            val path = documentId.substringAfter(':', missingDelimiterValue = "")
            val volume = documentId.substringBefore(':')
            return when {
                path.isNotEmpty() -> path
                volume == "primary" -> null
                else -> volume
            } ?: queryName(DocumentsContract.buildDocumentUriUsingTree(uri, documentId))
        }
        return queryName(DocumentsContract.buildDocumentUriUsingTree(uri, documentId))
    }

    /**
     * Whether [path] — a `Record.path` — is a document directly inside the folder [treeUri].
     * Compares the tree part of the Uri only, without asking the provider.
     */
    fun isIn(path: String, treeUri: String): Boolean {
        if (!isDocumentPath(path)) return false
        val tree = treeUriOf(path) ?: return false
        return tree == treeUri.toUri()
    }

    /**
     * The folder the document at [path] — a `Record.path` — belongs to, as a tree Uri string in the
     * form [hasAccess] compares against the app's grants; null for a path that names no folder.
     */
    fun folderOf(path: String): String? = treeUriOf(path)?.toString()

    /** The tree Uri a document Uri was built under, or null for a Uri that has none. */
    private fun treeUriOf(path: String): Uri? = try {
        val uri = path.toUri()
        DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri))
    } catch (e: IllegalArgumentException) {
        null
    }

    /**
     * Whether the folder holding the document at [path] can be reached right now: the grant is
     * still held and the folder answers. False for an SD card that is not mounted, and for a
     * folder renamed, moved or deleted outside the app. A document whose Uri names no folder
     * counts as reachable: there is nothing to check it against.
     */
    fun isFolderReachable(path: String): Boolean {
        val tree = treeUriOf(path) ?: return true
        return hasAccess(tree.toString()) && askFolder(tree) == FolderAnswer.FOLDER
    }

    /**
     * Whether the document at [path] is there. Lost only when that is known, because "Delete all"
     * on the lost records deletes their rows: [Presence.MISSING] when its folder answers without
     * it, or when the folder is gone for good, [Presence.OUT_OF_REACH] when the folder cannot be
     * asked right now.
     *
     * A folder is gone for good when:
     * - The app holds no grant on it. The app keeps the grant on every folder a record points
     *   into, see [com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMover.releaseUnusedFolderAccess],
     *   so this is one that 2.5.x gave up after the file was found gone, or a library restored
     *   from a backup on another device. Either way the file cannot be opened again unless the
     *   folder is picked again, which takes the grant back.
     * - It does not answer while the storage volume it is on is mounted: deleted, or renamed or
     *   moved outside the app, which look the same from here. Only an answer that there is no
     *   folder counts. A question that fails says nothing.
     *
     * Out of reach is everything else that does not answer: a folder on an SD card that is out,
     * whose volume is then not mounted, a provider that fails, a volume this cannot place. So is
     * the folder in use, [folderInUse], whatever the reason: Settings warns about that one, and
     * picking it again or putting it back brings its recordings back, which a "Delete all"
     * taken first would not.
     *
     * @param folderInUse tree Uri of the picked folder recordings go to now, or null when none is.
     */
    fun presence(path: String, folderInUse: String?): Presence {
        val tree = treeUriOf(path)
        if (tree != null && !hasAccess(tree.toString())) return ungrantedPresence(tree, folderInUse)
        if (queryExists(path)) return Presence.PRESENT
        // Asked only now, so a recording that is there costs no extra call.
        if (tree == null) return Presence.MISSING
        return when (folderState(tree, folderInUse)) {
            FolderState.REACHABLE, FolderState.GONE -> Presence.MISSING
            FolderState.OUT_OF_REACH -> Presence.OUT_OF_REACH
        }
    }

    /**
     * Whether the document at [path] is there or may be, by the rule of [presence]: only a
     * recording known to be gone is not. One out of reach counts as existing, since calling it
     * lost would invite the user to delete its database entry.
     */
    fun exists(path: String, folderInUse: String?): Boolean =
        presence(path, folderInUse) != Presence.MISSING

    /**
     * Those of [paths], document paths, whose document is gone, by the rule of [presence]. For a
     * whole list at once: [presence] asks for the grants and queries the document on every call,
     * two calls into other processes per recording, where this asks for the grants once and
     * lists each folder once. A document not found in its folder's listing, one in a subfolder
     * say, is still queried on its own before it counts as gone. A folder that cannot be listed
     * is asked once whether it is there at all, and its documents are all gone or none is.
     */
    fun missing(paths: Collection<String>, folderInUse: String?): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val granted = grantedTrees()
        val missing = HashSet<String>()
        for ((tree, inTree) in paths.groupBy { treeUriOf(it) }) {
            if (tree != null && tree.toString() !in granted) {
                if (ungrantedPresence(tree, folderInUse) == Presence.MISSING) missing += inTree
                continue
            }
            val children = tree?.let { listChildren(it) }
            if (tree != null && children == null) {
                val state = folderState(tree, folderInUse)
                if (state == FolderState.GONE) missing += inTree
                // One that answers but cannot be listed has its documents asked one by one below.
                if (state != FolderState.REACHABLE) continue
            }
            val childIds = children?.mapTo(HashSet()) { it.documentId }
            for (path in inTree) {
                val isListed = childIds != null && documentIdOf(path) in childIds
                if (!isListed && !queryExists(path)) missing.add(path)
            }
        }
        return missing
    }

    /** [presence] of a document in the folder [tree], which the app holds no grant on. */
    private fun ungrantedPresence(tree: Uri, folderInUse: String?): Presence =
        if (tree.toString() == folderInUse) Presence.OUT_OF_REACH else Presence.MISSING

    /** What [presence] makes of a folder, see there. */
    private enum class FolderState { REACHABLE, GONE, OUT_OF_REACH }

    /**
     * The state of the folder [tree], which the app holds the grant on, for a document of it that
     * did not answer. The volume is looked up only for a folder that is not there.
     */
    private fun folderState(tree: Uri, folderInUse: String?): FolderState = when (askFolder(tree)) {
        FolderAnswer.FOLDER -> FolderState.REACHABLE
        FolderAnswer.NOT_FOUND -> if (tree.toString() != folderInUse && isVolumeMounted(tree)) {
            FolderState.GONE
        } else {
            FolderState.OUT_OF_REACH
        }
        FolderAnswer.FAILED -> FolderState.OUT_OF_REACH
    }

    /**
     * Asks the folder [treeUri] for itself. Says nothing about the grant, see [hasAccess].
     *
     * The local storage provider says the same of a folder deleted from a volume as of any folder
     * on a volume that is not mounted: there is nothing there. So [FolderAnswer.NOT_FOUND] alone
     * does not make a folder gone, see [isVolumeMounted]. An answer that is not a folder is not
     * found either: whatever is at that place now, the folder is not.
     *
     * Asked through a [android.content.ContentProviderClient], not [ContentResolver.query]. A
     * documents provider answers a document that is not there with no cursor at all:
     * `DocumentsProvider.query` catches its own `FileNotFoundException` and returns null, which is
     * what the local storage provider does for a deleted or renamed folder. But
     * [ContentResolver.query] also returns null when it cannot reach the provider, and that says
     * nothing about the folder. A client tells the two apart: there is none when the provider
     * cannot be reached, and its query throws when the provider dies during the call.
     */
    private fun askFolder(treeUri: Uri): FolderAnswer = try {
        val folder = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        val client = resolver.acquireUnstableContentProviderClient(folder)
        if (client == null) {
            Timber.w("No provider answers for %s", treeUri)
            FolderAnswer.FAILED
        } else {
            client.use {
                it.query(
                    folder, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst() && cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        FolderAnswer.FOLDER
                    } else {
                        FolderAnswer.NOT_FOUND
                    }
                } ?: FolderAnswer.NOT_FOUND
            }
        }
    } catch (e: FileNotFoundException) {
        FolderAnswer.NOT_FOUND
    } catch (e: Exception) {
        Timber.w(e, "Could not reach %s", treeUri)
        FolderAnswer.FAILED
    }

    /**
     * Whether the storage volume holding the folder [treeUri] is mounted, so that the folder not
     * answering means it is not there. False whenever that is not known for sure: a volume the
     * system does not list, and a provider whose ids do not name their volume.
     */
    private fun isVolumeMounted(treeUri: Uri): Boolean {
        val volumeId = volumeIdOf(treeUri) ?: return false
        val state = volumeState(volumeId)
        return state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
    }

    /**
     * The storage volume the folder [treeUri] is on, `primary` or a volume's uuid, or null when its
     * Uri does not tell. The local storage provider starts its ids with the volume
     * (`1A2B-3C4D:Rec`); the downloads provider's `raw:` ids are paths, which Android mounts at
     * `/storage/emulated/<user>` for the device's own storage and `/storage/<uuid>` for others.
     */
    private fun volumeIdOf(treeUri: Uri): String? {
        val documentId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return when (treeUri.authority) {
            EXTERNAL_STORAGE_AUTHORITY -> documentId.substringBefore(':', missingDelimiterValue = "")
                .takeIf { it.isNotEmpty() && '/' !in it }
                ?.let { if (it == HOME_VOLUME) PRIMARY_VOLUME else it }
            DOWNLOADS_AUTHORITY -> rawPathOf(documentId)?.let { path ->
                val segments = path.split('/').filter { it.isNotEmpty() }
                when {
                    segments.size < 2 || segments[0] != "storage" -> null
                    segments[1] == "emulated" || segments[1] == "self" -> PRIMARY_VOLUME
                    else -> segments[1]
                }
            }
            else -> null
        }
    }

    /** The default [volumeState]: asks the system. */
    private fun readVolumeState(volumeId: String): String? = try {
        val storageManager = context.getSystemService(StorageManager::class.java)
        val volume = if (volumeId == PRIMARY_VOLUME) {
            storageManager?.primaryStorageVolume
        } else {
            storageManager?.storageVolumes?.firstOrNull { it.uuid.equals(volumeId, ignoreCase = true) }
        }
        volume?.state
    } catch (e: Exception) {
        Timber.w(e, "Could not read the state of storage volume %s", volumeId)
        null
    }

    /** Tree Uris the app holds a persisted read and write grant on, as strings. */
    private fun grantedTrees(): Set<String> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && it.isWritePermission }
        .mapTo(HashSet()) { it.uri.toString() }

    private fun documentIdOf(path: String): String? = try {
        DocumentsContract.getDocumentId(path.toUri())
    } catch (e: IllegalArgumentException) {
        null
    }

    /** One document directly inside a folder: its id and display name. */
    private class Child(val documentId: String, val displayName: String?)

    /**
     * Every document directly inside the folder [treeUri], in one query, or null when the folder
     * cannot be listed. [DocumentFile.listFiles] would do the same, but every `getName()` on what
     * it returns is another query.
     */
    private fun listChildren(treeUri: Uri): List<Child>? = try {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    add(Child(id, cursor.getString(1)))
                }
            }
        }
    } catch (e: Exception) {
        Timber.w(e, "Could not list %s", treeUri)
        null
    }

    /** Whether the document at [path] answers a query, with [exists]'s reading of failures. */
    private fun queryExists(path: String): Boolean {
        val uri = path.toUri()
        return try {
            resolver.query(
                uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
            )?.use { it.moveToFirst() } ?: false
        } catch (e: FileNotFoundException) {
            false
        } catch (e: IllegalArgumentException) {
            // Some providers report a missing document this way.
            false
        } catch (e: SecurityException) {
            Timber.w(e, "No access to %s", path)
            true
        } catch (e: Exception) {
            Timber.w(e, "Could not query %s", path)
            true
        }
    }

    /** Size in bytes of the document at [path], or -1 when it cannot be read. */
    fun length(path: String): Long = try {
        resolver.query(
            path.toUri(), arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
        } ?: -1L
    } catch (e: Exception) {
        Timber.w(e, "Could not read the size of %s", path)
        -1L
    }

    /** Last modification time of the document at [path] in epoch millis, or -1 when unknown. */
    fun lastModified(path: String): Long = try {
        resolver.query(
            path.toUri(), arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
        } ?: -1L
    } catch (e: Exception) {
        Timber.w(e, "Could not read the modification time of %s", path)
        -1L
    }

    /** Display name of the document at [path], extension included, or null when unreadable. */
    fun name(path: String): String? = queryName(path.toUri())

    private fun queryName(uri: Uri): String? = try {
        resolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (e: Exception) {
        Timber.w(e, "Could not read the name of %s", uri)
        null
    }

    /** Whether a document named [displayName] exists in the folder holding [path]. */
    fun siblingExists(path: String, displayName: String): Boolean {
        val tree = treeUriOf(path) ?: return false
        return displayName in childNames(tree)
    }

    /** Names of the documents directly inside [treeUri]; empty when it cannot be listed. */
    private fun childNames(treeUri: Uri): Set<String> =
        listChildren(treeUri)?.mapNotNullTo(HashSet()) { it.displayName } ?: emptySet()

    /**
     * Creates an empty document in [treeUri] named after [fileName], adding a `-1`, `-2`, …
     * suffix when the name is taken, the same way local recordings resolve a clash.
     *
     * @return the new document's Uri as a `Record.path`.
     * @throws IOException when the folder is unreachable or refuses the document.
     */
    @Throws(IOException::class)
    fun create(treeUri: String, fileName: String): String {
        val tree = treeUri.toUri()
        val parent = try {
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } catch (e: IllegalArgumentException) {
            throw IOException("Not a folder Uri: $treeUri", e)
        }
        val base = fileName.substringBeforeLast('.')
        val extension = fileName.substringAfterLast('.', missingDelimiterValue = "")
        val mime = mimeTypeOf(extension)
        // Listed once, not per name tried: a library of "Record-N" names would otherwise list the
        // whole folder hundreds of times for one new document.
        val taken = childNames(tree)
        for (attempt in 0..MAX_NAME_ATTEMPTS) {
            val candidate = when {
                attempt == 0 -> fileName
                extension.isEmpty() -> "$base-$attempt"
                else -> "$base-$attempt.$extension"
            }
            if (candidate in taken) continue
            val created = try {
                DocumentsContract.createDocument(resolver, parent, mime, candidate)
            } catch (e: SecurityException) {
                throw IOException("No access to $treeUri", e)
            } catch (e: Exception) {
                throw IOException("Could not create $candidate in $treeUri", e)
            } ?: throw IOException("Provider refused to create $candidate in $treeUri")
            val createdName = queryName(created)
            if (createdName != null && createdName != candidate) {
                // Some providers resolve a clash themselves ("name (1).m4a") or adjust the
                // extension to the MIME type. Either way the document is usable as created.
                Timber.d("Provider named %s as %s", candidate, createdName)
            }
            return created.toString()
        }
        throw IOException("No free name for $fileName in $treeUri")
    }

    /**
     * Renames the document at [path] to [displayName], extension included.
     *
     * @return the document's Uri after the rename — the local storage provider derives ids from
     * paths, so it usually changes — or null when the rename failed.
     */
    fun rename(path: String, displayName: String): String? = try {
        DocumentsContract.renameDocument(resolver, path.toUri(), displayName)?.toString()
    } catch (e: Exception) {
        Timber.e(e, "Could not rename %s to %s", path, displayName)
        null
    }

    /** Deletes the document at [path]. True also when it was already gone. */
    fun delete(path: String): Boolean = try {
        DocumentsContract.deleteDocument(resolver, path.toUri())
    } catch (e: FileNotFoundException) {
        true
    } catch (e: Exception) {
        Timber.e(e, "Could not delete %s", path)
        false
    }

    @Throws(IOException::class)
    fun openInput(path: String): InputStream = try {
        resolver.openInputStream(path.toUri())
    } catch (e: SecurityException) {
        throw IOException("No access to $path", e)
    } ?: throw IOException("Could not open $path")

    /** Opens the document at [path] for writing, truncating whatever it held. */
    @Throws(IOException::class)
    fun openOutput(path: String): OutputStream = try {
        // "wt", not "w": plain "w" does not truncate on every provider, which would leave the tail
        // of a longer previous version behind a shorter new one.
        resolver.openOutputStream(path.toUri(), "wt")
    } catch (e: SecurityException) {
        throw IOException("No access to $path", e)
    } ?: throw IOException("Could not open $path for writing")

    /** Copies the document at [path] into [target], overwriting it. */
    @Throws(IOException::class)
    fun copyTo(path: String, target: File) {
        openInput(path).buffered().use { input ->
            target.outputStream().buffered().use { output -> input.copyTo(output) }
        }
    }

    /** Replaces the content of the document at [path] with [source]. */
    @Throws(IOException::class)
    fun overwriteWith(path: String, source: File) {
        source.inputStream().buffered().use { input ->
            openOutput(path).buffered().use { output -> input.copyTo(output) }
        }
    }

    /**
     * MIME type to create a document with. Only one the platform maps back to the same extension
     * is safe: the local storage provider appends the extension of any other type to the name, so
     * `a.opus` sent as `audio/opus` could come back as `a.opus.ogg`. Unknown extensions go as
     * `application/octet-stream`, which every provider stores under the name it was given.
     */
    private fun mimeTypeOf(extension: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
            ?: "application/octet-stream"
}
