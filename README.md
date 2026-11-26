# Smart Mobile Cam

A high-performance Android mobile application supporting **Android 10 (API 29) and above**, specifically engineered and optimized for **standard Android** and **Android Go Edition** devices.

This application transforms your Android smartphone into a low-latency wireless **IP WebCam** (broadcasting live Camera and Microphone audio) and also serves as a **Live Viewer Client** to connect to and view streams from other devices across your local Wi-Fi or mobile hotspot.

---

## 🚀 Key Features

### 1. Dual Mode in a Single App
- **Server Mode (Camera Broadcaster)**:
  - Broadcasts live video and synchronized microphone audio over local IP address.
  - Displays the local IP address clearly (e.g., `http://192.168.1.100:8080`) with **1-tap Copy** and **Share** buttons.
  - Active viewer counter, live FPS monitor, resolution indicator, and live zoom status.
  - Live controls: **Front/Back camera switch**, **Torch (flashlight) toggle**, **Microphone mute/unmute**, **Pinch-to-zoom**, **Lock Camera Focus**, **On-Device Video Recording**, **On-Device Snapshot**, and **Stream Settings**.
  - Foreground service with notification and Wi-Fi/CPU WakeLock to ensure streaming never terminates when the screen dims or another app is opened.
  - **Universal Browser Compatibility**: Devices on the same Wi-Fi (such as Windows PC, macOS, Linux, iPhone, iPad, or Smart TV) can simply open `http://<ip>:8080` in Chrome/Safari/Edge to view the live video feed, listen to microphone audio, and control the camera remotely (remote zoom, flashlight, camera flip, remote recording, remote snapshot, and focus lock)!
  
- **Client Mode (Live Viewer)**:
  - Connects to any server phone by entering its IP address (and port).
  - Remembers recent server IP addresses for quick 1-tap reconnecting.
  - Ultra-low latency video stream rendering with real-time FPS counter.
  - Synchronized real-time audio playback through `AudioTrack` with minimal delay (< 100ms).
  - **Remote Camera Zooming**: Real-time remote zoom with interactive slider, `+` / `−` zoom buttons, double-tap zoom presets, and natural two-finger pinch-to-zoom gesture directly on the video stream!
  - **Remote Recording & Snapshot**: Remotely trigger video recording (MP4 with audio) and high-res snapshot capture directly on the camera broadcaster device!
  - **Remote Camera Focus Lock**: Remotely lock and unlock autofocus to maintain stable focus during streaming and recording.
  - **Remote Controls**: Remotely toggle the broadcaster device's flashlight or switch its camera directly from the viewer!
  - **Full-Screen Mode**: Immersive full-screen viewing with rotation support.
  - **High-Resolution Snapshots**: Save frames directly to the viewer's device gallery as well.

### 2. Android Go Edition Optimizations
- **Low Memory Footprint**: Operates comfortably within 30MB–45MB of RAM, avoiding out-of-memory errors on 1GB/2GB RAM Android Go phones.
- **Buffer Recycling**: Reusable byte buffers and pooled NV21 buffers prevent garbage collector (GC) pauses that cause stuttering or frame drops.
- **Configurable Resolutions**:
  - `480p (640x480)`: Ultra-lightweight profile tailored for low-spec Android Go chipsets (MediaTek Helio A, Unisoc SC).
  - `720p (1280x720)`: Balanced HD profile recommended for modern devices.
  - `1080p (1920x1080)`: Full HD profile for high-end phones.
- **NEON / SIMD Accelerated Compression**: Uses native accelerated `YuvImage` compression for real-time JPEG encoding without thermal throttling.

---

## 📡 HTTP & Streaming Endpoints

| Endpoint | Method | Description |
| :--- | :--- | :--- |
| `/` | `GET` | Responsive web client (HTML5/CSS3/JS) for PC/Mac/iOS browsers |
| `/video` | `GET` | Multipart MJPEG video stream (`multipart/x-mixed-replace; boundary=smartcam_frame`) |
| `/audio` | `GET` | Live streaming audio (`audio/wav`, 16kHz 16-bit PCM Mono) |
| `/snapshot` | `GET` | Current high-resolution JPEG photo snapshot |
| `/status` | `GET` | JSON server status (FPS, resolution, torch state, zoom level, active viewers, uptime) |
| `/control` | `POST` | Remote control API (`action=zoom&ratio=X`, `action=torch`, `action=switch_camera`, `action=mute`, `action=record_toggle`, `action=record_start`, `action=record_stop`, `action=snapshot_remote`, `action=focus_lock`) |

---

## 🛠️ Project Structure

```
Smart Mobile Cam/
├── app/
│   ├── src/main/
│   │   ├── java/com/smartcam/app/
│   │   │   ├── client/
│   │   │   │   ├── AudioStreamPlayer.kt     # Low-latency live audio receiver & AudioTrack player
│   │   │   │   └── MjpegStreamDecoder.kt    # Low-latency multipart MJPEG frame parser
│   │   │   ├── model/
│   │   │   │   ├── ServerStatus.kt          # Data class for JSON status API
│   │   │   │   └── StreamSettings.kt        # Video resolution & compression quality models
│   │   │   ├── server/
│   │   │   │   ├── AudioStreamer.kt         # AudioRecord 16kHz PCM capture & multi-client stream
│   │   │   │   ├── CameraServerService.kt   # Android Foreground Service + WakeLock
│   │   │   │   ├── CameraStreamer.kt        # CameraX engine, frame capture & MJPEG dispatch
│   │   │   │   └── WebCamHttpServer.kt      # NanoHTTPD server (video, audio, web UI, control APIs)
│   │   │   ├── ui/
│   │   │   │   ├── ClientActivity.kt        # Viewer UI with HUD, remote controls, snapshot
│   │   │   │   ├── MainActivity.kt          # Mode selection (Server vs Client) & permissions
│   │   │   │   └── ServerActivity.kt        # Broadcaster UI, camera preview, IP display, controls
│   │   │   └── utils/
│   │   │       ├── NetworkUtils.kt          # IP address detection (Wi-Fi/Hotspot/Ethernet)
│   │   │       ├── PreferencesHelper.kt     # SharedPreferences persistence for IPs & settings
│   │   │       └── YuvToJpegConverter.kt    # Reusable memory buffer converter for Android Go
│   │   ├── assets/web/
│   │   │   └── index.html                   # Modern dark-mode web viewer for laptop/browser
│   │   ├── res/
│   │   │   ├── layout/                      # UI XML layouts for all screens and dialogs
│   │   │   ├── drawable/                    # Vector icons and card backgrounds
│   │   │   └── values/                      # Themes, Material 3 colors, strings
│   │   └── AndroidManifest.xml              # Permissions, camera/audio features, foreground types
│   ├── build.gradle                         # App dependencies (CameraX, NanoHTTPD, OkHttp, Gson)
│   └── proguard-rules.pro
├── build.gradle                             # Root build configuration
└── settings.gradle                          # Project settings & repository declarations
```

---

## 📦 How to Build and Run

### 1. Requirements
- JDK 17
- Android SDK 34 (Android 14) with build-tools `34.0.0`
- Minimum Android version on target devices: **Android 10 (API level 29)**

### 2. Build Debug APK
```bash
./gradlew assembleDebug
```
The compiled APK will be located at:
```
app/build/outputs/apk/debug/app-debug.apk
```

### 3. Install via ADB
Connect your Android phone via USB with USB debugging enabled:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 📖 How to Use

1. **Connect both devices**:
   - Ensure both Android phones are connected to the same Wi-Fi network, **OR** turn on Wi-Fi Hotspot on one phone and connect the other phone to it.
2. **On Device 1 (Camera Broadcaster)**:
   - Tap **"Start Camera Server"**.
   - Grant Camera & Audio permissions.
   - The screen will display the live camera preview and the IP address (e.g. `http://192.168.1.100:8080`).
3. **On Device 2 (Live Viewer)**:
   - Tap **"Open Live Viewer"**.
   - Enter the IP address shown on Device 1 (e.g. `192.168.1.100`) and tap **"Connect & Stream"**.
   - The live video and audio feed will immediately stream with low latency!
4. **On PC / Laptop (Optional)**:
   - Open Chrome or any browser on your computer and navigate to `http://192.168.1.100:8080`.
