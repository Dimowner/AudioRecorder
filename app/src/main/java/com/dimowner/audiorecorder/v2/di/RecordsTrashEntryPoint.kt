package com.dimowner.audiorecorder.v2.di

import com.dimowner.audiorecorder.v2.data.RecordsTrash
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Reaches [RecordsTrash] from code Hilt does not construct: the legacy V1 repository, which shares
 * the Room records table with V2 and has to give a trashed file its name back on restore.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface RecordsTrashEntryPoint {
    fun recordsTrash(): RecordsTrash
}
