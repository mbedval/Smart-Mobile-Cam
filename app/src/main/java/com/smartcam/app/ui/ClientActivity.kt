package com.smartcam.app.ui

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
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
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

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

    // Remote Zoom control state
    private var currentZoomRatio: Float = 1.0f
    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 8.0f
    private var isUserTrackingSeekBar = false
    private var lastZoomRequestTime = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingZoomRunnable: Runnable? = null
    private var statusPollRunnable: Runnable? = null

    // Remote recording & focus lock state
    private var isRemoteRecording = false
    private var isRemoteFocusLocked = false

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
                // Audio is optional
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
        binding.scrollClientControls.visibility = View.VISIBLE
        binding.layoutZoomControls.visibility = View.VISIBLE
        binding.tvConnectedServer.text = "$ip:$port"
        binding.btnConnect.isEnabled = true

        startStatusPolling()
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

        binding.btnRemoteRecord.setOnClickListener {
            sendRemoteControl("action=record_toggle") { body ->
                handleServerStatusResponse(body)
            }
        }

        binding.btnRemoteSnapshot.setOnClickListener {
            sendRemoteControl("action=snapshot_remote") { body ->
                runOnUiThread {
                    if (!body.isNullOrEmpty() && body.contains("\"success\":true")) {
                        Toast.makeText(this@ClientActivity, "Remote snapshot saved on camera device", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ClientActivity, "Remote snapshot captured", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.btnRemoteFocusLock.setOnClickListener {
            sendRemoteControl("action=focus_lock") { body ->
                handleServerStatusResponse(body)
                runOnUiThread {
                    Toast.makeText(this@ClientActivity, if (isRemoteFocusLocked) "Remote Focus Locked" else "Remote Focus: Auto", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnRemoteTorch.setOnClickListener {
            sendRemoteControl("action=torch")
        }

        binding.btnRemoteSwitch.setOnClickListener {
            sendRemoteControl("action=switch_camera") {
                mainHandler.postDelayed({ fetchServerStatus() }, 400)
            }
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

        // Remote Zoom controls
        binding.btnZoomIn.setOnClickListener {
            zoomStep(0.5f)
        }

        binding.btnZoomOut.setOnClickListener {
            zoomStep(-0.5f)
        }

        binding.tvZoomRatio.setOnClickListener {
            resetZoom()
        }

        binding.seekBarZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val ratio = minZoomRatio + (progress / 100f) * (maxZoomRatio - minZoomRatio)
                    currentZoomRatio = ratio
                    val formatted = String.format(Locale.US, "%.1fx", ratio)
                    binding.tvZoomRatio.text = formatted
                    binding.tvHudZoom.text = formatted
                    sendZoomRequest(ratio)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserTrackingSeekBar = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserTrackingSeekBar = false
                val progress = seekBar?.progress ?: 0
                val ratio = minZoomRatio + (progress / 100f) * (maxZoomRatio - minZoomRatio)
                sendZoomRequest(ratio, immediate = true)
            }
        })

        setupVideoGestures()
    }

    private fun setupVideoGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val scale = detector.scaleFactor
                val target = (currentZoomRatio * scale).coerceIn(minZoomRatio, maxZoomRatio)
                currentZoomRatio = target
                updateZoomUI(target)
                sendZoomRequest(target)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                sendZoomRequest(currentZoomRatio, immediate = true)
            }
        })

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isConnected) {
                    val newVisibility = if (binding.scrollClientControls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    binding.scrollClientControls.visibility = newVisibility
                    binding.layoutZoomControls.visibility = newVisibility
                    binding.clientHudTop.visibility = newVisibility
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isConnected) {
                    val target = if (currentZoomRatio > 1.2f) 1.0f else (2.0f).coerceIn(minZoomRatio, maxZoomRatio)
                    currentZoomRatio = target
                    updateZoomUI(target)
                    sendZoomRequest(target, immediate = true)
                }
                return true
            }
        })

        binding.ivVideoStream.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun zoomStep(delta: Float) {
        val target = (currentZoomRatio + delta).coerceIn(minZoomRatio, maxZoomRatio)
        currentZoomRatio = target
        updateZoomUI(target)
        sendZoomRequest(target, immediate = true)
    }

    private fun resetZoom() {
        currentZoomRatio = 1.0f
        updateZoomUI(1.0f)
        sendZoomRequest(1.0f, immediate = true)
    }

    private fun updateZoomUI(ratio: Float) {
        val clamped = ratio.coerceIn(minZoomRatio, maxZoomRatio)
        val formatted = String.format(Locale.US, "%.1fx", clamped)
        binding.tvZoomRatio.text = formatted
        binding.tvHudZoom.text = formatted
        if (!isUserTrackingSeekBar && maxZoomRatio > minZoomRatio) {
            val progress = (((clamped - minZoomRatio) / (maxZoomRatio - minZoomRatio)) * 100f).toInt().coerceIn(0, 100)
            binding.seekBarZoom.progress = progress
        }
    }

    private fun sendZoomRequest(ratio: Float, immediate: Boolean = false) {
        pendingZoomRunnable?.let { mainHandler.removeCallbacks(it) }
        val now = System.currentTimeMillis()
        if (immediate || now - lastZoomRequestTime > 80) {
            lastZoomRequestTime = now
            val query = String.format(Locale.US, "action=zoom&ratio=%.2f", ratio)
            sendRemoteControl(query) { body -> handleServerStatusResponse(body) }
        } else {
            pendingZoomRunnable = Runnable {
                lastZoomRequestTime = System.currentTimeMillis()
                val query = String.format(Locale.US, "action=zoom&ratio=%.2f", ratio)
                sendRemoteControl(query) { body -> handleServerStatusResponse(body) }
            }
            mainHandler.postDelayed(pendingZoomRunnable!!, 80)
        }
    }

    private fun handleServerStatusResponse(body: String?) {
        if (body.isNullOrEmpty()) return
        try {
            val json = JSONObject(body)
            if (json.has("zoomRatio")) {
                val ratio = json.getDouble("zoomRatio").toFloat()
                val minR = if (json.has("minZoomRatio")) json.getDouble("minZoomRatio").toFloat() else minZoomRatio
                val maxR = if (json.has("maxZoomRatio")) json.getDouble("maxZoomRatio").toFloat() else maxZoomRatio
                runOnUiThread {
                    minZoomRatio = minR
                    maxZoomRatio = maxR
                    if (!isUserTrackingSeekBar) {
                        currentZoomRatio = ratio
                        updateZoomUI(ratio)
                    }
                }
            }

            if (json.has("isRecording")) {
                val isRec = json.getBoolean("isRecording")
                val dur = if (json.has("duration")) json.getLong("duration") else if (json.has("recordingDurationSeconds")) json.getLong("recordingDurationSeconds") else 0L
                isRemoteRecording = isRec
                runOnUiThread {
                    updateRemoteRecordingUI(isRec, dur)
                }
            }

            if (json.has("focusLocked")) {
                val isLocked = json.getBoolean("focusLocked")
                isRemoteFocusLocked = isLocked
                runOnUiThread {
                    updateRemoteFocusLockUI(isLocked)
                }
            } else if (json.has("isFocusLocked")) {
                val isLocked = json.getBoolean("isFocusLocked")
                isRemoteFocusLocked = isLocked
                runOnUiThread {
                    updateRemoteFocusLockUI(isLocked)
                }
            }
        } catch (ignored: Exception) {}
    }

    private fun updateRemoteRecordingUI(isRecording: Boolean, durationSeconds: Long) {
        if (isRecording) {
            val min = durationSeconds / 60
            val sec = durationSeconds % 60
            binding.badgeClientRec.visibility = View.VISIBLE
            binding.badgeClientRec.text = String.format(Locale.US, "● REC %02d:%02d", min, sec)
            binding.btnRemoteRecord.setImageResource(R.drawable.ic_recording_active)
        } else {
            binding.badgeClientRec.visibility = View.GONE
            binding.btnRemoteRecord.setImageResource(R.drawable.ic_record)
        }
    }

    private fun updateRemoteFocusLockUI(isLocked: Boolean) {
        binding.badgeClientFocusLocked.visibility = if (isLocked) View.VISIBLE else View.GONE
        binding.btnRemoteFocusLock.setImageResource(if (isLocked) R.drawable.ic_focus_lock else R.drawable.ic_focus_auto)
        val colorRes = if (isLocked) R.color.primary else R.color.text_primary_dark
        binding.btnRemoteFocusLock.setColorFilter(ContextCompat.getColor(this, colorRes))
    }

    private fun startStatusPolling() {
        stopStatusPolling()
        statusPollRunnable = object : Runnable {
            override fun run() {
                if (!isConnected) return
                fetchServerStatus()
                mainHandler.postDelayed(this, 3000)
            }
        }
        mainHandler.postDelayed(statusPollRunnable!!, 800)
    }

    private fun stopStatusPolling() {
        statusPollRunnable?.let { mainHandler.removeCallbacks(it) }
        statusPollRunnable = null
    }

    private fun fetchServerStatus() {
        if (!isConnected) return
        val url = "http://$connectedServerHost:$connectedServerPort/status"
        val request = Request.Builder().url(url).build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                response.close()
                handleServerStatusResponse(body)
            }
        })
    }

    private fun sendRemoteControl(query: String, onComplete: ((String?) -> Unit)? = null) {
        if (!isConnected) return
        val url = "http://$connectedServerHost:$connectedServerPort/control?$query"
        val request = Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)).build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    Toast.makeText(this@ClientActivity, "Remote action failed", Toast.LENGTH_SHORT).show()
                }
                onComplete?.invoke(null)
            }
            override fun onResponse(call: Call, response: Response) {
                val bodyStr = response.body?.string()
                response.close()
                onComplete?.invoke(bodyStr)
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
        stopStatusPolling()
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
        binding.scrollClientControls.visibility = View.GONE
        binding.layoutZoomControls.visibility = View.GONE
        binding.badgeClientRec.visibility = View.GONE
        binding.badgeClientFocusLocked.visibility = View.GONE
        binding.scrollConnectCard.visibility = View.VISIBLE
        binding.ivVideoStream.setImageBitmap(null)
        currentZoomRatio = 1.0f
        isRemoteRecording = false
        isRemoteFocusLocked = false
        updateRemoteRecordingUI(false, 0)
        updateRemoteFocusLockUI(false)
        updateZoomUI(1.0f)
        populateRecentIps()
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnect()
    }
}
