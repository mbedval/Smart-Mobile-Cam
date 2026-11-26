package com.smartcam.app.model

data class ServerStatus(
    val isRunning: Boolean,
    val ipAddress: String,
    val port: Int,
    val activeViewers: Int,
    val fps: Float,
    val resolution: String,
    val torch: Boolean,
    val facing: String,
    val uptimeSeconds: Long,
    val zoomRatio: Float = 1.0f,
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 1.0f,
    val linearZoom: Float = 0.0f,
    val isRecording: Boolean = false,
    val recordingDurationSeconds: Long = 0L,
    val isFocusLocked: Boolean = false
)
