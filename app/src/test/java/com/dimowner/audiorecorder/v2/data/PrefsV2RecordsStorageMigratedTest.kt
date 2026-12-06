package com.dimowner.audiorecorder.v2.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.BuildConfig
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [PrefsV2.isRecordsStorageMigrated] with records left behind: done for this app version, so the
 * move is not retried on every start, and not done for the next one, which tries them again.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class PrefsV2RecordsStorageMigratedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: PrefsV2Impl

    @Before
    fun setUp() {
        prefs = PrefsV2Impl(context)
        prefs.changeStorageLocation(StorageLocation.PublicRecordings)
    }

    @After
    fun tearDown() {
        prefs.fullPreferenceReset()
    }

    /** What an older version of the app wrote when it left records behind. */
    private fun leaveRecordsBehindInAnotherVersion() {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putInt(LEFT_BEHIND_KEY, BuildConfig.VERSION_CODE - 1)
            .commit()
    }

    @Test
    fun `a move that left records behind is done for this version`() {
        assertTrue(prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings, hasRecordsLeftBehind = true))

        assertTrue(prefs.isRecordsStorageMigrated)
        assertTrue(PrefsV2Impl(context).isRecordsStorageMigrated)
    }

    @Test
    fun `a move that left records behind is not done for the next version`() {
        prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings, hasRecordsLeftBehind = true)

        leaveRecordsBehindInAnotherVersion()

        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun `a move that left nothing behind stays done across versions`() {
        prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings, hasRecordsLeftBehind = true)
        prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings, hasRecordsLeftBehind = false)

        // Whatever an older version wrote is gone with the clean run.
        assertTrue(prefs.isRecordsStorageMigrated)
        assertFalse(
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).contains(LEFT_BEHIND_KEY),
        )
    }

    @Test
    fun `setting the flag or changing the location forgets the records left behind`() {
        leaveRecordsBehindInAnotherVersion()
        prefs.isRecordsStorageMigrated = true
        assertTrue(prefs.isRecordsStorageMigrated)

        leaveRecordsBehindInAnotherVersion()
        prefs.changeStorageLocation(StorageLocation.Private)
        prefs.markRecordsStorageMigrated(StorageLocation.Private)
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun `a move superseded by a location change is not marked done`() {
        assertFalse(prefs.markRecordsStorageMigrated(StorageLocation.Private, hasRecordsLeftBehind = true))

        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun `a run under way when the user asks to try again is not marked done`() {
        prefs.markRecordsStorageMigrated(StorageLocation.PublicRecordings, hasRecordsLeftBehind = true)
        val runStartedAt = prefs.recordsStorageMoveRetryCount

        prefs.requestRecordsStorageMoveRetry()

        assertFalse(prefs.isRecordsStorageMigrated)
        assertFalse(
            prefs.markRecordsStorageMigrated(
                StorageLocation.PublicRecordings, hasRecordsLeftBehind = true, retryCount = runStartedAt,
            ),
        )
        assertFalse(prefs.isRecordsStorageMigrated)
    }

    @Test
    fun `a run started after the retry may mark the move done`() {
        prefs.requestRecordsStorageMoveRetry()
        val runStartedAt = prefs.recordsStorageMoveRetryCount

        assertTrue(
            prefs.markRecordsStorageMigrated(
                StorageLocation.PublicRecordings, hasRecordsLeftBehind = true, retryCount = runStartedAt,
            ),
        )
        assertTrue(prefs.isRecordsStorageMigrated)
    }

    private companion object {
        const val PREF_NAME = "com.dimowner.audiorecorder.data.PrefsImpl"
        const val LEFT_BEHIND_KEY = "pref_key_records_left_behind_in_version"
    }
}
