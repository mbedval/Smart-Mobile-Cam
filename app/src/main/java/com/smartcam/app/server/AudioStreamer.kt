package com.smartcam.app.server

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamer {

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private var audioRecord: AudioRecord? = null
    private var recordThread: Thread? = null
    private val isRecording = AtomicBoolean(false)
    private var isMuted = false

    private val subscribers = CopyOnWriteArrayList<OutputStream>()

    fun setMuted(muted: Boolean) {
        this.isMuted = muted
    }

    fun isMuted(): Boolean = isMuted

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start() {
        if (isRecording.get()) return

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = minBufferSize.coerceAtLeast(4096)

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = null
                return
            }

            audioRecord?.startRecording()
            isRecording.set(true)

            recordThread = Thread({
                val audioBuffer = ByteArray(2048)
                val silentBuffer = ByteArray(2048) // All zeros

                while (isRecording.get()) {
                    val bytesRead = audioRecord?.read(audioBuffer, 0, audioBuffer.size) ?: -1
                    if (bytesRead > 0 && subscribers.isNotEmpty()) {
                        val dataToSend = if (isMuted) silentBuffer else audioBuffer
                        for (out in subscribers) {
                            try {
                                out.write(dataToSend, 0, bytesRead)
                                out.flush()
                            } catch (e: Exception) {
                                subscribers.remove(out)
                            }
                        }
                    }
                }
            }, "AudioStreamerThread").apply {
                priority = Thread.NORM_PRIORITY
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun stop() {
        isRecording.set(false)
        try {
            recordThread?.interrupt()
            recordThread = null
            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        subscribers.clear()
    }

    fun addSubscriber(outputStream: OutputStream) {
        // Send pseudo-infinite WAV header so standard players/browsers stream indefinitely
        val wavHeader = createWavHeader(SAMPLE_RATE, 1, 16)
        try {
            outputStream.write(wavHeader)
            outputStream.flush()
            subscribers.add(outputStream)
            if (!isRecording.get()) {
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun removeSubscriber(outputStream: OutputStream) {
        subscribers.remove(outputStream)
        if (subscribers.isEmpty()) {
            // Can pause recording to save battery if no one is listening
            stop()
        }
    }

    /**
     * Builds a standard 44-byte WAV header configured for continuous streaming.
     */
    private fun createWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val totalAudioLen = 0x7FFFFFFF - 36 // Max integer for endless live streaming
        val totalDataLen = 0x7FFFFFFF
        val byteRate = (sampleRate * channels * bitsPerSample / 8)
        val blockAlign = (channels * bitsPerSample / 8)

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16) // Subchunk1Size for PCM
        header.putShort(1.toShort()) // AudioFormat (1 = PCM)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray())
        header.putInt(totalAudioLen)

        return header.array()
    }
}
