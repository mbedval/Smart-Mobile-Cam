package com.smartcam.app.server

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.smartcam.app.model.StreamSettings
import com.smartcam.app.model.VideoResolution
import com.smartcam.app.utils.YuvToJpegConverter
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class CameraStreamer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    var settings: StreamSettings
) {
    companion object {
        private const val TAG = "CameraStreamer"
        const val BOUNDARY = "--smartcam_frame\r\n"
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var cameraControl: CameraControl? = null
    private var cameraInfo: CameraInfo? = null

    private var previewUseCase: Preview? = null
    private var imageAnalysisUseCase: ImageAnalysis? = null
    private var videoCaptureUseCase: VideoCapture<Recorder>? = null
    private var currentPreviewView: PreviewView? = null

    private var activeRecording: Recording? = null

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var recordingStartTime: Long = 0L
        private set

    @Volatile
    var isFocusLocked: Boolean = false
        private set

    var onRecordingStateChanged: ((isRecording: Boolean, durationSeconds: Long) -> Unit)? = null
    var onRecordingFinished: ((success: Boolean, message: String?) -> Unit)? = null

    private var orientationEventListener: OrientationEventListener? = null
    @Volatile
    private var currentTargetRotation: Int = Surface.ROTATION_0

    private val yuvToJpegConverter = YuvToJpegConverter()
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val mjpegSubscribers = CopyOnWriteArrayList<OutputStream>()
    private val activeViewerCount = AtomicInteger(0)

    @Volatile
    private var latestJpegFrame: ByteArray? = null

    @Volatile
    private var currentZoomRatio: Float = 1.0f

    // FPS calculation
    private var frameCount = 0
    private var lastFpsTimestamp = System.currentTimeMillis()
    @Volatile
    var currentFps: Float = 0f
        private set

    var onStatusChanged: (() -> Unit)? = null

    fun start() {
        initOrientationListener()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                bindCamera()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get camera provider", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun initOrientationListener() {
        orientationEventListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val newRotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (newRotation != currentTargetRotation) {
                    currentTargetRotation = newRotation
                    try {
                        imageAnalysisUseCase?.targetRotation = newRotation
                        previewUseCase?.targetRotation = newRotation
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update targetRotation", e)
                    }
                }
            }
        }
        if (orientationEventListener?.canDetectOrientation() == true) {
            orientationEventListener?.enable()
        }
    }

    fun stop() {
        try {
            if (isRecording) {
                stopRecording()
            }
            if (isFocusLocked) {
                lockFocus(false)
            }
            orientationEventListener?.disable()
            orientationEventListener = null
            cameraProvider?.unbindAll()
            cameraExecutor.shutdown()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping camera", e)
        }
        mjpegSubscribers.clear()
        activeViewerCount.set(0)
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun bindCamera() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            ContextCompat.getMainExecutor(context).execute {
                bindCamera()
            }
            return
        }

        val provider = cameraProvider ?: return
        provider.unbindAll()

        val cameraSelector = CameraSelector.Builder()
            .requireLensFacing(settings.cameraFacing)
            .build()

        val targetResolution = settings.resolution.size

        // Setup ImageAnalysis with backpressure strategy KEEP_ONLY_LATEST and dynamic target rotation
        imageAnalysisUseCase = ImageAnalysis.Builder()
            .setTargetResolution(targetResolution)
            .setTargetRotation(currentTargetRotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build().apply {
                setAnalyzer(cameraExecutor) { imageProxy ->
                    processFrame(imageProxy)
                }
            }

        // Setup VideoCapture with Recorder
        val quality = when (settings.resolution) {
            VideoResolution.FHD_1080P -> Quality.FHD
            VideoResolution.HD_720P -> Quality.HD
            VideoResolution.SD_480P -> Quality.SD
        }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
            .build()
        videoCaptureUseCase = VideoCapture.withOutput(recorder)

        val useCases = mutableListOf<androidx.camera.core.UseCase>(imageAnalysisUseCase!!)

        // Attach preview if PreviewView is present
        currentPreviewView?.let { pView ->
            previewUseCase = Preview.Builder()
                .setTargetResolution(targetResolution)
                .setTargetRotation(currentTargetRotation)
                .build().apply {
                    setSurfaceProvider(pView.surfaceProvider)
                }
            useCases.add(previewUseCase!!)
        }

        videoCaptureUseCase?.let { useCases.add(it) }

        try {
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                cameraSelector,
                *useCases.toTypedArray()
            )
            cameraControl = camera?.cameraControl
            cameraInfo = camera?.cameraInfo

            // Restore zoom state if supported
            cameraInfo?.zoomState?.value?.let { zs ->
                val target = currentZoomRatio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                currentZoomRatio = target
                cameraControl?.setZoomRatio(target)
            }

            // Restore torch state if back camera
            if (settings.cameraFacing == CameraSelector.LENS_FACING_BACK && settings.torchEnabled) {
                setTorch(true)
            }

            // Re-apply focus lock if was enabled
            if (isFocusLocked) {
                lockFocus(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera bindToLifecycle failed with videoCapture, attempting fallback without videoCapture", e)
            try {
                videoCaptureUseCase?.let { useCases.remove(it) }
                videoCaptureUseCase = null
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    *useCases.toTypedArray()
                )
                cameraControl = camera?.cameraControl
                cameraInfo = camera?.cameraInfo
            } catch (fallbackEx: Exception) {
                Log.e(TAG, "Camera bindToLifecycle fallback also failed", fallbackEx)
            }
        }
    }

    @Synchronized
    fun attachPreviewView(pView: PreviewView) {
        this.currentPreviewView = pView
        if (cameraProvider != null) {
            bindCamera()
        }
    }

    @Synchronized
    fun detachPreviewView() {
        this.currentPreviewView = null
        val provider = cameraProvider
        val preview = previewUseCase
        if (provider != null && preview != null && provider.isBound(preview)) {
            try {
                provider.unbind(preview)
                previewUseCase = null
            } catch (e: Exception) {
                Log.e(TAG, "Error unbinding preview", e)
            }
        }
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            val jpeg = yuvToJpegConverter.convert(imageProxy, settings.jpegQuality, rotationDegrees)
            if (jpeg != null) {
                latestJpegFrame = jpeg
                broadcastFrame(jpeg)
                updateFps()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Frame processing error", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun broadcastFrame(jpegBytes: ByteArray) {
        if (mjpegSubscribers.isEmpty()) return

        val header = (
            BOUNDARY +
            "Content-Type: image/jpeg\r\n" +
            "Content-Length: " + jpegBytes.size + "\r\n\r\n"
        ).toByteArray()

        val footer = "\r\n".toByteArray()

        for (out in mjpegSubscribers) {
            try {
                out.write(header)
                out.write(jpegBytes)
                out.write(footer)
                out.flush()
            } catch (e: Exception) {
                // Client disconnected
                removeMjpegSubscriber(out)
            }
        }
    }

    private fun updateFps() {
        frameCount++
        val now = System.currentTimeMillis()
        val elapsed = now - lastFpsTimestamp
        if (elapsed >= 1000) {
            currentFps = (frameCount * 1000f) / elapsed
            frameCount = 0
            lastFpsTimestamp = now
            onStatusChanged?.invoke()
        }
    }

    fun addMjpegSubscriber(outputStream: OutputStream) {
        mjpegSubscribers.add(outputStream)
        activeViewerCount.incrementAndGet()
        onStatusChanged?.invoke()
    }

    fun removeMjpegSubscriber(outputStream: OutputStream) {
        if (mjpegSubscribers.remove(outputStream)) {
            activeViewerCount.decrementAndGet()
            onStatusChanged?.invoke()
        }
    }

    fun getActiveViewerCount(): Int = activeViewerCount.get()

    fun getLatestJpeg(): ByteArray? = latestJpegFrame

    fun toggleTorch(): Boolean {
        if (settings.cameraFacing != CameraSelector.LENS_FACING_BACK) return false
        val newState = !settings.torchEnabled
        setTorch(newState)
        return newState
    }

    fun setTorch(enable: Boolean) {
        if (cameraInfo?.hasFlashUnit() == true) {
            cameraControl?.enableTorch(enable)
            settings.torchEnabled = enable
            onStatusChanged?.invoke()
        }
    }

    fun switchCamera() {
        if (isRecording) {
            stopRecording()
        }
        settings.cameraFacing = if (settings.cameraFacing == CameraSelector.LENS_FACING_BACK) {
            settings.torchEnabled = false
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        bindCamera()
        onStatusChanged?.invoke()
    }

    fun updateResolution(newResolution: VideoResolution) {
        if (isRecording) {
            stopRecording()
        }
        settings.resolution = newResolution
        bindCamera()
        onStatusChanged?.invoke()
    }

    fun getZoomState(): androidx.camera.core.ZoomState? = cameraInfo?.zoomState?.value

    fun getZoomRatio(): Float = cameraInfo?.zoomState?.value?.zoomRatio ?: currentZoomRatio

    fun getMaxZoomRatio(): Float = cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f

    fun getMinZoomRatio(): Float = cameraInfo?.zoomState?.value?.minZoomRatio ?: 1.0f

    fun getLinearZoom(): Float = cameraInfo?.zoomState?.value?.linearZoom ?: 0.0f

    fun setZoomRatio(ratio: Float): Float {
        val minZ = getMinZoomRatio()
        val maxZ = getMaxZoomRatio()
        val target = ratio.coerceIn(minZ, maxZ)
        currentZoomRatio = target
        cameraControl?.setZoomRatio(target)
        onStatusChanged?.invoke()
        return target
    }

    fun setLinearZoom(linear: Float): Float {
        val clamped = linear.coerceIn(0f, 1f)
        cameraControl?.setLinearZoom(clamped)
        cameraInfo?.zoomState?.value?.zoomRatio?.let {
            currentZoomRatio = it
        }
        onStatusChanged?.invoke()
        return clamped
    }

    fun zoomIn(step: Float = 0.5f): Float {
        val current = getZoomRatio()
        return setZoomRatio(current + step)
    }

    fun zoomOut(step: Float = 0.5f): Float {
        val current = getZoomRatio()
        return setZoomRatio(current - step)
    }

    fun resetZoom(): Float {
        return setZoomRatio(1.0f)
    }

    // Camera Focus Lock
    fun lockFocus(lock: Boolean): Boolean {
        val control = cameraControl ?: return isFocusLocked
        try {
            if (lock) {
                val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
                val centerPoint = factory.createPoint(0.5f, 0.5f)
                val action = FocusMeteringAction.Builder(centerPoint, FocusMeteringAction.FLAG_AF)
                    .disableAutoCancel()
                    .build()
                control.startFocusAndMetering(action)
                isFocusLocked = true
            } else {
                control.cancelFocusAndMetering()
                isFocusLocked = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error changing focus lock: $lock", e)
        }
        onStatusChanged?.invoke()
        return isFocusLocked
    }

    fun toggleFocusLock(): Boolean {
        return lockFocus(!isFocusLocked)
    }

    fun focusAndLock(x: Float, y: Float, factory: MeteringPointFactory? = null): Boolean {
        val control = cameraControl ?: return false
        try {
            val pointFactory = factory ?: SurfaceOrientedMeteringPointFactory(1f, 1f)
            val point = pointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                .disableAutoCancel()
                .build()
            control.startFocusAndMetering(action)
            isFocusLocked = true
            onStatusChanged?.invoke()
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error focusing at point ($x, $y)", e)
            return false
        }
    }

    // Remote Device Snapshot
    fun takeSnapshot(onComplete: ((Boolean, String?) -> Unit)? = null) {
        val jpeg = latestJpegFrame
        if (jpeg == null || jpeg.isEmpty()) {
            onComplete?.invoke(false, "No frame available to capture")
            return
        }

        val filename = "SmartCam_IMG_${System.currentTimeMillis()}.jpg"
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SmartMobileCam")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        try {
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(jpeg)
                    out.flush()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    context.contentResolver.update(uri, contentValues, null, null)
                }
                onComplete?.invoke(true, filename)
            } else {
                onComplete?.invoke(false, "Failed to create image in MediaStore")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving snapshot", e)
            onComplete?.invoke(false, e.message)
        }
    }

    // Remote Device Video Recording
    @Synchronized
    fun startRecording(onResult: ((Boolean, String?) -> Unit)? = null) {
        if (isRecording) {
            onResult?.invoke(false, "Already recording")
            return
        }
        val vCapture = videoCaptureUseCase ?: run {
            onResult?.invoke(false, "Video recording not supported on this device/configuration")
            return
        }

        val filename = "SmartCam_VID_${System.currentTimeMillis()}.mp4"
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SmartMobileCam")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val mediaStoreOutput = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        try {
            var pendingRecording = vCapture.output.prepareRecording(context, mediaStoreOutput)
            val hasAudioPermission = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasAudioPermission && settings.audioEnabled) {
                try {
                    pendingRecording = pendingRecording.withAudioEnabled()
                } catch (se: SecurityException) {
                    Log.w(TAG, "Microphone access error in recording", se)
                }
            }

            val recording = pendingRecording.start(ContextCompat.getMainExecutor(context)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Start -> {
                        isRecording = true
                        recordingStartTime = System.currentTimeMillis()
                        onRecordingStateChanged?.invoke(true, 0L)
                        onStatusChanged?.invoke()
                    }
                    is VideoRecordEvent.Status -> {
                        val durationSec = recordEvent.recordingStats.recordedDurationNanos / 1_000_000_000L
                        onRecordingStateChanged?.invoke(true, durationSec)
                    }
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        recordingStartTime = 0L
                        activeRecording = null
                        onRecordingStateChanged?.invoke(false, 0L)
                        onStatusChanged?.invoke()
                        if (recordEvent.hasError()) {
                            Log.e(TAG, "Video recording finalize error: ${recordEvent.error}", recordEvent.cause)
                            onRecordingFinished?.invoke(false, "Recording error: ${recordEvent.error}")
                        } else {
                            onRecordingFinished?.invoke(true, filename)
                        }
                    }
                }
            }
            activeRecording = recording
            isRecording = true
            recordingStartTime = System.currentTimeMillis()
            onRecordingStateChanged?.invoke(true, 0L)
            onStatusChanged?.invoke()
            onResult?.invoke(true, filename)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            isRecording = false
            activeRecording = null
            onResult?.invoke(false, e.message)
        }
    }

    @Synchronized
    fun stopRecording(onResult: ((Boolean, String?) -> Unit)? = null) {
        if (!isRecording && activeRecording == null) {
            onResult?.invoke(false, "Not recording")
            return
        }
        try {
            activeRecording?.stop()
            activeRecording = null
            isRecording = false
            recordingStartTime = 0L
            onRecordingStateChanged?.invoke(false, 0L)
            onStatusChanged?.invoke()
            onResult?.invoke(true, "Recording stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recording", e)
            onResult?.invoke(false, e.message)
        }
    }

    fun toggleRecording(onResult: ((Boolean, String?) -> Unit)? = null) {
        if (isRecording) {
            stopRecording(onResult)
        } else {
            startRecording(onResult)
        }
    }

    fun getRecordingDurationSeconds(): Long {
        return if (isRecording && recordingStartTime > 0) {
            (System.currentTimeMillis() - recordingStartTime) / 1000
        } else {
            0L
        }
    }
}
