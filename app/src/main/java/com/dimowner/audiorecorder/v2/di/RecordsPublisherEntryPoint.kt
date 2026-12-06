package com.dimowner.audiorecorder.v2.di

import com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Reaches [RecordsPublisher] from code Hilt does not construct — the static starter of the shared
 * legacy `DecodeService`, which has to place its hold on a record before the service even starts.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface RecordsPublisherEntryPoint {
    fun recordsPublisher(): RecordsPublisher
}
