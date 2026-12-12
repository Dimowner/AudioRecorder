package com.dimowner.audiorecorder.v2.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.util.TestARApplication
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [PrefsV2.clearRecordedRecordIdIf]: forgetting the recording a crash interrupted must never
 * forget a recording started meanwhile.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class PrefsV2RecordedRecordIdTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        PrefsV2Impl(context).fullPreferenceReset()
    }

    @Test
    fun `clears the id while it is the expected one`() {
        val prefs = PrefsV2Impl(context)
        prefs.recordedRecordId = INTERRUPTED_ID

        assertTrue(prefs.clearRecordedRecordIdIf(INTERRUPTED_ID))
        assertEquals(-1L, prefs.recordedRecordId)
    }

    @Test
    fun `keeps an id that is another recording's`() {
        val prefs = PrefsV2Impl(context)
        prefs.recordedRecordId = NEW_ID

        assertFalse(prefs.clearRecordedRecordIdIf(INTERRUPTED_ID))
        assertEquals(NEW_ID, prefs.recordedRecordId)
    }

    @Test
    fun `keeps an id a new recording writes between the check and the clear`() {
        lateinit var prefs: PrefsV2Impl
        var writer: Thread? = null
        val shared = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        // The first read of the id is the check. Right then, a new recording stores its id from
        // another thread, the way AudioRecordingService does when recording starts.
        val interceptingPrefs = object : SharedPreferences by shared {
            override fun getLong(key: String?, defValue: Long): Long {
                val value = shared.getLong(key, defValue)
                if (key == RECORDED_RECORD_ID_KEY && writer == null) {
                    writer = Thread { prefs.recordedRecordId = NEW_ID }.apply {
                        start()
                        // Long enough for an unguarded write to land before the clear; a guarded one
                        // waits for the clear instead.
                        join(WRITER_GRACE_MILLS)
                    }
                }
                return value
            }
        }
        val interceptingContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = interceptingPrefs
        }
        prefs = PrefsV2Impl(interceptingContext)
        prefs.recordedRecordId = INTERRUPTED_ID

        prefs.clearRecordedRecordIdIf(INTERRUPTED_ID)
        writer!!.join()

        assertEquals("the new recording's id survives", NEW_ID, shared.getLong(RECORDED_RECORD_ID_KEY, -1))
    }

    private companion object {
        const val INTERRUPTED_ID = 7L
        const val NEW_ID = 9L
        const val PREF_NAME = com.dimowner.audiorecorder.AppConstants.PREF_NAME
        const val RECORDED_RECORD_ID_KEY = "recorded_record_id"
        const val WRITER_GRACE_MILLS = 300L
    }
}
