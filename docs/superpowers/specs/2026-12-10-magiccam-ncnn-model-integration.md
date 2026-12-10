# ZoomForge Cam NCNN Model Integration — Specification

## Goal

Bundle and connect one verified, real NCNN super-resolution model for `com.magiccam`, while retaining the burst-merge image as the safe fallback whenever SR cannot initialize or run.

## Model selection

Use the user's priority order: first `realesr-general-x4v3` / WDN or a compact equivalent; then the named photographic models (`RealESRGAN_x4plus`, `RealESRGAN_x2plus`, Nomos8kSC, SPAN, ShuffleMixer, SwinIR-light). Select one compatible model pair for the first integration and record its provenance and license.

The current candidate is Real-ESRGAN general-x4v3, with these expected asset checksums:

- `realesr-general-x4v3.param`: 6,339 bytes; SHA-256 `77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3` (trailing horizontal whitespace normalized; graph tokens unchanged).
- `realesr-general-x4v3.bin`: 2,435,272 bytes; SHA-256 `01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1`.

These are actual NCNN files: the `.param` must parse as an NCNN graph, and the `.bin` must be its real binary weights. Do not substitute placeholders, HTML, or `.pth` files renamed to `.bin`.

The current pair was obtained from the NCNN Real-ESRGAN model bundle mirrored in `TheSuperHackers/GeneralsTools`, commit `b802b9a09062c5c3ba8f79cd16f33142663ed904`, under `Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models/`. Upstream project: `https://github.com/xinntao/Real-ESRGAN`; include its BSD-3-Clause notice with the bundled files.

## Runtime contract

- Keep the model pair in `app/src/main/assets/magiccam_sr/` and copy it to the app cache before passing file paths to JNI.
- Configure this x4 model with `scale=4`, `tileSize=256`, and `overlap=32`; keep the model's actual NCNN input/output blob names aligned with native extraction.
- Preserve the existing Phase 2 merged-image result if the asset is missing, NCNN is unavailable, model initialization fails, or inference fails.
- Log initialization and inference success/failure sufficiently for a device test to identify model-load and graph/scale errors.

## Delivery and validation

Report the selected model, file sizes and checksums, provenance/license, Kotlin/native configuration, required build prerequisites and Gradle commands, and a Logcat filter plus expected success/fallback messages. Build prerequisites: JDK 17, Android SDK platform 36, Android NDK 27.2.12479018, CMake 3.22.1 and OpenCV Android SDK 4.x; NCNN is optional but required to enable SR and must provide matching ABI libraries through `ncnn.dir`. The project checks are `./gradlew :app:testDebugUnitTest`, `./gradlew :app:externalNativeBuildDebug`, and `./gradlew :app:assembleDebug`. Static integrity checks and source-level tests may be run by the agent; real-device build/runtime validation remains with the user after handoff. Do not claim device validation without a device run.
