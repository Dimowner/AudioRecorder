package com.dimowner.audiorecorder.v2.data.extensions

import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.data.model.SortOrder

const val RECORDS_COLUMN_ADDED = "added"
const val RECORDS_COLUMN_NAME = "name"
const val RECORDS_COLUMN_DURATION = "duration"

fun SortOrder.toSqlSortOrder(): String {
    return when (this) {
        SortOrder.DateDesc,
        SortOrder.NameDesc,
        SortOrder.DurationLongest -> "DESC"
        SortOrder.DateAsc,
        SortOrder.NameAsc,
        SortOrder.DurationShortest -> "ASC"
    }
}

fun SortOrder.toRecordsSortColumnName(): String {
    return when (this) {
        SortOrder.DateAsc,
        SortOrder.DateDesc -> RECORDS_COLUMN_ADDED
        SortOrder.NameAsc,
        SortOrder.NameDesc -> RECORDS_COLUMN_NAME
        SortOrder.DurationShortest,
        SortOrder.DurationLongest -> RECORDS_COLUMN_DURATION
    }
}

/**
 * Records whose file is gone. [exists] decides per `Record.path`; pass
 * [com.dimowner.audiorecorder.v2.data.FileDataSource.isRecordFileExists] wherever records may live
 * in a user-picked folder, whose paths are document Uris a plain file check cannot see.
 */
fun checkForLostRecords(
    records: List<Record>,
    exists: (path: String) -> Boolean = ::isFileExists,
): List<Record> {
    return records.filter { !exists(it.path) }
}

/**
 * Ids of the records to offer in the lost-records dialog: those of [loaded] whose path is in
 * [missingPaths], and the [pendingIds] an earlier check of the whole library found.
 *
 * A pending id that is among [loaded] is decided by what was just seen. That look is newer than
 * the one the id came from, so a file that is there now, put back or never really gone, is not
 * offered as lost.
 */
fun lostRecordIdsToOffer(
    loaded: List<Record>,
    missingPaths: Set<String>,
    pendingIds: List<Long>,
): List<Long> {
    val loadedIds = loaded.mapTo(HashSet()) { it.id }
    val loadedLostIds = checkForLostRecords(loaded) { path -> path !in missingPaths }.map { it.id }
    return (loadedLostIds + pendingIds.filter { it !in loadedIds }).distinct()
}

/** Whether this record's file is gone; see [checkForLostRecords] for [exists]. */
fun Record.isLostRecord(exists: (path: String) -> Boolean = ::isFileExists): Boolean {
    return !exists(this.path)
}