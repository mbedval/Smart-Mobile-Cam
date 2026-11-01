package com.smartcam.app.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamPlayer(
    private val audioUrl: String,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "AudioStreamPlayer"
        private const val DEFAULT_SAMPLE_RATE = 16000
    }

    private val isPlaying = AtomicBoolean(false)
    private var playThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private var isMuted = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    fun setMuted(muted: Boolean) {
        this.isMuted = muted
        if (muted) {
            audioTrack?.setVolume(0f)
        } else {
            audioTrack?.setVolume(1.0f)
        }
    }

    fun isMuted(): Boolean = isMuted

    fun start() {
        if (isPlaying.get()) return
        isPlaying.set(true)

        playThread = Thread({
            var response: Response? = null
            var inputStream: InputStream? = null

            try {
                val request = Request.Builder()
                    .url(audioUrl)
                    .build()

                response = client.newCall(request).execute()
                if (!response.isSuccessful) {
                    onError("Audio HTTP Error: ${response.code}")
                    return@Thread
                }

                val body = response.body ?: return@Thread
                inputStream = BufferedInputStream(body.byteStream(), 8192)

                // Read 44-byte WAV header if present
                val headerBytes = ByteArray(44)
                var bytesRead = 0
                while (bytesRead < 44) {
                    val read = inputStream.read(headerBytes, bytesRead, 44 - bytesRead)
                    if (read == -1) break
                    bytesRead += read
                }

                var sampleRate = DEFAULT_SAMPLE_RATE
                if (bytesRead >= 44 && String(headerBytes, 0, 4) == "RIFF") {
                    val buffer = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
                    sampleRate = buffer.getInt(24)
                }

                initAudioTrack(sampleRate)

                val buffer = ByteArray(2048)
                while (isPlaying.get()) {
                    val count = inputStream.read(buffer, 0, buffer.size)
                    if (count == -1) break
                    if (count > 0 && !isMuted) {
                        audioTrack?.write(buffer, 0, count)
                    }
                }
            } catch (e: Exception) {
                if (isPlaying.get()) {
                    Log.e(TAG, "Audio player error", e)
                }
            } finally {
                try {
                    inputStream?.close()
                    response?.close()
                } catch (ignored: Exception) {}
                releaseAudioTrack()
            }
        }, "AudioStreamPlayerThread").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    private fun initAudioTrack(sampleRate: Int) {
        val minBufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBufferSize.coerceAtLeast(4096)

        audioTrack = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
                AudioTrack.MODE_STREAM
            )
        }

        audioTrack?.play()
    }

    private fun releaseAudioTrack() {
        try {
            audioTrack?.stop()
            audioTrack?.release()
            audioTrack = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stop() {
        isPlaying.set(false)
        try {
            playThread?.interrupt()
            playThread = null
            client.dispatcher.cancelAll()
            releaseAudioTrack()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
