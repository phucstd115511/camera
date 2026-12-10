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
and the `.bin` weights are unchanged. The Kotlin camera engine copies this pair
to cacheDir/magiccam_sr/ and
passes the matching filenames to NativeBridge. Configuration: scale 4,
input tile 256, overlap 32, 4 CPU threads, Vulkan requested, CLAHE clip 2.0
(grid 8), sharpen 0.35. Inference validates that the model actually emits 4x.

Source snapshot for the NCNN-exported files:
  TheSuperHackers/GeneralsTools
  Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models/
  commit b802b9a09062c5c3ba8f79cd16f33142663ed904
  https://github.com/TheSuperHackers/GeneralsTools/tree/b802b9a09062c5c3ba8f79cd16f33142663ed904/Tools/realesrgan-ncnn-vulkan/realesrgan-ncnn-vulkan-v0.2.0-windows/models

The upstream Real-ESRGAN project is https://github.com/xinntao/Real-ESRGAN.
Redistribution notice: see LICENSE-Real-ESRGAN.txt in this directory.

NCNN must still be enabled in the Android native build (see ncnn.dir in
local.properties). If NCNN is unavailable or model initialization/inference
fails, capture continues with the Phase 2 burst-merged image; the app does
not fabricate SR output.
