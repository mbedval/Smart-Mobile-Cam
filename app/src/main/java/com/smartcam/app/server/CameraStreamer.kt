package com.smartcam.app.server

import android.content.Context
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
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
    private var currentPreviewView: PreviewView? = null

    private var orientationEventListener: OrientationEventListener? = null
    @Volatile
    private var currentTargetRotation: Int = Surface.ROTATION_0

    private val yuvToJpegConverter = YuvToJpegConverter()
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val mjpegSubscribers = CopyOnWriteArrayList<OutputStream>()
    private val activeViewerCount = AtomicInteger(0)

    @Volatile
    private var latestJpegFrame: ByteArray? = null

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

        try {
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                cameraSelector,
                *useCases.toTypedArray()
            )
            cameraControl = camera?.cameraControl
            cameraInfo = camera?.cameraInfo

            // Restore torch state if back camera
            if (settings.cameraFacing == CameraSelector.LENS_FACING_BACK && settings.torchEnabled) {
                setTorch(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera bindToLifecycle failed", e)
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
        settings.resolution = newResolution
        bindCamera()
        onStatusChanged?.invoke()
    }
}
