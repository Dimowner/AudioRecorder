package com.dimowner.audiorecorder.v2.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-wide signal that the records table changed outside of the currently visible screen, e.g.
 * records re-pointed by the storage move running in the background
 * ([com.dimowner.audiorecorder.v2.data.migration.RecordsStorageMigrationService]). Screens that
 * keep their own in-memory copy of the records list (like RecordsScreen) collect this to know
 * when to re-query.
 */
@Singleton
class RecordsChangeNotifier @Inject constructor() {

    private val _recordsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val recordsChanged: SharedFlow<Unit> = _recordsChanged

    fun notifyRecordsChanged() {
        _recordsChanged.tryEmit(Unit)
    }
}
