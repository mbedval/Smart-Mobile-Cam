package com.smartcam.app.ui

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.chip.Chip
import com.smartcam.app.R
import com.smartcam.app.client.AudioStreamPlayer
import com.smartcam.app.client.MjpegStreamDecoder
import com.smartcam.app.databinding.ActivityClientBinding
import com.smartcam.app.utils.NetworkUtils
import com.smartcam.app.utils.PreferencesHelper
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream
import okhttp3.RequestBody.Companion.toRequestBody

class ClientActivity : AppCompatActivity() {

    private lateinit var binding: ActivityClientBinding
    private lateinit var prefsHelper: PreferencesHelper

    private var mjpegDecoder: MjpegStreamDecoder? = null
    private var audioPlayer: AudioStreamPlayer? = null
    private val httpClient = OkHttpClient()

    private var connectedServerHost: String = ""
    private var connectedServerPort: Int = 8080
    private var isConnected = false
    private var isFullscreen = false
    private var latestBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityClientBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsHelper = PreferencesHelper(this)

        setupInputForm()
        setupControls()
    }

    private fun setupInputForm() {
        val lastIp = prefsHelper.getLastIp()
        val defaultIp = if (lastIp.isNotEmpty()) lastIp else NetworkUtils.getSubnetPrefix()
        binding.etServerIp.setText(defaultIp)
        binding.etServerPort.setText(prefsHelper.getLastPort().toString())

        populateRecentIps()

        binding.btnConnect.setOnClickListener {
            val ip = binding.etServerIp.text.toString().trim()
            val portStr = binding.etServerPort.text.toString().trim()
            val port = portStr.toIntOrNull() ?: 8080

            if (ip.isEmpty() || !ip.contains(".")) {
                binding.tvConnectionStatus.visibility = View.VISIBLE
                binding.tvConnectionStatus.text = "Please enter a valid IP address"
                return@setOnClickListener
            }

            connectToServer(ip, port)
        }
    }

    private fun populateRecentIps() {
        val recentList = prefsHelper.getRecentIps()
        if (recentList.isNotEmpty()) {
            binding.layoutRecentIps.visibility = View.VISIBLE
            binding.chipGroupRecent.removeAllViews()

            for (entry in recentList) {
                val chip = Chip(this).apply {
                    text = entry
                    isClickable = true
                    setOnClickListener {
                        val parts = entry.split(":")
                        if (parts.isNotEmpty()) {
                            binding.etServerIp.setText(parts[0])
                            if (parts.size > 1) {
                                binding.etServerPort.setText(parts[1])
                            }
                        }
                    }
                }
                binding.chipGroupRecent.addView(chip)
            }
        } else {
            binding.layoutRecentIps.visibility = View.GONE
        }
    }

    private fun connectToServer(ip: String, port: Int) {
        connectedServerHost = ip
        connectedServerPort = port

        binding.tvConnectionStatus.visibility = View.GONE
        binding.progressBar.visibility = View.VISIBLE
        binding.btnConnect.isEnabled = false

        val baseUrl = "http://$ip:$port"
        val videoUrl = "$baseUrl/video"
        val audioUrl = "$baseUrl/audio"

        var hasReceivedFirstFrame = false

        mjpegDecoder = MjpegStreamDecoder(
            streamUrl = videoUrl,
            onFrameReceived = { bitmap ->
                latestBitmap = bitmap
                binding.ivVideoStream.setImageBitmap(bitmap)

                if (!hasReceivedFirstFrame) {
                    hasReceivedFirstFrame = true
                    onConnected(ip, port)
                }
            },
            onFpsUpdated = { fps ->
                binding.tvClientFps.text = getString(R.string.fps_counter, fps)
            },
            onError = { error ->
                runOnUiThread {
                    if (!isConnected) {
                        onConnectionFailed(error)
                    } else {
                        Toast.makeText(this, "Stream lost: $error", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
        mjpegDecoder?.start()

        // Start real-time audio playback
        audioPlayer = AudioStreamPlayer(
            audioUrl = audioUrl,
            onError = { _ ->
                // Audio is optional, log error
            }
        )
        audioPlayer?.start()
    }

    private fun onConnected(ip: String, port: Int) {
        isConnected = true
        prefsHelper.saveLastConnection(ip, port)

        binding.progressBar.visibility = View.GONE
        binding.scrollConnectCard.visibility = View.GONE
        binding.clientHudTop.visibility = View.VISIBLE
        binding.clientControls.visibility = View.VISIBLE
        binding.tvConnectedServer.text = "$ip:$port"
        binding.btnConnect.isEnabled = true
    }

    private fun onConnectionFailed(error: String) {
        disconnect()
        binding.progressBar.visibility = View.GONE
        binding.btnConnect.isEnabled = true
        binding.tvConnectionStatus.visibility = View.VISIBLE
        binding.tvConnectionStatus.text = "Connection failed: $error"
    }

    private fun setupControls() {
        binding.btnDisconnect.setOnClickListener {
            disconnect()
        }

        binding.btnRemoteTorch.setOnClickListener {
            sendRemoteControl("action=torch")
        }

        binding.btnRemoteSwitch.setOnClickListener {
            sendRemoteControl("action=switch_camera")
        }

        binding.btnClientAudio.setOnClickListener {
            val audio = audioPlayer ?: return@setOnClickListener
            val newMuted = !audio.isMuted()
            audio.setMuted(newMuted)
            binding.btnClientAudio.setImageResource(if (newMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
            val colorRes = if (newMuted) R.color.error else R.color.text_primary_dark
            binding.btnClientAudio.setColorFilter(ContextCompat.getColor(this, colorRes))
        }

        binding.btnSnapshot.setOnClickListener {
            saveCurrentSnapshot()
        }

        binding.btnFullscreen.setOnClickListener {
            toggleFullscreen()
        }

        // Tap video to toggle controls visibility in streaming mode
        binding.ivVideoStream.setOnClickListener {
            if (isConnected) {
                val newVisibility = if (binding.clientControls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                binding.clientControls.visibility = newVisibility
                binding.clientHudTop.visibility = newVisibility
            }
        }
    }

    private fun sendRemoteControl(query: String) {
        if (!isConnected) return
        val url = "http://$connectedServerHost:$connectedServerPort/control?$query"
        val request = Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    Toast.makeText(this@ClientActivity, "Remote action failed", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun saveCurrentSnapshot() {
        val bitmap = latestBitmap ?: run {
            Toast.makeText(this, "No frame to capture", Toast.LENGTH_SHORT).show()
            return
        }

        val filename = "SmartCam_${System.currentTimeMillis()}.jpg"
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SmartMobileCam")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out: OutputStream ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    contentResolver.update(uri, contentValues, null, null)
                }
                Toast.makeText(this, "Snapshot saved to Gallery", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Failed to save snapshot: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)

        if (isFullscreen) {
            windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
            windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            binding.btnFullscreen.setColorFilter(ContextCompat.getColor(this, R.color.primary))
        } else {
            windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            binding.btnFullscreen.setColorFilter(ContextCompat.getColor(this, R.color.text_primary_dark))
        }
    }

    private fun disconnect() {
        isConnected = false
        try {
            mjpegDecoder?.stop()
            mjpegDecoder = null
            audioPlayer?.stop()
            audioPlayer = null
        } catch (e: Exception) {
            e.printStackTrace()
        }

        binding.clientHudTop.visibility = View.GONE
        binding.clientControls.visibility = View.GONE
        binding.scrollConnectCard.visibility = View.VISIBLE
        binding.ivVideoStream.setImageBitmap(null)
        populateRecentIps()
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnect()
    }
}
