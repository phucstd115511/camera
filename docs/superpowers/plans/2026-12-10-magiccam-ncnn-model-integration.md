# Real-ESRGAN NCNN Model Integration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the bundled Real-ESRGAN general-x4v3 integration verifiable across assets, Kotlin configuration and native scale handling, while preserving the Phase 2 merge fallback.

**Architecture:** Keep the verified `.param`/`.bin` pair in Android assets, expose filenames and inference settings through one Kotlin descriptor, and copy the pair to app cache before JNI initialization. Native code resolves NCNN graph blob names and validates the configured 4x output scale. Asset/config tests and a host scale test cover deterministic contracts; physical-device acceptance is handed to the user.

**Tech Stack:** Kotlin, Android assets, Robolectric/JUnit, JNI, C++17, NCNN, OpenCV, CMake/CTest, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-10-magiccam-ncnn-model-integration.md`

## Workspace Baseline

The working tree already contains a first-pass model pair, Kotlin/native wiring, scale validation, logging and README updates from the previous turn. They have not been built or run on-device. Reuse and test them; do not redownload or overwrite the model unless its integrity check fails. Assets, Kotlin and native changes form one inference path, so keep them in this single plan rather than splitting independent subsystems.

## Global Constraints

- Respect the spec's priority order; start with `realesr-general-x4v3`/WDN or a compact equivalent.
- Never substitute fake weights, HTML, `.pth` files renamed to `.bin`, or a mismatched pair.
- Selected contract: `realesr-general-x4v3.param` + `.bin`; NCNN input `data`, output `output`; scale 4, tile 256, overlap 32.
- Preserve the merged Phase 2 image on missing assets, unavailable NCNN, initialization errors or inference errors.
- Build prerequisites: JDK 17, Android SDK platform 36, Android NDK 27.2.12479018, CMake 3.22.1 and OpenCV Android SDK 4.x; NCNN is optional for SR and requires matching ABI libraries.
- Do not claim an Android build or device run that was not performed. Physical-device validation belongs to the user.
- The branch contains existing uncommitted changes: never use `git add -A`; stage only reviewed task changes.

## Review Focus

- Missing/truncated/HTML/renamed `.pth` or wrong model bytes — `SuperResAssetContractTest.bundledX4v3Pair_hasExpectedSizeChecksumAndGraph` (Task 1).
- Unexpected or ambiguous graph input/output names — assert the bundled graph contract in Task 1 and verify NCNN initialization on-device (Task 3).
- x2, non-integer or aspect-mismatched tile output for an x4 config — `superResOutputScaleMatches_*` (Task 2).
- Missing NCNN/assets or failed init/inference — asset integrity regression, unloaded-JNI tests, and the no-model/no-NCNN fallback checklist (Tasks 1 and 3).
- Partial edge tiles, seams and memory pressure on 1080p input — user device checklist checks 4x dimensions, tile count, seams and stability (Task 3).

---

## File Map

- `app/src/main/assets/magiccam_sr/` — model pair, source metadata and license.
- `app/src/main/java/com/magiccam/camera/SuperResModelSpec.kt` — single Kotlin source for asset names, hashes, sizes and inference settings.
- `CameraEngine.kt` — cache copy, JNI initialization and merged-image fallback.
- `app/src/main/cpp/super_res_model_contract.h` — dependency-free output-scale predicate.
- `ai_super_res.cpp` / `native_bridge.cpp` — NCNN graph/scale checks and JNI diagnostics.
- `CMakeLists.txt` / `super_res_model_contract_test.cpp` — host test target.
- `SuperResAssetContractTest.kt` / `NativeBridgeTest.kt` — JVM/Robolectric contracts.
- `README.md` and asset `README.txt` — prerequisites, commands and device checklist.

### Task 1: Pin the Model Asset and Kotlin Configuration

**Files:** Reuse/verify `app/src/main/assets/magiccam_sr/realesr-general-x4v3.{param,bin}`, `README.txt`, and `LICENSE-Real-ESRGAN.txt`; create `app/src/main/java/com/magiccam/camera/SuperResModelSpec.kt` and `app/src/test/java/com/magiccam/camera/SuperResAssetContractTest.kt`; modify `CameraEngine.kt:650-685`.

**Interfaces:** `internal object SuperResModelSpec` exposes `PARAM_FILE`, `BIN_FILE`, `PARAM_BYTES`, `BIN_BYTES`, `PARAM_SHA256`, `BIN_SHA256`, `SCALE`, `TILE_SIZE`, `OVERLAP`, `NUM_THREADS`, `USE_GPU`, `CLAHE_CLIP`, `CLAHE_GRID`, and `SHARPEN_AMOUNT`. Values: filenames above; sizes 6,339 and 2,435,272; SHA-256 `77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3` and `01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1`; settings `4`, `256`, `32`, `4`, `true`, `2.0f`, `8`, `0.35f`. `CameraEngine.ensureSuperResInitialized(): Boolean` consumes this descriptor and retains its current catch/fallback behavior.

- [ ] **Step 1: Write the failing contract test.** Add `SuperResAssetContractTest.bundledX4v3Pair_hasExpectedSizeChecksumAndGraph()` using Robolectric assets. Assert descriptor values, file lengths/hashes, param header `7767517`, counts `72 73`, exactly one input `data`, exactly one output `output`, and 4x `PixelShuffle`/`Interp` factors.
- [ ] **Step 2: Run the focused test.** `./gradlew :app:testDebugUnitTest --tests com.magiccam.camera.SuperResAssetContractTest`. Expected red: unresolved `SuperResModelSpec` (the binary assets already exist in this working tree).
- [ ] **Step 3: Add the descriptor and wire `CameraEngine` to its constants.** Reuse the existing pair; if either integrity check fails, stop and report it rather than substituting another file.
- [ ] **Step 4: Re-run the focused test.** Expected: PASS for assets, graph metadata and config values.
- [ ] **Step 5: Review and commit Task 1 only.** Inspect staged paths and `git diff --cached --check`; commit as `test(sr): pin bundled model contract` without sweeping other working-tree edits.

### Task 2: Test the Native Output-Scale Contract

**Files:** Create `app/src/main/cpp/super_res_model_contract.h` and `super_res_model_contract_test.cpp`; modify `ai_super_res.cpp` and `CMakeLists.txt`.

**Interface:** `zoomforge::superResOutputScaleMatches(int inputWidth, int inputHeight, int outputWidth, int outputHeight, int expectedScale) -> bool`. It returns true only for positive dimensions/scale and exact width/height multiplication, using 64-bit intermediates. `ai_super_res.cpp` calls it before allocating/blending the output canvas and returns a descriptive error on mismatch.

- [ ] **Step 1: Write and register the five host cases.** Test exact values: `256x192 -> 1024x768, scale 4` passes; `256x192 -> 512x384, scale 4` fails; `256x192 -> 1000x768, scale 4` fails; `256x192 -> 1024x1024, scale 4` fails; zero/negative dimensions fail. Register `super_res_model_contract_test` with CTest and include the not-yet-created helper header.
- [ ] **Step 2: Verify red.** Configure with OpenCV, then build the target. Expected: compilation fails because `super_res_model_contract.h` / `superResOutputScaleMatches` is not defined.
- [ ] **Step 3: Implement the helper and use it in `ai_super_res.cpp`.** Preserve current error reporting and reject mismatched output before tile blending.
- [ ] **Step 4: Verify green.** Run `cmake --build build_host --target super_res_model_contract_test` and `ctest --test-dir build_host -R super_res_model_contract_test --output-on-failure`. Expected: all five cases pass.
- [ ] **Step 5: Review and commit Task 2 only.** Commit the helper, tests, CMake target and native call site as `test(sr): validate native model output scale`.

### Task 3: Lock Down Fallback and Prepare Device Handoff

**Files:** Modify `app/src/test/java/com/magiccam/native/NativeBridgeTest.kt`; verify `CameraEngine.kt` and `native_bridge.cpp` fallback/log paths; verify/update `README.md` and `app/src/main/assets/magiccam_sr/README.txt`.

**Interfaces:** `NativeBridge.initSuperRes(modelDir, paramName, binName, scale, tileSize, overlap, numThreads, useGpu, claheClip, claheGrid, sharpenAmount): Boolean` returns false when unloaded or initialization fails. `NativeBridge.runSuperResolution(jobId: Int): SuperResResult?` returns null on hard failure. CameraEngine retains the merged image when either step fails. Log tags: `MagicCam/Engine`, `MagicCam/Native`.

- [ ] **Step 1: Add bridge regression tests.** In `NativeBridgeContractTest`, add `initSuperRes_returnsFalse_whenNotLoaded` and `runSuperResolution_returnsNull_whenNotLoaded`, resetting the singleton with the existing helper.
- [ ] **Step 2: Run bridge tests.** `./gradlew :app:testDebugUnitTest --tests com.magiccam.native.NativeBridgeContractTest`. Expected: PASS without loading or calling JNI.
- [ ] **Step 3: Verify failure and success diagnostics.** Initialization errors must expose the pipeline's reason; success must include model filename, scale, tile and overlap. CameraEngine must still log the merged-image fallback on SR failure.
- [ ] **Step 4: Document build prerequisites and handoff.** Record `sdk.dir`, `opencv.dir`, optional `ncnn.dir`; prerequisites JDK 17, Android SDK platform 36, NDK 27.2.12479018, CMake 3.22.1, OpenCV Android 4.x and matching NCNN ABI libraries; commands `./gradlew :app:testDebugUnitTest`, `./gradlew :app:externalNativeBuildDebug`, `./gradlew :app:assembleDebug`; and `adb logcat -s MagicCam/Engine MagicCam/Native` with expected success/fallback messages. Do not claim commands passed unless actually run.
- [ ] **Step 5: Hand physical-device validation to the user.** Do not simulate or claim a device run. Ask the user to verify (a) fallback with no NCNN, (b) fallback when a model asset is absent in a disposable local test build (restore the bundled pair afterward; never use a dummy), and (c) NCNN logs (`ensureSuperResInitialized: ok=true`, `SR init succeeded ... scale=4 tile=256 overlap=32`, `runSuperResolution: backend=... tiles=...`). Check 4x output dimensions, edge seams, memory use and stability on 1080p input.
- [ ] **Step 6: Review and commit Task 3 only.** Inspect the staged diff and commit as `test(sr): cover fallback and document device validation`, excluding all pre-existing unrelated edits.
