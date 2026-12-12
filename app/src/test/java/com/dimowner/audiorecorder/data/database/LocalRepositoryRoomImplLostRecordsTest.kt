package com.dimowner.audiorecorder.data.database

import com.dimowner.audiorecorder.data.FileRepository
import com.dimowner.audiorecorder.data.Prefs
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * V1's lost-records check must decide by V2's rule ([LocalRepositoryRoomImpl]'s
 * `findMissingRecordFiles`), not by `File.exists`: a record in a folder the user picked has a
 * `content://` path, which no `File` can see, and V1's Lost records screen offers to delete the
 * rows of everything it is told is lost (NEW-6).
 */
class LocalRepositoryRoomImplLostRecordsTest {

    private val recordDao = mockk<RecordDao>()
    private val askedPaths = mutableListOf<Collection<String>>()
    private var missingPaths: Set<String> = emptySet()
    private var lost: List<Record>? = null

    private lateinit var repository: LocalRepositoryRoomImpl

    @Before
    fun setUp() {
        repository = LocalRepositoryRoomImpl(
            recordDao,
            mockk<FileRepository>(relaxed = true),
            mockk<Prefs>(relaxed = true),
            restoreTrashedRecord = { false },
            findMissingRecordFiles = { paths ->
                askedPaths.add(paths.toList())
                missingPaths.intersect(paths.toSet())
            },
        )
        repository.setOnRecordsLostListener { lost = it }
    }

    @Test
    fun documentRecordsThatArePresent_areNotReportedLost() {
        every { recordDao.getAllRecords() } returns listOf(entity(1, DOC_A), entity(2, DOC_B))

        repository.getAllRecords()

        assertEquals(listOf(listOf(DOC_A, DOC_B)), askedPaths)
        assertNull(lost)
    }

    @Test
    fun onlyTheRecordsTheCheckCallsMissing_areReportedLost() {
        missingPaths = setOf(FILE_GONE)
        every { recordDao.getRecordsByPage(any(), any()) } returns
            listOf(entity(1, DOC_A), entity(2, FILE_GONE), entity(3, FILE_PRESENT))

        repository.getRecords(1)

        assertEquals(listOf(FILE_GONE), lost?.map { it.path })
    }

    @Test
    fun singleRecord_isCheckedTheSameWay() {
        every { recordDao.getRecordById(7L) } returns entity(7, DOC_A)

        repository.getRecord(7)

        assertEquals(listOf(listOf(DOC_A)), askedPaths)
        assertNull(lost)
    }

    @Test
    fun noRecords_noCheck() {
        every { recordDao.getAllRecords() } returns emptyList()

        repository.getAllRecords()

        assertEquals(emptyList<Collection<String>>(), askedPaths)
        assertNull(lost)
    }

    private fun entity(id: Long, path: String) = RecordEntity(
        id = id,
        name = "Record-$id",
        duration = 1000,
        created = 0,
        added = 0,
        removed = Long.MAX_VALUE,
        path = path,
        format = "m4a",
        size = 1,
        sampleRate = 44100,
        channelCount = 2,
        bitrate = 128000,
        isBookmarked = false,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = intArrayOf(),
    )

    private companion object {
        const val TREE = "content://com.android.externalstorage.documents/tree/primary%3AMyFolder"
        const val DOC_A = "$TREE/document/primary%3AMyFolder%2FRecord-1.m4a"
        const val DOC_B = "$TREE/document/primary%3AMyFolder%2FRecord-2.m4a"
        const val FILE_GONE = "/nonexistent/Record-2.m4a"
        const val FILE_PRESENT = "/storage/emulated/0/Music/AudioRecorder/Record-3.m4a"
    }
}
