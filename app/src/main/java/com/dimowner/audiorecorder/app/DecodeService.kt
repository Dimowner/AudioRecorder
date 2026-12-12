/*
 * Copyright 2021 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dimowner.audiorecorder.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.graphics.Color
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.dimowner.audiorecorder.ARApplication
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.AppConstants.DECODE_DURATION
import com.dimowner.audiorecorder.AppConstants.PENDING_INTENT_FLAGS
import com.dimowner.audiorecorder.BackgroundQueue
import com.dimowner.audiorecorder.ColorMap
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.app.main.MainActivity
import com.dimowner.audiorecorder.audio.AudioDecodingListener
import com.dimowner.audiorecorder.audio.AudioWaveformVisualization
import com.dimowner.audiorecorder.data.database.LocalRepository
import com.dimowner.audiorecorder.data.database.Record
import com.dimowner.audiorecorder.util.isUsingNightModeResources
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.isDocumentPath
import com.dimowner.audiorecorder.v2.data.migration.RecordsPublisher
import com.dimowner.audiorecorder.v2.di.RecordsPublisherEntryPoint
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import com.dimowner.audiorecorder.v2.di.qualifiers.MainDispatcher
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/**
 * Created on 02.02.2021.
 * @author Dimowner
 */
@AndroidEntryPoint
class DecodeService : Service() {

	companion object {
		private const val CHANNEL_NAME = "Default"
		private const val CHANNEL_ID = "com.dimowner.audiorecorder.Decode.Notification"
		const val ACTION_START_DECODING_SERVICE = "ACTION_START_DECODING_SERVICE"
		const val ACTION_STOP_DECODING_SERVICE = "ACTION_STOP_DECODING_SERVICE"
		const val ACTION_CANCEL_DECODE = "ACTION_CANCEL_DECODE"
		const val EXTRAS_KEY_DECODE_INFO = "key_decode_info"
		const val EXTRAS_KEY_DECODE_RECORD_DURATION = "key_decode_decode_record_duration"
		const val EXTRAS_KEY_DECODE_RECORD_PATH = "key_decode_decode_record_path"
		private const val NOTIF_ID = 104

		fun startNotification(context: Context, recordId: Long) {
			val intent = Intent(context, DecodeService::class.java)
			intent.action = ACTION_START_DECODING_SERVICE
			intent.putExtra(EXTRAS_KEY_DECODE_INFO, recordId)
			startDecodeService(context, intent)
		}

		fun startNotificationV2(context: Context, recordId: Long, path: String, durationMills: Long) {
			val intent = Intent(context, DecodeService::class.java)
			intent.action = ACTION_START_DECODING_SERVICE
			intent.putExtra(EXTRAS_KEY_DECODE_INFO, recordId)
			intent.putExtra(EXTRAS_KEY_DECODE_RECORD_PATH, path)
			intent.putExtra(EXTRAS_KEY_DECODE_RECORD_DURATION, durationMills)
			// Held from the request on, not from when the service gets to it: a recording bound for
			// a user-picked folder must not be published while it waits to be decoded by its path.
			val publisher = recordsPublisher(context)
			publisher.hold(recordId)
			if (!startDecodeService(context, intent)) {
				publisher.release(recordId)
			}
		}

		private fun recordsPublisher(context: Context): RecordsPublisher =
			EntryPointAccessors.fromApplication(context, RecordsPublisherEntryPoint::class.java)
				.recordsPublisher()

		/**
		 * The service promotes itself to foreground in [onStartCommand], so it has to be started
		 * with startForegroundService(). A plain startService() does not reserve a foreground
		 * service start allowance: the system re-evaluates it when startForeground() is finally
		 * called on the main thread, and by then the app may have left the foreground (the
		 * recording service that requested decoding stops right after the request), which makes
		 * startForeground() throw ForegroundServiceStartNotAllowedException.
		 *
		 * Starting from the background is still not always permitted, so a failed start is logged
		 * and swallowed instead of crashing — records keep the waveform captured while recording.
		 */
		private fun startDecodeService(context: Context, intent: Intent): Boolean {
			return try {
				ContextCompat.startForegroundService(context, intent)
				true
			} catch (e: Exception) {
				Timber.e(e, "Failed to start DecodeService as a foreground service")
				false
			}
		}
	}

    @Inject
    lateinit var recordsDataSource: RecordsDataSource

	@Inject
	lateinit var recordsPublisher: RecordsPublisher

	@Inject
	lateinit var fileDataSource: FileDataSource

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

	@Inject
	@MainDispatcher
	lateinit var mainDispatcher: CoroutineDispatcher

    private val serviceJob = SupervisorJob()
    private val serviceScope by lazy { CoroutineScope(ioDispatcher + serviceJob) }

    private var decodeListener: DecodeServiceListener? = null
	private val binder = LocalBinder()

	lateinit var notificationManager: NotificationManagerCompat
	lateinit var contentPendingIntent: PendingIntent
	private var decodeProgress = 0
	private var notifiedProgress = -1
	lateinit var processingTasks: BackgroundQueue
	lateinit var recordingsTasks: BackgroundQueue
	lateinit var localRepository: LocalRepository
	lateinit var waveformVisualization: AudioWaveformVisualization
	lateinit var colorMap: ColorMap
	private var isCancel = false
	private var isForegroundStarted = false

	override fun onBind(intent: Intent): IBinder? {
		return binder
	}

	override fun onCreate() {
		super.onCreate()
		colorMap = ARApplication.injector.provideColorMap(applicationContext)
		processingTasks = ARApplication.injector.provideProcessingTasksQueue()
		recordingsTasks = ARApplication.injector.provideRecordingTasksQueue()
		localRepository = ARApplication.injector.provideLocalRepository(applicationContext)
		waveformVisualization = ARApplication.injector.provideAudioWaveformVisualization()
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		if (intent != null) {
			val action = intent.action
			if (action != null && action.isNotEmpty()) {
				when (action) {
					ACTION_START_DECODING_SERVICE -> {
						val recordId = intent.getLongExtra(EXTRAS_KEY_DECODE_INFO, -1)
						val path = intent.getStringExtra(EXTRAS_KEY_DECODE_RECORD_PATH)
						val duration = intent.getLongExtra(EXTRAS_KEY_DECODE_RECORD_DURATION, 0)
						if (path != null) {
							startDecodeV2(recordId, path, duration)
						} else if (recordId >= 0) {
							startDecode(recordId)
						} else {
							//Nothing to decode. The service is started with startForegroundService(),
							//so it has to be stopped instead of staying alive without a notification.
							stopService()
						}
					}
					ACTION_STOP_DECODING_SERVICE -> stopService()
					ACTION_CANCEL_DECODE -> {
						isCancel = true
						stopService()
					}
				}
			}
		}
		return super.onStartCommand(intent, flags, startId)
	}

    override fun onDestroy() {
        super.onDestroy()
        serviceJob.cancel()
    }

	private fun startDecode(id: Long) {
		isCancel = false
		startNotification()
		processingTasks.postRunnable {
			var prevTime: Long = 0
			val rec = localRepository.getRecord(id.toInt())
			if (rec != null && rec.duration / 1000 < DECODE_DURATION) {
				decodeWaveform(rec.path, object : AudioDecodingListener {
					override fun isCanceled(): Boolean {
						return isCancel
					}

					override fun onStartProcessing(duration: Long, channelsCount: Int, sampleRate: Int) {
						decodeListener?.onStartProcessing()
					}

					override fun onProcessingProgress(percent: Int) {
						val curTime = System.currentTimeMillis()
						if (percent == 100 || curTime > prevTime + 200) {
							updateNotification(percent)
							prevTime = curTime
						}
					}

					override fun onProcessingCancel() {
						Toast.makeText(applicationContext, R.string.processing_canceled, Toast.LENGTH_LONG).show()
						decodeListener?.onFinishProcessing(id,intArrayOf())
						stopService()
					}

					override fun onFinishProcessing(data: IntArray, duration: Long) {
						recordingsTasks.postRunnable {
							val rec1 = localRepository.getRecord(id.toInt())
							if (rec1 != null) {
								val decodedRecord = Record(
										rec1.id,
										rec1.name,
										rec1.duration,
										rec1.created,
										rec1.added,
										rec1.removed,
										rec1.path,
										rec1.format,
										rec1.size,
										rec1.sampleRate,
										rec1.channelCount,
										rec1.bitrate,
										rec1.isBookmarked,
										true,
										data)
								localRepository.updateRecord(decodedRecord)
							}
							decodeListener?.onFinishProcessing(id, data)
							stopService()
						}
					}

					override fun onError(exception: Exception) {
						Timber.e(exception)
						decodeListener?.onFinishProcessing(id,intArrayOf())
						stopService()
					}
				})
			} else {
				stopService()
			}
		}
	}

	private fun startDecodeV2(recordId: Long, path: String, durationMills: Long) {
		isCancel = false
		startNotification()
		// Ends the hold startNotificationV2() placed, once this record's decoding is over either way.
		val releaseRecord = { recordsPublisher.release(recordId) }
		processingTasks.postRunnable {
			var prevTime: Long = 0
			if (durationMills < DECODE_DURATION) {
				decodeWaveform(path, object : AudioDecodingListener {
					override fun isCanceled(): Boolean {
						return isCancel
					}

					override fun onStartProcessing(duration: Long, channelsCount: Int, sampleRate: Int) {
						decodeListener?.onStartProcessing()
					}

					override fun onProcessingProgress(percent: Int) {
						val curTime = System.currentTimeMillis()
						if (percent == 100 || curTime > prevTime + 200) {
							updateNotification(percent)
							prevTime = curTime
						}
					}

					override fun onProcessingCancel() {
						releaseRecord()
						Toast.makeText(applicationContext, R.string.processing_canceled, Toast.LENGTH_LONG).show()
						decodeListener?.onFinishProcessing(recordId, intArrayOf())
						stopService()
					}

					override fun onFinishProcessing(data: IntArray, duration: Long) {
						serviceScope.launch(ioDispatcher) {
							if (recordId < 0) return@launch
							recordsDataSource.getRecord(recordId)?.let { record ->
								recordsDataSource.updateRecord(
									record.copy(
										amps = data,
										isWaveformProcessed = true
									)
								)
							}
							withContext(mainDispatcher) {
								decodeListener?.onFinishProcessing(recordId, data)
								stopService()
							}
						}.invokeOnCompletion {
							// After the update, which writes the whole row back, path included. On
							// completion rather than in a finally: a job cancelled before it starts,
							// when the service is destroyed, never runs its body.
							releaseRecord()
						}
					}

					override fun onError(exception: Exception) {
						Timber.e(exception)
						releaseRecord()
						decodeListener?.onFinishProcessing(recordId, intArrayOf())
						stopService()
					}
				})
			} else {
				releaseRecord()
				stopService()
			}
		}
	}

	/**
	 * Decodes the waveform of the recording at [path], a file or, in a folder the user picked, a
	 * document Uri, which has no File: that is read through its provider. Called on a background
	 * thread, since asking a provider for the document's name can block.
	 */
	private fun decodeWaveform(path: String, listener: AudioDecodingListener) {
		if (isDocumentPath(path)) {
			val name = fileDataSource.getRecordFileName(path)
			if (name == null) {
				listener.onError(IOException("Could not read the name of $path"))
			} else {
				waveformVisualization.decodeDocumentWaveform(applicationContext, path.toUri(), name, listener)
			}
		} else {
			waveformVisualization.decodeRecordWaveform(path, listener)
		}
	}

	/**
	 * Promotes the service to foreground. The system may still refuse the promotion (the app left
	 * the foreground between the start request and this call), in which case decoding continues as
	 * a plain background service instead of crashing the process — the work is short lived and the
	 * result is only a waveform.
	 */
	@SuppressLint("WrongConstant")
	private fun startNotification() {
		notificationManager = NotificationManagerCompat.from(this)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			createNotificationChannel(CHANNEL_ID, CHANNEL_NAME)
		}
		// Create notification default intent.
		val intent = Intent(applicationContext, MainActivity::class.java)
		intent.flags = Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP
		contentPendingIntent = PendingIntent.getActivity(applicationContext, 0, intent, PENDING_INTENT_FLAGS)
		try {
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
				startForeground(NOTIF_ID, buildNotification())
			} else {
				startForeground(NOTIF_ID, buildNotification(), FOREGROUND_SERVICE_TYPE_DATA_SYNC)
			}
			isForegroundStarted = true
		} catch (e: Exception) {
			//ForegroundServiceStartNotAllowedException on API 31+, IllegalStateException below it.
			isForegroundStarted = false
			Timber.e(e, "DecodeService: startForeground() not allowed, decoding in background")
		}
	}

	/**
	 * Builds a fresh [RemoteViews] reflecting the current decoding progress.
	 *
	 * RemoteViews accumulates every setter call in an internal action list that is serialized on
	 * each notify(). Reusing a single instance across progress updates grows that list without
	 * bound and eventually breaks the binder transaction limit (TransactionTooLargeException),
	 * so a new instance is created for every notification instead.
	 */
	private fun buildRemoteViews(): RemoteViews {
		val isNightMode = isUsingNightModeResources(applicationContext)

		val views = RemoteViews(packageName, R.layout.layout_progress_notification)
		views.setOnClickPendingIntent(R.id.btn_close, getCancelDecodePendingIntent(applicationContext))
		views.setTextViewText(R.id.txt_name, resources.getString(R.string.record_processing))
		views.setProgressBar(R.id.progress, 100, decodeProgress, false)
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
			views.setInt(
				R.id.container,
				"setBackgroundColor",
				this.resources.getColor(colorMap.primaryColorRes)
			)
			views.setInt(R.id.app_logo, "setVisibility", View.VISIBLE)
		} else {
			views.setInt(
				R.id.container,
				"setBackgroundColor",
				this.resources.getColor(R.color.transparent)
			)
			views.setInt(R.id.app_logo, "setVisibility", View.GONE)
			if (isNightMode) {
				views.setInt(R.id.txt_name, "setTextColor", this.resources.getColor(R.color.text_primary_light))
				views.setInt(R.id.txt_app_label, "setTextColor", this.resources.getColor(R.color.text_primary_light))
				views.setInt(R.id.btn_close, "setImageResource", R.drawable.ic_round_close)
			} else {
				views.setInt(R.id.txt_name, "setTextColor", this.resources.getColor(R.color.text_primary_dark))
				views.setInt(R.id.txt_app_label, "setTextColor", this.resources.getColor(R.color.text_primary_dark))
				views.setInt(R.id.btn_close, "setImageResource", R.drawable.ic_round_close_dark)
			}
		}
		return views
	}

	private fun buildNotification(): Notification {
		// Create notification builder.
		val builder = NotificationCompat.Builder(this, CHANNEL_ID)
		builder.setWhen(System.currentTimeMillis())
		builder.setContentTitle(resources.getString(R.string.app_name))
		builder.setSmallIcon(R.drawable.ic_loop)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
			builder.priority = NotificationManagerCompat.IMPORTANCE_DEFAULT
		} else {
			builder.priority = NotificationCompat.PRIORITY_DEFAULT
		}
		// Make head-up notification.
		builder.setContentIntent(contentPendingIntent)
		builder.setCustomContentView(buildRemoteViews())
		builder.setCustomBigContentView(buildRemoteViews())
		builder.setOngoing(true)
		builder.setOnlyAlertOnce(true)
		builder.setDefaults(0)
		builder.setSound(null)
		return builder.build()
	}

	fun stopService() {
		if (Build.VERSION.SDK_INT>Build.VERSION_CODES.S_V2) {
			stopForeground(STOP_FOREGROUND_REMOVE)
		}else {
			@Suppress("DEPRECATION")
			stopForeground(true)
		}
		isForegroundStarted = false
		stopSelf()
	}

	/**
	 * Called by the system on API 35+ when a [android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC]
	 * foreground service has been running for the maximum allowed duration (6 hours).
	 * Stop the service gracefully so it doesn't get force-killed.
	 */
	@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
	override fun onTimeout(startId: Int, fgsType: Int) {
		super.onTimeout(startId, fgsType)
		Timber.w("DecodeService: onTimeout — stopping foreground service after system-imposed limit")
		stopService()
	}

	@SuppressLint("WrongConstant")
	private fun getCancelDecodePendingIntent(context: Context): PendingIntent {
		val intent = Intent(context, StopDecodeReceiver::class.java)
		intent.action = ACTION_CANCEL_DECODE
		return PendingIntent.getBroadcast(context, 15, intent, AppConstants.PENDING_INTENT_FLAGS)
	}

	@RequiresApi(Build.VERSION_CODES.O)
	private fun createNotificationChannel(channelId: String, channelName: String) {
		val channel = notificationManager.getNotificationChannel(channelId)
		if (channel == null) {
			val chan = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT)
			chan.lightColor = Color.BLUE
			chan.lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
			chan.setSound(null, null)
			chan.enableLights(false)
			chan.enableVibration(false)
			notificationManager.createNotificationChannel(chan)
		} else {
			Timber.v("Channel already exists: %s", CHANNEL_ID)
		}
	}

	private fun updateNotification(percent: Int) {
		//Without a foreground start the progress notification would not be removed by
		//stopForeground() and would stay in the shade after decoding is done.
		if (!isForegroundStarted) return
		if (percent == notifiedProgress) return
		decodeProgress = percent
		notifiedProgress = percent
		notificationManager.notify(NOTIF_ID, buildNotification())
	}

	fun setDecodeListener(listener: DecodeServiceListener?) {
		decodeListener = listener
	}

	class StopDecodeReceiver : BroadcastReceiver() {
		override fun onReceive(context: Context, intent: Intent) {
			val stopIntent = Intent(context, DecodeService::class.java)
			stopIntent.action = intent.action
			try {
				//A plain start, the stop actions never promote the service to foreground.
				context.startService(stopIntent)
			} catch (e: Exception) {
				//The service is already gone and the app is in the background - nothing to stop.
				Timber.e(e, "Failed to deliver %s to DecodeService", intent.action)
			}
		}
	}

	inner class LocalBinder : Binder() {
		fun getService(): DecodeService = this@DecodeService
	}
}

interface DecodeServiceListener {
	fun onStartProcessing()
	fun onFinishProcessing(recordId: Long, decodedData: IntArray)
}
