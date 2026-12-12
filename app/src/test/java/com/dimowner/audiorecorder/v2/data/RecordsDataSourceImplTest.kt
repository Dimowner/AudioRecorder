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

import androidx.sqlite.db.SupportSQLiteQuery
import com.dimowner.audiorecorder.app.info.RecordInfo
import com.dimowner.audiorecorder.audio.AudioDecoder
import com.dimowner.audiorecorder.v2.app.records.models.RecordsFilter
import com.dimowner.audiorecorder.v2.audio.BrokenRecordRestorer
import com.dimowner.audiorecorder.v2.audio.TagScratchCleaner
import com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.data.room.RecordDao
import com.dimowner.audiorecorder.v2.data.room.RecordEntity
import com.dimowner.audiorecorder.v2.data.room.RecordIdAndPath
import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecordsDataSourceImplTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @MockK
    lateinit var prefs: PrefsV2

    @MockK
    lateinit var recordDao: RecordDao

    @MockK
    lateinit var fileDataSource: FileDataSource

    @MockK
    lateinit var brokenRecordRestorer: BrokenRecordRestorer

    @RelaxedMockK
    lateinit var mediaStoreIndexer: MediaStoreIndexer

    @MockK
    lateinit var recordsTrash: RecordsTrash

    @MockK
    lateinit var recordsPublisher: RecordsPublisher

    @MockK
    lateinit var tagScratchCleaner: TagScratchCleaner

    private lateinit var recordsDataSourceImpl: RecordsDataSourceImpl

    private val testRecordEntity =  RecordEntity(
        id = 101,
        name = "name",
        duration = 100,
        created = 100500,
        added =  500100,
        removed = -1,
        path = "path",
        format = "format",
        size = 400,
        sampleRate = 32000,
        channelCount = 2,
        bitrate = 128000,
        isBookmarked = true,
        isWaveformProcessed = true,
        isMovedToRecycle = false,
        amps = intArrayOf(1, 2, 3, 4)
    )

    @Before
    fun setUp() {
        MockKAnnotations.init(this)

        // Null means "recordings are in app-private storage", so tags are written in place —
        // which is what these tests assert against.
        every { fileDataSource.getRewriteScratchDir(any()) } returns null
        // Plain file paths throughout: the recording is handed to the block as it is.
        every { fileDataSource.useRecordAsFile(any(), any(), any<(File) -> Any?>()) } answers {
            thirdArg<(File) -> Any?>().invoke(File(firstArg<String>()))
        }
        every { fileDataSource.getRecordFileSize(any()) } answers { File(firstArg<String>()).length() }
        every { fileDataSource.findRecordFileSize(any()) } answers { File(firstArg<String>()).length() }
        every { tagScratchCleaner.isRestorePending(any()) } returns false
        every { fileDataSource.getRecordFileName(any()) } answers { File(firstArg<String>()).name }

        recordsDataSourceImpl = RecordsDataSourceImpl(
            prefs,
            recordDao,
            fileDataSource,
            brokenRecordRestorer,
            mediaStoreIndexer,
            // No scratch dir: AAC sidecars are written next to the recording, as before.
            ScratchDirProvider { null },
            recordsTrash,
            recordsPublisher,
            tagScratchCleaner,
        )
    }

    @Test
    fun test_getRecord() = runBlocking {
        val id = 101L

        every {  recordDao.getRecordById(id) } returns testRecordEntity


        val resultNull = recordsDataSourceImpl.getRecord(-1)
        assertNull(resultNull)

        val result = recordsDataSourceImpl.getRecord(id)

        assertNotNull(result)
        assertEquals(id, result?.id)
        assertEquals("name", result?.name)
        assertEquals(100L, result?.durationMills)
        assertEquals(100500L, result?.created)
        assertEquals(500100L, result?.added)
        assertEquals(-1L, result?.removed)
        assertEquals("path", result?.path)
        assertEquals("format", result?.format)
        assertEquals(400L, result?.size)
        assertEquals(32000, result?.sampleRate)
        assertEquals(2, result?.channelCount)
        assertEquals(128000, result?.bitrate)
        assertEquals(true, result?.isBookmarked)
        assertEquals(true, result?.isWaveformProcessed)
        assertEquals(false, result?.isMovedToRecycle)
        assertEquals(intArrayOf(1, 2, 3, 4).size, result?.amps?.size)
    }

    @Test
    fun test_getRecords() = runBlocking {
        val id1 = 101L
        val id2 = 201L
        val recordName1 = "record 1"
        val recordName2 = "record 2"

        val testRecord1 = testRecordEntity.copy(id = id1, name = recordName1)
        val testRecord2 = testRecordEntity.copy(id = id2, name = recordName2)

        every { recordDao.getRecordsByIds(listOf(id1, id2)) } returns listOf(testRecord1, testRecord2)

        val emptyList = recordsDataSourceImpl.getRecords(listOf(-1))
        assertTrue(emptyList.isEmpty())

        val result = recordsDataSourceImpl.getRecords(listOf(id1, id2))

        assertEquals(2, result.size)
        assertEquals(id1, result[0].id)
        assertEquals(id2, result[1].id)
        assertEquals(recordName1, result[0].name)
        assertEquals(recordName2, result[1].name)
    }

    @Test
    fun test_updateRecord() = runBlocking {
        val id = 101L
        val recordName = "record 1"
        val record = testRecordEntity.copy(id = id, name = recordName).toRecord()

        every {  recordDao.updateRecord(record.toRecordEntity()) } returns 1

        val isUpdated = recordsDataSourceImpl.updateRecord(record)
        assertTrue(isUpdated)
    }

    @Test
    fun test_updateRecordDescription_db_only_updates_db_when_write_to_file_false() = runBlocking {
        val id = 101L
        val description = "A note for this record"

        every { recordDao.getRecordById(id) } returns testRecordEntity
        every { recordDao.updateRecord(any()) } returns 1

        val result = recordsDataSourceImpl.updateRecordDescription(id, description, writeToFile = false)

        assertTrue(result)
        verify(exactly = 1) {
            recordDao.updateRecord(
                testRecordEntity.toRecord().copy(description = description).toRecordEntity()
            )
        }
    }

    @Test
    fun test_updateRecordDescription_removes_comment_tag_from_file_when_write_to_file_false() = runBlocking {
        val id = 101L
        val testFile = tempFolder.newFile("test.mp3")
        val entityWithRealPath = testRecordEntity.copy(path = testFile.absolutePath)
        val audioFileMock = mockk<AudioFile>(relaxed = true)
        val tagMock = mockk<Tag>(relaxed = true)

        mockkStatic(AudioFileIO::class)
        try {
            every { AudioFileIO.read(testFile) } returns audioFileMock
            every { audioFileMock.tagOrCreateAndSetDefault } returns tagMock
            every { AudioFileIO.write(audioFileMock) } just Runs

            every { recordDao.getRecordById(id) } returns entityWithRealPath
            every { recordDao.updateRecord(any()) } returns 1

            recordsDataSourceImpl.updateRecordDescription(
                id,
                "some description",
                writeToFile = false
            )

            verify { tagMock.deleteField(FieldKey.COMMENT) }
            verify(exactly = 0) { tagMock.setField(FieldKey.COMMENT, any()) }
        } finally {
            unmockkStatic(AudioFileIO::class)
        }
    }

    @Test
    fun test_updateRecordDescription_real_file_gets_the_rewrite_scratch_dir_and_is_rescanned() = runBlocking {
        val id = 101L
        val file = tempFolder.newFile("note.opus")
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = file.absolutePath)
        every { recordDao.updateRecord(any()) } returns 1

        recordsDataSourceImpl.updateRecordDescription(id, "some description", writeToFile = true)

        verify(exactly = 1) { fileDataSource.getRewriteScratchDir(any()) }
        // The tag changed the file's size, which other apps read from MediaStore.
        verify(exactly = 1) { mediaStoreIndexer.index(file) }
    }

    @Test
    fun test_updateRecordDescription_document_is_not_copied_through_scratch_a_second_time() = runBlocking {
        val id = 101L
        val documentPath = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2Fnote.opus"
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = documentPath)
        every { recordDao.updateRecord(any()) } returns 1

        val result = recordsDataSourceImpl.updateRecordDescription(id, "some description", writeToFile = true)

        assertTrue(result)
        // useRecordAsFile already hands the tag writer a private copy, which can hold a sibling.
        verify(exactly = 0) { fileDataSource.getRewriteScratchDir(any()) }
        verify(exactly = 1) { fileDataSource.useRecordAsFile(documentPath, true, any<(File) -> Any?>()) }
        // MediaStore does not know the document by that path, nor would a scan of the copy help.
        verify(exactly = 0) { mediaStoreIndexer.index(any()) }
    }

    /**
     * Runs [block] with jaudiotagger faked so that "writing the tag" appends [grownBy] bytes to
     * [file], which is what a first-time tag block or a longer M4A description does to a real one.
     */
    private inline fun <T> withTagWriteGrowing(file: File, grownBy: Int, block: () -> T): T {
        val audioFileMock = mockk<AudioFile>(relaxed = true)
        val tagMock = mockk<Tag>(relaxed = true)
        mockkStatic(AudioFileIO::class)
        try {
            every { AudioFileIO.read(file) } returns audioFileMock
            every { audioFileMock.tagOrCreateAndSetDefault } returns tagMock
            every { AudioFileIO.write(audioFileMock) } answers { file.appendBytes(ByteArray(grownBy)) }
            return block()
        } finally {
            unmockkStatic(AudioFileIO::class)
        }
    }

    @Test
    fun test_updateRecordDescription_stores_the_size_the_tag_left_the_file_with() = runBlocking {
        val id = 101L
        val file = tempFolder.newFile("grown.mp3").apply { writeBytes(ByteArray(400)) }
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = file.absolutePath, size = 400)
        every { recordDao.updateRecord(any()) } returns 1
        every { recordDao.updateRecordSize(any(), any()) } returns 1

        val result = withTagWriteGrowing(file, grownBy = 138) {
            recordsDataSourceImpl.updateRecordDescription(id, "a note", writeToFile = true)
        }

        assertTrue(result)
        assertEquals(538L, file.length())
        // Only the size is written, so a rename or new waveform made meanwhile is not undone.
        verify(exactly = 1) { recordDao.updateRecordSize(id, 538L) }
        verify(exactly = 1) { recordDao.updateRecord(any()) }
    }

    @Test
    fun test_updateRecordDescription_leaves_the_stored_size_alone_when_the_file_did_not_change() = runBlocking {
        val id = 101L
        val file = tempFolder.newFile("same.mp3").apply { writeBytes(ByteArray(400)) }
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = file.absolutePath, size = 400)
        every { recordDao.updateRecord(any()) } returns 1

        val result = withTagWriteGrowing(file, grownBy = 0) {
            recordsDataSourceImpl.updateRecordDescription(id, "a note", writeToFile = true)
        }

        assertTrue(result)
        verify(exactly = 0) { recordDao.updateRecordSize(any(), any()) }
    }

    @Test
    fun test_updateRecordDescription_takes_a_documents_size_from_the_copy_it_wrote_back() = runBlocking {
        val id = 101L
        val documentPath = "content://com.android.externalstorage.documents/tree/primary%3ARecs/document/primary%3ARecs%2Fnote.mp3"
        // What useRecordAsFile hands the block: the document's private copy.
        val copy = tempFolder.newFile("note.mp3").apply { writeBytes(ByteArray(400)) }
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = documentPath, size = 400)
        every { recordDao.updateRecord(any()) } returns 1
        every { recordDao.updateRecordSize(any(), any()) } returns 1
        every { fileDataSource.useRecordAsFile(documentPath, true, any<(File) -> Any?>()) } answers {
            thirdArg<(File) -> Any?>().invoke(copy)
        }

        val result = withTagWriteGrowing(copy, grownBy = 50) {
            recordsDataSourceImpl.updateRecordDescription(id, "a note", writeToFile = true)
        }

        assertTrue(result)
        verify(exactly = 1) { recordDao.updateRecordSize(id, 450L) }
        // Asking the provider would give 0 for one that reports no size, and store that.
        verify(exactly = 0) { fileDataSource.getRecordFileSize(any()) }
    }

    @Test
    fun test_updateRecordDescription_never_stores_a_size_of_zero() = runBlocking {
        val id = 101L
        val file = tempFolder.newFile("empty.mp3")
        every { recordDao.getRecordById(id) } returns testRecordEntity.copy(path = file.absolutePath, size = 400)
        every { recordDao.updateRecord(any()) } returns 1

        val result = withTagWriteGrowing(file, grownBy = 0) {
            recordsDataSourceImpl.updateRecordDescription(id, "a note", writeToFile = true)
        }

        assertTrue(result)
        verify(exactly = 0) { recordDao.updateRecordSize(any(), any()) }
    }

    @Test
    fun test_updateRecordDescription_record_not_found() = runBlocking {
        val id = 101L

        every { recordDao.getRecordById(id) } returns null

        val result = recordsDataSourceImpl.updateRecordDescription(id, "note", writeToFile = true)

        assertFalse(result)
        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun test_updateRecordDescription_truncates_description_over_500_chars() = runBlocking {
        val id = 101L
        val longDescription = "A".repeat(600)

        every { recordDao.getRecordById(id) } returns testRecordEntity
        every { recordDao.updateRecord(any()) } returns 1

        val result = recordsDataSourceImpl.updateRecordDescription(id, longDescription, writeToFile = false)

        assertTrue(result)
        verify(exactly = 1) {
            recordDao.updateRecord(
                testRecordEntity.toRecord().copy(description = "A".repeat(500)).toRecordEntity()
            )
        }
    }

    @Test
    fun test_updateRecordDescription_keeps_description_at_exactly_500_chars() = runBlocking {
        val id = 101L
        val description500 = "B".repeat(500)

        every { recordDao.getRecordById(id) } returns testRecordEntity
        every { recordDao.updateRecord(any()) } returns 1

        val result = recordsDataSourceImpl.updateRecordDescription(id, description500, writeToFile = false)

        assertTrue(result)
        verify(exactly = 1) {
            recordDao.updateRecord(
                testRecordEntity.toRecord().copy(description = description500).toRecordEntity()
            )
        }
    }

    @Test
    fun test_updateRecords() = runBlocking {
        val id1 = 101L
        val id2 = 201L
        val recordName1 = "record 1"
        val recordName2 = "record 2"

        val testRecord1 = testRecordEntity.copy(id = id1, name = recordName1).toRecord()
        val testRecord2 = testRecordEntity.copy(id = id2, name = recordName2).toRecord()

        every {  recordDao.updateRecords(
            listOf(testRecord1.toRecordEntity(), testRecord2.toRecordEntity()))
        } returns 2

        val updatedCount = recordsDataSourceImpl.updateRecords(listOf(testRecord1, testRecord2))
        assertEquals(2, updatedCount)
    }

    @Test
    fun test_getActiveRecord() = runBlocking {
        val id = 101L
        every { recordDao.getRecordById(id) } returns testRecordEntity
        every { prefs.activeRecordId } returns -1

        val resultNull = recordsDataSourceImpl.getActiveRecord()
        assertNull(resultNull)

        every { prefs.activeRecordId } returns id

        val result = recordsDataSourceImpl.getActiveRecord()

        assertNotNull(result)
        assertEquals(id, result?.id)
        assertEquals("name", result?.name)
        assertEquals(100L, result?.durationMills)
        assertEquals(100500L, result?.created)
        assertEquals(500100L, result?.added)
        assertEquals(-1L, result?.removed)
        assertEquals("path", result?.path)
        assertEquals("format", result?.format)
        assertEquals(400L, result?.size)
        assertEquals(32000, result?.sampleRate)
        assertEquals(2, result?.channelCount)
        assertEquals(128000, result?.bitrate)
        assertEquals(true, result?.isBookmarked)
        assertEquals(true, result?.isWaveformProcessed)
        assertEquals(false, result?.isMovedToRecycle)
        assertEquals(intArrayOf(1, 2, 3, 4).size, result?.amps?.size)
    }

    @Test
    fun test_renameRecord_success() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "record_new_name"
        val renamedPath = "path/record_new_name"

        every { fileDataSource.renameFile(record.path, newName) } returns renamedPath
        every { recordDao.updateRecord(any()) } returns 1

        val result = recordsDataSourceImpl.renameRecord(record, newName)

        assertTrue(result)
        verify(exactly = 1) { fileDataSource.renameFile(record.path, newName) }
        verify(exactly = 1) {
            recordDao.updateRecord(
                record.copy(name = newName, path = renamedPath).toRecordEntity()
            )
        }
    }

    @Test
    fun test_renameRecord_step_1_failed() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "record_new_name"

        every { fileDataSource.renameFile(record.path, newName) } throws Exception("Failed to rename")

        val result = recordsDataSourceImpl.renameRecord(record, newName)

        assertFalse(result)
        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun test_renameRecord_step_2_failed_update_returns_0_and_rollback_success() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "record_new_name"
        val renamedPath = "path/record_new_name"

        every { fileDataSource.renameFile(record.path, newName) } returns renamedPath
        every { recordDao.updateRecord(any()) } returns 0
        every { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) } returns record.path

        val result = recordsDataSourceImpl.renameRecord(record, newName)

        assertFalse(result)
        verify(exactly = 1) { fileDataSource.renameFile(record.path, newName) }
        verify(exactly = 1) { recordDao.updateRecord(record.copy(name = newName, path = renamedPath).toRecordEntity()) }
        verify(exactly = 1) { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) }
    }

    @Test
    fun test_renameRecord_step_2_failed_and_rollback_success() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "record_new_name"
        val renamedPath = "path/record_new_name"

        every { fileDataSource.renameFile(record.path, newName) } returns renamedPath
        every { recordDao.updateRecord(any()) } throws Exception("Failed to update record")
        every { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) } returns record.path

        val result = recordsDataSourceImpl.renameRecord(record, newName)

        assertFalse(result)
        verify(exactly = 1) { fileDataSource.renameFile(record.path, newName) }
        verify(exactly = 1) { recordDao.updateRecord(record.copy(name = newName, path = renamedPath).toRecordEntity()) }
        verify(exactly = 1) { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) }
    }

    @Test
    fun test_renameRecord_step_2_failed_and_rollback_failed() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "record_new_name"
        val renamedPath = "path/record_new_name"

        every { fileDataSource.renameFile(record.path, newName) } returns renamedPath
        every { recordDao.updateRecord(any()) } throws Exception("Failed to update record")
        every { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) } throws Exception("Failed to rollback")

        val result = recordsDataSourceImpl.renameRecord(record, newName)

        assertFalse(result)
        verify(exactly = 1) { fileDataSource.renameFile(record.path, newName) }
        verify(exactly = 1) { fileDataSource.renameFile(renamedPath, FILE_BASE_NAME) }
    }

    @Test
    fun test_renameRecord_names_the_file_without_characters_shared_storage_refuses() = runBlocking {
        val record = testRecordEntity.toRecord()
        val newName = "Meeting 10:30? a/b"
        val renamedPath = "Meeting 10_30_ a_b.m4a"

        every { fileDataSource.renameFile(record.path, "Meeting 10_30_ a_b") } returns renamedPath
        every { recordDao.updateRecord(any()) } returns 1

        assertTrue(recordsDataSourceImpl.renameRecord(record, newName))

        verify(exactly = 1) { fileDataSource.renameFile(record.path, "Meeting 10_30_ a_b") }
        // The app shows the name as typed.
        verify(exactly = 1) { recordDao.updateRecord(record.copy(name = newName, path = renamedPath).toRecordEntity()) }
    }

    @Test
    fun test_renameRecord_that_keeps_the_file_name_changes_only_the_row() = runBlocking {
        // Moved into shared storage as "Meeting 10_30_.m4a", shown as "Meeting 10:30?".
        val record = testRecordEntity.toRecord().copy(name = "Meeting 10:30?", path = "dir/Meeting 10_30_.m4a")
        every { recordDao.updateRecord(any()) } returns 1

        assertTrue(recordsDataSourceImpl.renameRecord(record, "Meeting 10:30*"))

        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
        verify(exactly = 1) { recordDao.updateRecord(record.copy(name = "Meeting 10:30*").toRecordEntity()) }
        verify(exactly = 0) { mediaStoreIndexer.reindex(any(), any()) }
    }

    @Test
    fun test_renameRecord_that_keeps_the_file_name_does_not_touch_the_file_when_the_row_fails() = runBlocking {
        val record = testRecordEntity.toRecord().copy(name = "Meeting 10:30?", path = "dir/Meeting 10_30_.m4a")
        every { recordDao.updateRecord(any()) } returns 0

        assertFalse(recordsDataSourceImpl.renameRecord(record, "Meeting 10:30*"))

        verify(exactly = 0) { fileDataSource.renameFile(any(), any()) }
    }

    @Test
    fun test_renameRecord_rolls_back_to_the_file_name_not_the_record_name() = runBlocking {
        // The row's name is not the file's; rolled back to the row's, the row would point at a
        // file that is not there any more.
        val record = testRecordEntity.toRecord().copy(name = "Meeting 10:30?", path = "dir/Meeting 10_30_.m4a")
        every { fileDataSource.renameFile(record.path, "Other") } returns "dir/Other.m4a"
        every { recordDao.updateRecord(any()) } returns 0
        every { fileDataSource.renameFile("dir/Other.m4a", "Meeting 10_30_") } returns record.path

        assertFalse(recordsDataSourceImpl.renameRecord(record, "Other"))

        verify(exactly = 1) { fileDataSource.renameFile("dir/Other.m4a", "Meeting 10_30_") }
    }

    @Test
    fun test_renameRecord_refused_by_storage_changes_nothing() = runBlocking {
        val record = testRecordEntity.toRecord()
        every { fileDataSource.renameFile(record.path, any()) } returns null

        assertFalse(recordsDataSourceImpl.renameRecord(record, "Other"))

        verify(exactly = 0) { recordDao.updateRecord(any()) }
    }

    @Test
    fun test_deleteRecordAndFileForever_success() = runBlocking {
        val recordId = 101L

        every { recordDao.getRecordById(recordId) } returns testRecordEntity
        every { recordDao.deleteRecordById(recordId) } returns Unit
        every { fileDataSource.deleteRecordFile(testRecordEntity.path) } returns true

        val result = recordsDataSourceImpl.deleteRecordAndFileForever(recordId)

        assertTrue(result)
        verify(exactly = 1) { recordDao.deleteRecordById(recordId) }
        verify(exactly = 1) { fileDataSource.deleteRecordFile(testRecordEntity.path) }
    }

    @Test
    fun test_deleteRecordAndFileForever_step_1_failed() = runBlocking {
        val recordId = 101L

        every { recordDao.getRecordById(recordId) } returns testRecordEntity
        every { recordDao.deleteRecordById(recordId) } throws Exception("Failed to delete")

        val result = recordsDataSourceImpl.deleteRecordAndFileForever(recordId)

        assertFalse(result)
        verify(exactly = 0) { fileDataSource.deleteRecordFile(any()) }
    }

    @Test
    fun test_deleteRecordAndFileForever_step_2_failed() = runBlocking {
        val recordId = 101L

        every { recordDao.getRecordById(recordId) } returns testRecordEntity
        every { recordDao.deleteRecordById(recordId) } returns Unit
        every { fileDataSource.deleteRecordFile(testRecordEntity.path) } returns false andThen false

        val result = recordsDataSourceImpl.deleteRecordAndFileForever(recordId)

        assertFalse(result)
        verify(exactly = 1) { recordDao.deleteRecordById(recordId) }
        verify(exactly = 2) { fileDataSource.deleteRecordFile(testRecordEntity.path) }
    }

    @Test
    fun test_deleteRecordAndFileForever_step_2_failed_step2_retry_success() = runBlocking {
        val recordId = 101L

        every { recordDao.getRecordById(recordId) } returns testRecordEntity
        every { recordDao.deleteRecordById(recordId) } returns Unit
        every { fileDataSource.deleteRecordFile(testRecordEntity.path) } returns false andThen true

        val result = recordsDataSourceImpl.deleteRecordAndFileForever(recordId)

        assertTrue(result)
        verify(exactly = 1) { recordDao.deleteRecordById(recordId) }
        verify(exactly = 2) { fileDataSource.deleteRecordFile(testRecordEntity.path) }
    }

    // ==================== trash and restore ====================
    // What hiding the file of a trashed recording does is RecordsTrashTest's. These cover what the
    // data source decides on top of it.

    private fun givenNotInUse(recordId: Long) {
        every { recordsPublisher.isHeld(recordId) } returns false
        every { prefs.recordedRecordId } returns -1L
    }

    @Test
    fun test_moveRecordToRecycle_hands_the_record_to_the_trash_with_its_file_to_hide() = runBlocking {
        val record = testRecordEntity.copy(id = 101L)
        every { recordDao.getRecordById(101L) } returns record
        givenNotInUse(101L)
        every { recordsTrash.trash(any(), any(), any()) } returns true

        val result = recordsDataSourceImpl.moveRecordToRecycle(101L)

        assertTrue(result)
        verify(exactly = 1) { recordsTrash.trash(record, true, any()) }
    }

    @Test
    fun test_moveRecordToRecycle_leaves_the_file_of_a_held_record_alone() = runBlocking {
        val record = testRecordEntity.copy(id = 101L)
        every { recordDao.getRecordById(101L) } returns record
        every { recordsPublisher.isHeld(101L) } returns true
        every { prefs.recordedRecordId } returns -1L
        every { recordsTrash.trash(any(), any(), any()) } returns true

        val result = recordsDataSourceImpl.moveRecordToRecycle(101L)

        // Trashed all the same: only the rename waits for whatever is working on the file.
        assertTrue(result)
        verify(exactly = 1) { recordsTrash.trash(record, false, any()) }
    }

    @Test
    fun test_moveRecordToRecycle_leaves_the_file_of_the_recording_in_progress_alone() = runBlocking {
        val record = testRecordEntity.copy(id = 101L)
        every { recordDao.getRecordById(101L) } returns record
        every { recordsPublisher.isHeld(101L) } returns false
        every { prefs.recordedRecordId } returns 101L
        every { recordsTrash.trash(any(), any(), any()) } returns true

        recordsDataSourceImpl.moveRecordToRecycle(101L)

        verify(exactly = 1) { recordsTrash.trash(record, false, any()) }
    }

    @Test
    fun test_moveRecordToRecycle_recordNotFound_returnsFalse() = runBlocking {
        every { recordDao.getRecordById(999L) } returns null

        val result = recordsDataSourceImpl.moveRecordToRecycle(999L)

        assertFalse(result)
        verify(exactly = 0) { recordsTrash.trash(any(), any(), any()) }
    }

    @Test
    fun test_moveRecordToRecycle_reports_a_record_the_trash_could_not_take() = runBlocking {
        every { recordDao.getRecordById(101L) } returns testRecordEntity.copy(id = 101L)
        givenNotInUse(101L)
        every { recordsTrash.trash(any(), any(), any()) } returns false

        assertFalse(recordsDataSourceImpl.moveRecordToRecycle(101L))
    }

    @Test
    fun test_moveRecordsToRecycle_counts_the_records_that_were_trashed() = runBlocking {
        val ids = listOf(101L, 102L, 103L)
        val records = ids.map { testRecordEntity.copy(id = it) }
        every { recordDao.getRecordsByIds(ids) } returns records
        every { recordsPublisher.isHeld(any()) } returns false
        every { prefs.recordedRecordId } returns -1L
        every { recordsTrash.trash(any(), any(), any()) } answers { firstArg<RecordEntity>().id != 102L }

        val resultCount = recordsDataSourceImpl.moveRecordsToRecycle(ids)

        assertEquals(2, resultCount)
        verify(exactly = 3) { recordsTrash.trash(any(), true, any()) }
    }

    @Test
    fun test_restoreRecordFromRecycle_hands_the_record_to_the_trash() = runBlocking {
        val record = testRecordEntity.copy(id = 101L, isMovedToRecycle = true, removed = 999L)
        every { recordDao.getRecordById(101L) } returns record
        every { recordsTrash.restore(record) } returns true

        val result = recordsDataSourceImpl.restoreRecordFromRecycle(101L)

        assertTrue(result)
        verify(exactly = 1) { recordsTrash.restore(record) }
    }

    @Test
    fun test_restoreRecordFromRecycle_recordNotFound() = runBlocking {
        every { recordDao.getRecordById(999L) } returns null

        val result = recordsDataSourceImpl.restoreRecordFromRecycle(999L)

        assertFalse(result)
        verify(exactly = 0) { recordsTrash.restore(any()) }
    }

    @Test
    fun test_restoreRecordFromRecycle_reports_a_restore_the_trash_could_not_do() = runBlocking {
        val record = testRecordEntity.copy(id = 101L, isMovedToRecycle = true, removed = 999L)
        every { recordDao.getRecordById(101L) } returns record
        every { recordsTrash.restore(record) } returns false

        assertFalse(recordsDataSourceImpl.restoreRecordFromRecycle(101L))
    }

    // ==================== getAllRecords ====================

    @Test
    fun test_getAllRecords_returnsMappedRecords() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, name = "record_1")
        val entity2 = testRecordEntity.copy(id = 2, name = "record_2")

        every { recordDao.getAllRecords() } returns listOf(entity1, entity2)

        val result = recordsDataSourceImpl.getAllRecords()

        assertEquals(2, result.size)
        assertEquals(1L, result[0].id)
        assertEquals("record_1", result[0].name)
        assertEquals(2L, result[1].id)
        assertEquals("record_2", result[1].name)
    }

    @Test
    fun test_getAllRecords_emptyList() = runBlocking {
        every { recordDao.getAllRecords() } returns emptyList()

        val result = recordsDataSourceImpl.getAllRecords()

        assertTrue(result.isEmpty())
    }

    // ==================== getMovedToRecycleRecords ====================

    @Test
    fun test_getMovedToRecycleRecords_returnsMappedRecords() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, name = "recycled_1", isMovedToRecycle = true)
        val entity2 = testRecordEntity.copy(id = 2, name = "recycled_2", isMovedToRecycle = true)

        every { recordDao.getMovedToRecycleRecords() } returns listOf(entity1, entity2)

        val result = recordsDataSourceImpl.getMovedToRecycleRecords()

        assertEquals(2, result.size)
        assertEquals(1L, result[0].id)
        assertEquals("recycled_1", result[0].name)
        assertTrue(result[0].isMovedToRecycle)
        assertEquals(2L, result[1].id)
        assertEquals("recycled_2", result[1].name)
        assertTrue(result[1].isMovedToRecycle)
    }

    @Test
    fun test_getMovedToRecycleRecords_emptyList() = runBlocking {
        every { recordDao.getMovedToRecycleRecords() } returns emptyList()

        val result = recordsDataSourceImpl.getMovedToRecycleRecords()

        assertTrue(result.isEmpty())
    }

    // ==================== getMovedToRecycleRecords (paged) ====================

    @Test
    fun test_getMovedToRecycleRecords_paged_firstPage_returnsMappedRecords() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, name = "recycled_1", isMovedToRecycle = true)
        val entity2 = testRecordEntity.copy(id = 2, name = "recycled_2", isMovedToRecycle = true)

        every { recordDao.getMovedToRecycleRecordsByPage(10, 0) } returns listOf(entity1, entity2)

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 1, pageSize = 10)

        assertEquals(2, result.size)
        assertEquals(1L, result[0].id)
        assertEquals("recycled_1", result[0].name)
        assertTrue(result[0].isMovedToRecycle)
        assertEquals(2L, result[1].id)
        assertEquals("recycled_2", result[1].name)
        assertTrue(result[1].isMovedToRecycle)

        verify(exactly = 1) { recordDao.getMovedToRecycleRecordsByPage(10, 0) }
    }

    @Test
    fun test_getMovedToRecycleRecords_paged_secondPage_usesCorrectOffset() = runBlocking {
        val entity = testRecordEntity.copy(id = 11, name = "recycled_11", isMovedToRecycle = true)

        // page=2, pageSize=10 → offset = (2-1)*10 = 10
        every { recordDao.getMovedToRecycleRecordsByPage(10, 10) } returns listOf(entity)

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 2, pageSize = 10)

        assertEquals(1, result.size)
        assertEquals(11L, result[0].id)

        verify(exactly = 1) { recordDao.getMovedToRecycleRecordsByPage(10, 10) }
    }

    @Test
    fun test_getMovedToRecycleRecords_paged_thirdPage_usesCorrectOffset() = runBlocking {
        // page=3, pageSize=5 → offset = (3-1)*5 = 10
        every { recordDao.getMovedToRecycleRecordsByPage(5, 10) } returns emptyList()

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 3, pageSize = 5)

        assertTrue(result.isEmpty())
        verify(exactly = 1) { recordDao.getMovedToRecycleRecordsByPage(5, 10) }
    }

    @Test
    fun test_getMovedToRecycleRecords_paged_emptyList() = runBlocking {
        every { recordDao.getMovedToRecycleRecordsByPage(10, 0) } returns emptyList()

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 1, pageSize = 10)

        assertTrue(result.isEmpty())
        verify(exactly = 1) { recordDao.getMovedToRecycleRecordsByPage(10, 0) }
    }

    @Test
    fun test_getMovedToRecycleRecords_paged_fullPage_returnsAllItems() = runBlocking {
        val entities = (1..10).map { i ->
            testRecordEntity.copy(id = i.toLong(), name = "recycled_$i", isMovedToRecycle = true)
        }

        every { recordDao.getMovedToRecycleRecordsByPage(10, 0) } returns entities

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 1, pageSize = 10)

        assertEquals(10, result.size)
        result.forEachIndexed { index, record ->
            assertEquals((index + 1).toLong(), record.id)
            assertTrue(record.isMovedToRecycle)
        }
    }

    @Test
    fun test_getMovedToRecycleRecords_paged_pageSizeOne_firstPage() = runBlocking {
        val entity = testRecordEntity.copy(id = 99, name = "recycled_99", isMovedToRecycle = true)
        // page=1, pageSize=1 → offset=0
        every { recordDao.getMovedToRecycleRecordsByPage(1, 0) } returns listOf(entity)

        val result = recordsDataSourceImpl.getMovedToRecycleRecords(page = 1, pageSize = 1)

        assertEquals(1, result.size)
        assertEquals(99L, result[0].id)
        verify(exactly = 1) { recordDao.getMovedToRecycleRecordsByPage(1, 0) }
    }

    // ==================== getMovedToRecycleRecordsCount ====================

    @Test
    fun test_getMovedToRecycleRecordsCount() = runBlocking {
        every { recordDao.getMovedToRecycleRecordsCount() } returns 5

        val result = recordsDataSourceImpl.getMovedToRecycleRecordsCount()

        assertEquals(5, result)
    }

    @Test
    fun test_getMovedToRecycleRecordsCount_zero() = runBlocking {
        every { recordDao.getMovedToRecycleRecordsCount() } returns 0

        val result = recordsDataSourceImpl.getMovedToRecycleRecordsCount()

        assertEquals(0, result)
    }

    // ==================== getRecords (paged) ====================

    @Test
    fun test_getRecords_paged_defaultSortOrder() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, name = "record_1")
        val entity2 = testRecordEntity.copy(id = 2, name = "record_2")

        every { recordDao.getRecordsRewQuery(any()) } returns listOf(entity1, entity2)

        val result = recordsDataSourceImpl.getRecords(page = 1, pageSize = 10)

        assertEquals(2, result.size)
        assertEquals(1L, result[0].id)
        assertEquals(2L, result[1].id)

        verify(exactly = 1) { recordDao.getRecordsRewQuery(any()) }
    }

    @Test
    fun test_getRecords_paged_withBookmarked() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, name = "bookmarked_1", isBookmarked = true)
        val querySlot = slot<SupportSQLiteQuery>()

        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(entity1)

        val result = recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = RecordsFilter(bookmarkedOnly = true)
        )

        assertTrue(querySlot.captured.sql.contains("isBookmarked = 1"))
        assertEquals(1, result.size)
        assertEquals(1L, result[0].id)
        assertEquals("bookmarked_1", result[0].name)
    }

    @Test
    fun test_getRecords_paged_withoutBookmarkedOnly_addsNoBookmarkClause() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns emptyList()

        recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = RecordsFilter(bookmarkedOnly = false)
        )

        assertFalse(querySlot.captured.sql.contains("isBookmarked"))
    }

    @Test
    fun test_getRecords_paged_secondPage() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 11, name = "record_11")

        every { recordDao.getRecordsRewQuery(any()) } returns listOf(entity1)

        val result = recordsDataSourceImpl.getRecords(page = 2, pageSize = 10)

        assertEquals(1, result.size)
        assertEquals(11L, result[0].id)
    }

    @Test
    fun test_getRecords_paged_emptyResult() = runBlocking {
        every { recordDao.getRecordsRewQuery(any()) } returns emptyList()

        val result = recordsDataSourceImpl.getRecords(page = 1, pageSize = 10)

        assertTrue(result.isEmpty())
    }

    @Test
    fun test_getRecords_paged_nameSortOrder() = runBlocking {
        every { recordDao.getRecordsRewQuery(any()) } returns listOf(testRecordEntity)

        val result = recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 20,
            sortOrder = SortOrder.NameAsc
        )

        assertEquals(1, result.size)
    }

    @Test
    fun test_getRecords_paged_noFilter_buildsQueryWithoutInClause() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(testRecordEntity)

        recordsDataSourceImpl.getRecords(page = 1, pageSize = 10)

        val sql = querySlot.captured.sql
        assertTrue(sql.contains("WHERE isMovedToRecycle = 0"))
        assertFalse(sql.contains(" IN ("))
        assertEquals(0, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_withSearchQuery_buildsLikeClauseOverNameAndDescription() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(testRecordEntity)

        val result = recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            searchQuery = "meeting"
        )

        assertEquals(1, result.size)
        val sql = querySlot.captured.sql
        assertTrue(sql.contains("name LIKE ? ESCAPE '\\'"))
        assertTrue(sql.contains("description LIKE ? ESCAPE '\\'"))
        // One bound argument per LIKE.
        assertEquals(2, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_blankSearchQuery_addsNoLikeClause() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns emptyList()

        recordsDataSourceImpl.getRecords(page = 1, pageSize = 10, searchQuery = "   ")

        val sql = querySlot.captured.sql
        assertFalse(sql.contains("LIKE"))
        assertEquals(0, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_searchQueryWithWildcards_escapesThem() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        val bindStatement = mockk<androidx.sqlite.db.SupportSQLiteProgram>(relaxed = true)
        val boundArgs = mutableListOf<String>()
        every { bindStatement.bindString(any(), capture(boundArgs)) } returns Unit
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns emptyList()

        recordsDataSourceImpl.getRecords(page = 1, pageSize = 10, searchQuery = "50%_off")

        querySlot.captured.bindTo(bindStatement)
        // The literal % and _ the user typed must not act as LIKE wildcards.
        assertEquals(listOf("%50\\%\\_off%", "%50\\%\\_off%"), boundArgs)
    }

    @Test
    fun test_getRecords_paged_searchQueryCombinesWithFilter() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(testRecordEntity)

        recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = RecordsFilter(bookmarkedOnly = true, formats = setOf("m4a")),
            searchQuery = "notes"
        )

        val sql = querySlot.captured.sql
        assertTrue(sql.contains("isBookmarked = 1"))
        assertTrue(sql.contains("format IN (?)"))
        assertTrue(sql.contains("LIKE"))
        // 2 search patterns + 1 format
        assertEquals(3, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_withFilter_buildsInClausesAndBindsArgs() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(testRecordEntity)

        val filter = RecordsFilter(
            formats = setOf("mp3", "wav"),
            sampleRates = setOf(44100),
            channelCounts = setOf(1, 2),
            bitrates = setOf(128),
        )

        val result = recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = filter
        )

        assertEquals(1, result.size)

        val sql = querySlot.captured.sql
        assertTrue(sql.contains("format IN (?, ?)"))
        assertTrue(sql.contains("sampleRate IN (?)"))
        assertTrue(sql.contains("channelCount IN (?, ?)"))
        assertTrue(sql.contains("bitrate IN (?)"))
        // 2 formats + 1 sampleRate + 2 channelCounts + 1 bitrate = 6 bound args
        assertEquals(6, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_emptyFilter_addsNoInClause() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns emptyList()

        recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = RecordsFilter()
        )

        val sql = querySlot.captured.sql
        assertFalse(sql.contains(" IN ("))
        assertEquals(0, querySlot.captured.argCount)
    }

    @Test
    fun test_getRecords_paged_partialFilter_onlyFiltersProvidedDimensions() = runBlocking {
        val querySlot = slot<SupportSQLiteQuery>()
        every { recordDao.getRecordsRewQuery(capture(querySlot)) } returns listOf(testRecordEntity)

        recordsDataSourceImpl.getRecords(
            page = 1,
            pageSize = 10,
            filter = RecordsFilter(formats = setOf("m4a"))
        )

        val sql = querySlot.captured.sql
        assertTrue(sql.contains("format IN (?)"))
        assertFalse(sql.contains("sampleRate IN"))
        assertFalse(sql.contains("channelCount IN"))
        assertFalse(sql.contains("bitrate IN"))
        assertEquals(1, querySlot.captured.argCount)
    }

    // ==================== getFilterOptions ====================

    @Test
    fun test_getFilterOptions_mapsDaoValues() = runBlocking {
        every { recordDao.getDistinctFormats() } returns listOf("m4a", "mp3", "wav")
        every { recordDao.getDistinctSampleRates() } returns listOf(8000, 16000, 44100)
        every { recordDao.getDistinctChannelCounts() } returns listOf(1, 2)
        every { recordDao.getDistinctBitrates() } returns listOf(64, 128, 192)

        val result = recordsDataSourceImpl.getFilterOptions()

        assertEquals(listOf("m4a", "mp3", "wav"), result.formats)
        assertEquals(listOf(8000, 16000, 44100), result.sampleRates)
        assertEquals(listOf(1, 2), result.channelCounts)
        assertEquals(listOf(64, 128, 192), result.bitrates)
        assertFalse(result.isEmpty)
    }

    @Test
    fun test_getFilterOptions_emptyWhenNoRecords() = runBlocking {
        every { recordDao.getDistinctFormats() } returns emptyList()
        every { recordDao.getDistinctSampleRates() } returns emptyList()
        every { recordDao.getDistinctChannelCounts() } returns emptyList()
        every { recordDao.getDistinctBitrates() } returns emptyList()

        val result = recordsDataSourceImpl.getFilterOptions()

        assertTrue(result.formats.isEmpty())
        assertTrue(result.sampleRates.isEmpty())
        assertTrue(result.channelCounts.isEmpty())
        assertTrue(result.bitrates.isEmpty())
        assertTrue(result.isEmpty)
    }

    // ==================== insertRecord ====================

    @Test
    fun test_insertRecord() = runBlocking {
        val record = testRecordEntity.toRecord()
        val generatedId = 42L

        every { recordDao.insertRecord(record.toRecordEntity()) } returns generatedId

        val result = recordsDataSourceImpl.insertRecord(record)

        assertEquals(generatedId, result)
        verify(exactly = 1) { recordDao.insertRecord(any()) }
    }

    // ==================== getRecordsCount ====================

    @Test
    fun test_getRecordsCount() = runBlocking {
        every { recordDao.getRecordsCount() } returns 15

        val result = recordsDataSourceImpl.getRecordsCount()

        assertEquals(15, result)
    }

    @Test
    fun test_getRecordsCount_zero() = runBlocking {
        every { recordDao.getRecordsCount() } returns 0

        val result = recordsDataSourceImpl.getRecordsCount()

        assertEquals(0, result)
    }

    // ==================== getRecordTotalDuration ====================
    @Test
    fun test_getRecordTotalDuration() = runBlocking {
        every { recordDao.getRecordTotalDuration() } returns 360000L

        val result = recordsDataSourceImpl.getRecordTotalDuration()

        assertEquals(360000L, result)
    }

    @Test
    fun test_getRecordTotalDuration_zero() = runBlocking {
        every { recordDao.getRecordTotalDuration() } returns 0L

        val result = recordsDataSourceImpl.getRecordTotalDuration()

        assertEquals(0L, result)
    }

    // ==================== clearRecycle ====================

    @Test
    fun test_clearRecycle_success() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, isMovedToRecycle = true)
        val entity2 = testRecordEntity.copy(id = 2, isMovedToRecycle = true)

        every { recordDao.getMovedToRecycleRecords() } returns listOf(entity1, entity2)
        every { recordDao.deleteRecordById(1L) } returns Unit
        every { fileDataSource.deleteRecordFile(entity1.path) } returns true
        every { recordDao.deleteRecordById(2L) } returns Unit
        every { fileDataSource.deleteRecordFile(entity2.path) } returns true

        val result = recordsDataSourceImpl.clearRecycle()

        assertTrue(result)
    }

    @Test
    fun test_clearRecycle_partialFailure_returnsFalse() = runBlocking {
        val entity1 = testRecordEntity.copy(id = 1, isMovedToRecycle = true)
        val entity2 = testRecordEntity.copy(id = 2, isMovedToRecycle = true)

        every { recordDao.getMovedToRecycleRecords() } returns listOf(entity1, entity2)
        every { recordDao.deleteRecordById(1L) } returns Unit
        every { fileDataSource.deleteRecordFile(entity1.path) } returns true
        every { recordDao.deleteRecordById(2L) } returns Unit
        every { fileDataSource.deleteRecordFile(entity2.path) } returns false

        val result = recordsDataSourceImpl.clearRecycle()

        assertFalse(result)
    }

    @Test
    fun test_clearRecycle_singleRecord_dbDeleteFails() = runBlocking {
        val entity = testRecordEntity.copy(id = 1, isMovedToRecycle = true)

        every { recordDao.getMovedToRecycleRecords() } returns listOf(entity)
        every { recordDao.deleteRecordById(1L) } throws Exception("DB error")

        val result = recordsDataSourceImpl.clearRecycle()

        assertFalse(result)
    }

    // ==================== deleteLostRecord ====================

    @Test
    fun test_deleteLostRecord_success() = runBlocking {
        val recordId = 101L

        every { recordDao.deleteRecordById(recordId) } returns Unit
        every { prefs.activeRecordId } returns recordId
        every { prefs.activeRecordId = -1 } returns Unit

        val result = recordsDataSourceImpl.deleteLostRecord(recordId)

        assertTrue(result)
        verify(exactly = 1) { recordDao.deleteRecordById(recordId) }
        verify(exactly = 1) { prefs.activeRecordId = -1 }
    }

    @Test
    fun test_deleteLostRecord_success_activeRecordIdDifferent() = runBlocking {
        val recordId = 101L

        every { recordDao.deleteRecordById(recordId) } returns Unit
        every { prefs.activeRecordId } returns 999L

        val result = recordsDataSourceImpl.deleteLostRecord(recordId)

        assertTrue(result)
        verify(exactly = 1) { recordDao.deleteRecordById(recordId) }
        verify(exactly = 0) { prefs.activeRecordId = -1 }
    }

    @Test
    fun test_deleteLostRecord_dbFailure_returnsFalse() = runBlocking {
        val recordId = 101L

        every { recordDao.deleteRecordById(recordId) } throws Exception("DB error")

        val result = recordsDataSourceImpl.deleteLostRecord(recordId)

        assertFalse(result)
    }

    // ==================== getLostRecordIds ====================

    private val firstId = Long.MIN_VALUE

    private fun idAndPath(id: Long) = RecordIdAndPath(id, "/records/$id.m4a")

    /**
     * The files of [ids] are the only ones that exist, whichever way they are asked about: the whole
     * page at once, as the walk does, or one by one, as the re-check of a suspect does.
     */
    private fun givenFilesExist(vararg ids: Long) {
        val exists = { path: String -> ids.any { path == "/records/$it.m4a" } }
        every { fileDataSource.findMissingRecordFiles(any()) } answers {
            firstArg<Collection<String>>().filterNotTo(HashSet(), exists)
        }
        every { fileDataSource.isRecordFileExists(any()) } answers { exists(firstArg()) }
    }

    private fun givenRows(vararg ids: Long) {
        for (id in ids) {
            every { recordDao.getRecordById(id) } returns testRecordEntity.copy(id = id, path = "/records/$id.m4a")
        }
    }

    @Test
    fun test_getLostRecordIds_emptyLibrary() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns emptyList()

        assertTrue(recordsDataSourceImpl.getLostRecordIds().isEmpty())
    }

    @Test
    fun test_getLostRecordIds_reportsOnlyTheRecordsWhoseFileIsGone() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns listOf(1L, 2L, 3L, 4L).map(::idAndPath)
        givenFilesExist(1L, 3L)
        givenRows(2L, 4L)

        assertEquals(listOf(2L, 4L), recordsDataSourceImpl.getLostRecordIds())
    }

    @Test
    fun test_getLostRecordIds_asksAboutAWholePageOfFilesAtOnce() = runBlocking {
        // For records in a picked folder one question per record is two calls into the provider
        // each; the page goes to findMissingRecordFiles together, and only the one it reports
        // missing is looked at again on its own.
        val paths = listOf(1L, 2L, 3L, 4L).map(::idAndPath)
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns paths
        givenFilesExist(1L, 3L, 4L)
        givenRows(2L)

        recordsDataSourceImpl.getLostRecordIds()

        verify(exactly = 1) { fileDataSource.findMissingRecordFiles(paths.map { it.path }) }
        verify(exactly = 1) { fileDataSource.isRecordFileExists(any()) }
    }

    @Test
    fun test_getLostRecordIds_findsLostRecordsPastTheFirstPage() = runBlocking {
        // The records screen shows the newest 50. A lost record far behind them must still be found,
        // and so must one on the page after a full one.
        val fullPage = (1L..500L).toList()
        every { recordDao.getRecordPathsPageAfterId(firstId, 500) } returns fullPage.map(::idAndPath)
        every { recordDao.getRecordPathsPageAfterId(500L, 500) } returns listOf(501L, 502L).map(::idAndPath)
        givenFilesExist(*(fullPage - 7L).toLongArray(), 501L)
        givenRows(7L, 502L)

        assertEquals(listOf(7L, 502L), recordsDataSourceImpl.getLostRecordIds())
        verify(exactly = 1) { recordDao.getRecordPathsPageAfterId(500L, 500) }
    }

    @Test
    fun test_getLostRecordIds_stopsAtAShortPage() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns listOf(idAndPath(1L))
        givenFilesExist(1L)

        recordsDataSourceImpl.getLostRecordIds()

        verify(exactly = 1) { recordDao.getRecordPathsPageAfterId(any(), any()) }
    }

    @Test
    fun test_getLostRecordIds_aRecordMovedWhileTheWalkRanIsNotLost() = runBlocking {
        // The storage migration copies the file, re-points the row, then deletes the source. The walk
        // read the old path before that, and finds nothing there after.
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns listOf(idAndPath(1L))
        every { fileDataSource.findMissingRecordFiles(any()) } returns setOf("/records/1.m4a")
        every { recordDao.getRecordById(1L) } returns testRecordEntity.copy(id = 1L, path = "/moved/1.m4a")
        every { fileDataSource.isRecordFileExists("/moved/1.m4a") } returns true

        assertTrue(recordsDataSourceImpl.getLostRecordIds().isEmpty())
    }

    @Test
    fun test_getLostRecordIds_aRecordDeletedWhileTheWalkRanIsNotReported() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns listOf(idAndPath(1L))
        every { fileDataSource.findMissingRecordFiles(any()) } returns setOf("/records/1.m4a")
        every { recordDao.getRecordById(1L) } returns null

        assertTrue(recordsDataSourceImpl.getLostRecordIds().isEmpty())
    }

    @Test
    fun test_getLostRecordIds_aRecordTrashedWhileTheWalkRanIsNotReported() = runBlocking {
        // A trashed record is not in the list the user sees, and the trash hides its file.
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns listOf(idAndPath(1L))
        every { fileDataSource.findMissingRecordFiles(any()) } returns setOf("/records/1.m4a")
        every { recordDao.getRecordById(1L) } returns testRecordEntity.copy(id = 1L, isMovedToRecycle = true)
        every { fileDataSource.isRecordFileExists(any()) } returns false

        assertTrue(recordsDataSourceImpl.getLostRecordIds().isEmpty())
    }

    @Test
    fun test_getLostRecordIds_aFailureIsThrownNotPassedOffAsAWholeWalk() = runBlocking {
        // A partial result returned as complete would have the weekly check store its time, and the
        // records the walk never reached would go unchecked for a week.
        every { recordDao.getRecordPathsPageAfterId(firstId, 500) } returns (1L..500L).map(::idAndPath)
        every { recordDao.getRecordPathsPageAfterId(500L, 500) } throws IllegalStateException("db closed")
        givenFilesExist(*((1L..500L).toList() - 3L).toLongArray())
        givenRows(3L)

        val failed = try {
            recordsDataSourceImpl.getLostRecordIds()
            false
        } catch (e: IllegalStateException) {
            true
        }

        assertTrue(failed)
    }

    @Test
    fun test_getLostRecordIds_cancellingDuringTheLastPageWithNothingMissingIsNotSwallowed() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns (1L..10L).map(::idAndPath)
        lateinit var walk: Deferred<List<Long>>
        every { fileDataSource.findMissingRecordFiles(any()) } answers {
            walk.cancel()
            emptySet()
        }
        walk = async(start = CoroutineStart.LAZY) { recordsDataSourceImpl.getLostRecordIds() }

        val cancelled = try {
            walk.await()
            false
        } catch (e: CancellationException) {
            true
        }

        assertTrue("a cancelled walk must not return as if it were complete", cancelled)
    }

    @Test
    fun test_getLostRecordIds_cancellingStopsTheWalk() = runBlocking {
        every { recordDao.getRecordPathsPageAfterId(firstId, any()) } returns (1L..10L).map(::idAndPath)
        lateinit var walk: Deferred<List<Long>>
        every { fileDataSource.findMissingRecordFiles(any()) } answers {
            walk.cancel()
            firstArg<Collection<String>>().toSet()
        }
        // Lazy: the walk must not start before `walk` is assigned, because the page check cancels it.
        walk = async(start = CoroutineStart.LAZY) { recordsDataSourceImpl.getLostRecordIds() }

        val cancelled = try {
            walk.await()
            false
        } catch (e: CancellationException) {
            true
        }

        assertTrue("the walk must not swallow its cancellation", cancelled)
        verify(exactly = 0) { recordDao.getRecordById(any()) }
    }

    @Test
    fun test_getRecords_asksForALongListOfIdsInChunks() = runBlocking {
        // SQLite caps the variables in one statement; a library of lost records can be longer.
        val chunks = mutableListOf<List<Long>>()
        every { recordDao.getRecordsByIds(capture(chunks)) } answers {
            firstArg<List<Long>>().map { testRecordEntity.copy(id = it) }
        }

        val result = recordsDataSourceImpl.getRecords((1L..1200L).toList() + -5L)

        assertEquals(listOf(500, 500, 200), chunks.map { it.size })
        assertEquals("every id comes back once", (1L..1200L).toList(), result.map { it.id }.sorted())
        assertTrue("an invalid id never reaches the query", chunks.none { -5L in it })
    }

    // ==================== deleteRecordAndFileForever - record not found ====================

    @Test
    fun test_deleteRecordAndFileForever_recordNotFound_returnsFalse() = runBlocking {
        val recordId = 999L

        every { recordDao.getRecordById(recordId) } returns null

        val result = recordsDataSourceImpl.deleteRecordAndFileForever(recordId)

        assertFalse(result)
        verify(exactly = 0) { recordDao.deleteRecordById(any()) }
    }

    // ── Restoring a recording a crash interrupted ──────────────────────────────

    /**
     * Runs [block] with the restorer reporting [result] and [AudioDecoder] reading [file] as it is
     * after restoring: [infoSize] bytes, 12 seconds long.
     */
    private inline fun <T> withRestoredFile(
        file: File,
        infoSize: Long,
        result: BrokenRecordRestorer.RestoreResult = BrokenRecordRestorer.RestoreResult.Success(12_000_000L),
        infoFormat: String = "mp3",
        infoSampleRate: Int = 44100,
        block: () -> T,
    ): T {
        every { brokenRecordRestorer.restoreFile(any(), any(), any(), any(), any(), any()) } returns result
        mockkStatic(AudioDecoder::class)
        try {
            every { AudioDecoder.readRecordInfo(file) } returns RecordInfo(
                "name", infoFormat, 12_000_000L, infoSize, file.absolutePath, 0L, infoSampleRate, 1, 128000, false,
            )
            return block()
        } finally {
            unmockkStatic(AudioDecoder::class)
        }
    }

    private fun givenBrokenRecordFile(name: String, format: String = "mp3", sampleRate: Int = 32000): File {
        val file = tempFolder.newFile(name).apply { writeBytes(ByteArray(400)) }
        every { recordDao.getRecordById(101L) } returns testRecordEntity.copy(
            path = file.absolutePath, duration = 0, size = 0, format = format, bitrate = 128000, sampleRate = sampleRate,
        )
        every { prefs.recordAuthorName } returns "Alice"
        return file
    }

    @Test
    fun test_restoreBrokenRecord_writes_the_title_and_author_tags_a_normal_stop_would_have() = runBlocking {
        val file = givenBrokenRecordFile("broken.mp3")
        every { recordDao.updateRecord(any()) } returns 1
        val audioFileMock = mockk<AudioFile>(relaxed = true)
        val tagMock = mockk<Tag>(relaxed = true)
        mockkStatic(AudioFileIO::class)
        try {
            every { AudioFileIO.read(file) } returns audioFileMock
            every { audioFileMock.tagOrCreateAndSetDefault } returns tagMock
            every { AudioFileIO.write(audioFileMock) } just Runs

            val result = withRestoredFile(file, infoSize = 400) {
                recordsDataSourceImpl.restoreBrokenRecord(101L)
            }

            assertTrue(result)
            verify(exactly = 1) { tagMock.setField(FieldKey.TITLE, "name") }
            verify(exactly = 1) { tagMock.setField(FieldKey.ARTIST, "Alice") }
        } finally {
            unmockkStatic(AudioFileIO::class)
        }
    }

    @Test
    fun test_restoreBrokenRecord_stores_the_size_the_tags_left_the_file_with() = runBlocking {
        val file = givenBrokenRecordFile("grown.mp3")
        val saved = slot<RecordEntity>()
        every { recordDao.updateRecord(capture(saved)) } returns 1

        // The decoder read the file before the tags were written, which made it 138 bytes longer.
        val result = withTagWriteGrowing(file, grownBy = 138) {
            withRestoredFile(file, infoSize = 400) { recordsDataSourceImpl.restoreBrokenRecord(101L) }
        }

        assertTrue(result)
        assertEquals(538L, file.length())
        assertEquals(538L, saved.captured.size)
        assertEquals(12_000L, saved.captured.duration)
    }

    @Test
    fun test_restoreBrokenRecord_rescans_the_file_the_tags_resized() = runBlocking {
        val file = givenBrokenRecordFile("rescan.mp3")
        every { recordDao.updateRecord(any()) } returns 1

        withTagWriteGrowing(file, grownBy = 138) {
            withRestoredFile(file, infoSize = 400) { recordsDataSourceImpl.restoreBrokenRecord(101L) }
        }

        verify(exactly = 1) { mediaStoreIndexer.index(file) }
    }

    @Test
    fun test_restoreBrokenRecord_lets_the_restorer_clear_the_frame_index_of_a_plain_file() = runBlocking {
        val file = givenBrokenRecordFile("plain.m4a", format = "m4a")
        every { recordDao.updateRecord(any()) } returns 1

        withRestoredFile(file, infoSize = 400, infoFormat = "m4a") { recordsDataSourceImpl.restoreBrokenRecord(101L) }

        // The file restored is the recording itself, so nothing is left to rebuild from the index.
        verify(exactly = 1) { brokenRecordRestorer.restoreFile(file.path, any(), any(), keepFrameIndex = false, recordId = 101L, matchFrameIndexByName = true) }
    }

    @Test
    fun test_restoreBrokenRecord_still_succeeds_when_the_tags_cannot_be_written() = runBlocking {
        val file = givenBrokenRecordFile("untaggable.mp3")
        val saved = slot<RecordEntity>()
        every { recordDao.updateRecord(capture(saved)) } returns 1
        val audioFileMock = mockk<AudioFile>(relaxed = true)
        mockkStatic(AudioFileIO::class)
        try {
            every { AudioFileIO.read(file) } returns audioFileMock
            every { audioFileMock.tagOrCreateAndSetDefault } returns mockk<Tag>(relaxed = true)
            every { AudioFileIO.write(audioFileMock) } throws java.io.IOException("read-only file")

            val result = withRestoredFile(file, infoSize = 400) {
                recordsDataSourceImpl.restoreBrokenRecord(101L)
            }

            // The audio is back; losing the tags must not make the user think the recording is lost.
            assertTrue(result)
            assertEquals(12_000L, saved.captured.duration)
            assertEquals(400L, saved.captured.size)
        } finally {
            unmockkStatic(AudioFileIO::class)
        }
    }

    @Test
    fun test_restoreBrokenRecord_still_succeeds_when_preparing_the_tag_write_fails() = runBlocking {
        // jaudiotagger's own failures are absorbed by the tag writer; this is what comes from around it.
        val file = givenBrokenRecordFile("scratchless.mp3")
        val saved = slot<RecordEntity>()
        every { recordDao.updateRecord(capture(saved)) } returns 1
        every { fileDataSource.getRewriteScratchDir(any()) } throws IllegalStateException("no scratch directory")

        val result = withRestoredFile(file, infoSize = 400) {
            recordsDataSourceImpl.restoreBrokenRecord(101L)
        }

        assertTrue(result)
        assertEquals(12_000L, saved.captured.duration)
    }

    @Test
    fun test_restoreBrokenRecord_takes_the_sample_rate_from_the_file_for_other_formats() = runBlocking {
        val file = givenBrokenRecordFile("broken.mp3", sampleRate = 32000)
        val saved = slot<RecordEntity>()
        every { recordDao.updateRecord(capture(saved)) } returns 1

        val result = withRestoredFile(file, infoSize = 400, infoSampleRate = 44100) {
            recordsDataSourceImpl.restoreBrokenRecord(101L)
        }

        assertTrue(result)
        assertEquals(44100, saved.captured.sampleRate)
    }

    @Test
    fun test_restoreBrokenRecord_leaves_a_file_it_could_not_restore_untagged_and_unscanned() = runBlocking {
        val file = givenBrokenRecordFile("hopeless.mp3")

        val result = withTagWriteGrowing(file, grownBy = 138) {
            withRestoredFile(file, infoSize = 400, result = BrokenRecordRestorer.RestoreResult.Failed("no audio")) {
                recordsDataSourceImpl.restoreBrokenRecord(101L)
            }
        }

        assertFalse(result)
        assertEquals("no tag was written", 400L, file.length())
        verify(exactly = 0) { recordDao.updateRecord(any()) }
        verify(exactly = 0) { mediaStoreIndexer.index(any()) }
    }
}

/** The file class of the tag writers, mocked to make them report an outcome. */
private const val RECORD_TAG_WRITER = "com.dimowner.audiorecorder.v2.audio.RecordTagWriterKt"

/** The file name of `testRecordEntity` without extension, which a failed rename is rolled back to. */
private const val FILE_BASE_NAME = "path"
