# ZoomForge Cam

**Post-capture computational camera for Android:** a CameraX viewfinder with
Camera2 interop controls, YUV burst capture, native frame alignment/merge,
optional tiled NCNN super-resolution, and a Before/After review screen.

## Pipeline

```text
CameraX Preview + ImageCapture / ImageAnalysis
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
| 1 | Android/Compose scaffold, CameraX viewfinder/HUD, burst capture and JNI handoff | ✅ implemented |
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
├── build.gradle.kts                       # Android, Compose, CameraX app config
├── proguard-rules.pro                     # JNI/Parcelable keep rules
└── src/
    ├── main/
    │   ├── AndroidManifest.xml            # activities, camera and legacy save permission
    │   ├── assets/magiccam_sr/             # Real-ESRGAN x4v3 NCNN model + license notices
    │   ├── cpp/
    │   │   ├── CMakeLists.txt              # OpenCV required; NCNN optional
    │   │   ├── align_merge.h/.cpp           # YUV conversion, ECC alignment, merge
    │   │   ├── ai_super_res.h/.cpp           # NCNN engine + graceful unavailable backend
    │   │   ├── burst_pipeline.h/.cpp         # native job storage and processing
    │   │   ├── native_bridge.cpp             # JNI exports and bitmap transfer
    │   │   ├── align_merge_test.cpp          # host-side C++ algorithm tests
    │   │   └── super_res_model_contract_test.cpp # model scale/output guard tests
    │   ├── java/com/magiccam/
    │   │   ├── MainActivity.kt              # CameraX viewfinder and Compose HUD
    │   │   ├── ZoomForgeApp.kt               # loads the JNI library
    │   │   ├── camera/CameraEngine.kt        # CameraX capture and pipeline orchestration
    │   │   ├── camera/SuperResModelRegistry.kt # Verified model descriptors and default selection
    │   │   ├── camera/SuperResModelSpec.kt    # Default-model compatibility facade and debug switch
    │   │   ├── camera/ModelTestHarness.kt     # One-shot registry-driven synthetic benchmark
    │   │   ├── domain/Models.kt              # UI state and parcelable capture result
    │   │   ├── native/NativeBridge.kt        # Kotlin/JNI contract
    │   │   ├── review/ReviewActivity.kt      # comparison, save/share, memory-bounded decode
    │   │   ├── ui/CameraViewModel.kt         # UI state and capture state machine
    │   │   └── ui/theme/Theme.kt             # Compose Material 3 theme
    │   └── res/                              # manifest resources, theme, FileProvider paths
    └── test/java/com/magiccam/
        ├── camera/SuperResAssetContractTest.kt # model hashes, graph and licenses
        ├── camera/SuperResModelRegistryTest.kt # registry/default model contract
        ├── native/NativeBridgeTest.kt        # unloaded-JNI contract tests
        └── ui/CameraViewModelTest.kt         # view-model state and delegation tests
```

## Packaged SR model registry

`SuperResModelRegistry` is the source of truth for verified, packaged model
metadata and the default inference model. Its descriptor records asset paths,
scale/tile recommendation, 3-channel RGB normalization, license/provenance,
verification status, and a baseline tier. The initial registry intentionally
contains only `realesr-general-x4v3`; it adds no new weights and exposes no
model-selection UI. The `registryEnabled` feature flag defaults to `true`; the
debug benchmark iterates verified entries and separates each model's cache and
output files. Missing, size/hash-mismatched, or wrong-magic
assets and failed native initialization/self-test mark that entry `REJECTED`
with a reason; capture then uses the existing non-SR fallback. Add another entry
only after its real NCNN pair, license/provenance, graph blobs, scale, and asset
references are verified. `SuperResModelSpec` remains a default-model
compatibility facade for existing call sites.

## Build prerequisites

- JDK 17.
- Android SDK platform 36 and build tools compatible with the Android Gradle Plugin.
- Android NDK 27.2.12479018 and CMake 3.22.1.
- OpenCV Android SDK 4.x. The native build intentionally fails fast when
  `OpenCV_DIR` is not configured; alignment/merge depends on OpenCV core,
  imgproc and video modules.
- NCNN is required for the default Android native build and AI super-resolution.
  Set `ncnn.dir` in `local.properties` to the NCNN SDK root, which must contain
  `<ABI>/include/ncnn/net.h` and `<ABI>/lib/cmake/ncnn/ncnnConfig.cmake`.
  CMake resolves the ABI package directory directly and bypasses Android
  package-root re-rooting. A no-NCNN stub build is permitted only when CMake is
  explicitly configured with `-DZOOMFORGE_ALLOW_SR_STUB=ON`; captures then keep
  using the original or burst-merged photo without AI. The current Gradle ABI
  filter is temporarily limited to `arm64-v8a` for the supplied NCNN package.
- The real `realesr-general-x4v3.param` / `.bin` pair is bundled under
  `app/src/main/assets/magiccam_sr/` and copied to the model-isolated cache
  directory `cacheDir/magiccam_sr/<model-id>/` before JNI initialization.
  Reference size and SHA-256 values are enforced during asset copy; a mismatch
  marks the registry entry `REJECTED` and preserves the normal-photo fallback.
  Runtime acceptance requires `.param` magic `7767517`, nonempty weights,
  successful NCNN `load_param` and `load_model`,
  and a 64×64 inference self-test whose output is `64 * scale` pixels square.
  Cache-copy corruption is deleted and recopied. No model download is needed.
  Model contract: NCNN input `data`, output `output`, scale 4, tile 256,
  overlap 32, and a 36,000,000 output-pixel safety cap. Vulkan is attempted
  first; NCNN initialization or inference falls back to CPU where possible.
- Model source snapshot: `TheSuperHackers/GeneralsTools`, commit
  `b802b9a09062c5c3ba8f79cd16f33142663ed904`, under
  `Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models/`;
  the corresponding official v0.2.0 Windows release archive is
  `https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan/releases/download/v0.2.0/realesrgan-ncnn-vulkan-v0.2.0-windows.zip`.
  The bundled `.bin` exactly matches that pinned snapshot's Git blob; the
  normalized `.param` graph matches after trailing horizontal whitespace is
  removed. Retain both bundled notices: the pinned NCNN release bundle's MIT license
  (Xintao Wang and nihui) and the official Real-ESRGAN BSD 3-Clause notice.
  Neither restricts commercial use; comply with each license's redistribution,
  attribution, disclaimer and non-endorsement conditions.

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
cmake --build build_host --target align_merge_test super_res_model_contract_test
ctest --test-dir build_host --output-on-failure
```

## Device validation checklist

Use a Camera2-capable physical Android device (API 26+; zoom-ratio control is
available from API 30). Install the debug APK, grant Camera permission, and
check the following:

1. Preview opens and the HUD controls respond. On API 26–29, zoom-ratio control
   is unavailable and remains at the lens default.
2. Capture bursts at 1, 3, 5 and 8 frames; verify completion/fallback behavior
   and check Logcat for `MagicCam/CameraX` and `MAGICCAM_SR` messages.
3. Review opens for successful output; drag the comparison divider, pinch/pan,
   then try Share and Save. Confirm the saved image appears in
   `Pictures/ZoomForge Cam`.
4. Without NCNN in the native build, confirm capture still shows the
   original or burst-merged image and Review displays the AI-fallback reason.
   With NCNN configured, inspect `MAGICCAM_SR` for
   `ensureSuperResInitialized: ok=true`, `init ready`, and
   `runSuperResolution: completed` / `inference succeeded ... backend=...`
   (including input/output dimensions and tile count).
   Vulkan failures should show a CPU retry; check the
   final backend. Filter with `adb logcat -s MAGICCAM_SR MagicCam/CameraX`.
5. Repeat captures and leave/return from Review to check camera release,
   bitmap cleanup and device heat/memory behavior.

## Runtime notes and limitations

- OpenCV is required for CMake configuration and native builds. If it is not
  installed/configured, the Gradle native task fails before producing an APK.
- NCNN is optional; the Real-ESRGAN general-x4v3 model weights are bundled.
  If the NCNN Android SDK/backend is missing, model loading fails, or inference
  fails, Phase 3 falls back to the merged Phase 2 image; the capture/review UI
  states that AI was not applied and logs the reason under `MAGICCAM_SR`.
  The native output guard rejects scaled images above 36,000,000 pixels before
  inference allocation (1920×1080 input at x4 is 33,177,600 pixels; larger
  inputs may intentionally save without AI). This cap does not guarantee that
  every device has enough RAM for the maximum permitted output.
- CameraX device support and Camera2 interop controls vary by vendor.
  Exposure/focus ranges, burst throughput and thermal limits should be validated
  on target devices.
- JVM unit tests cover the unloaded-native contract, bundled-model asset
  integrity, and ViewModel logic; they do not replace native/OpenCV tests or a
  real-device camera test.
