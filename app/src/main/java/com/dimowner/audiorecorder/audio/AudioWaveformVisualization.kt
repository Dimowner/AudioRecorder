package com.dimowner.audiorecorder.audio

import android.content.Context
import android.net.Uri
import com.dimowner.audiorecorder.BackgroundQueue
import java.lang.Exception

/**
 * Created on 03.02.2021.
 * @author Dimowner
 */
class AudioWaveformVisualization(
		private val processingTasks: BackgroundQueue
) {

	fun decodeRecordWaveform(path: String, listener: AudioDecodingListener? = null) {
		processingTasks.postRunnable {
			AudioDecoder.decode(path, forwardingTo(listener))
		}
	}

	/**
	 * [decodeRecordWaveform] for a recording in a folder the user picked: [uri] is its document,
	 * [displayName] its file name, extension included.
	 */
	fun decodeDocumentWaveform(
		context: Context,
		uri: Uri,
		displayName: String,
		listener: AudioDecodingListener? = null,
	) {
		processingTasks.postRunnable {
			AudioDecoder.decodeDocument(context, uri, displayName, forwardingTo(listener))
		}
	}

	private fun forwardingTo(listener: AudioDecodingListener?) = object : AudioDecodingListener {
		override fun isCanceled(): Boolean {
			return listener?.isCanceled() ?: false
		}

		override fun onStartProcessing(duration: Long, channelsCount: Int, sampleRate: Int) {
			listener?.onStartProcessing(duration, channelsCount, sampleRate)
		}

		override fun onProcessingProgress(percent: Int) {
			listener?.onProcessingProgress(percent)
		}

		override fun onProcessingCancel() {
			listener?.onProcessingCancel()
		}

		override fun onFinishProcessing(data: IntArray, duration: Long) {
			listener?.onFinishProcessing(data, duration)
		}

		override fun onError(exception: Exception) {
			listener?.onError(exception)
		}
	}
}
