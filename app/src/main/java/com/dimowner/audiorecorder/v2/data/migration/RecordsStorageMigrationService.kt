package com.dimowner.audiorecorder.v2.data.migration

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.app.AppRecorderImpl
import com.dimowner.audiorecorder.util.isUsingNightModeResources
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.app.HomeActivity
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordDocuments
import com.dimowner.audiorecorder.v2.data.RecordsChangeNotifier
import com.dimowner.audiorecorder.v2.data.model.StorageLocation
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.di.qualifiers.MainDispatcher
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/**
 * Moves existing recordings into the directory the storage-location preference names, and rewrites
 * their database paths to match.
 *
 * Runs once after the update that made shared storage the default — recordings in
 * `Android/data/<appId>/` are destroyed by an uninstall or a "Clear data", which is exactly what
 * users were losing them to — and again whenever the user changes the setting.
 *
 * Each record is moved **copy → verify → update the database → delete the source**, never any other
 * order. A crash between any two steps leaves the record playable from one location or the other;
 * the reverse order would leave rows pointing at files that no longer exist, and
 * [com.dimowner.audiorecorder.v2.data.extensions.isLostRecord] would then show the user's entire
 * library as lost. The run is resumable for the same reason: a record already at the destination is
 * simply skipped.
 *
 * Only one run is ever in progress. If the user changes the location again mid-run, the run stops
 * at the next record boundary and starts over toward the location now selected; see [start].
 */
@AndroidEntryPoint
class RecordsStorageMigrationService : Service() {

    companion object {
        private const val CHANNEL_NAME = "RecordsStorageMigration"
        private const val CHANNEL_ID = "com.dimowner.audiorecorder.RecordsStorageMigration.Notification"
        private const val ACTION_START_MIGRATION = "ACTION_START_STORAGE_MIGRATION"
        private const val EXTRA_IS_AUTOMATIC = "is_automatic"
        private const val NOTIF_ID = 108

        /** Records between notification updates — the bar should move without thrashing the UI. */
        private const val PROGRESS_UPDATE_STEP = 5

        /**
         * Starts the migration. Call from a foreground Activity: a background service start would
         * be refused outright on Android 8+.
         *
         * A start for a reason — the user changed the location or asked to try again — is the
         * default: call it without [isAutomatic]. It bypasses [RecordsStorageMigrationGate], and
         * arriving during a run it makes the run start over once it ends, toward the location now
         * selected.
         *
         * @param isAutomatic only for HomeActivity's own start once per process, after claiming it
         * from [RecordsStorageMigrationGate] (see [RecordsStorageMigrationStarter]). Arriving
         * during a run, it changes nothing.
         */
        fun startService(context: Context, isAutomatic: Boolean = false) {
            val intent = Intent(context, RecordsStorageMigrationService::class.java)
            intent.action = ACTION_START_MIGRATION
            intent.putExtra(EXTRA_IS_AUTOMATIC, isAutomatic)
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Whether a start request that arrives while a run is in progress makes the run start over
         * once it ends. Only one with a reason does: an automatic start would repeat a run that
         * has just looked at every record, and repeat its failures.
         */
        internal fun isRerunRequestedBy(isAutomatic: Boolean): Boolean = !isAutomatic
    }

    @Inject
    lateinit var mover: RecordsStorageMover

    @Inject
    lateinit var folderAccessMaintenance: FolderAccessMaintenance

    @Inject
    lateinit var prefs: PrefsV2

    @Inject
    lateinit var fileDataSource: FileDataSource

    @Inject
    lateinit var recordsChangeNotifier: RecordsChangeNotifier

    @Inject
    lateinit var recordDocuments: RecordDocuments

    @Inject
    lateinit var analyticsTracker: AnalyticsTracker

    @Inject
    lateinit var failureLedger: MoveFailureLedger

    @Inject
    lateinit var gate: RecordsStorageMigrationGate

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    @MainDispatcher
    lateinit var mainDispatcher: CoroutineDispatcher

    private lateinit var builder: NotificationCompat.Builder
    private lateinit var notificationManager: NotificationManagerCompat
    private lateinit var remoteViewsSmall: RemoteViews
    private lateinit var remoteViewsBig: RemoteViews

    private val scope by lazy { CoroutineScope(SupervisorJob() + ioDispatcher) }

    /** The run in progress, if any. Main thread only, like [start]. */
    private var migrationJob: Job? = null

    /** A start request arrived while [migrationJob] was running. Main thread only. */
    private var isRerunRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START_MIGRATION) {
            start(isAutomatic = intent.getBooleanExtra(EXTRA_IS_AUTOMATIC, false))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** @param isAutomatic see [startService]; false for a rerun. */
    private fun start(isAutomatic: Boolean = false) {
        if (migrationJob != null) {
            if (isRerunRequestedBy(isAutomatic)) {
                // The location was changed again while records were still moving. A second run
                // started alongside would race this one over the same rows, and whichever finished
                // first would stop the service under the other. This run notices the change at the
                // next record boundary instead, and the rerun moves everything to the location now
                // selected.
                Timber.d("Records storage migration already running, scheduling a rerun")
                isRerunRequested = true
                // The rerun heads somewhere else now; say so straight away rather than after the
                // current record finishes.
                setStatusText(migrationStatusText())
            } else {
                Timber.d("Records storage migration already running, nothing to add")
            }
            // Every startForegroundService() call needs its own startForeground().
            startForeground()
            return
        }
        // Before any of the early exits below: the service is always started with
        // startForegroundService(), and stopping it without a startForeground() first crashes the
        // app on Android 8+ ("did not then call Service.startForeground()").
        startNotification()
        if (prefs.isRecordsStorageMigrated) {
            Timber.d("Records storage migration already completed, skipping")
            stopService()
            return
        }
        // Also started from Settings, which does not go through HomeActivity's check.
        if (!prefs.isDatabaseMigratedToRoom) {
            Timber.d("Database migration to Room not finished yet, postponing storage migration")
            stopService()
            return
        }
        // A V1 recording carried across the switch to V2 is still written to private storage, and
        // the in-flight skip only knows V2's own recording. Retried on a later HomeActivity resume
        // while no run has started in this process, see RecordsStorageMigrationStarter.
        if (AppRecorderImpl.isRecordingInProgress()) {
            Timber.d("Legacy recording in progress, postponing storage migration")
            stopService()
            return
        }
        // Whatever started it, HomeActivity starts no automatic run after this one.
        gate.onRunStarted()
        migrationJob = scope.launch {
            var isSuperseded = false
            try {
                isSuperseded = migrate()
            } catch (e: Exception) {
                Timber.e(e, "Records storage migration failed")
                analyticsTracker.trackStorageMigrationFailed(e, movedRecordCount = 0)
            }
            // Decided on the main thread, where start() runs, so a start request can never slip in
            // between "no rerun requested" and stopping the service.
            withContext(mainDispatcher) {
                migrationJob = null
                if (isSuperseded || isRerunRequested) {
                    isRerunRequested = false
                    start()
                } else {
                    stopService()
                }
            }
        }
    }

    /**
     * Moves every record not yet in the directory the preference names.
     *
     * A record whose move keeps failing is left where it is after a few runs ("parked", see
     * [MoveFailureLedger]), and a run that leaves nothing else behind marks the move done: it would
     * otherwise be retried, with its notification and toast, every time the app opens.
     *
     * @return true when the location changed mid-run and the run stopped short of it; the caller
     * starts over toward the new location.
     */
    private fun migrate(): Boolean {
        // The preference may have changed since the directory was last resolved.
        fileDataSource.invalidateRecordingDir()
        val destination = fileDataSource.getRecordsDestination()
        if (destination == null) {
            // For a picked folder: access lost or volume unmounted. For shared storage: not
            // writable right now. The flag stays cleared, so the move is retried on the next launch.
            Timber.e("No records destination available, cannot migrate")
            return false
        }
        // The location [destination] was resolved for; a change from here on supersedes the run,
        // and so does the user's "Try again", which forgets the records this run finds parked.
        val location = prefs.storageLocation
        val customFolderUri = prefs.customStorageFolderUri
        val retryCount = prefs.recordsStorageMoveRetryCount
        val run = StorageMoveRun(failureLedger, analyticsTracker, moveDestinationKey(location, customFolderUri))

        val total = mover.recordCount()
        val startMs = System.currentTimeMillis()
        var isStarted = false
        var scanned = 0
        var isSuperseded = false
        try {
            walk@ for (page in mover.pendingPages(destination)) {
                run.onPage(page)
                if (!isStarted && page.pending.isNotEmpty()) {
                    isStarted = true
                    analyticsTracker.trackStorageMigrationStarted(
                        target = location.value,
                        recordCount = total,
                    )
                    Timber.d("Moving records to %s", destination)
                }
                for ((index, record) in page.pending.withIndex()) {
                    // Checked between records, never during one: each move is complete on its own, so
                    // stopping here leaves every record playable from wherever it is now.
                    if (isRunSuperseded(location, customFolderUri, retryCount)) {
                        isSuperseded = true
                        break@walk
                    }
                    // Read for every record, not once per run: a run can take minutes, and a recording
                    // started meanwhile is a private-storage file that a picked-folder run would
                    // otherwise copy and delete while the recorder is still writing to it.
                    run.onResult(record, mover.moveDetailed(record, destination, prefs.recordedRecordId))
                    if (index % PROGRESS_UPDATE_STEP == 0) {
                        updateProgress(scanned + index + 1, total)
                    }
                }
                run.flush()
                scanned += page.scannedCount
                updateProgress(scanned, total)
            }
        } finally {
            // What the run counted so far still counts if it is cut short.
            run.flush()
        }
        val summary = run.finish(isWalkComplete = !isSuperseded)

        if (!isStarted) {
            Timber.d("No records to move, storage migration is already complete")
            val isMarked = prefs.markRecordsStorageMigrated(
                location, customFolderUri, hasRecordsLeftBehind = summary.parked > 0, retryCount = retryCount,
            )
            if (isMarked) releaseUnusedFolderAccess()
            return !isMarked
        }

        // Only when something new happened: a record failed for the first time or was left where
        // it is. A record that keeps failing would otherwise bring the same toast on every run.
        val message = when (summary.notice.takeUnless { isSuperseded }) {
            StorageMoveRun.Notice.NO_SPACE -> R.string.storage_migration_no_space
            StorageMoveRun.Notice.LEFT_BEHIND -> R.string.storage_migration_left_behind
            StorageMoveRun.Notice.WILL_RETRY -> R.string.storage_migration_incomplete
            null -> null
        }
        if (message != null) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }

        if (summary.moved > 0) {
            // Screens holding their own copy of the records list are now showing stale paths.
            recordsChangeNotifier.notifyRecordsChanged()
        }

        // Marked atomically with location changes and retries: a change that lands after the last
        // record was checked means every record went to the old location, and a retry that does
        // means the parked records were never tried again. Either way the run must start over.
        if (!isSuperseded && summary.isDone) {
            isSuperseded = !prefs.markRecordsStorageMigrated(
                location, customFolderUri, hasRecordsLeftBehind = summary.parked > 0, retryCount = retryCount,
            )
            if (!isSuperseded) releaseUnusedFolderAccess()
        }
        if (isSuperseded) {
            Timber.d(
                "Storage location changed to %s, or the move was retried, mid-run after moving %d records, starting over",
                prefs.storageLocation, summary.moved,
            )
            return true
        }

        // Only a run that moved everything, or left behind only records parked for failing too
        // often, may set the flag: anything else has to be retried on next launch, otherwise those
        // recordings stay where an uninstall destroys them.
        if (summary.isDone && summary.parked == 0) {
            analyticsTracker.trackStorageMigrationSuccess(
                movedRecordCount = summary.moved,
                skippedRecordCount = summary.skipped,
                durationMs = System.currentTimeMillis() - startMs,
            )
        } else {
            val parked = if (summary.parked > 0) ", ${summary.parked} parked" else ""
            analyticsTracker.trackStorageMigrationFailed(
                error = IOException(
                    "Storage migration incomplete: ${summary.deferred} deferred, ${summary.failed} failed, " +
                        "${summary.noSpace} out of space$parked"
                ),
                movedRecordCount = summary.moved,
                failedStageTop = summary.failedStageTop,
                parkedCount = summary.parked,
            )
        }
        Timber.d(
            "Records storage migration finished: moved=%d skipped=%d deferred=%d failed=%d noSpace=%d parked=%d",
            summary.moved, summary.skipped, summary.deferred, summary.failed, summary.noSpace, summary.parked,
        )
        return false
    }

    /** Whether the location changed, or the user asked to try again, since the run started. */
    private fun isRunSuperseded(location: StorageLocation, customFolderUri: String?, retryCount: Int): Boolean =
        prefs.storageLocation != location ||
            (location == StorageLocation.CustomFolder && prefs.customStorageFolderUri != customFolderUri) ||
            prefs.recordsStorageMoveRetryCount != retryCount

    /**
     * Gives up the grant on any folder no recording lives in any more. Only after a clean run:
     * until then, records may still sit in the folder the user moved away from. A failure is
     * logged, never thrown: the run has moved everything and been marked done.
     */
    private fun releaseUnusedFolderAccess() = folderAccessMaintenance.runSafely()

    private fun updateProgress(current: Int, total: Int) {
        if (!::builder.isInitialized) return
        // The library can grow while the walk runs; never let the bar overshoot.
        val progress = current.coerceAtMost(total)
        try {
            remoteViewsSmall.setProgressBar(R.id.progress, total, progress, false)
            remoteViewsBig.setProgressBar(R.id.progress, total, progress, false)
            notificationManager.notify(NOTIF_ID, builder.build())
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS can be revoked while the migration runs; the work continues.
            Timber.w(e, "Could not update the migration notification")
        }
    }

    @SuppressLint("WrongConstant")
    private fun startNotification() {
        notificationManager = NotificationManagerCompat.from(this)
        createNotificationChannel(CHANNEL_ID, CHANNEL_NAME)

        val status = migrationStatusText()
        val isNightMode = isUsingNightModeResources(applicationContext)
        // Below API 30 the notification background is the app's own colour, so the label needs the
        // matching contrast colour; from API 30 the system paints it and picks the text colour.
        val textColor = if (isNightMode) R.color.text_primary_light else R.color.text_primary_dark

        remoteViewsSmall = RemoteViews(packageName, R.layout.layout_migration_notification_small)
        remoteViewsBig = RemoteViews(packageName, R.layout.layout_migration_notification_big)
        setStatusText(status)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            remoteViewsSmall.setInt(
                R.id.container, "setBackgroundColor", resources.getColor(R.color.transparent, theme)
            )
            remoteViewsBig.setInt(
                R.id.container, "setBackgroundColor", resources.getColor(R.color.transparent, theme)
            )
            remoteViewsSmall.setInt(
                R.id.txt_app_label, "setTextColor", resources.getColor(textColor, theme)
            )
            remoteViewsSmall.setInt(
                R.id.txt_migration_status, "setTextColor", resources.getColor(textColor, theme)
            )
            remoteViewsBig.setInt(
                R.id.txt_migration_status, "setTextColor", resources.getColor(textColor, theme)
            )
        }

        val intent = Intent(applicationContext, HomeActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP
        val pendingIntent = PendingIntent.getActivity(
            applicationContext, 0, intent, AppConstants.PENDING_INTENT_FLAGS
        )

        builder = NotificationCompat.Builder(this, CHANNEL_ID)
        builder.setWhen(System.currentTimeMillis())
        builder.setContentTitle(resources.getString(R.string.app_name))
        builder.setSmallIcon(R.drawable.ic_save_alt)
        builder.priority = NotificationCompat.PRIORITY_LOW
        builder.setContentIntent(pendingIntent)
        builder.setCustomContentView(remoteViewsSmall)
        builder.setCustomBigContentView(remoteViewsBig)
        builder.setOngoing(true)
        builder.setOnlyAlertOnce(true)
        builder.setDefaults(0)
        builder.setSound(null)

        startForeground()
    }

    /** Names the location the records are moving to, matching its label in Settings. */
    private fun migrationStatusText(): String = when (prefs.storageLocation) {
        StorageLocation.PublicRecordings -> resources.getString(R.string.records_storage_migration_to_shared)
        StorageLocation.Private -> resources.getString(R.string.records_storage_migration_to_private)
        StorageLocation.CustomFolder -> {
            val label = prefs.customStorageFolderUri?.let { recordDocuments.folderLabel(it) }
            if (label != null) {
                resources.getString(R.string.records_storage_migration_to_custom_folder, label)
            } else {
                resources.getString(R.string.records_storage_migration_to_custom_folder_unnamed)
            }
        }
    }

    private fun setStatusText(status: String) {
        remoteViewsSmall.setTextViewText(R.id.txt_migration_status, status)
        remoteViewsBig.setTextViewText(R.id.txt_migration_status, status)
    }

    private fun startForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            startForeground(NOTIF_ID, builder.build())
        } else {
            startForeground(NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
    }

    private fun stopService() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.S_V2) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    /**
     * Called on API 35+ once a `dataSync` foreground service hits the system's six-hour limit.
     * Stopping cleanly leaves the migration resumable instead of being force-killed mid-copy.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        Timber.w("RecordsStorageMigrationService: stopping after the system-imposed limit")
        stopService()
    }

    private fun createNotificationChannel(channelId: String, channelName: String) {
        val existing = notificationManager.getNotificationChannel(channelId)
        if (existing != null) return
        val channel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW)
        channel.lightColor = Color.BLUE
        channel.setSound(null, null)
        channel.enableVibration(false)
        notificationManager.createNotificationChannel(channel)
    }
}
