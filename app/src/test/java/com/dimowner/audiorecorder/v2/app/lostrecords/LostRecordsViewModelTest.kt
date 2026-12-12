/*
 * Copyright 2026 Dmytro Ponomarenko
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
package com.dimowner.audiorecorder.v2.app.lostrecords

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * What the lost-records screen lists. Ids handed over from the weekly check can be hours old, and
 * "Remove all" there deletes the rows of whatever is listed, so a recording put back or moved to
 * the trash since must not be among them.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class LostRecordsViewModelTest {

    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var fileDataSource: FileDataSource
    private lateinit var lostRecordsCheck: LostRecordsCheck
    private lateinit var context: Context

    @Before
    fun setup() {
        recordsDataSource = mockk(relaxed = true)
        fileDataSource = mockk(relaxed = true)
        lostRecordsCheck = LostRecordsCheck(recordsDataSource, mockk<PrefsV2>(relaxed = true))
        context = ApplicationProvider.getApplicationContext()
        every { fileDataSource.findMissingRecordFiles(any()) } answers {
            firstArg<Collection<String>>().filterTo(HashSet()) { it.startsWith(GONE) }
        }
    }

    private fun record(id: Long, path: String, isTrashed: Boolean = false): Record = mockk(relaxed = true) {
        every { this@mockk.id } returns id
        every { this@mockk.path } returns path
        every { name } returns "Recording-$id"
        every { isMovedToRecycle } returns isTrashed
    }

    private fun createViewModel() = LostRecordsViewModel(
        recordsDataSource = recordsDataSource,
        lostRecordsCheck = lostRecordsCheck,
        fileDataSource = fileDataSource,
        mainDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
        context = context,
    )

    @Test
    fun `lists only the handed-over records whose file is still gone`() {
        lostRecordsCheck.review(listOf(1L, 2L, 3L))
        coEvery { recordsDataSource.getRecords(listOf(1L, 2L, 3L)) } returns listOf(
            record(1L, "$GONE/1.m4a"),
            record(2L, "/storage/emulated/0/Music/2.m4a"), // put back since the check
            record(3L, "$GONE/3.m4a", isTrashed = true), // moved to the trash since the check
        )

        val viewModel = createViewModel()

        assertEquals(listOf(1L), viewModel.state.value.records.map { it.recordId })
        assertFalse(viewModel.state.value.isLoading)
    }

    @Test
    fun `walks the library when nothing was handed over`() {
        // After the process was killed: the hand-over lives in memory only.
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(4L)
        coEvery { recordsDataSource.getRecords(listOf(4L)) } returns listOf(record(4L, "$GONE/4.m4a"))

        val viewModel = createViewModel()

        assertEquals(listOf(4L), viewModel.state.value.records.map { it.recordId })
    }

    @Test
    fun `a failed walk ends the loading instead of hanging`() {
        coEvery { recordsDataSource.getLostRecordIds() } throws IllegalStateException("db closed")

        val viewModel = createViewModel()

        assertTrue(viewModel.state.value.records.isEmpty())
        assertFalse(viewModel.state.value.isLoading)
    }

    private companion object {
        const val GONE = "/storage/emulated/0/Gone"
    }
}
