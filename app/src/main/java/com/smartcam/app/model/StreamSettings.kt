package com.smartcam.app.model

import android.util.Size
import androidx.camera.core.CameraSelector

enum class VideoResolution(val label: String, val size: Size) {
    SD_480P("640x480 (SD / Go)", Size(640, 480)),
    HD_720P("1280x720 (HD)", Size(1280, 720)),
    FHD_1080P("1920x1080 (Full HD)", Size(1920, 1080))
}

data class StreamSettings(
    var resolution: VideoResolution = VideoResolution.HD_720P,
    var jpegQuality: Int = 75,
    var targetFps: Int = 30,
    var port: Int = 8080,
    var audioEnabled: Boolean = true,
    var cameraFacing: Int = CameraSelector.LENS_FACING_BACK,
    var torchEnabled: Boolean = false
)
