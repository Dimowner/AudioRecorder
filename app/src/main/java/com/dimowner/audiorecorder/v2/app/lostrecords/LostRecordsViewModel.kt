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

import android.app.Application
import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dimowner.audiorecorder.util.TimeUtils
import com.dimowner.audiorecorder.v2.app.info.RecordInfoState
import com.dimowner.audiorecorder.v2.app.info.toRecordInfoState
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.di.qualifiers.MainDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
internal class LostRecordsViewModel @Inject constructor(
    private val recordsDataSource: RecordsDataSource,
    private val lostRecordsCheck: LostRecordsCheck,
    private val fileDataSource: FileDataSource,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @ApplicationContext context: Context
) : AndroidViewModel(context as Application) {

    private val _state = mutableStateOf(LostRecordsScreenState())
    val state: State<LostRecordsScreenState> = _state

    private val _event = MutableSharedFlow<LostRecordsScreenEvent?>()
    val event: SharedFlow<LostRecordsScreenEvent?> = _event

    fun deleteRecord(recordId: Long) {
        viewModelScope.launch(ioDispatcher) {
            if (recordsDataSource.deleteLostRecord(recordId)) {
                withContext(mainDispatcher) {
                    _state.value = _state.value.copy(
                        records = _state.value.records.filter { it.recordId != recordId }
                    )
                }
            }
        }
    }

    fun deleteAllRecords() {
        viewModelScope.launch(ioDispatcher) {
            val recordIds = _state.value.records.map { it.recordId }
            for (id in recordIds) {
                recordsDataSource.deleteLostRecord(id)
            }
            withContext(mainDispatcher) {
                _state.value = _state.value.copy(
                    records = emptyList()
                )
            }
        }
    }

    init {
        loadRecords()
    }

    /**
     * Shows the records the user chose to review, handed over through [LostRecordsCheck]. After the
     * process was killed that is gone, so the library is walked for lost records instead: slower,
     * but the alternative is a screen that wrongly says nothing is missing.
     */
    private fun loadRecords() {
        viewModelScope.launch(ioDispatcher) {
            val context: Context = getApplication<Application>().applicationContext
            val lostRecordItems = try {
                val recordIds = lostRecordsCheck.idsToReview.ifEmpty { recordsDataSource.getLostRecordIds() }
                stillLostRecords(recordIds).map { it.toLostRecordListItem(context) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Could not load lost records")
                emptyList()
            }
            withContext(mainDispatcher) {
                _state.value = _state.value.copy(records = lostRecordItems, isLoading = false)
            }
        }
    }

    /**
     * Those of [ids] whose file is still gone, as the rows are now. Ids the weekly check found at
     * app start can be hours old: a recording may have been put back or moved to the trash since,
     * and offering it here would let "Remove all" delete the row of a recording that is fine.
     * Only these few are looked at, not the whole library.
     */
    private suspend fun stillLostRecords(ids: List<Long>): List<Record> {
        if (ids.isEmpty()) return emptyList()
        val records = recordsDataSource.getRecords(ids).filter { !it.isMovedToRecycle }
        val missing = fileDataSource.findMissingRecordFiles(records.map { it.path })
        return records.filter { it.path in missing }
    }

    fun showRecordInfo(recordId: Long) {
        viewModelScope.launch(ioDispatcher) {
            recordsDataSource.getRecord(recordId)?.toRecordInfoState()?.let {
                emitEvent(LostRecordsScreenEvent.RecordInformationEvent(it))
            }
        }
    }

    fun onAction(action: LostRecordsScreenAction) {
        when (action) {
            is LostRecordsScreenAction.DeleteRecord -> deleteRecord(action.recordId)
            LostRecordsScreenAction.DeleteAllRecords -> deleteAllRecords()
            is LostRecordsScreenAction.ShowRecordInfo -> showRecordInfo(action.recordId)
        }
    }

    private fun emitEvent(event: LostRecordsScreenEvent) {
        viewModelScope.launch {
            _event.emit(event)
        }
    }
}

internal data class LostRecordsScreenState(
    val records: List<LostRecordListItem> = emptyList(),
    /** Until the records are loaded: the empty state would otherwise flash first. */
    val isLoading: Boolean = true,
)

internal data class LostRecordListItem(
    val recordId: Long,
    val name: String,
    /** When it was recorded, so the user can tell which recording it was. */
    val date: String,
    val duration: String,
    val size: String,
    val path: String,
)

internal sealed class LostRecordsScreenEvent {
    data class RecordInformationEvent(val recordInfo: RecordInfoState) : LostRecordsScreenEvent()
}

internal sealed class LostRecordsScreenAction {
    data class DeleteRecord(val recordId: Long) : LostRecordsScreenAction()
    data object DeleteAllRecords : LostRecordsScreenAction()
    data class ShowRecordInfo(val recordId: Long) : LostRecordsScreenAction()
}

internal fun Record.toLostRecordListItem(context: Context): LostRecordListItem {
    return LostRecordListItem(
        recordId = this.id,
        name = this.name,
        date = TimeUtils.formatDateTimeLocale(this.created),
        duration = TimeUtils.formatTimeIntervalHourMinSec2(this.durationMills),
        size = Formatter.formatShortFileSize(context, this.size),
        path = this.path,
    )
}
