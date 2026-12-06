package com.dimowner.audiorecorder.v2.di

import com.dimowner.audiorecorder.v2.data.FileDataSource
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Reaches [FileDataSource] from code Hilt does not construct: the legacy V1 repository, which
 * lists the same records as V2, including those kept in a folder the user picked, and must call
 * them lost by the same rule.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface FileDataSourceEntryPoint {
    fun fileDataSource(): FileDataSource
}
