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

import androidx.sqlite.db.SimpleSQLiteQuery
import com.dimowner.audiorecorder.AppConstantsV2.RECORD_DESCRIPTION_MAX_LENGTH
import com.dimowner.audiorecorder.app.info.RecordInfo
import com.dimowner.audiorecorder.audio.AudioDecoder
import com.dimowner.audiorecorder.v2.app.records.models.RecordsFilter
import com.dimowner.audiorecorder.v2.app.records.models.RecordsFilterOptions
import com.dimowner.audiorecorder.v2.audio.AacFrameIndex
import com.dimowner.audiorecorder.v2.audio.BrokenRecordRestorer
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.audio.writeCommentTag
import com.dimowner.audiorecorder.v2.audio.writeTags
import com.dimowner.audiorecorder.v2.data.extensions.recordFileBaseName
import com.dimowner.audiorecorder.v2.data.extensions.toRecordsSortColumnName
import com.dimowner.audiorecorder.v2.data.extensions.toSqlSortOrder
import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher
import com.dimowner.audiorecorder.v2.data.model.convertToRecordingFormat
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Records read from the database at a time when looking for lost ones; just an id and a path each. */
private const val LOST_SCAN_PAGE_SIZE = 500

/**
 * Ids in one `IN (...)` query. SQLite limits the variables in a statement, to 999 before Android
 * 12, and a list of every lost record can be longer than that.
 */
private const val IDS_PER_QUERY = 500

@SuppressWarnings("TooGenericExceptionCaught")
@Singleton
class RecordsDataSourceImpl @Inject internal constructor(
    private val prefs: PrefsV2,
    private val recordDao: RecordDao,
    private val fileDataSource: FileDataSource,
    private val brokenRecordRestorer: BrokenRecordRestorer,
    private val mediaStoreIndexer: MediaStoreIndexer,
    private val scratchDirProvider: ScratchDirProvider,
    private val recordsTrash: RecordsTrash,
    private val recordsPublisher: RecordsPublisher,
    private val tagScratchCleaner: TagScratchCleaner,
) : RecordsDataSource {

    override suspend fun getRecord(id: Long): Record? {
        return if (id >= 0) {
            recordDao.getRecordById(id)?.toRecord()
        } else {
            null
        }
    }

    override suspend fun getRecords(ids: List<Long>): List<Record> {
        return ids.filter { it >= 0 }
            .chunked(IDS_PER_QUERY)
            .flatMap { recordDao.getRecordsByIds(it) }
            .map { it.toRecord() }
    }

    override suspend fun getActiveRecord(): Record? {
        val id = prefs.activeRecordId
        return if (id >= 0) {
            recordDao.getRecordById(id)?.toRecord()
        } else {
            null
        }
    }

    override suspend fun getAllRecords(): List<Record> {
        return recordDao.getAllRecords().map { it.toRecord() }
    }

    override suspend fun getMovedToRecycleRecords(): List<Record> {
        return recordDao.getMovedToRecycleRecords().map { it.toRecord() }
    }

    override suspend fun getMovedToRecycleRecords(page: Int, pageSize: Int): List<Record> {
        return recordDao.getMovedToRecycleRecordsByPage(pageSize, (page - 1) * pageSize).map { it.toRecord() }
    }

    override suspend fun getMovedToRecycleRecordsCount(): Int {
        return recordDao.getMovedToRecycleRecordsCount()
    }

    override suspend fun getRecords(
        page: Int,
        pageSize: Int,
        sortOrder: SortOrder,
        filter: RecordsFilter,
        searchQuery: String,
    ): List<Record> {
        val args = mutableListOf<Any>()
        val sb = StringBuilder()
        sb.append("SELECT * FROM records")
        sb.append(" WHERE isMovedToRecycle = 0")
        if (filter.bookmarkedOnly) {
            sb.append(" AND isBookmarked = 1")
        }
        appendSearchClause(sb, args, searchQuery)
        appendInClause(sb, args, "format", filter.formats)
        appendInClause(sb, args, "sampleRate", filter.sampleRates)
        appendInClause(sb, args, "channelCount", filter.channelCounts)
        appendInClause(sb, args, "bitrate", filter.bitrates)
        sb.append(" ORDER BY ${sortOrder.toRecordsSortColumnName()} ${sortOrder.toSqlSortOrder()}")
        sb.append(" LIMIT $pageSize")
        sb.append(" OFFSET " + ((page - 1) * pageSize))
        return recordDao.getRecordsRewQuery(SimpleSQLiteQuery(sb.toString(), args.toTypedArray()))
            .map { it.toRecord() }
    }

    /**
     * Appends an `AND (name LIKE ? OR description LIKE ?)` clause matching [query] anywhere in
     * either column. Blank queries are ignored. SQLite's LIKE is case-insensitive for ASCII,
     * which is what the records list needs. The wildcards `%` and `_` (and the escape
     * character itself) are escaped so a user typing them searches for the literal character
     * instead of matching everything.
     */
    private fun appendSearchClause(
        sb: StringBuilder,
        args: MutableList<Any>,
        query: String,
    ) {
        if (query.isBlank()) return
        val escaped = query.trim()
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        val pattern = "%$escaped%"
        sb.append(" AND (name LIKE ? ESCAPE '\\' OR description LIKE ? ESCAPE '\\')")
        args.add(pattern)
        args.add(pattern)
    }

    /**
     * Appends an `AND column IN (?, ?, ...)` clause for the given [values], adding the bound
     * arguments to [args]. Empty value sets are ignored so the column is not filtered.
     */
    private fun appendInClause(
        sb: StringBuilder,
        args: MutableList<Any>,
        column: String,
        values: Collection<Any>
    ) {
        if (values.isEmpty()) return
        val placeholders = values.joinToString(separator = ", ") { "?" }
        sb.append(" AND $column IN ($placeholders)")
        args.addAll(values)
    }

    override suspend fun getFilterOptions(): RecordsFilterOptions {
        return RecordsFilterOptions(
            formats = recordDao.getDistinctFormats(),
            sampleRates = recordDao.getDistinctSampleRates(),
            channelCounts = recordDao.getDistinctChannelCounts(),
            bitrates = recordDao.getDistinctBitrates(),
        )
    }

    override suspend fun insertRecord(record: Record): Long {
        return recordDao.insertRecord(record.toRecordEntity())
    }

    override suspend fun updateRecord(record: Record): Boolean {
        return recordDao.updateRecord(record.toRecordEntity()) == 1
    }

    override suspend fun updateRecords(records: List<Record>): Int {
        return recordDao.updateRecords(records.map { it.toRecordEntity() })
    }

    override suspend fun renameRecord(record: Record, newName: String): Boolean {
        return try {
            // The file is named without the characters shared storage refuses; the row keeps the
            // name as typed. Names that differ only in those characters share a file name, and
            // then only the row changes.
            val fileBaseName = recordFileBaseName(newName)
            val currentBaseName = fileDataSource.getRecordFileName(record.path)?.substringBeforeLast('.')
            val renamed = if (currentBaseName == fileBaseName) {
                record.path
            } else try {
                fileDataSource.renameFile(record.path, fileBaseName)
            } catch (e: Exception) {
                Timber.e(e)
                null
            }
            if (renamed == null) {
                // Step 1 failed — nothing to roll back.
                false
            } else {
                val isUpdated = try {
                    val updated = recordDao.updateRecord(
                        record.copy(
                            name = newName,
                            path = renamed
                        ).toRecordEntity()
                    )
                    if (updated == 0) {
                        throw Exception("No records updated")
                    }
                    // Other apps see the recording under its old name until the index catches up.
                    // A document in a picked folder is indexed by its provider, if at all.
                    if (renamed != record.path && !isDocumentPath(renamed)) {
                        mediaStoreIndexer.reindex(record.path, File(renamed))
                    }
                    true
                } catch (e: Exception) {
                    Timber.e(e)
                    // Step 2 failed — roll back the file rename, to the file's own name: the
                    // record's name may not be the file's.
                    if (renamed != record.path) {
                        try {
                            fileDataSource.renameFile(renamed, currentBaseName ?: record.name)
                        } catch (re: Exception) {
                            Timber.e(re, "Failed to rollback file rename after DB update failure")
                        }
                    }
                    false
                }
                isUpdated
            }
        } catch (e: Exception) {
            Timber.e(e)
            false
        }
    }

    override suspend fun updateRecordDescription(
        recordId: Long,
        description: String,
        writeToFile: Boolean,
    ): Boolean {
        return try {
            val record = getRecord(recordId)
            if (record != null) {
                val truncated = description.take(RECORD_DESCRIPTION_MAX_LENGTH)
                val updated = updateRecord(record.copy(description = truncated))
                if (updated) {
                    val comment = if (writeToFile) truncated else ""
                    val isDocument = isDocumentPath(record.path)
                    // The block gets a private copy of a document, so a sibling can be made next to
                    // it without a second copy through scratch.
                    val rewriteScratchDir = if (isDocument) null else fileDataSource.getRewriteScratchDir(File(record.path))
                    // The length is read from the file the tag was written to, not asked of the
                    // document afterwards: that is what ends up in the document, and a provider that
                    // reports no size would otherwise store 0.
                    val sizeAfterTagging = fileDataSource.useRecordAsFile(record.path, writeBack = true) { file ->
                        file.writeCommentTag(comment, rewriteScratchDir)
                        file.length()
                    }
                    // The tag resized the file (first-time MP3, FLAC and WAV tag blocks grow it, an
                    // M4A description does too), so the stored size is stale until written back.
                    if (sizeAfterTagging > 0 && sizeAfterTagging != record.size) {
                        recordDao.updateRecordSize(record.id, sizeAfterTagging)
                    }
                    // The tag changed the file's size and modification time; the copy of a document
                    // is not what MediaStore knows, so only a real file is worth scanning.
                    if (!isDocument) mediaStoreIndexer.index(File(record.path))
                }
                updated
            } else {
                Timber.w("updateRecordDescription: record %s not found", recordId)
                false
            }
        } catch (e: Exception) {
            Timber.e(e, "updateRecordDescription failed for record %s", recordId)
            false
        }
    }

    override suspend fun getRecordsCount(): Int {
        return recordDao.getRecordsCount()
    }

    override suspend fun getRecordTotalDuration(): Long {
        return recordDao.getRecordTotalDuration()
    }

    override suspend fun deleteRecordAndFileForever(id: Long): Boolean {
        return recordDao.getRecordById(id)?.let { recordToDelete ->
            return@let deleteRecordAndFileForever(recordToDelete)
        } ?: false
    }

    private fun deleteRecordAndFileForever(record: RecordEntity): Boolean {
        fun deleteFile(): Boolean {
            return try {
                // Drops the frame index too, if the recording was force-killed and never restored.
                // By name only for a plain file: a document's name says nothing about whose it is.
                AacFrameIndex.delete(
                    File(record.path), scratchDirProvider.get(), record.id, matchByName = !isDocumentPath(record.path)
                )
                fileDataSource.deleteRecordFile(record.path).also { deleted ->
                    // A row left behind keeps offering the recording to other apps forever. Also
                    // when the file was already gone: below API 30 the row outlives it.
                    if (deleted && !isDocumentPath(record.path)) mediaStoreIndexer.remove(record.path)
                }
            } catch (e: Exception) {
                Timber.e(e)
                false
            }
        }

        return try {
            // Step 1 — delete record from database.
            val isRecordDeleted = try {
                recordDao.deleteRecordById(record.id)
                true
            } catch (e: Exception) {
                Timber.e(e)
                false
            }
            if (isRecordDeleted) {
                // Step 2 — delete the file from disk.
                if (!deleteFile()) {
                    //Retry deleting the file once more.
                    deleteFile()
                } else {
                    true
                }
            } else {
                false
            }
        } catch (e: Exception) {
            Timber.e(e)
            false
        }
    }

    override suspend fun moveRecordToRecycle(id: Long): Boolean {
        return recordDao.getRecordById(id)?.let { moveToTrash(it) } ?: false
    }

    override suspend fun moveRecordsToRecycle(ids: List<Long>): Int {
        return recordDao.getRecordsByIds(ids).count { moveToTrash(it) }
    }

    /**
     * The file of a recording that is being recorded, finalized or decoded is read by its path, and
     * stays where it is until that is over; [RecordsPublisher] hides it when it lets go.
     */
    private fun moveToTrash(record: RecordEntity): Boolean {
        val isInUse = recordsPublisher.isHeld(record.id) || prefs.recordedRecordId == record.id
        return recordsTrash.trash(record, canHideFile = !isInUse)
    }

    override suspend fun restoreRecordFromRecycle(id: Long): Boolean {
        return recordDao.getRecordById(id)?.let { recordsTrash.restore(it) } ?: false
    }

    override suspend fun clearRecycle(): Boolean {
        val records = recordDao.getMovedToRecycleRecords()
        return if (records.isNotEmpty()) {
            var result = true
            for (recordToDelete in records) {
                if (!deleteRecordAndFileForever(recordToDelete)) {
                    result = false
                }
            }
            result
        } else {
            false
        }
    }


    override suspend fun deleteLostRecord(id: Long): Boolean {
        return try {
            // For lost records, the file doesn't exist, so we only need to delete from DB
            recordDao.deleteRecordById(id)
            if (prefs.activeRecordId == id) {
                prefs.activeRecordId = -1
            }
            true
        } catch (e: Exception) {
            Timber.e(e)
            false
        }
    }

    override suspend fun getLostRecordIds(): List<Long> {
        val lost = mutableListOf<Long>()
        // A failure is not caught: a walk cut short must not pass for a whole one, or the records
        // it never reached would go unchecked until the next weekly look.
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = recordDao.getRecordPathsPageAfterId(afterId, LOST_SCAN_PAGE_SIZE)
            if (page.isEmpty()) break
            afterId = page.last().id
            currentCoroutineContext().ensureActive()
            // A page at a time: for records in a picked folder that is a few queries, where one
            // question per record is two calls into the folder's provider each.
            val missing = fileDataSource.findMissingRecordFiles(page.map { it.path })
            for (candidate in page) {
                if (candidate.path !in missing) continue
                currentCoroutineContext().ensureActive()
                if (isStillLost(candidate.id)) lost += candidate.id
            }
            if (page.size < LOST_SCAN_PAGE_SIZE) break
        }
        // A cancel during the last page's file check, with nothing missing on it, would otherwise
        // go unnoticed and the walk would return as if it were complete.
        currentCoroutineContext().ensureActive()
        return lost
    }

    /**
     * Looks at a record whose file was not at the path read a moment ago once more, from the row as
     * it is now. The walk reads a page of paths and then asks the file system about them, and in
     * that time the storage migration may have moved a record: it copies the file,
     * re-points the row and only then deletes the source, so a file missing at the old path means
     * the row already names the new one. Without this a migration running while the walk does would
     * report recordings that are not lost, and "Delete all" on that list would delete their rows.
     */
    private fun isStillLost(id: Long): Boolean {
        val current = recordDao.getRecordById(id) ?: return false
        return !current.isMovedToRecycle && !fileDataSource.isRecordFileExists(current.path)
    }

    override suspend fun getBrokenRecords(): List<Record> {
        return try {
            recordDao.getBrokenRecords()
                .map { it.toRecord() }
                .filter { isRestorable(it) }
        } catch (e: Exception) {
            Timber.e(e, "Failed to get broken records")
            emptyList()
        }
    }

    /**
     * Whether the broken [record] can be restored now, so is worth offering.
     *
     * Only a record whose recording is there with some audio in it: one that is gone or empty is
     * truly lost. Asked of the data source, not of File: in a picked folder the path is a document
     * Uri, which has no File. A document in a folder out of reach (SD card unmounted, the folder in
     * use without its grant) answers no size, so it is left out until the folder is back. It is not
     * lost, but a restore could not read it now and would only fail. One in a folder gone for good
     * is lost, see [RecordDocuments.presence]. Some providers report no size for a document that
     * is there, and such a document is offered: whether it holds audio is found out on its copy,
     * see [restoreFile].
     *
     * A recording a rescue copy waits to be written back over ([TagScratchCleaner.isRestorePending])
     * is left out too. It is the file a failed write-back cut short, and the copy is its only
     * complete version. Restoring the cut short file would change it, after which the copy is never
     * put back and is deleted once old enough, losing the end of the recording.
     */
    private fun isRestorable(record: Record): Boolean {
        val path = record.path
        val hasAudio = when (val size = fileDataSource.findRecordFileSize(path)) {
            null -> when {
                // Gone, or in a folder that is gone for good: lost, not waiting.
                !fileDataSource.isRecordFileExists(path) -> false
                fileDataSource.isRecordFolderUnreachable(path) -> {
                    Timber.w("Broken record %d is in a folder out of reach, offered once it is back", record.id)
                    false
                }
                else -> true
            }
            else -> size > 0
        }
        if (!hasAudio) return false
        if (tagScratchCleaner.isRestorePending(path)) {
            Timber.w("Broken record %d waits for a rescue copy to be written back, offered once it is", record.id)
            return false
        }
        return true
    }

    /**
     * What restoring a broken record's file found, read before a document's copy is written back.
     * [file] is the file that was restored: for a document, its private copy, gone by the time
     * this is read, but still named like the recording. [matchFrameIndexByName] is whether a
     * frame index found by that name was taken to be this recording's, see [mayOwnFrameIndexNamed].
     */
    private class RestoredFile(
        val file: File,
        val info: RecordInfo,
        val restoredDurationMicros: Long,
        val size: Long,
        val matchFrameIndexByName: Boolean,
    )

    /** Thrown out of [useRecordAsFile][FileDataSource.useRecordAsFile] so a failed restore writes nothing back. */
    private class RestoreFailedException(message: String) : Exception(message)

    override suspend fun restoreBrokenRecord(recordId: Long): Boolean {
        return try {
            val record = recordDao.getRecordById(recordId)?.toRecord() ?: return false
            if (!isRestorable(record)) {
                Timber.e(
                    "Cannot restore broken record: file does not exist, is empty, is out of reach " +
                        "or waits for a rescue copy: ${record.path}"
                )
                return false
            }
            val isDocument = isDocumentPath(record.path)
            // A recording in a picked folder is restored and tagged on a private copy, which is
            // written back over the document afterwards. A plain file is worked on in place.
            val restored = try {
                fileDataSource.useRecordAsFile(record.path, writeBack = true) { file ->
                    restoreFile(file, record, isDocument)
                }
            } catch (e: RestoreFailedException) {
                Timber.e("Failed to restore broken record: id=$recordId, error=${e.message}")
                return false
            }
            if (isDocument) {
                // The restorer kept the AAC frame index, since it only repaired the copy. The
                // document has now been written back and carries a sample table of its own.
                AacFrameIndex.delete(restored.file, scratchDirProvider.get(), record.id, restored.matchFrameIndexByName)
            }
            val info = restored.info
            // Some formats (e.g. FLAC with total_samples still 0, or MP3 lacking an
            // ID3 duration tag) may cause AudioDecoder to return duration = 0.
            // Fall back to the duration recovered during restoration in that case.
            val durationMills = when {
                info.duration > 0 -> info.duration / 1000
                restored.restoredDurationMicros > 0 -> restored.restoredDurationMicros / 1000
                else -> 0L
            }
            val updatedRecord = record.copy(
                durationMills = durationMills,
                format = info.format,
                // Not info.size: that was read before the tags were written, which can resize the file.
                size = restored.size,
                sampleRate = when {
                    info.sampleRate > 0 -> info.sampleRate
                    else -> record.sampleRate
                },
                channelCount = if (info.channelCount > 0) info.channelCount else record.channelCount,
                bitrate = when {
                    info.format.convertToRecordingFormat()?.hasBitrate != true -> 0
                    info.bitrate > 0 -> info.bitrate
                    else -> record.bitrate
                },
            )
            val success = recordDao.updateRecord(updatedRecord.toRecordEntity()) == 1
            if (success) {
                Timber.d("Broken record restored successfully: id=$recordId, duration=${updatedRecord.durationMills}ms")
                // The tags changed the file's size and modification time, which other apps read from
                // MediaStore. The copy of a document is not what MediaStore knows, so only a real file.
                if (!isDocument) mediaStoreIndexer.index(File(record.path))
            }
            success
        } catch (e: Exception) {
            Timber.e(e, "Failed to restore broken record: id=$recordId")
            false
        }
    }

    /**
     * Restores [file] (the broken record's own file, or the private copy of its document), reads
     * its metadata back and tags it the way a normal stop would have.
     *
     * @throws RestoreFailedException when nothing playable came back.
     */
    private fun restoreFile(file: File, record: Record, isDocument: Boolean): RestoredFile {
        // Checked on the file itself: a document whose provider reports no size was let through
        // by isRestorable without knowing whether it holds anything.
        if (file.length() <= 0L) throw RestoreFailedException("${file.name} is empty")
        val matchFrameIndexByName = !isDocument || mayOwnFrameIndexNamed(file.name, record.id)
        val restoreResult = brokenRecordRestorer.restoreFile(
            filePath = file.path,
            sampleRate = record.sampleRate,
            channelCount = record.channelCount,
            // A document's copy is not the recording: should the write-back never happen (process
            // killed, folder gone), the document is still broken and only the index rebuilds it.
            keepFrameIndex = isDocument,
            recordId = record.id,
            matchFrameIndexByName = matchFrameIndexByName,
        )
        val restoredDurationMicros = when (restoreResult) {
            is BrokenRecordRestorer.RestoreResult.Success -> restoreResult.durationMicros
            is BrokenRecordRestorer.RestoreResult.AlreadyReadable -> restoreResult.durationMicros
            is BrokenRecordRestorer.RestoreResult.Failed -> throw RestoreFailedException(restoreResult.error)
        }
        // File is now readable — read its metadata.
        val info = AudioDecoder.readRecordInfo(file)
        // A recording that ended normally is tagged as it stops, and this one never did.
        tagRestoredFile(file, record.name, isDocument)
        return RestoredFile(file, info, restoredDurationMicros, file.length(), matchFrameIndexByName)
    }

    /**
     * Whether a frame index named after [fileName] may be that of the document of the record
     * [recordId]. A document's own index is normally the one the record [claimed][AacFrameIndex.claim]
     * when its recording was published. One found by name is left from a version that did not
     * claim, and is ruled out while another unfinished recording is a plain file of that name: the
     * recorder names the index after the file it writes, so it is that recording's. That includes
     * the one being recorded right now, whose row also has no duration yet.
     */
    private fun mayOwnFrameIndexNamed(fileName: String, recordId: Long): Boolean =
        recordDao.getBrokenRecords().none { other ->
            other.id != recordId && !isDocumentPath(other.path) && File(other.path).name == fileName
        }

    /**
     * Writes the title and author tags into a file just restored. Best effort: the audio is already
     * back, so a tag that cannot be written must not turn the restore into a failure.
     */
    private fun tagRestoredFile(file: File, recordName: String, isDocument: Boolean) {
        try {
            // The private copy of a document is already somewhere a sibling can be made.
            val rewriteScratchDir = if (isDocument) null else fileDataSource.getRewriteScratchDir(file)
            file.writeTags(recordName, prefs.recordAuthorName, rewriteScratchDir)
        } catch (e: Exception) {
            Timber.e(e, "Failed to tag the restored file: ${file.name}")
        }
    }
}
