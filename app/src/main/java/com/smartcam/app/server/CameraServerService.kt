package com.smartcam.app.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.smartcam.app.R
import com.smartcam.app.model.StreamSettings
import com.smartcam.app.ui.ServerActivity
import com.smartcam.app.utils.NetworkUtils
import com.smartcam.app.utils.PreferencesHelper

class CameraServerService : LifecycleService() {

    companion object {
        private const val TAG = "CameraServerService"
        const val CHANNEL_ID = "smart_cam_server_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "action_start_server"
        const val ACTION_STOP = "action_stop_server"
        const val EXTRA_IP = "extra_ip"
        const val EXTRA_PORT = "extra_port"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val binder = LocalBinder()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var cameraStreamer: CameraStreamer? = null
    private var audioStreamer: AudioStreamer? = null
    private var httpServer: WebCamHttpServer? = null
    private var streamSettings: StreamSettings = StreamSettings()
    private var serverIp: String = "127.0.0.1"
    private var serverPort: Int = 8080

    var onStatusChanged: (() -> Unit)? = null

    inner class LocalBinder : Binder() {
        fun getService(): CameraServerService = this@CameraServerService
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent?.action == ACTION_STOP) {
            stopServiceAndStreaming()
            return START_NOT_STICKY
        }

        serverIp = intent?.getStringExtra(EXTRA_IP) ?: NetworkUtils.getLocalIpAddress() ?: "127.0.0.1"
        serverPort = intent?.getIntExtra(EXTRA_PORT, 8080) ?: 8080

        val prefsHelper = PreferencesHelper(this)
        streamSettings = prefsHelper.getSettings()
        streamSettings.port = serverPort

        startStreaming()

        val notification = buildNotification("http://$serverIp:$serverPort", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            startForeground(NOTIFICATION_ID, notification, serviceType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        isRunning = true
        return START_STICKY
    }

    private fun startStreaming() {
        if (cameraStreamer != null) return

        // Audio capture
        audioStreamer = AudioStreamer().apply {
            if (streamSettings.audioEnabled) {
                start()
            }
        }

        // Camera capture bound to this Service's lifecycle
        val streamer = CameraStreamer(
            this,
            this, // LifecycleOwner is this Service
            streamSettings
        )
        streamer.onStatusChanged = {
            this@CameraServerService.onStatusChanged?.invoke()
            updateNotification()
        }
        streamer.onRecordingStateChanged = { _, _ ->
            this@CameraServerService.onStatusChanged?.invoke()
            updateNotification()
        }
        streamer.start()
        cameraStreamer = streamer

        // HTTP Server
        try {
            httpServer = WebCamHttpServer(
                this,
                serverPort,
                cameraStreamer!!,
                audioStreamer!!,
                serverIp
            )
            httpServer?.start()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting HTTP server", e)
        }
    }

    fun attachPreview(previewView: PreviewView) {
        cameraStreamer?.attachPreviewView(previewView)
    }

    fun detachPreview() {
        cameraStreamer?.detachPreviewView()
    }

    fun getCameraStreamer(): CameraStreamer? = cameraStreamer
    fun getAudioStreamer(): AudioStreamer? = audioStreamer
    fun getHttpServer(): WebCamHttpServer? = httpServer
    fun getSettings(): StreamSettings = streamSettings
    fun getServerUrl(): String = "http://$serverIp:$serverPort"

    private var lastNotifiedViewerCount = -1
    private var lastNotifiedRecordingState = false

    private fun updateNotification() {
        val count = cameraStreamer?.getActiveViewerCount() ?: 0
        val isRec = cameraStreamer?.isRecording == true
        if (count != lastNotifiedViewerCount || isRec != lastNotifiedRecordingState) {
            lastNotifiedViewerCount = count
            lastNotifiedRecordingState = isRec
            try {
                val notification = buildNotification(getServerUrl(), count)
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun buildNotification(url: String, viewerCount: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ServerActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CameraServerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isRec = cameraStreamer?.isRecording == true
        val content = if (isRec) {
            val dur = cameraStreamer?.getRecordingDurationSeconds() ?: 0L
            val min = dur / 60
            val sec = dur % 60
            String.format(java.util.Locale.US, "🔴 REC %02d:%02d • %s • %d viewer(s)", min, sec, url, viewerCount)
        } else if (viewerCount > 0) {
            "Streaming on $url • $viewerCount viewer(s)"
        } else {
            "Streaming on $url (Background active)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Smart Mobile Cam Broadcaster")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, "Stop", stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartMobileCam:ServerWakeLock")
            wakeLock?.acquire(24 * 60 * 60 * 1000L) // 24 hours max

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SmartMobileCam:WifiLock")
            wifiLock?.acquire()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stopServiceAndStreaming() {
        isRunning = false
        try {
            httpServer?.stop()
            httpServer = null
            cameraStreamer?.stop()
            cameraStreamer = null
            audioStreamer?.stop()
            audioStreamer = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
            httpServer?.stop()
            cameraStreamer?.stop()
            audioStreamer?.stop()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
