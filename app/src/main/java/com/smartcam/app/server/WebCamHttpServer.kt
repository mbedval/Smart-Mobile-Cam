package com.smartcam.app.server

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import com.google.gson.Gson
import com.smartcam.app.model.ServerStatus
import com.smartcam.app.model.VideoResolution
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class WebCamHttpServer(
    private val context: Context,
    val port: Int,
    private val cameraStreamer: CameraStreamer,
    private val audioStreamer: AudioStreamer,
    private val ipAddress: String
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "WebCamHttpServer"
    }

    private val gson = Gson()
    private val startTime = System.currentTimeMillis()

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method

        return when {
            uri == "/" || uri == "/index.html" -> serveWebClient()
            uri == "/video" || uri == "/mjpeg" -> serveMjpegStream()
            uri == "/audio" -> serveAudioStream()
            uri == "/snapshot" -> serveSnapshot()
            uri == "/status" -> serveStatus()
            uri == "/control" && (method == Method.POST || method == Method.GET) -> handleControl(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404 Not Found")
        }
    }

    private fun serveWebClient(): Response {
        return try {
            val inputStream: InputStream = context.assets.open("web/index.html")
            val html = inputStream.bufferedReader().use { it.readText() }
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading web client asset", e)
            newFixedLengthResponse(Response.Status.OK, "text/html", "<h2>Smart Mobile Cam Running</h2><img src='/video' width='100%'/><audio controls autoplay src='/audio'></audio>")
        }
    }

    private fun serveMjpegStream(): Response {
        val pipedOut = PipedOutputStream()
        val pipedIn = try {
            PipedInputStream(pipedOut, 65536)
        } catch (e: IOException) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Stream buffer error")
        }

        cameraStreamer.addMjpegSubscriber(pipedOut)

        val response = newChunkedResponse(
            Response.Status.OK,
            "multipart/x-mixed-replace; boundary=smartcam_frame",
            pipedIn
        )
        response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate, pre-check=0, post-check=0, max-age=0")
        response.addHeader("Pragma", "no-cache")
        response.addHeader("Expires", "0")
        response.addHeader("Connection", "close")
        return response
    }

    private fun serveAudioStream(): Response {
        val pipedOut = PipedOutputStream()
        val pipedIn = try {
            PipedInputStream(pipedOut, 32768)
        } catch (e: IOException) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Audio buffer error")
        }

        audioStreamer.addSubscriber(pipedOut)

        val response = newChunkedResponse(
            Response.Status.OK,
            "audio/wav",
            pipedIn
        )
        response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
        response.addHeader("Connection", "close")
        return response
    }

    private fun serveSnapshot(): Response {
        val jpeg = cameraStreamer.getLatestJpeg()
        return if (jpeg != null && jpeg.isNotEmpty()) {
            val response = newFixedLengthResponse(
                Response.Status.OK,
                "image/jpeg",
                ByteArrayInputStream(jpeg),
                jpeg.size.toLong()
            )
            response.addHeader("Content-Disposition", "inline; filename=\"snapshot.jpg\"")
            response
        } else {
            newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "Frame not ready")
        }
    }

    private fun serveStatus(): Response {
        val zs = cameraStreamer.getZoomState()
        val status = ServerStatus(
            isRunning = isAlive,
            ipAddress = ipAddress,
            port = port,
            activeViewers = cameraStreamer.getActiveViewerCount(),
            fps = cameraStreamer.currentFps,
            resolution = cameraStreamer.settings.resolution.label,
            torch = cameraStreamer.settings.torchEnabled,
            facing = if (cameraStreamer.settings.cameraFacing == CameraSelector.LENS_FACING_FRONT) "Front" else "Back",
            uptimeSeconds = (System.currentTimeMillis() - startTime) / 1000,
            zoomRatio = zs?.zoomRatio ?: cameraStreamer.getZoomRatio(),
            minZoomRatio = zs?.minZoomRatio ?: cameraStreamer.getMinZoomRatio(),
            maxZoomRatio = zs?.maxZoomRatio ?: cameraStreamer.getMaxZoomRatio(),
            linearZoom = zs?.linearZoom ?: cameraStreamer.getLinearZoom(),
            isRecording = cameraStreamer.isRecording,
            recordingDurationSeconds = cameraStreamer.getRecordingDurationSeconds(),
            isFocusLocked = cameraStreamer.isFocusLocked
        )
        val json = gson.toJson(status)
        val response = newFixedLengthResponse(Response.Status.OK, "application/json", json)
        response.addHeader("Access-Control-Allow-Origin", "*")
        return response
    }

    private fun handleControl(session: IHTTPSession): Response {
        val params = session.parameters
        val action = params["action"]?.firstOrNull() ?: ""

        when (action) {
            "focus_lock", "lock_focus" -> {
                val stateParam = params["locked"]?.firstOrNull()?.toBoolean()
                val newState = if (stateParam != null) {
                    cameraStreamer.lockFocus(stateParam)
                } else {
                    cameraStreamer.toggleFocusLock()
                }
                return jsonOk("""{"focusLocked": $newState}""")
            }
            "snapshot_remote", "snapshot", "take_snapshot" -> {
                var success = false
                var msg: String? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                cameraStreamer.takeSnapshot { ok, resultMsg ->
                    success = ok
                    msg = resultMsg
                    latch.countDown()
                }
                try {
                    latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                } catch (ignored: Exception) {}
                val filenameJson = if (msg != null) "\"$msg\"" else "null"
                return jsonOk("""{"success": $success, "filename": $filenameJson}""")
            }
            "record", "record_toggle" -> {
                var success = false
                var msg: String? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                cameraStreamer.toggleRecording { ok, resultMsg ->
                    success = ok
                    msg = resultMsg
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (ignored: Exception) {}
                val isRec = cameraStreamer.isRecording
                val dur = cameraStreamer.getRecordingDurationSeconds()
                val msgJson = if (msg != null) "\"$msg\"" else "null"
                return jsonOk("""{"success": $success, "isRecording": $isRec, "duration": $dur, "message": $msgJson}""")
            }
            "record_start" -> {
                var success = false
                var msg: String? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                cameraStreamer.startRecording { ok, resultMsg ->
                    success = ok
                    msg = resultMsg
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (ignored: Exception) {}
                val isRec = cameraStreamer.isRecording
                val dur = cameraStreamer.getRecordingDurationSeconds()
                val msgJson = if (msg != null) "\"$msg\"" else "null"
                return jsonOk("""{"success": $success, "isRecording": $isRec, "duration": $dur, "message": $msgJson}""")
            }
            "record_stop" -> {
                var success = false
                var msg: String? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                cameraStreamer.stopRecording { ok, resultMsg ->
                    success = ok
                    msg = resultMsg
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (ignored: Exception) {}
                val isRec = cameraStreamer.isRecording
                val msgJson = if (msg != null) "\"$msg\"" else "null"
                return jsonOk("""{"success": $success, "isRecording": $isRec, "duration": 0, "message": $msgJson}""")
            }
            "torch" -> {
                val stateParam = params["state"]?.firstOrNull()
                val newState = if (stateParam != null) {
                    val target = stateParam.toBoolean()
                    cameraStreamer.setTorch(target)
                    target
                } else {
                    cameraStreamer.toggleTorch()
                }
                return jsonOk("""{"torch": $newState}""")
            }
            "switch_camera" -> {
                cameraStreamer.switchCamera()
                val facing = if (cameraStreamer.settings.cameraFacing == CameraSelector.LENS_FACING_FRONT) "Front" else "Back"
                return jsonOk("""{"facing": "$facing"}""")
            }
            "zoom" -> {
                val ratioParam = params["ratio"]?.firstOrNull()?.toFloatOrNull()
                    ?: params["zoom"]?.firstOrNull()?.toFloatOrNull()
                val linearParam = params["linear"]?.firstOrNull()?.toFloatOrNull()
                val stepParam = params["step"]?.firstOrNull()

                when {
                    ratioParam != null -> {
                        cameraStreamer.setZoomRatio(ratioParam)
                    }
                    linearParam != null -> {
                        cameraStreamer.setLinearZoom(linearParam)
                    }
                    stepParam == "in" || stepParam == "zoom_in" -> {
                        cameraStreamer.zoomIn()
                    }
                    stepParam == "out" || stepParam == "zoom_out" -> {
                        cameraStreamer.zoomOut()
                    }
                    stepParam == "reset" -> {
                        cameraStreamer.resetZoom()
                    }
                }
                val zs = cameraStreamer.getZoomState()
                val ratio = zs?.zoomRatio ?: cameraStreamer.getZoomRatio()
                val linear = zs?.linearZoom ?: cameraStreamer.getLinearZoom()
                val minR = zs?.minZoomRatio ?: cameraStreamer.getMinZoomRatio()
                val maxR = zs?.maxZoomRatio ?: cameraStreamer.getMaxZoomRatio()
                return jsonOk("""{"zoomRatio": $ratio, "linearZoom": $linear, "minZoomRatio": $minR, "maxZoomRatio": $maxR}""")
            }
            "zoom_in" -> {
                cameraStreamer.zoomIn()
                val zs = cameraStreamer.getZoomState()
                val ratio = zs?.zoomRatio ?: cameraStreamer.getZoomRatio()
                val linear = zs?.linearZoom ?: cameraStreamer.getLinearZoom()
                val minR = zs?.minZoomRatio ?: cameraStreamer.getMinZoomRatio()
                val maxR = zs?.maxZoomRatio ?: cameraStreamer.getMaxZoomRatio()
                return jsonOk("""{"zoomRatio": $ratio, "linearZoom": $linear, "minZoomRatio": $minR, "maxZoomRatio": $maxR}""")
            }
            "zoom_out" -> {
                cameraStreamer.zoomOut()
                val zs = cameraStreamer.getZoomState()
                val ratio = zs?.zoomRatio ?: cameraStreamer.getZoomRatio()
                val linear = zs?.linearZoom ?: cameraStreamer.getLinearZoom()
                val minR = zs?.minZoomRatio ?: cameraStreamer.getMinZoomRatio()
                val maxR = zs?.maxZoomRatio ?: cameraStreamer.getMaxZoomRatio()
                return jsonOk("""{"zoomRatio": $ratio, "linearZoom": $linear, "minZoomRatio": $minR, "maxZoomRatio": $maxR}""")
            }
            "zoom_reset" -> {
                cameraStreamer.resetZoom()
                val zs = cameraStreamer.getZoomState()
                val ratio = zs?.zoomRatio ?: cameraStreamer.getZoomRatio()
                val linear = zs?.linearZoom ?: cameraStreamer.getLinearZoom()
                val minR = zs?.minZoomRatio ?: cameraStreamer.getMinZoomRatio()
                val maxR = zs?.maxZoomRatio ?: cameraStreamer.getMaxZoomRatio()
                return jsonOk("""{"zoomRatio": $ratio, "linearZoom": $linear, "minZoomRatio": $minR, "maxZoomRatio": $maxR}""")
            }
            "mute" -> {
                val state = params["state"]?.firstOrNull()?.toBoolean() ?: !audioStreamer.isMuted()
                audioStreamer.setMuted(state)
                return jsonOk("""{"muted": $state}""")
            }
            "resolution" -> {
                val res = params["res"]?.firstOrNull()
                when (res?.lowercase()) {
                    "480p" -> cameraStreamer.updateResolution(VideoResolution.SD_480P)
                    "720p" -> cameraStreamer.updateResolution(VideoResolution.HD_720P)
                    "1080p" -> cameraStreamer.updateResolution(VideoResolution.FHD_1080P)
                }
                return jsonOk("""{"resolution": "${cameraStreamer.settings.resolution.label}"}""")
            }
            else -> {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", """{"error": "Unknown action"}""")
            }
        }
    }

    private fun jsonOk(content: String): Response {
        val response = newFixedLengthResponse(Response.Status.OK, "application/json", content)
        response.addHeader("Access-Control-Allow-Origin", "*")
        return response
    }
}
