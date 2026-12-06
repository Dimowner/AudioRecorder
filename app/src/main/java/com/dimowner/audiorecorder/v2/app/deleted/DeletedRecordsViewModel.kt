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

package com.dimowner.audiorecorder.v2.app.deleted

import android.app.Application
import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dimowner.audiorecorder.util.TimeUtils
import com.dimowner.audiorecorder.v2.app.info.RecordInfoState
import com.dimowner.audiorecorder.v2.app.info.toRecordInfoState
import com.dimowner.audiorecorder.v2.app.records.DEFAULT_PAGE_SIZE
import com.dimowner.audiorecorder.v2.app.toInfoCombinedText
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.di.qualifiers.MainDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
internal class DeletedRecordsViewModel @Inject constructor(
    private val recordsDataSource: RecordsDataSource,
    @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @ApplicationContext context: Context
) : AndroidViewModel(context as Application) {

    private val _state = mutableStateOf(DeletedRecordsScreenState())
    val state: State<DeletedRecordsScreenState> = _state

    private val _event = MutableSharedFlow<DeletedRecordsScreenEvent?>()
    val event: SharedFlow<DeletedRecordsScreenEvent?> = _event

    private var currentPage = 1

    init {
        loadFirstPage()
    }

    private fun loadFirstPage() {
        currentPage = 1
        _state.value = _state.value.copy(isShowLoadingProgress = true)
        viewModelScope.launch(ioDispatcher) {
            val records = recordsDataSource.getMovedToRecycleRecords(
                page = currentPage,
                pageSize = DEFAULT_PAGE_SIZE,
            )
            withContext(mainDispatcher) {
                val context: Context = getApplication<Application>().applicationContext
                _state.value = DeletedRecordsScreenState(
                    records = records.map { it.toDeletedRecordListItem(context) },
                    hasMoreData = records.size >= DEFAULT_PAGE_SIZE,
                    isShowLoadingProgress = false,
                )
            }
        }
    }

    fun loadNextPage() {
        if (!state.value.hasMoreData || state.value.isShowLoadingProgress) return
        _state.value = _state.value.copy(isShowLoadingProgress = true)
        viewModelScope.launch(ioDispatcher) {
            currentPage++
            val newRecords = recordsDataSource.getMovedToRecycleRecords(
                page = currentPage,
                pageSize = DEFAULT_PAGE_SIZE,
            )
            withContext(mainDispatcher) {
                val context: Context = getApplication<Application>().applicationContext
                _state.value = _state.value.copy(
                    records = _state.value.records + newRecords.map { it.toDeletedRecordListItem(context) },
                    hasMoreData = newRecords.size >= DEFAULT_PAGE_SIZE,
                    isShowLoadingProgress = false,
                )
            }
        }
    }

    fun deleteAllRecordsFromRecycle() {
        viewModelScope.launch(ioDispatcher) {
            if (recordsDataSource.clearRecycle()) {
                withContext(mainDispatcher) {
                    _state.value = DeletedRecordsScreenState(
                        records = emptyList()
                    )
                }
            } else {
                withContext(mainDispatcher) {
                    emitEvent(DeletedRecordsScreenEvent.ErrorDeleteAllEvent)
                    loadFirstPage()
                }
            }
        }
    }

    fun showRecordInfo(recordId: Long) {
        viewModelScope.launch(ioDispatcher) {
            recordsDataSource.getRecord(recordId)?.toRecordInfoState()?.let {
                emitEvent(DeletedRecordsScreenEvent.RecordInformationEvent(it))
            }
        }
    }

    fun restoreRecord(recordId: Long) {
        viewModelScope.launch(ioDispatcher) {
            if (recordId != -1L && recordsDataSource.restoreRecordFromRecycle(recordId)) {
                withContext(mainDispatcher) {
                    _state.value = DeletedRecordsScreenState(
                        records = state.value.records.filter { it.recordId != recordId }
                    )
                    emitEvent(DeletedRecordsScreenEvent.RecordRestoredEvent)
                }
            } else {
                withContext(mainDispatcher) {
                    emitEvent(DeletedRecordsScreenEvent.ErrorRestoreEvent)
                }
            }
        }
    }

    fun deleteForeverRecord(recordId: Long) {
        viewModelScope.launch(ioDispatcher) {
            if (recordId != -1L && recordsDataSource.deleteRecordAndFileForever(recordId)) {
                withContext(mainDispatcher) {
                    _state.value = DeletedRecordsScreenState(
                        records = state.value.records.filter { it.recordId != recordId }
                    )
                    emitEvent(DeletedRecordsScreenEvent.RecordDeletedForeverEvent)
                }
            } else {
                withContext(mainDispatcher) {
                    emitEvent(DeletedRecordsScreenEvent.ErrorDeleteEvent)
                    // The row is deleted before the file, so a failure can still have removed it.
                    loadFirstPage()
                }
            }
        }
    }

    fun onAction(action: DeletedRecordsScreenAction) {
        when (action) {
            is DeletedRecordsScreenAction.ShowRecordInfo -> showRecordInfo(action.recordId)
            is DeletedRecordsScreenAction.RestoreRecord -> restoreRecord(action.recordId)
            is DeletedRecordsScreenAction.DeleteForeverRecord -> deleteForeverRecord(action.recordId)
            DeletedRecordsScreenAction.DeleteAllRecordsFromRecycle -> deleteAllRecordsFromRecycle()
            DeletedRecordsScreenAction.LoadNextPage -> loadNextPage()
        }
    }

    private fun emitEvent(event: DeletedRecordsScreenEvent) {
        viewModelScope.launch {
            _event.emit(event)
        }
    }
}

internal data class DeletedRecordsScreenState(
    val records: List<DeletedRecordListItem> = emptyList(),
    val hasMoreData: Boolean = false,
    val isShowLoadingProgress: Boolean = false,
)

internal data class DeletedRecordListItem(
    val recordId: Long,
    val name: String,
    val details: String,
    val duration: String,
    val isBookmarked: Boolean
)

internal sealed class DeletedRecordsScreenEvent {
    data class RecordInformationEvent(val recordInfo: RecordInfoState) : DeletedRecordsScreenEvent()
    data object RecordRestoredEvent : DeletedRecordsScreenEvent()
    data object RecordDeletedForeverEvent : DeletedRecordsScreenEvent()
    data object ErrorRestoreEvent : DeletedRecordsScreenEvent()
    data object ErrorDeleteEvent : DeletedRecordsScreenEvent()
    data object ErrorDeleteAllEvent : DeletedRecordsScreenEvent()
}

internal sealed class DeletedRecordsScreenAction {
    data class ShowRecordInfo(val recordId: Long) : DeletedRecordsScreenAction()
    data class RestoreRecord(val recordId: Long) : DeletedRecordsScreenAction()
    data class DeleteForeverRecord(val recordId: Long) : DeletedRecordsScreenAction()
    data object DeleteAllRecordsFromRecycle : DeletedRecordsScreenAction()
    data object LoadNextPage : DeletedRecordsScreenAction()
}

internal fun Record.toDeletedRecordListItem(context: Context): DeletedRecordListItem {
    return DeletedRecordListItem(
        recordId = this.id,
        name = this.name,
        details = this.toInfoCombinedText(context),
        duration =  TimeUtils.formatTimeIntervalHourMinSec2(this.durationMills),
        isBookmarked = this.isBookmarked
    )
}
