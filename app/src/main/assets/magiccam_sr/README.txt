ZoomForge Cam bundled NCNN super-resolution model

Model: Real-ESRGAN general-x4v3 (4x, general photographic images)
Files:
  realesr-general-x4v3.param   6,339 bytes
  realesr-general-x4v3.bin     2,435,272 bytes

SHA-256:
  param  77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3
  bin    01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1

The NCNN graph declares input blob "data" and output blob "output". Only
trailing horizontal whitespace was removed from the text `.param`; graph tokens
and the `.bin` weights are unchanged. The `.param` is LF-terminated and starts
with NCNN magic `7767517`. Its 74 LF terminators mean a CRLF checkout would
add exactly 74 bytes (6,413 total), without changing graph tokens. Root
`.gitattributes` marks both model extensions as binary, preventing that
checkout-time conversion. Reference size and SHA-256 values are enforced as
asset identity checks. A missing, mismatched, wrong-magic, or failed native
load/self-test marks the registry entry REJECTED with a reason and keeps the
ordinary ImageCapture fallback. Runtime acceptance requires magic `7767517`,
nonempty `.bin` weights, NCNN `load_param` and `load_model` success, and a 64x64
self-test whose output is exactly `64 * scale` in both dimensions. A cache copy
that does not match the just-copied APK asset is deleted and recopied.
The Kotlin camera engine copies this pair afresh to
`cacheDir/magiccam_sr/<model-id>/` and passes the descriptor filenames to
NativeBridge. Configuration: scale 4,
input tile 256, overlap 32, 4 CPU threads, Vulkan requested, CLAHE clip 2.0
(grid 8), sharpen 0.35. Inference validates that the model actually emits 4x.

Source snapshot for the NCNN-exported files:
  TheSuperHackers/GeneralsTools
  Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models/
  commit b802b9a09062c5c3ba8f79cd16f33142663ed904
  https://github.com/TheSuperHackers/GeneralsTools/tree/b802b9a09062c5c3ba8f79cd16f33142663ed904/Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models
  Official v0.2.0 Windows release archive:
  https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan/releases/download/v0.2.0/realesrgan-ncnn-vulkan-v0.2.0-windows.zip

The upstream Real-ESRGAN project is https://github.com/xinntao/Real-ESRGAN.
Keep both license notices in this directory when redistributing:
  LICENSE-realesrgan-ncnn-vulkan-MIT.txt — exact LICENSE from the pinned
  NCNN Windows release bundle; MIT notices for Xintao Wang and nihui.
  LICENSE-Real-ESRGAN.txt — BSD 3-Clause notice from the official
  Real-ESRGAN repository.

NCNN must still be enabled in the Android native build (see ncnn.dir in
local.properties). If NCNN is unavailable or model initialization/inference
fails, the original ImageCapture still remains available for saving; the app
does not fabricate SR output.

Independent source verification (2026-12-10): GitHub Contents API metadata at
the pinned commit reports upstream blob SHA ce1d3f8a3b5e89526825d6d9da7e3f65d4be7fda
for the .bin; the bundled file has that exact Git blob SHA. The upstream .param
blob SHA is 376392ab98b6f6e21bfa76927b86040e1ef1be40 (6,410 bytes); the
bundled 6,339-byte graph matches after removing trailing horizontal whitespace.
The pinned release bundle's LICENSE (Git blob SHA
e8ea6d78d0c63ae4038b7169e5d029e67ce9673b; 2,228 bytes) is MIT for Xintao
Wang and nihui; the file above is an exact copy. The official Real-ESRGAN
repository's LICENSE is BSD 3-Clause; its bundled notice has the same terms,
with line wrapping normalized and this project attribution appended. Neither
notice contains a non-commercial restriction; retain both notices and comply
with their respective conditions when redistributing.
