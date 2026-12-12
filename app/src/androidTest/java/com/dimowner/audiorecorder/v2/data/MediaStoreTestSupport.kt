package com.dimowner.audiorecorder.v2.data

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What the instrumented tests that look at recordings from another app's point of view share. */
internal object MediaStoreTestSupport {

    private const val WAV_HEADER_SIZE = 44
    const val WAV_PCM_BYTES = 16_000
    const val WAV_SIZE = WAV_HEADER_SIZE + WAV_PCM_BYTES

    /** A small valid WAV, which every API level's scanner files as audio. */
    fun wav(): ByteArray {
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + WAV_PCM_BYTES).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        header.putInt(8000).putInt(8000 * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(WAV_PCM_BYTES)
        return header.array() + ByteArray(WAV_PCM_BYTES) { (it % 64).toByte() }
    }

    /** Asks the media scanner to index [file] and waits until it has. */
    fun scan(context: Context, file: File) {
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null) { _, _ -> done.countDown() }
        done.await(10, TimeUnit.SECONDS)
    }

    /** How many rows of the audio collection have [displayName], as another app would count them. */
    fun audioRows(context: Context, displayName: String): Int =
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID),
            "${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null,
        )?.use { it.count } ?: 0

    /** MediaProvider catches up with a rename asynchronously on some versions. */
    fun waitFor(timeoutMs: Long = 8_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(200)
        }
        return condition()
    }
}
