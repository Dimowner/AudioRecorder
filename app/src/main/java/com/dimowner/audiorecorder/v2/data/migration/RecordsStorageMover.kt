package com.dimowner.audiorecorder.v2.data.migration

import android.annotation.SuppressLint
import android.database.SQLException
import com.dimowner.audiorecorder.v2.audio.AacFrameIndex
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.audio.isOutOfSpace
import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsDestination
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import com.dimowner.audiorecorder.v2.data.isDocumentPath
import com.dimowner.audiorecorder.v2.data.extensions.createFile
import com.dimowner.audiorecorder.v2.data.extensions.sharedStorageSafeName
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

/** Headroom over the bytes of the file being copied, so the volume is not filled to the brim. */
private const val REQUIRED_SPACE_FACTOR = 1.1

/**
 * Records loaded from the database at a time. Each row carries its waveform `amps` array, so a
 * library of thousands loaded at once is a real out-of-memory risk on low-end devices.
 */
private const val PAGE_SIZE = 100

/**
 * Moves recordings between storage directories and keeps the database in step.
 *
 * Split out of [RecordsStorageMigrationService] because the ordering below is the part that has to
 * be right: the service around it is notification plumbing.
 */
@Singleton
class RecordsStorageMover @Inject constructor(
    private val recordDao: RecordDao,
    private val mediaStoreIndexer: MediaStoreIndexer,
    private val recordDocuments: RecordDocuments,
    private val moveJournal: MoveJournal,
    private val recordHolds: RecordHolds,
    private val tagScratchCleaner: TagScratchCleaner,
    private val scratchDirProvider: ScratchDirProvider,
    private val failureLedger: MoveFailureLedger,
) {

    /**
     * Serializes [move]. The migration service and [RecordsPublisher] both move records, and two
     * moves of the same record at once would each copy it and race to re-point its row. With one
     * move at a time, the second finds the source already gone and skips it. Also taken by
     * [releaseUnusedFolderAccess], which must not run while a move is still copying.
     */
    private val moveLock = Any()

    /** What happened to a single record. */
    enum class Outcome {
        /** The file was copied to the destination and the record now points at it. */
        MOVED,

        /**
         * Nothing to do: already at the destination, or the recording is lost — its file is gone,
         * or the picked folder it was in is, see [RecordDocuments.presence].
         */
        SKIPPED,

        /**
         * Still being recorded, paused mid-recording, held through [RecordHolds], or waiting for a
         * rescue copy to be written back over it; the run must be retried later.
         */
        DEFERRED,

        /** The destination has no room for this file right now; the run must be retried later. */
        NO_SPACE,

        /** The move failed. The record still points at a file that exists. */
        FAILED,

        /**
         * Left where it is, untouched: its move failed too often, see [MoveFailureLedger]. It
         * still plays from there.
         */
        PARKED,
    }

    /**
     * What happened to a single record, and where and why it failed when it did.
     *
     * @property failure set when [outcome] is [Outcome.FAILED].
     */
    class MoveResult(val outcome: Outcome, val failure: MoveFailure? = null)

    /**
     * One page of the library.
     *
     * @property scannedCount Records examined for this page, including those already in place.
     * @property pending Those of them whose file is not yet in the destination, and that are to
     * be moved.
     * @property parkedIds Those not in the destination that stay where they are, see
     * [Outcome.PARKED].
     */
    class Page(
        val scannedCount: Int,
        val pending: List<RecordEntity>,
        val parkedIds: List<Long> = emptyList(),
    )

    /** Size of the whole library, trash included — the total that [pendingPages] walks. */
    fun recordCount(): Int = recordDao.getAllRecordsIncludingTrashCount()

    /**
     * Gives up the grant on every picked folder except the one in use and those that records,
     * trash included, still point into. For after a run that moved everything it could, and for
     * app start, see [FolderAccessMaintenance].
     *
     * Such a run can still leave records in the folder the user moved away from: those whose
     * file was already gone, which it skips. Each keeps its folder's grant, as does every record
     * still waiting to be moved when this runs at app start. A record in a folder the app holds
     * no grant on counts as lost (see [RecordDocuments.presence]), so a grant given up too early
     * would make a recording that is fine lost for good, and one in a folder renamed outside the
     * app could not come back once the folder is renamed back.
     *
     * Runs under [moveLock]. A [RecordsPublisher] move into the old folder can still be copying
     * when the run that moved away from it finishes. Its row is re-pointed only at the end, so
     * releasing alongside it would give up the folder that record is about to live in. For the
     * same reason [folderInUse] is asked only once the lock is held: a copy can hold it for
     * minutes, and the user may pick another folder meanwhile.
     *
     * A copy a killed move left half-written is removed first, see [discardInterruptedCopy]. No
     * record points at it, so its folder can be among those given up, and once the grant is gone
     * the copy can never be deleted. A move does the same before it copies, but a run with nothing
     * to move makes no move, and at app start this runs before any move. A copy that could not be
     * removed keeps its folder's grant, so a later try can still remove it.
     *
     * Best effort. If the database cannot be read, every grant is kept: a grant kept too long only
     * holds a slot until a later release, while one given up too early cannot be taken back. It
     * also does not fail the run, which has already moved everything and been marked done.
     *
     * @param folderInUse tree Uri of the picked folder in use, or null when none is.
     */
    fun releaseUnusedFolderAccess(folderInUse: () -> String?) = synchronized(moveLock) {
        val keep = try {
            discardInterruptedCopy()
            recordDao.getOneDocumentPathPerFolder()
                .mapNotNullTo(HashSet()) { recordDocuments.folderOf(it) }
        } catch (e: SQLException) {
            Timber.w(e, "Could not read the records, keeping every folder grant")
            return@synchronized
        }
        moveJournal.interrupted()?.let { recordDocuments.folderOf(it) }?.let { keep += it }
        folderInUse()?.let { keep += it }
        recordDocuments.releaseAccessExcept(keep)
    }

    /**
     * Walks the library [PAGE_SIZE] records at a time, so at most one page is in memory at once.
     * A page is yielded even when nothing on it needs moving, so the caller can report progress.
     *
     * Trash records are included: they are real files on disk and just as lost on uninstall.
     * Moving a record only rewrites its path, never its id, so the walk is unaffected by the moves
     * it drives. Parked records are not pending, see [Page.parkedIds].
     */
    fun pendingPages(destination: File): Sequence<Page> =
        pendingPages(RecordsDestination.Directory(destination))

    fun pendingPages(destination: RecordsDestination): Sequence<Page> = sequence {
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = recordDao.getRecordsPageAfterId(afterId, PAGE_SIZE)
            if (page.isEmpty()) break
            afterId = page.last().id
            val (parked, pending) = page.filter { !isIn(it.path, destination) }
                .partition { failureLedger.isParked(it.id) }
            yield(Page(page.size, pending, parked.map { it.id }))
            if (page.size < PAGE_SIZE) break
        }
    }

    /** Free bytes on the volume holding [dir]; a seam so tests can simulate a full disk. */
    @SuppressLint("UsableSpace")
    internal var usableSpace: (dir: File) -> Long = { it.usableSpace }

    fun move(record: RecordEntity, destination: File, inFlightRecordId: Long): Outcome =
        move(record, RecordsDestination.Directory(destination), inFlightRecordId)

    /**
     * Moves one record's file into [destination] and re-points its database row at the new path.
     *
     * The order is **copy → verify → update the database → delete the source**, and nothing else
     * will do. A crash between any two steps leaves the recording playable from one location or
     * the other, whereas updating the database first would leave rows pointing at files that do
     * not exist yet — and
     * [com.dimowner.audiorecorder.v2.data.extensions.isLostRecord] would then report the user's
     * whole library as lost. Failing after the copy deletes the copy, so a retry starts clean.
     *
     * A copy cut off by the process dying cannot delete itself, so the destination file is noted in
     * [moveJournal] before the first byte is written and the next move removes what it names; see
     * [discardInterruptedCopy].
     *
     * @param inFlightRecordId id of the recording currently being written, or -1 for none.
     */
    fun move(record: RecordEntity, destination: RecordsDestination, inFlightRecordId: Long): Outcome =
        moveDetailed(record, destination, inFlightRecordId).outcome

    /**
     * [move], telling where and why the move failed when it did, for [MoveFailureLedger]. A record
     * parked there is left where it is, whoever asks for the move.
     */
    fun moveDetailed(record: RecordEntity, destination: RecordsDestination, inFlightRecordId: Long): MoveResult =
        synchronized(moveLock) { moveLocked(record, destination, inFlightRecordId, isReread = false) }

    /** @param isReread whether [record] was just read again because its file was not at its path. */
    private fun moveLocked(
        record: RecordEntity,
        destination: RecordsDestination,
        inFlightRecordId: Long,
        isReread: Boolean,
    ): MoveResult {
        // First, before this move can pick a name: the leftover usually holds the very name this
        // record's copy is about to want, and would push it to a -1 suffix.
        discardInterruptedCopy()
        if (failureLedger.isParked(record.id)) {
            Timber.d("Record %d failed to move too often, leaving it where it is", record.id)
            return MoveResult(Outcome.PARKED)
        }
        val source = record.path
        val isSourceDocument = isDocumentPath(source)
        val presence = when {
            // The folder a run moves into is the folder in use.
            isSourceDocument -> recordDocuments.presence(
                source, folderInUse = (destination as? RecordsDestination.DocumentTree)?.treeUri,
            )
            File(source).exists() -> RecordDocuments.Presence.PRESENT
            else -> RecordDocuments.Presence.MISSING
        }
        if (presence == RecordDocuments.Presence.OUT_OF_REACH) {
            // Not lost, just out of reach — an unmounted SD card, a provider that fails. Failing
            // keeps the run unfinished, so it is retried once it is back.
            Timber.w("Record %d is in a folder the app cannot reach: %s", record.id, source)
            return failed(MoveStage.UNREACHABLE_FOLDER, record, destination, nameInPath(source))
        }
        if (presence == RecordDocuments.Presence.MISSING) {
            // The record may have been read before its row last changed. The storage migration
            // loads its records a page at a time, and a RecordsPublisher move that was copying when
            // a page was read re-points the row and deletes the file at the path read. Skipping it
            // would leave it in the picked folder for good, not where the user moved the library.
            if (!isReread) {
                val current = recordDao.getRecordById(record.id)
                if (current != null && current.path != source) {
                    Timber.d("Record %d moved since it was read, now at %s", record.id, current.path)
                    return moveLocked(current, destination, inFlightRecordId, isReread = true)
                }
            }
            // Already gone — lost before this migration ever ran, or its folder is gone for good.
            Timber.w("Record %d has no file at %s, nothing to move", record.id, record.path)
            return MoveResult(Outcome.SKIPPED)
        }
        if (isIn(source, destination)) {
            return MoveResult(Outcome.SKIPPED)
        }
        // Always deferred, however long its file has gone unwritten: a paused recording leaves
        // the file untouched while the recorder still holds it open, and moving it then would
        // lose everything recorded after resume. If the id is stale — a force-kill mid-recording
        // leaves it set — the record just waits for a later run, once a new recording clears it.
        if (record.id == inFlightRecordId) {
            Timber.d("Record %d is still being recorded, deferring", record.id)
            return MoveResult(Outcome.DEFERRED)
        }
        // Checked again where the row is re-pointed, which is what makes a hold safe to take at
        // any time; this early check only saves a copy that would be thrown away.
        if (recordHolds.isHeld(record.id)) {
            Timber.d("Record %d is held, deferring", record.id)
            return MoveResult(Outcome.DEFERRED)
        }
        // A rescue copy knows its recording only by path; moved, the recording would never get
        // its only complete version back. Moved once the copy has been written back over it.
        if (tagScratchCleaner.isRestorePending(source)) {
            Timber.w("Record %d waits for a rescue copy to be written back, deferring", record.id)
            return MoveResult(Outcome.DEFERRED)
        }
        val sourceLength = if (isSourceDocument) recordDocuments.length(source) else File(source).length()
        if (sourceLength < 0) {
            // A provider that reports no size leaves nothing to verify the copy against. Without
            // this, a document-to-document move would read -1 on both sides, call that a match and
            // delete a source it never checked.
            Timber.w("Record %d: the size of %s is unknown, cannot verify a copy", record.id, source)
            return failed(MoveStage.SIZE_UNKNOWN, record, destination, nameInPath(source))
        }
        // Checked per file, not for the whole library up front: each move deletes its source, and
        // the private and shared directories sit on the same volume, so every completed move frees
        // the space the next one needs. Only a single copy is ever outstanding at a time.
        // A picked folder's free space cannot be asked for; the copy fails on its own if it must.
        if (destination is RecordsDestination.Directory && !hasRoomFor(sourceLength, destination.dir)) {
            Timber.w("Not enough free space to move record %d (%d bytes)", record.id, sourceLength)
            return MoveResult(Outcome.NO_SPACE)
        }
        val sourceName = if (isSourceDocument) {
            recordDocuments.name(source) ?: run {
                Timber.w("Record %d: could not read the name of %s", record.id, source)
                return failed(MoveStage.READ_NAME, record, destination, nameInPath(source))
            }
        } else {
            File(source).name
        }

        var target: String? = null
        // How far the move got, for a failure to name; see MoveStage.
        var stage = MoveStage.CREATE
        return try {
            // Both kinds of destination resolve a name clash with a -1/-2 suffix rather than
            // overwriting.
            target = when (destination) {
                is RecordsDestination.Directory -> createTarget(record.id, destination, sourceName)
                is RecordsDestination.DocumentTree -> recordDocuments.create(destination.treeUri, sourceName)
            }
            moveJournal.begin(target)
            stage = MoveStage.COPY
            openSource(source).buffered().use { input ->
                openTarget(target).buffered().use { output -> input.copyTo(output) }
            }
            stage = MoveStage.VERIFY
            val targetLength = lengthOf(target)
            if (targetLength != sourceLength) {
                Timber.e(
                    "Copy of %s is %d bytes, expected %d",
                    sourceName, targetLength, sourceLength,
                )
                abandon(target)
                return failed(
                    stage, record, destination, sourceName,
                    detail = "copied $targetLength of $sourceLength bytes",
                )
            }
            stage = MoveStage.REPOINT
            // Under the hold lock: a hold taken during the copy means something is now working on
            // the file by its old path, and the copy is dropped instead. One taken after this sees
            // the new path.
            val updatedRows = recordHolds.ifNotHeld(record.id) {
                recordDao.updateRecordPath(record.id, oldPath = source, newPath = target)
            }
            if (updatedRows == null) {
                Timber.d("Record %d was held during its move, deferring", record.id)
                abandon(target)
                return MoveResult(Outcome.DEFERRED)
            }
            if (updatedRows == 0) {
                Timber.e("Could not re-point record %d at %s", record.id, target)
                abandon(target)
                return failed(stage, record, destination, sourceName, detail = "row changed")
            }
            // The record owns the copy now; from here on it is a recording, not a leftover.
            stage = MoveStage.DELETE_SOURCE
            moveJournal.clear()
            if (!isSourceDocument && record.duration == 0L) {
                // An unfinished recording: its AAC frame index is named after the file it was
                // recorded into, a name the move may not keep and a later recording may reuse.
                AacFrameIndex.claim(File(source), scratchDirProvider.get(), record.id)
            }

            if (!isDocumentPath(target)) mediaStoreIndexer.index(File(target))
            val isSourceDeleted = if (isSourceDocument) {
                recordDocuments.delete(source)
            } else {
                File(source).delete()
            }
            if (!isSourceDeleted) {
                // The recording is reachable either way; this only leaves a duplicate behind.
                Timber.w("Moved record %d but could not delete %s", record.id, source)
            }
            if (!isSourceDocument) mediaStoreIndexer.remove(source)
            MoveResult(Outcome.MOVED)
        } catch (e: IOException) {
            thrown(e, stage, target, record, destination, sourceName)
        } catch (e: SecurityException) {
            thrown(e, stage, target, record, destination, sourceName)
        }
    }

    /**
     * What an exception thrown while moving [record] at [stage] leaves. Before the row was
     * re-pointed, the copy is deleted and the move failed, or waits for space when the volume is
     * full ([Outcome.NO_SPACE]). After, the record has moved and the
     * copy is its file: deleting it would lose the recording, so it is kept, and at worst the
     * source is left behind as a duplicate.
     */
    private fun thrown(
        e: Exception,
        stage: MoveStage,
        target: String?,
        record: RecordEntity,
        destination: RecordsDestination,
        sourceName: String,
    ): MoveResult {
        if (stage == MoveStage.DELETE_SOURCE) {
            Timber.e(e, "Moved record %d, but could not finish removing its old file", record.id)
            return MoveResult(Outcome.MOVED)
        }
        target?.let { abandon(it) }
        if (e.isOutOfSpace()) {
            // A picked folder's free space cannot be asked for up front, so a full one shows up
            // here rather than in hasRoomFor. No fault of the record: it waits for space like any
            // other, instead of counting towards leaving it where it is.
            Timber.w(e, "Not enough free space to move record %d, at %s", record.id, stage.label)
            return MoveResult(Outcome.NO_SPACE)
        }
        Timber.e(e, "Failed to move record %d at %s", record.id, stage.label)
        return failed(stage, record, destination, sourceName, error = e)
    }

    /**
     * A failed move of [record] at [stage], described for [MoveFailureLedger] and analytics.
     *
     * @param fileName the source's name, as far as it is known. It decides the extension and the
     * directory the copy was going to, and is kept out of the error text, as is the record's name.
     */
    private fun failed(
        stage: MoveStage,
        record: RecordEntity,
        destination: RecordsDestination,
        fileName: String,
        error: Throwable? = null,
        detail: String? = null,
    ): MoveResult {
        val namesToHide = listOf(
            fileName, fileName.substringBeforeLast('.'), fileName.substringBefore('.'), record.name,
        )
        val target = when (destination) {
            is RecordsDestination.DocumentTree -> MoveTargetKind.DOCUMENT_TREE
            is RecordsDestination.Directory ->
                if (destination.nonAudioDir != null && destination.dirFor(fileName) == destination.nonAudioDir) {
                    MoveTargetKind.NON_AUDIO_DIR
                } else {
                    MoveTargetKind.AUDIO_DIR
                }
        }
        val errorText = error?.let { describeMoveError(it, namesToHide) } ?: detail ?: stage.label
        return MoveResult(
            Outcome.FAILED,
            MoveFailure(stage, moveFileExtension(fileName), target, errorText, error),
        )
    }

    /**
     * The file name at the end of [path], for a failure before the name could be asked for. A
     * document's is the end of its id, which the local storage provider builds from the path.
     */
    private fun nameInPath(path: String): String {
        if (!isDocumentPath(path)) return File(path).name
        val lastSegment = path.substringAfterLast('/')
        val decoded = try {
            URLDecoder.decode(lastSegment, "UTF-8")
        } catch (e: IllegalArgumentException) {
            lastSegment
        }
        return decoded.substringAfterLast('/').substringAfterLast(':')
    }

    /**
     * Creates the file a copy of the record is written to in [destination], and returns its path.
     *
     * Into shared storage, where [RecordsDestination.Directory.nonAudioDir] is set:
     * - The copy's name loses the characters shared storage refuses in any folder, see
     *   [sharedStorageSafeName]. Private storage takes them, so a record renamed there can have
     *   them. The record keeps its name; only the file's changes.
     * - What the audio directory does not take goes to the companion directory, see
     *   [RecordsDestination.Directory.dirFor]: a `.3gp`, a V1 trash file (`.m4a.del`), a file
     *   without an extension.
     * - A name the audio directory refuses although its type says audio gets one more try in the
     *   companion directory, which takes any type. Failing there too fails the move.
     */
    @Throws(IOException::class)
    private fun createTarget(recordId: Long, destination: RecordsDestination.Directory, sourceName: String): String {
        val nonAudioDir = destination.nonAudioDir
            ?: return createFile(destination.dir, sourceName).absolutePath
        val name = sharedStorageSafeName(sourceName)
        val dir = destination.dirFor(name)
        return try {
            createFile(dir, name).absolutePath
        } catch (e: IOException) {
            if (dir == nonAudioDir) throw e
            Timber.w(e, "Record %d: the audio directory refused its copy, trying the other one", recordId)
            createFile(nonAudioDir, name).absolutePath
        }
    }

    /**
     * Removes the copy a previous move left behind when it was cut off — the process was killed
     * while the file was still being written — and forgets it.
     *
     * A copy that could not be deleted stays in the journal, so the next move, or the next app
     * start, tries again. The journal holds one entry, so a new move that begins before then
     * forgets it. The exception is a copy in a folder the app no longer has a grant on: no try can
     * ever delete it, and each would fail and be reported.
     *
     * Only the file the journal names is touched, and only while no record points at it: a kill
     * can also land after the row was re-pointed but before the entry was cleared, and then the
     * file is the recording. The source is always intact at this point, since it is deleted only
     * after the row is updated, so the record is moved again from scratch.
     *
     * Called with [moveLock] held, so any entry found belongs to a move that is over, never to one
     * still copying on another thread. That covers an exception nothing here catches as well as a
     * kill: the next move cleans up after either.
     */
    private fun discardInterruptedCopy() {
        val leftover = moveJournal.interrupted() ?: return
        val folder = if (isDocumentPath(leftover)) recordDocuments.folderOf(leftover) else null
        when {
            recordDao.countRecordsAtPath(leftover) != 0 ->
                Timber.d("Interrupted move had finished, keeping %s", leftover)
            folder != null && !recordDocuments.hasAccess(folder) ->
                Timber.w("No access left to the copy an interrupted move left: %s", leftover)
            else -> {
                Timber.w("Removing the copy left by an interrupted move: %s", leftover)
                if (!deleteQuietly(leftover)) {
                    Timber.w("Could not remove %s, trying again later", leftover)
                    return
                }
            }
        }
        moveJournal.clear()
    }

    /**
     * Deletes a copy that did not make it, and forgets it, so a retry starts clean. One that could
     * not be deleted stays in the journal for [discardInterruptedCopy] to try again.
     */
    private fun abandon(target: String) {
        if (deleteQuietly(target)) moveJournal.clear()
    }

    @Throws(IOException::class)
    private fun openSource(path: String): InputStream =
        if (isDocumentPath(path)) recordDocuments.openInput(path) else File(path).inputStream()

    @Throws(IOException::class)
    private fun openTarget(path: String): OutputStream =
        if (isDocumentPath(path)) recordDocuments.openOutput(path) else FileOutputStream(path)

    private fun lengthOf(path: String): Long =
        if (isDocumentPath(path)) recordDocuments.length(path) else File(path).length()

    /** Deletes the file at [path]. Returns whether it is gone, deleted now or missing already. */
    private fun deleteQuietly(path: String): Boolean = if (isDocumentPath(path)) {
        recordDocuments.delete(path)
    } else {
        File(path).let { !it.exists() || it.delete() }
    }

    private fun hasRoomFor(sourceLength: Long, destination: File): Boolean {
        val available = usableSpace(destination)
        // 0 means the figure could not be read; let the copy run and fail on its own if it must.
        return available == 0L || available >= sourceLength * REQUIRED_SPACE_FACTOR
    }

    /** Whether the record at [path] already sits in [destination]. */
    fun isIn(path: String, destination: RecordsDestination): Boolean = when (destination) {
        // The companion directory counts too, or every .3gp or .del would be moved again on each run.
        is RecordsDestination.Directory ->
            !isDocumentPath(path) && destination.directories.any { isIn(File(path), it) }
        is RecordsDestination.DocumentTree -> recordDocuments.isIn(path, destination.treeUri)
    }

    /**
     * Whether [file] already sits in [destination].
     *
     * Compared canonically: external storage is reachable as both `/sdcard/...` and
     * `/storage/emulated/0/...`, and a plain path comparison would call the same directory
     * different and copy every record onto itself under a `-1` suffix.
     */
    private fun isIn(file: File, destination: File): Boolean = try {
        file.canonicalFile.parentFile == destination.canonicalFile
    } catch (e: IOException) {
        Timber.w(e, "Could not canonicalize %s", file.absolutePath)
        file.absoluteFile.parentFile == destination.absoluteFile
    }

}
