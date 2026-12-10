# ZoomForge Cam

**Post-capture AI pipeline** for Android — manual Camera2 viewfinder + burst
capture + C++ (OpenCV/NCNN) alignment/merge/AI super-resolution.

## Architecture

```
Kotlin (Compose M3) ──Camera2──> ImageReader (YUV_420_888 burst)
        │                              │
        │  NativeBridge (JNI)           │  direct ByteBuffer, no copy
        ▼                              ▼
  C++ (CMake, C++17) ──OpenCV──> align + merge (Phase 2)
        │
        ▼
  NCNN / ONNX Runtime ──tiled inference──> super-res + denoise (Phase 3)
        │
        ▼
  Bitmap ──> ReviewActivity (Before/After slider)
```

## Phases

| Phase | Scope | Status |
|-------|-------|--------|
| 1 | Project scaffolding, Camera2 manual viewfinder, HUD, burst capture + native handoff | ✅ done |
| 2 | C++ JNI bridge, multi-frame burst align/merge, fallback | ⏳ |
| 3 | Tiled AI super-resolution (NCNN/ONNX), post-processing | ⏳ |
| 4 | Review screen, Before/After comparison, memory/thermal review | ⏳ |

## Project layout

```
app/
├── build.gradle.kts              # Compose 2024.09, CameraX 1.4.1, NDK arm64/x86_64
├── proguard-rules.pro
├── src/main/
│   ├── AndroidManifest.xml       # CAMERA, storage, auto-focus feature
│   ├── cpp/
│   │   ├── CMakeLists.txt        # links OpenCV + jvm
│   │   ├── burst_pipeline.h/cpp   # Phase 1: store burst, opaque handles
│   │   └── native_bridge.cpp     # JNI exports
│   ├── java/com/example/zoomforge/
│   │   ├── MainActivity.kt        # viewfinder + HUD (Compose)
│   │   ├── ZoomForgeApp.kt        # loads native lib on Application init
│   │   ├── camera/CameraEngine.kt# Camera2: preview, zoom, manual focus, EV/ISO, burst
│   │   ├── domain/Models.kt       # UiState, CaptureResult, enums
│   │   ├── native/NativeBridge.kt # JNI contract
│   │   ├── ui/CameraViewModel.kt # state + capture orchestration
│   │   ├── ui/theme/Theme.kt      # Material 3 dark
│   │   └── review/ReviewActivity.kt
│   └── test/java/...              # JVM unit tests (no device needed)
└── gradle/wrapper/               # Gradle 8.10.1
```

## Build & run

```bash
# 1. Install Android Studio (SDK 35 + NDK 27.x + CMake 3.27)
# 2. From Android Studio: File → New → Import Project
#    (or open this folder and let Gradle sync)
# 3. Ensure NDK is installed: sdkmanager "ndk;27.2.12479018"
# 4. OpenCV Android SDK → extract to $ANDROID_HOME/opencv-4.x/sdk
#    Then set OpenCV_DIR in local.properties:
#        sdk.dir=/path/to/Android/Sdk
#        opencv.dir=/path/to/Android/Sdk/opencv-4.x/sdk/native/jni
# 5. ./gradlew :app:assembleDebug
# 6. Run on a device with Camera2 + API 26+ (Android 8+).
```

## HUD controls (Phase 1)

- **Zoom** slider → `CONTROL_ZOOM_RATIO` (API 29+)
- **Focus**: Auto / Manual / Locked
  - Manual → `CONTROL_AF_MODE_OFF` + `LENS_FOCUS_DISTANCE` (dioptres)
- **Exposure**: EV (−10..+10), ISO (100..25600), shutter (0..1 s)
  - Manual exposure → `CONTROL_AE_MODE_OFF` + `SENSOR_EXPOSURE_TIME` + `SENSOR_SENSITIVITY`
- **Burst count**: 1 / 3 / 5 / 8
- **AI Enhance** toggle (Phase 3 hook)

## Testing

```bash
# JVM unit tests (no device, no native code)
./gradlew :app:testDebugUnitTest
```

Tests cover:
- `NativeBridgeContractTest` — JNI contract without native lib
- `CameraViewModelLogicTest` — state machine transitions with a stub engine

## Known limitations (Phase 1)

- Native library must be built (`./gradlew :app:externalNativeBuildDebug`)
  before `NativeBridge.isLoaded()` returns true; otherwise capture reports a clean error.
- OpenCV is required by CMake; if not installed the native build fails —
  the Kotlin layer degrades gracefully (no crash).
- Review screen expects `CaptureResult` extras; Share/Save are stubs until Phase 4.
- No runtime permission handling is wired into the UI yet — add
  `accompanist-permissions` callbacks in `MainActivity` before release.