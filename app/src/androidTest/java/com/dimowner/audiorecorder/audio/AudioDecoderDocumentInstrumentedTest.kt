package com.dimowner.audiorecorder.audio

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * [AudioDecoder.decodeDocument] on a real device: a recording in a picked folder has a content Uri
 * for a path, which [AudioDecoder.decode] cannot open as a File, so a restored recording there got
 * no waveform. The app's own FileProvider stands in for the folder's provider: both hand the
 * extractor a file descriptor.
 */
@RunWith(AndroidJUnit4::class)
class AudioDecoderDocumentInstrumentedTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(context.getExternalFilesDir(null), "decoder-document-test").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun a_document_decodes_to_the_same_waveform_as_its_file() {
        val file = File(dir, "Record-1.wav").apply { writeBytes(sineWav(seconds = 3)) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.app_file_provider", file)

        val fromFile = decode { AudioDecoder.decode(file.path, it) }
        val fromDocument = decode { AudioDecoder.decodeDocument(context, uri, file.name, it) }

        assertNull(fromFile.error)
        assertNull(fromDocument.error)
        assertTrue("the file must give a waveform", fromFile.gains!!.isNotEmpty())
        assertArrayEquals(fromFile.gains, fromDocument.gains)
    }

    @Test
    fun a_document_that_cannot_be_opened_reports_an_error() {
        val gone = Uri.parse("content://${context.packageName}.app_file_provider/external_files/missing.wav")

        val result = decode { AudioDecoder.decodeDocument(context, gone, "missing.wav", it) }

        assertTrue(result.error != null)
    }

    private class Result(val gains: IntArray?, val error: Exception?)

    private fun decode(start: (AudioDecodingListener) -> Unit): Result {
        val done = CountDownLatch(1)
        var gains: IntArray? = null
        var error: Exception? = null
        start(object : AudioDecodingListener {
            override fun isCanceled() = false
            override fun onStartProcessing(duration: Long, channelsCount: Int, sampleRate: Int) = Unit
            override fun onProcessingProgress(percent: Int) = Unit
            override fun onProcessingCancel() = done.countDown()
            override fun onFinishProcessing(data: IntArray, duration: Long) {
                gains = data
                done.countDown()
            }

            override fun onError(exception: Exception) {
                error = exception
                done.countDown()
            }
        })
        assertTrue("decoding did not finish", done.await(20, TimeUnit.SECONDS))
        return Result(gains, error)
    }

    /** A 16-bit mono PCM WAV of a 440 Hz tone. */
    private fun sineWav(seconds: Int, sampleRate: Int = 16_000): ByteArray {
        val samples = sampleRate * seconds
        val dataSize = samples * 2
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(dataSize)
        for (i in 0 until samples) {
            buffer.putShort((sin(2 * PI * 440 * i / sampleRate) * 12_000).toInt().toShort())
        }
        return buffer.array()
    }
}
