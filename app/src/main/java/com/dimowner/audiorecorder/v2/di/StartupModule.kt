package com.dimowner.audiorecorder.v2.di

import android.content.Context
import com.dimowner.audiorecorder.BuildConfig
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.startup.AndroidProcessExitClassifier
import com.dimowner.audiorecorder.v2.startup.FileStartupJobGuard
import com.dimowner.audiorecorder.v2.startup.ProcessCrashRecord
import com.dimowner.audiorecorder.v2.startup.ProcessExitClassifier
import com.dimowner.audiorecorder.v2.startup.StartupJobGuard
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
abstract class StartupModule {

    @Singleton
    @Binds
    abstract fun bindProcessExitClassifier(impl: AndroidProcessExitClassifier): ProcessExitClassifier

    companion object {
        /**
         * In no-backup storage, like the guard's state: both name processes of this device. Both
         * are made on the main thread, so the folder is looked up when it is first needed.
         */
        @Singleton
        @Provides
        fun provideProcessCrashRecord(
            @ApplicationContext context: Context,
        ): ProcessCrashRecord = ProcessCrashRecord { File(context.noBackupFilesDir, "process-crashes") }

        @Singleton
        @Provides
        fun provideStartupJobGuard(
            @ApplicationContext context: Context,
            classifier: ProcessExitClassifier,
            analyticsTracker: AnalyticsTracker,
        ): StartupJobGuard = FileStartupJobGuard(
            resolveDir = { File(context.noBackupFilesDir, "startup-jobs") },
            versionCode = BuildConfig.VERSION_CODE,
            classifier = classifier,
            analyticsTracker = analyticsTracker,
        )
    }
}
