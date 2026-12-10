Put the NCNN model files here:
  model.param   (network definition, plain text)
  model.bin     (weights)

At runtime CameraEngine.ensureSuperResInitialized() copies both into
<cacheDir>/magiccam_sr/ and hands the path to NativeBridge.initSuperRes().

Without these files the app still runs: AI Enhance logs "model unavailable"
and returns the burst-merged image (Phase 2 result).

A 2x ESPCN/ESRGAN NCNN export is a good starting point — verify with
ncnnoptimize and check the last layer name matches what the engine probes
(the first "Output" layer, else the last layer).
