package com.smartcam.app.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MjpegStreamDecoder(
    private val streamUrl: String,
    private val onFrameReceived: (Bitmap) -> Unit,
    private val onFpsUpdated: (Float) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "MjpegDecoder"
        // JPEG Start-Of-Image and End-Of-Image markers
        private const val SOI_MARKER_FIRST = 0xFF
        private const val SOI_MARKER_SECOND = 0xD8
        private const val EOI_MARKER_FIRST = 0xFF
        private const val EOI_MARKER_SECOND = 0xD9
    }

    private val isRunning = AtomicBoolean(false)
    private var streamThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Indefinite read for live stream
        .build()

    // FPS calculation
    private var frameCount = 0
    private var lastFpsTimestamp = System.currentTimeMillis()

    fun start() {
        if (isRunning.get()) return
        isRunning.set(true)

        streamThread = Thread({
            var response: Response? = null
            var inputStream: InputStream? = null
            try {
                val request = Request.Builder()
                    .url(streamUrl)
                    .addHeader("Accept", "multipart/x-mixed-replace")
                    .build()

                response = client.newCall(request).execute()
                if (!response.isSuccessful) {
                    mainHandler.post { onError("HTTP Error: ${response.code}") }
                    return@Thread
                }

                val body = response.body
                if (body == null) {
                    mainHandler.post { onError("Empty stream body") }
                    return@Thread
                }

                inputStream = BufferedInputStream(body.byteStream(), 65536)
                readMjpegStream(inputStream)
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "Stream connection error", e)
                    mainHandler.post { onError(e.localizedMessage ?: "Connection error") }
                }
            } finally {
                try {
                    inputStream?.close()
                    response?.close()
                } catch (ignored: Exception) {}
            }
        }, "MjpegDecoderThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun readMjpegStream(input: InputStream) {
        val frameBuffer = ByteArrayOutputStream(65536)
        var prevByte = -1
        var insideJpeg = false

        while (isRunning.get()) {
            val currByte = input.read()
            if (currByte == -1) break

            if (!insideJpeg) {
                if (prevByte == SOI_MARKER_FIRST && currByte == SOI_MARKER_SECOND) {
                    insideJpeg = true
                    frameBuffer.reset()
                    frameBuffer.write(SOI_MARKER_FIRST)
                    frameBuffer.write(SOI_MARKER_SECOND)
                }
            } else {
                frameBuffer.write(currByte)
                if (prevByte == EOI_MARKER_FIRST && currByte == EOI_MARKER_SECOND) {
                    // Complete JPEG frame found
                    insideJpeg = false
                    val jpegBytes = frameBuffer.toByteArray()
                    val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                    if (bitmap != null) {
                        mainHandler.post { onFrameReceived(bitmap) }
                        trackFps()
                    }
                }
            }
            prevByte = currByte
        }
    }

    private fun trackFps() {
        frameCount++
        val now = System.currentTimeMillis()
        val elapsed = now - lastFpsTimestamp
        if (elapsed >= 1000) {
            val fps = (frameCount * 1000f) / elapsed
            frameCount = 0
            lastFpsTimestamp = now
            mainHandler.post { onFpsUpdated(fps) }
        }
    }

    fun stop() {
        isRunning.set(false)
        try {
            streamThread?.interrupt()
            streamThread = null
            client.dispatcher.cancelAll()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
