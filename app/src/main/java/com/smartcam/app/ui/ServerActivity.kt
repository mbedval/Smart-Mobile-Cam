package com.smartcam.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.core.content.ContextCompat
import com.smartcam.app.R
import com.smartcam.app.databinding.ActivityServerBinding
import com.smartcam.app.databinding.DialogServerSettingsBinding
import com.smartcam.app.model.VideoResolution
import com.smartcam.app.server.CameraServerService
import com.smartcam.app.utils.NetworkUtils
import com.smartcam.app.utils.PreferencesHelper

class ServerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityServerBinding
    private lateinit var prefsHelper: PreferencesHelper

    private var serverService: CameraServerService? = null
    private var isBound = false
    private var isDimmed = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CameraServerService.LocalBinder
            val s = binder.getService()
            serverService = s
            isBound = true

            s.attachPreview(binding.previewView)
            s.onStatusChanged = {
                runOnUiThread { updateStatsHUD() }
            }

            binding.tvServerUrl.text = s.getServerUrl()
            updateStatsHUD()
            updateControlIcons()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityServerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsHelper = PreferencesHelper(this)

        setupUI()
        setupBlackScreenGesture()
        setupPreviewGestures()
        startAndBindService()
    }

    override fun onStart() {
        super.onStart()
        if (isBound) {
            serverService?.attachPreview(binding.previewView)
            updateStatsHUD()
        }
    }

    override fun onStop() {
        super.onStop()
        // Detach preview when activity is not visible to free GPU resources,
        // but streaming continues in background!
        if (isBound) {
            serverService?.detachPreview()
        }
    }

    private fun startAndBindService() {
        val ip = NetworkUtils.getLocalIpAddress() ?: "127.0.0.1"
        val settings = prefsHelper.getSettings()

        val intent = Intent(this, CameraServerService::class.java).apply {
            action = CameraServerService.ACTION_START
            putExtra(CameraServerService.EXTRA_IP, ip)
            putExtra(CameraServerService.EXTRA_PORT, settings.port)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun setupUI() {
        binding.btnCopyUrl.setOnClickListener {
            val url = binding.tvServerUrl.text.toString()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Camera Stream URL", url)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "URL copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareUrl.setOnClickListener {
            val url = binding.tvServerUrl.text.toString()
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Smart Mobile Cam Stream")
                putExtra(Intent.EXTRA_TEXT, "View live camera stream here: $url")
            }
            startActivity(Intent.createChooser(intent, "Share Stream URL"))
        }

        binding.btnRecord.setOnClickListener {
            val streamer = serverService?.getCameraStreamer() ?: return@setOnClickListener
            streamer.toggleRecording { success, msg ->
                runOnUiThread {
                    if (!success && msg != null) {
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    updateStatsHUD()
                }
            }
            updateStatsHUD()
        }

        binding.btnSnapshot.setOnClickListener {
            val streamer = serverService?.getCameraStreamer() ?: return@setOnClickListener
            streamer.takeSnapshot { success, msg ->
                runOnUiThread {
                    if (success) {
                        Toast.makeText(this, "Snapshot saved to Gallery", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Snapshot failed: $msg", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.btnLockFocus.setOnClickListener {
            val streamer = serverService?.getCameraStreamer() ?: return@setOnClickListener
            val isLocked = streamer.toggleFocusLock()
            Toast.makeText(this, if (isLocked) "Focus Locked" else "Focus: Auto", Toast.LENGTH_SHORT).show()
            updateStatsHUD()
        }

        binding.btnToggleTorch.setOnClickListener {
            val streamer = serverService?.getCameraStreamer() ?: return@setOnClickListener
            val isTorchOn = streamer.toggleTorch()
            updateTorchIcon(isTorchOn)
        }

        binding.btnSwitchCamera.setOnClickListener {
            val streamer = serverService?.getCameraStreamer() ?: return@setOnClickListener
            streamer.switchCamera()
            updateTorchIcon(false)
        }

        binding.btnToggleAudio.setOnClickListener {
            val audio = serverService?.getAudioStreamer() ?: return@setOnClickListener
            val isMuted = !audio.isMuted()
            audio.setMuted(isMuted)
            updateAudioIcon(isMuted)
        }

        binding.btnDimScreen.setOnClickListener {
            toggleDimScreen(true)
        }

        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        binding.btnStopServer.setOnClickListener {
            stopServer()
        }
    }

    private fun setupBlackScreenGesture() {
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleDimScreen(false)
                return true
            }
        })

        binding.layoutBlackScreen.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun toggleDimScreen(enable: Boolean) {
        isDimmed = enable
        val lp = window.attributes
        if (enable) {
            binding.layoutBlackScreen.visibility = View.VISIBLE
            lp.screenBrightness = 0.01f
            Toast.makeText(this, "Screen dimmed. Double-tap to restore.", Toast.LENGTH_SHORT).show()
        } else {
            binding.layoutBlackScreen.visibility = View.GONE
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = lp
    }

    private fun setupPreviewGestures() {
        val scaleDetector = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                val streamer = serverService?.getCameraStreamer() ?: return false
                val current = streamer.getZoomRatio()
                val target = current * detector.scaleFactor
                streamer.setZoomRatio(target)
                updateStatsHUD()
                return true
            }
        })

        binding.previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            true
        }
    }

    private fun updateStatsHUD() {
        val streamer = serverService?.getCameraStreamer() ?: return
        binding.tvViewersCount.text = getString(R.string.active_viewers, streamer.getActiveViewerCount())
        binding.tvServerFps.text = getString(R.string.fps_counter, streamer.currentFps)
        binding.tvServerRes.text = streamer.settings.resolution.label.split(" ").first()
        binding.tvServerZoom.text = String.format(java.util.Locale.US, "%.1fx", streamer.getZoomRatio())

        // Recording HUD
        if (streamer.isRecording) {
            val dur = streamer.getRecordingDurationSeconds()
            val min = dur / 60
            val sec = dur % 60
            binding.badgeRecording.visibility = View.VISIBLE
            binding.badgeRecording.text = String.format(java.util.Locale.US, "● REC %02d:%02d", min, sec)
        } else {
            binding.badgeRecording.visibility = View.GONE
        }

        // Focus Lock HUD
        binding.badgeFocusLocked.visibility = if (streamer.isFocusLocked) View.VISIBLE else View.GONE

        updateControlIcons()
    }

    private fun updateControlIcons() {
        val streamer = serverService?.getCameraStreamer()
        val audio = serverService?.getAudioStreamer()
        updateTorchIcon(streamer?.settings?.torchEnabled ?: false)
        updateAudioIcon(audio?.isMuted() ?: false)
        updateRecordIcon(streamer?.isRecording ?: false)
        updateFocusLockIcon(streamer?.isFocusLocked ?: false)
    }

    private fun updateRecordIcon(isRecording: Boolean) {
        binding.btnRecord.setImageResource(if (isRecording) R.drawable.ic_recording_active else R.drawable.ic_record)
        binding.btnRecord.setColorFilter(ContextCompat.getColor(this, R.color.error))
    }

    private fun updateFocusLockIcon(isLocked: Boolean) {
        binding.btnLockFocus.setImageResource(if (isLocked) R.drawable.ic_focus_lock else R.drawable.ic_focus_auto)
        val colorRes = if (isLocked) R.color.primary else R.color.text_primary_dark
        binding.btnLockFocus.setColorFilter(ContextCompat.getColor(this, colorRes))
    }

    private fun updateTorchIcon(isOn: Boolean) {
        binding.btnToggleTorch.setImageResource(if (isOn) R.drawable.ic_flash_off else R.drawable.ic_flash_on)
        val colorRes = if (isOn) R.color.warning else R.color.text_primary_dark
        binding.btnToggleTorch.setColorFilter(ContextCompat.getColor(this, colorRes))
    }

    private fun updateAudioIcon(isMuted: Boolean) {
        binding.btnToggleAudio.setImageResource(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        val colorRes = if (isMuted) R.color.error else R.color.text_primary_dark
        binding.btnToggleAudio.setColorFilter(ContextCompat.getColor(this, colorRes))
    }

    private fun showSettingsDialog() {
        val service = serverService ?: return
        val settings = service.getSettings()
        val dialogBinding = DialogServerSettingsBinding.inflate(LayoutInflater.from(this))

        when (settings.resolution) {
            VideoResolution.SD_480P -> dialogBinding.rb480p.isChecked = true
            VideoResolution.HD_720P -> dialogBinding.rb720p.isChecked = true
            VideoResolution.FHD_1080P -> dialogBinding.rb1080p.isChecked = true
        }

        dialogBinding.sliderQuality.value = settings.jpegQuality.toFloat()
        dialogBinding.tvQualityVal.text = "${settings.jpegQuality}%"
        dialogBinding.sliderQuality.addOnChangeListener { _, value, _ ->
            dialogBinding.tvQualityVal.text = "${value.toInt()}%"
        }

        dialogBinding.switchAudio.isChecked = settings.audioEnabled

        val dialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.btnCancelSettings.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnApplySettings.setOnClickListener {
            val selectedRes = when (dialogBinding.rgResolution.checkedRadioButtonId) {
                R.id.rb480p -> VideoResolution.SD_480P
                R.id.rb1080p -> VideoResolution.FHD_1080P
                else -> VideoResolution.HD_720P
            }

            settings.resolution = selectedRes
            settings.jpegQuality = dialogBinding.sliderQuality.value.toInt()
            settings.audioEnabled = dialogBinding.switchAudio.isChecked

            prefsHelper.saveSettings(settings)
            service.getCameraStreamer()?.updateResolution(selectedRes)
            service.getCameraStreamer()?.settings?.jpegQuality = settings.jpegQuality

            if (settings.audioEnabled) {
                service.getAudioStreamer()?.start()
            } else {
                service.getAudioStreamer()?.stop()
            }

            dialog.dismiss()
        }

        dialog.show()
    }

    private fun stopServer() {
        if (isBound) {
            serverService?.stopServiceAndStreaming()
            try {
                unbindService(serviceConnection)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            isBound = false
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            try {
                unbindService(serviceConnection)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            isBound = false
        }
    }
}
