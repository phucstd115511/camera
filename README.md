# ZoomForge Cam

**Post-capture computational camera for Android:** a manual Camera2 viewfinder,
YUV burst capture, native frame alignment/merge, optional tiled NCNN
super-resolution, and a Before/After review screen.

## Pipeline

```text
Camera2 / TextureView
        │ YUV_420_888 burst (Image.Plane buffers + per-plane strides)
        ▼
Kotlin CameraEngine ──JNI──> native burst storage
        │                         │
        │                         ├─ OpenCV ECC alignment + weighted merge (Phase 2)
        │                         └─ optional NCNN tiled SR + post-processing (Phase 3)
        ▼
JPEG cache files ──> ReviewActivity (Phase 4: compare, zoom, share, save)
```

## Phases

| Phase | Scope | Status |
|-------|-------|--------|
| 1 | Android/Compose scaffold, Camera2 viewfinder/HUD, burst capture and JNI handoff | ✅ implemented |
| 2 | C++ JNI pipeline, stride-aware YUV conversion, ECC alignment, weighted merge and single-frame fallback | ✅ source implemented; native build/test pending |
| 3 | Optional NCNN model initialization, overlapping tiled inference, feather blending, CLAHE and sharpening | ⚠️ Real-ESRGAN general-x4v3 assets and source integration are bundled; Android NCNN build/device runtime remain unverified |
| 4 | Before/After slider, pinch zoom, bounded bitmap decode, timing/details, MediaStore save and FileProvider share | ✅ source implemented; Android device validation pending |

“Implemented” describes the source code. A native build/device run is still
needed on a machine with the Android toolchain and OpenCV installed. Phase 3
uses the bundled Real-ESRGAN general-x4v3 model when NCNN is enabled; without a
working NCNN backend, model initialization, or inference, it falls back to the
Phase 2 burst-merged image.

## Project layout

```text
app/
├── build.gradle.kts                       # Android, Compose, Camera2 app config
├── proguard-rules.pro                     # JNI/Parcelable keep rules
└── src/
    ├── main/
    │   ├── AndroidManifest.xml            # activities, camera and legacy save permission
    │   ├── assets/magiccam_sr/             # Real-ESRGAN x4v3 NCNN model + license
    │   ├── cpp/
    │   │   ├── CMakeLists.txt              # OpenCV required; NCNN optional
    │   │   ├── align_merge.h/.cpp           # YUV conversion, ECC alignment, merge
    │   │   ├── ai_super_res.h/.cpp           # NCNN engine + graceful unavailable backend
    │   │   ├── burst_pipeline.h/.cpp         # native job storage and processing
    │   │   ├── native_bridge.cpp             # JNI exports and bitmap transfer
    │   │   └── align_merge_test.cpp          # host-side C++ algorithm tests
    │   ├── java/com/magiccam/
    │   │   ├── MainActivity.kt              # Camera2 viewfinder and Compose HUD
    │   │   ├── ZoomForgeApp.kt               # loads the JNI library
    │   │   ├── camera/CameraEngine.kt        # Camera2 capture and pipeline orchestration
    │   │   ├── domain/Models.kt              # UI state and parcelable capture result
    │   │   ├── native/NativeBridge.kt        # Kotlin/JNI contract
    │   │   ├── review/ReviewActivity.kt      # comparison, save/share, memory-bounded decode
    │   │   ├── ui/CameraViewModel.kt         # UI state and capture state machine
    │   │   └── ui/theme/Theme.kt             # Compose Material 3 theme
    │   └── res/                              # manifest resources, theme, FileProvider paths
    └── test/java/com/magiccam/
        ├── native/NativeBridgeTest.kt        # unloaded-JNI contract tests
        └── ui/CameraViewModelTest.kt         # view-model state and delegation tests
```

## Build prerequisites

- JDK 17.
- Android SDK platform 36 and build tools compatible with the Android Gradle Plugin.
- Android NDK 27.2.12479018 and CMake 3.22.1.
- OpenCV Android SDK 4.x. The native build intentionally fails fast when
  `OpenCV_DIR` is not configured; alignment/merge depends on OpenCV core,
  imgproc and video modules.
- NCNN is optional. Set `ncnn.dir` to enable the native SR backend. The
  `realesr-general-x4v3.param` / `.bin` model pair is bundled under
  `app/src/main/assets/magiccam_sr/` and copied to the app cache at runtime;
  no manual model download is required.

Put machine-local paths in `local.properties` (do not commit it):

```properties
sdk.dir=/path/to/Android/Sdk
opencv.dir=/path/to/OpenCV-android-sdk/sdk/native/jni
# Optional; directory containing <abi>/include/ncnn/net.h and <abi>/lib/cmake/ncnn
ncnn.dir=/path/to/ncnn-android-sdk
```

Run the requested Android checks from the repository root:

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:externalNativeBuildDebug
./gradlew :app:assembleDebug
```

The JVM unit tests do not require a camera or load the native library. The
native build and APK assembly require the Android SDK/NDK and OpenCV path above.

### Optional host C++ tests

With a host C++17 compiler, CMake and OpenCV development files installed:

```bash
cmake -S app/src/main/cpp -B build_host -DOpenCV_DIR=/path/to/opencv/lib/cmake/opencv4
cmake --build build_host --target align_merge_test
ctest --test-dir build_host --output-on-failure
```

## Device validation checklist

Use a Camera2-capable physical Android device (API 26+; zoom-ratio control is
available from API 30). Install the debug APK, grant Camera permission, and
check the following:

1. Preview opens and the HUD controls respond. On API 26–29, zoom-ratio control
   is unavailable and remains at the lens default.
2. Capture bursts at 1, 3, 5 and 8 frames; verify completion/fallback behavior
   and check Logcat for `MagicCam/Native` / `MagicCam/Engine` errors.
3. Review opens for successful output; drag the comparison divider, pinch/pan,
   then try Share and Save. Confirm the saved image appears in
   `Pictures/ZoomForge Cam`.
4. Without NCNN in the native build, confirm capture still shows the
   burst-merged image and the UI does not crash. With an Android NCNN SDK
   configured, expect `ensureSuperResInitialized: ok=true`, then check
   `runSuperResolution: backend=... tiles=...` and the Before/After output.
   For device logs, use `adb logcat -s MagicCam/Engine MagicCam/Native`.
5. Repeat captures and leave/return from Review to check camera release,
   bitmap cleanup and device heat/memory behavior.

## Runtime notes and limitations

- OpenCV is required for CMake configuration and native builds. If it is not
  installed/configured, the Gradle native task fails before producing an APK.
- NCNN is optional; the Real-ESRGAN general-x4v3 model weights are bundled.
  If the NCNN Android SDK/backend is missing, model loading fails, or inference
  fails, Phase 3 falls back to the merged Phase 2 image; it does not synthesize
  replacement weights or fabricated SR output.
- Camera2 support and manual controls vary by vendor. Exposure/focus ranges,
  burst throughput and thermal limits should be validated on target devices.
- JVM unit tests cover the unloaded-native contract and ViewModel logic; they
  do not replace native/OpenCV tests or a real-device camera test.
