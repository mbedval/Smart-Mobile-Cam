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
    val uptimeSeconds: Long
)
