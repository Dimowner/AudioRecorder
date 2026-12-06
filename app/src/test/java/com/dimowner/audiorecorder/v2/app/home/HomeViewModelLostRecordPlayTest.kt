package com.dimowner.audiorecorder.v2.app.home

import android.app.Application
import android.content.Context
import android.webkit.MimeTypeMap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.util.AudioManagerHelper
import com.dimowner.audiorecorder.util.BluetoothMicState
import com.dimowner.audiorecorder.util.TestARApplication
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.analytics.PlaybackStartFailureReason
import com.dimowner.audiorecorder.v2.analytics.RecordReadPermissionOutcome
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.LostRecordsCheck
import com.dimowner.audiorecorder.v2.data.MediaStoreIndexer
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.extensions.sharedAudioReadPermission
import com.dimowner.audiorecorder.v2.data.model.Record
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Playing a record whose file is gone. The player fails on it without a word, so without the
 * lost-records dialog a tap on Play, or on a row on the Records screen, looked like the app was
 * broken; most of all once the user had dismissed that dialog for the record.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = TestARApplication::class, sdk = [36])
class HomeViewModelLostRecordPlayTest {

    private lateinit var prefs: PrefsV2
    private lateinit var recordsDataSource: RecordsDataSource
    private lateinit var fileDataSource: FileDataSource
    private lateinit var audioManagerHelper: AudioManagerHelper
    private lateinit var lostRecordsCheck: LostRecordsCheck
    private lateinit var analyticsTracker: AnalyticsTracker
    private lateinit var context: Context

    private val record: Record = mockk(relaxed = true) {
        every { id } returns RECORD_ID
        every { name } returns "Recording-14"
        every { path } returns PATH
    }

    @Before
    fun setup() {
        prefs = mockk(relaxed = true)
        recordsDataSource = mockk(relaxed = true)
        fileDataSource = mockk(relaxed = true)
        audioManagerHelper = mockk(relaxed = true)
        lostRecordsCheck = LostRecordsCheck(recordsDataSource, prefs)
        analyticsTracker = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
        shadowOf(MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("3gp", "video/3gpp")

        every { audioManagerHelper.bluetoothMicState } returns MutableStateFlow(BluetoothMicState())
        every { prefs.recordedRecordId } returns -1L
        coEvery { recordsDataSource.getActiveRecord() } returns record
    }

    private fun createViewModel() = HomeViewModel(
        recordsDataSource = recordsDataSource,
        fileDataSource = fileDataSource,
        mediaStoreIndexer = mockk(relaxed = true),
        prefs = prefs,
        audioPlayer = mockk<PlayerContractNew.Player>(relaxed = true),
        audioManagerHelper = audioManagerHelper,
        analyticsTracker = analyticsTracker,
        lostRecordsCheck = lostRecordsCheck,
        mainDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
        context = context,
    )

    /**
     * Whether playback was started. The view model also binds to the playback service, and
     * Robolectric lists that intent among the started ones too, so it is told apart by its action.
     */
    private fun isPlaybackStarted(): Boolean {
        val app = shadowOf(context as Application)
        return generateSequence { app.nextStartedService }
            .any { it.action == ACTION_START_PLAYBACK }
    }

    @Test
    fun `playing a record whose file is gone shows the dialog even after it was dismissed`() = runBlocking {
        every { fileDataSource.isRecordFileExists(PATH) } returns false
        lostRecordsCheck.dismiss(listOf(RECORD_ID))
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertTrue(viewModel.state.value.showLostRecordsDialog)
        assertEquals(RECORD_ID, viewModel.state.value.lostRecord?.id)
        assertFalse("no playback is started for a missing file", isPlaybackStarted())
    }

    @Test
    fun `playing a record whose file is there starts playback and shows no dialog`() = runBlocking {
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertFalse(viewModel.state.value.showLostRecordsDialog)
        assertTrue(isPlaybackStarted())
    }

    @Test
    fun `playing a record in a folder that cannot be reached says so, without the lost dialog`() = runBlocking {
        // An unmounted SD card: the record is not lost, but it cannot be played either (NEW-1).
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFolderUnreachable(PATH) } returns true
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertTrue(viewModel.state.value.showRecordFolderUnreachable)
        assertFalse(viewModel.state.value.showLostRecordsDialog)
        assertFalse("no playback is started for an unreachable folder", isPlaybackStarted())

        viewModel.onAction(HomeScreenAction.RecordFolderUnreachableShown)

        assertFalse(viewModel.state.value.showRecordFolderUnreachable)
    }

    @Test
    fun `playing a record the app may not open asks for the read permission`() = runBlocking {
        // A recording renamed in a file manager and back: still there, no longer the app's own.
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertEquals(RecordReadAccess.PERMISSION_NEEDED, viewModel.state.value.recordReadAccess)
        assertFalse(viewModel.state.value.showLostRecordsDialog)
        assertFalse("no playback is started for a file that cannot be opened", isPlaybackStarted())
        // Counted with the failures the player reports, which it would have been one of.
        verify {
            analyticsTracker.trackPlaybackStartFailed(match {
                it.reason == PlaybackStartFailureReason.READ_PERMISSION_NEEDED &&
                    it.format == "m4a" && it.uriScheme == "file" && it.fileExists == true
            })
        }
    }

    @Test
    fun `a 3gp the audio permission cannot open is reported as denied without asking`() = runBlocking {
        // From API 33 READ_MEDIA_AUDIO opens audio files only, and a .3gp is video to MediaProvider:
        // granting it would still leave the recording closed.
        val record3gp: Record = mockk(relaxed = true) {
            every { id } returns RECORD_ID
            every { name } returns "Recording-40"
            every { path } returns PATH_3GP
        }
        coEvery { recordsDataSource.getActiveRecord() } returns record3gp
        every { fileDataSource.isRecordFileExists(PATH_3GP) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH_3GP) } returns true
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertEquals(RecordReadAccess.DENIED, viewModel.state.value.recordReadAccess)
        assertFalse(isPlaybackStarted())
        verify {
            analyticsTracker.trackPlaybackStartFailed(match {
                it.reason == PlaybackStartFailureReason.READ_ACCESS_DENIED && it.format == "3gp"
            })
        }
    }

    @Test
    fun `granting the read permission plays the record`() = runBlocking {
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()
        viewModel.handlePlayClick()

        shadowOf(context as Application).grantPermissions(sharedAudioReadPermission())
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns false
        viewModel.onAction(HomeScreenAction.RecordReadPermissionResult(isGranted = true))

        assertNull(viewModel.state.value.recordReadAccess)
        assertTrue(isPlaybackStarted())
        verify { prefs.isSharedAudioReadPermissionRequested = true }
        verify { analyticsTracker.trackRecordReadPermissionAnswered(RecordReadPermissionOutcome.GRANTED, "m4a") }
    }

    @Test
    fun `refusing the read permission plays nothing`() = runBlocking {
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()
        viewModel.handlePlayClick()

        viewModel.onAction(
            HomeScreenAction.RecordReadPermissionResult(isGranted = false, couldAskBefore = false, couldAskAfter = true)
        )

        assertNull(viewModel.state.value.recordReadAccess)
        assertFalse(isPlaybackStarted())
        verify { analyticsTracker.trackRecordReadPermissionAnswered(RecordReadPermissionOutcome.REFUSED, "m4a") }
    }

    @Test
    fun `backing out of the first request does not offer settings`() = runBlocking {
        // Before the first request the system shows no rationale, as after a refusal for good, and
        // closing its dialog leaves it so: only the app knows it had not asked yet.
        every { prefs.isSharedAudioReadPermissionRequested } returns false
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()
        viewModel.handlePlayClick()

        viewModel.onAction(
            HomeScreenAction.RecordReadPermissionResult(isGranted = false, couldAskBefore = false, couldAskAfter = false)
        )

        assertNull(viewModel.state.value.recordReadAccess)
        verify { prefs.isSharedAudioReadPermissionRequested = true }
        verify { analyticsTracker.trackRecordReadPermissionAnswered(RecordReadPermissionOutcome.REFUSED, "m4a") }
    }

    @Test
    fun `a refusal for good made in the dialog just shown does not offer settings`() = runBlocking {
        // Refused once before, so the system asked again; refusing a second time is for good from
        // API 30, but the user has just answered.
        every { prefs.isSharedAudioReadPermissionRequested } returns true
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()
        viewModel.handlePlayClick()

        viewModel.onAction(
            HomeScreenAction.RecordReadPermissionResult(isGranted = false, couldAskBefore = true, couldAskAfter = false)
        )

        assertNull(viewModel.state.value.recordReadAccess)
        verify { analyticsTracker.trackRecordReadPermissionAnswered(RecordReadPermissionOutcome.REFUSED, "m4a") }
    }

    @Test
    fun `a refusal the system made without its dialog offers settings`() = runBlocking {
        // Asked before, and no rationale before or after: refused for good earlier, so the system
        // answered on its own.
        every { prefs.isSharedAudioReadPermissionRequested } returns true
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()
        viewModel.handlePlayClick()

        viewModel.onAction(
            HomeScreenAction.RecordReadPermissionResult(isGranted = false, couldAskBefore = false, couldAskAfter = false)
        )

        assertEquals(RecordReadAccess.PERMISSION_REFUSED, viewModel.state.value.recordReadAccess)
        assertFalse(isPlaybackStarted())
        verify {
            analyticsTracker.trackRecordReadPermissionAnswered(RecordReadPermissionOutcome.REFUSED_FOR_GOOD, "m4a")
        }

        viewModel.onAction(HomeScreenAction.RecordReadAccessShown)

        assertNull(viewModel.state.value.recordReadAccess)
    }

    @Test
    fun `a record that does not open with the read permission held is reported as denied`() = runBlocking {
        shadowOf(context as Application).grantPermissions(sharedAudioReadPermission())
        every { fileDataSource.isRecordFileExists(PATH) } returns true
        every { fileDataSource.isRecordFileReadDenied(PATH) } returns true
        val viewModel = createViewModel()

        viewModel.handlePlayClick()

        assertEquals(RecordReadAccess.DENIED, viewModel.state.value.recordReadAccess)
        assertFalse(isPlaybackStarted())

        viewModel.onAction(HomeScreenAction.RecordReadAccessShown)

        assertNull(viewModel.state.value.recordReadAccess)
    }

    @Test
    fun `refreshing the screen after a play does not hide the dialog the play opened`() = runBlocking {
        // A tap on a row on the Records screen asks to refresh and to play at the same time.
        every { fileDataSource.isRecordFileExists(PATH) } returns false
        every { fileDataSource.isRecordFileExists(any()) } returns false
        lostRecordsCheck.dismiss(listOf(RECORD_ID))
        val viewModel = createViewModel()

        viewModel.handlePlayClick()
        viewModel.onStart()

        assertTrue(viewModel.state.value.showLostRecordsDialog)
    }

    @Test
    fun `a dismissed record does not bring the dialog back on a refresh alone`() {
        every { fileDataSource.isRecordFileExists(any()) } returns false
        lostRecordsCheck.dismiss(listOf(RECORD_ID))
        val viewModel = createViewModel()

        viewModel.onStart()

        assertFalse(viewModel.state.value.showLostRecordsDialog)
    }

    private companion object {
        const val RECORD_ID = 14L
        /** AudioPlaybackService's own constant is private. */
        const val ACTION_START_PLAYBACK = "com.dimowner.audiorecorder.ACTION_START_PLAYBACK"
        const val PATH = "/storage/emulated/0/Music/AudioRecorder/Recording-14.m4a"
        const val PATH_3GP = "/storage/emulated/0/Documents/AudioRecorder/Recording-40.3gp"
    }
}
