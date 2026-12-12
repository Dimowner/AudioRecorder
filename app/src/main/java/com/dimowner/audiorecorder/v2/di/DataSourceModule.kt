package com.dimowner.audiorecorder.v2.di

import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.FileDataSourceImpl
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.PrefsV2Impl
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.RecordsDataSourceImpl
import com.dimowner.audiorecorder.v2.data.ScratchDirProvider
import com.dimowner.audiorecorder.v2.data.extensions.getScratchDir
import com.dimowner.audiorecorder.BuildConfig
import com.dimowner.audiorecorder.v2.data.migration.FileMoveFailureLedger
import com.dimowner.audiorecorder.v2.data.migration.FileMoveJournal
import com.dimowner.audiorecorder.v2.data.migration.MoveFailureLedger
import com.dimowner.audiorecorder.v2.data.migration.MoveJournal
import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

@InstallIn(SingletonComponent::class)
@Module
abstract class DataSourceModule {

    @Singleton
    @Binds
    abstract fun bindPrefs(impl: PrefsV2Impl): PrefsV2

    @Singleton
    @Binds
    abstract fun bindFileDataSource(impl: FileDataSourceImpl): FileDataSource

    @Singleton
    @Binds
    abstract fun bindRecordsDataSource(impl: RecordsDataSourceImpl): RecordsDataSource

    companion object {
        @Singleton
        @Provides
        fun provideScratchDirProvider(
            @ApplicationContext context: Context,
        ): ScratchDirProvider = ScratchDirProvider { getScratchDir(context) }

        /** In no-backup storage: an entry restored onto another device would name a foreign path. */
        @Singleton
        @Provides
        fun provideMoveJournal(
            @ApplicationContext context: Context,
        ): MoveJournal = FileMoveJournal(File(context.noBackupFilesDir, "records-move-journal"))

        /**
         * In no-backup storage like the journal: its ids would name other records elsewhere. Made
         * on the main thread, so the folder is looked up when the ledger is first used.
         */
        @Singleton
        @Provides
        fun provideMoveFailureLedger(
            @ApplicationContext context: Context,
        ): MoveFailureLedger = FileMoveFailureLedger(
            resolveFile = { File(context.noBackupFilesDir, "records-move-failures") },
            versionCode = BuildConfig.VERSION_CODE,
        )
    }
}
