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

package com.dimowner.audiorecorder.v2.data.room

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery

/** The part of a record that tells where its file is; see [RecordDao.getRecordPathsPageAfterId]. */
data class RecordIdAndPath(val id: Long, val path: String)

@SuppressWarnings("TooManyFunctions")
@Dao
interface RecordDao {

    @Query("SELECT * FROM records WHERE id = :recordId")
    fun getRecordById(recordId: Long): RecordEntity?

    @Query("SELECT * FROM records WHERE id IN (:recordIds)")
    fun getRecordsByIds(recordIds: List<Long>): List<RecordEntity>

    /** Those of [recordIds] that are still in the database, trash included. */
    @Query("SELECT id FROM records WHERE id IN (:recordIds)")
    fun getExistingRecordIds(recordIds: List<Long>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertRecord(record: RecordEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertRecords(records: List<RecordEntity>)

    @Update
    fun updateRecord(record: RecordEntity): Int // Returns the number of updated rows

    @Update
    fun updateRecords(records: List<RecordEntity>): Int // Returns the total number of updated rows

    @Delete
    fun deleteRecord(record: RecordEntity)

    @Query("DELETE FROM records WHERE id = :recordId")
    fun deleteRecordById(recordId: Long)

    @Query("DELETE FROM records")
    fun deleteAllRecords()

    @Query("SELECT COUNT(*) FROM records WHERE isMovedToRecycle = 0")
    fun getRecordsCount(): Int

    @Query("SELECT SUM(duration) AS total_duration FROM records WHERE isMovedToRecycle = 0")
    fun getRecordTotalDuration(): Long

    @Query("SELECT * FROM records WHERE isMovedToRecycle = 0 ORDER BY added DESC LIMIT :pageSize OFFSET :offset")
    fun getRecordsByPage(pageSize: Int, offset: Int): List<RecordEntity>

    @Query("SELECT * FROM records WHERE isMovedToRecycle = 0 ORDER BY added DESC")
    fun getAllRecords(): List<RecordEntity>

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT id FROM records WHERE isMovedToRecycle = 0 ORDER BY added DESC")
    fun getAllRecordIds(): List<Long>

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT * FROM records WHERE path = :path AND isMovedToRecycle = 0 LIMIT 1")
    fun findRecordByPath(path: String): RecordEntity?

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT * FROM records WHERE path LIKE '%' || :path || '%' AND isMovedToRecycle = 0")
    fun findRecordsByPathLike(path: String): List<RecordEntity>

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT COUNT(*) FROM records WHERE path LIKE '%' || :path || '%' AND isMovedToRecycle = 0")
    fun countRecordsByPathLike(path: String): Int

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT * FROM records WHERE isBookmarked = 1 AND isMovedToRecycle = 0 ORDER BY created DESC")
    fun getBookmarkedRecords(): List<RecordEntity>

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT duration FROM records WHERE isMovedToRecycle = 0")
    fun getRecordsDurations(): List<Long>

    @Query("SELECT * FROM records WHERE isMovedToRecycle = 1 ORDER BY removed DESC")
    fun getMovedToRecycleRecords(): List<RecordEntity>

    @Query("SELECT * FROM records WHERE isMovedToRecycle = 1 ORDER BY removed DESC LIMIT :pageSize OFFSET :offset")
    fun getMovedToRecycleRecordsByPage(pageSize: Int, offset: Int): List<RecordEntity>

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT id FROM records WHERE isMovedToRecycle = 1 ORDER BY removed DESC")
    fun getMovedToRecycleRecordIds(): List<Long>

    @Query("SELECT COUNT(*) FROM records WHERE isMovedToRecycle = 1")
    fun getMovedToRecycleRecordsCount(): Int

    @Deprecated("Used only for legacy app v1")
    @Query("SELECT * FROM records WHERE id = :recordId AND isMovedToRecycle = 1")
    fun getTrashRecordById(recordId: Long): RecordEntity?

    @Deprecated("Used only for legacy app v1")
    @Query("DELETE FROM records WHERE isMovedToRecycle = 1")
    fun deleteAllTrashRecords()

    /** Every record, trash included — the size of the library the storage migration walks. */
    @Query("SELECT COUNT(*) FROM records")
    fun getAllRecordsIncludingTrashCount(): Int

    /**
     * Up to [pageSize] records, trash included, whose id is greater than [afterId], in id order.
     * Keyset paging: unlike OFFSET, a row deleted or added mid-walk cannot shift a record out of
     * the walk, and each page costs the same however deep into the table it is.
     */
    @Query("SELECT * FROM records WHERE id > :afterId ORDER BY id ASC LIMIT :pageSize")
    fun getRecordsPageAfterId(afterId: Long, pageSize: Int): List<RecordEntity>

    /**
     * Like [getRecordsPageAfterId], restricted to records stored as a filesystem path — that is,
     * not yet published into a user-picked folder, whose records hold a `content://` Uri.
     */
    @Query("SELECT * FROM records WHERE id > :afterId AND path NOT LIKE 'content://%' ORDER BY id ASC LIMIT :pageSize")
    fun getFileRecordsPageAfterId(afterId: Long, pageSize: Int): List<RecordEntity>

    /** Whether [getFileRecordsPageAfterId] has anything to give, without loading a row. */
    @Query("SELECT EXISTS(SELECT 1 FROM records WHERE path NOT LIKE 'content://%')")
    fun hasFileRecords(): Boolean

    /**
     * The path of one record, trash included, in each user-picked folder that records point into:
     * one `content://` document Uri per folder, grouped by the part before `/document/`. For
     * telling which folders still hold records without loading every path of a large library.
     *
     * A `content://` path with no `/document/` in it is a group of its own and always returned.
     * Grouped by an empty prefix, they would all collapse into one row, and a tree Uri among them
     * still names a folder.
     */
    @Query(
        "SELECT MIN(path) FROM records WHERE path LIKE 'content://%' " +
            "GROUP BY CASE WHEN instr(path, '/document/') > 0 " +
            "THEN substr(path, 1, instr(path, '/document/')) ELSE path END"
    )
    fun getOneDocumentPathPerFolder(): List<String>

    /**
     * Re-points a record at [newPath], but only while it still points at [oldPath]. Touches the
     * path alone, so a move cannot undo a rename, a new waveform or any other change made to the
     * row while its file was being copied.
     *
     * @return the number of rows updated: 0 when the record is gone or was re-pointed meanwhile.
     */
    @Query("UPDATE records SET path = :newPath WHERE id = :id AND path = :oldPath")
    fun updateRecordPath(id: Long, oldPath: String, newPath: String): Int

    /**
     * Puts the record in the trash, touching nothing else. Not a whole-row [updateRecord]: the
     * caller's copy of the row can be older than a path change made while the file was being
     * renamed.
     *
     * @return the number of rows updated: 0 when the record is gone.
     */
    @Query("UPDATE records SET isMovedToRecycle = 1, removed = :removed WHERE id = :id")
    fun markRecordTrashed(id: Long, removed: Long): Int

    /**
     * Takes the record out of the trash and points it at [newPath], the path its file has after
     * being renamed back from its trashed name. Only while it still points at [oldPath], like
     * [updateRecordPath].
     *
     * @return the number of rows updated: 0 when the record is gone or was re-pointed meanwhile.
     */
    @Query("UPDATE records SET isMovedToRecycle = 0, removed = :removed, path = :newPath WHERE id = :id AND path = :oldPath")
    fun markRecordRestored(id: Long, oldPath: String, newPath: String, removed: Long): Int

    /**
     * Up to [pageSize] records in the trash whose id is greater than [afterId], in id order, for a
     * walk that renames files without the rows shifting under it.
     */
    @Query("SELECT * FROM records WHERE isMovedToRecycle = 1 AND id > :afterId ORDER BY id ASC LIMIT :pageSize")
    fun getTrashedRecordsPageAfterId(afterId: Long, pageSize: Int): List<RecordEntity>

    /** Ids of the records that went to the trash before [cutoff], which are due to be deleted. */
    @Query("SELECT id FROM records WHERE isMovedToRecycle = 1 AND removed < :cutoff")
    fun getTrashedRecordIdsRemovedBefore(cutoff: Long): List<Long>

    /**
     * Stores [size] as the size of the record's file, and nothing else. For after the file was
     * rewritten in place, as tagging does: a whole-row [updateRecord] from a copy read before the
     * rewrite would undo anything that changed the row meanwhile, such as a rename or a new
     * waveform.
     *
     * @return the number of rows updated: 0 when the record is gone.
     */
    @Query("UPDATE records SET size = :size WHERE id = :id")
    fun updateRecordSize(id: Long, size: Long): Int

    /**
     * Up to [pageSize] records outside the trash whose id is greater than [afterId], in id order,
     * as just their id and path. For walking the whole library to see which files are still there:
     * a full row carries the waveform, and none of that is needed to ask the file system.
     */
    @Query("SELECT id, path FROM records WHERE isMovedToRecycle = 0 AND id > :afterId ORDER BY id ASC LIMIT :pageSize")
    fun getRecordPathsPageAfterId(afterId: Long, pageSize: Int): List<RecordIdAndPath>

    /**
     * How many records, trash included, point at exactly [path]. Unlike [findRecordByPath] a
     * trashed record counts: its file is still the user's until the trash is emptied.
     */
    @Query("SELECT COUNT(*) FROM records WHERE path = :path")
    fun countRecordsAtPath(path: String): Int

    @RawQuery
    fun getRecordsRewQuery(query: SupportSQLiteQuery): List<RecordEntity>

    @Query("SELECT DISTINCT format FROM records WHERE isMovedToRecycle = 0 AND format != '' ORDER BY format ASC")
    fun getDistinctFormats(): List<String>

    @Query("SELECT DISTINCT sampleRate FROM records WHERE isMovedToRecycle = 0 AND sampleRate > 0 ORDER BY sampleRate ASC")
    fun getDistinctSampleRates(): List<Int>

    @Query("SELECT DISTINCT channelCount FROM records WHERE isMovedToRecycle = 0 AND channelCount > 0 ORDER BY channelCount ASC")
    fun getDistinctChannelCounts(): List<Int>

    @Query("SELECT DISTINCT bitrate FROM records WHERE isMovedToRecycle = 0 AND bitrate > 0 ORDER BY bitrate ASC")
    fun getDistinctBitrates(): List<Int>

    /**
     * Returns records that appear to be broken due to an interrupted recording.
     * A broken record has duration=0 (meaning handleRecordingStopped never ran)
     * and is not moved to recycle.
     */
    @Query("SELECT * FROM records WHERE duration = 0 AND isMovedToRecycle = 0")
    fun getBrokenRecords(): List<RecordEntity>
}
