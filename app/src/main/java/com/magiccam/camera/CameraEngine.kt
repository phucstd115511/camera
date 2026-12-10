package com.magiccam.camera

import android.graphics.ImageFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.util.Log
import android.view.Surface
import android.view.TextureView
import com.magiccam.domain.CameraDescriptor
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.FocusMode
import com.magiccam.domain.ProcessingState
import com.magiccam.domain.Size
import com.magiccam.native.BurstFrame
import com.magiccam.native.NativeBridge
import com.magiccam.native.SuperResResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Adapts a Handler to the Executor parameter Camera2 asks for. */
private class HandlerExecutor(private val handler: Handler) : java.util.concurrent.Executor {
    override fun execute(command: Runnable) { handler.post(command) }
}

/**
 * Wraps Camera2 API directly (no CameraX). Owns the [CameraDevice],
 * [android.hardware.camera2.CameraCaptureSession] and the burst [ImageReader].
 *
 * Thread model: all public methods must be called from the Android UI thread
 * (main). Camera callbacks arrive on the engine's dedicated camera executor.
 */
open class CameraEngine(
    private val appContext: android.content.Context?
) {
    private val TAG = "MagicCam/Engine"

    // Camera2 takes a Handler for repeating requests and image listeners;
    // executors are only accepted by openCamera/createCaptureSession.
    // Lazy: constructing the engine (e.g. from a test or a preview) must not
    // spawn a thread that is never used and never quit.
    @Volatile private var cameraStarted = false
    private val cameraThread by lazy {
        cameraStarted = true
        HandlerThread("MagicCam-Camera").apply { start() }
    }
    private val cameraHandler by lazy { Handler(cameraThread.looper) }

    private val cameraManager: CameraManager? =
        appContext?.getSystemService(android.content.Context.CAMERA_SERVICE)
                as? CameraManager

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private var characteristics: CameraCharacteristics? = null

    private val _ui = MutableStateFlow(CameraUiState())
    val ui: StateFlow<CameraUiState> = _ui.asStateFlow()

    private val scopeJob = Job()
    private val scope = CoroutineScope(Dispatchers.Main + scopeJob)

    /** True once NativeBridge.initSuperRes() has succeeded. */
    @Volatile private var srInitialized = false

    /** Surface a non-fatal problem (e.g. a denied permission) to the HUD. */
    fun reportError(message: String) = _ui.update { it.copy(lastError = message) }

    // ---- discovery --------------------------------------------------------
    open fun discoverCameras() {
        // Checked before posting: with no CameraManager (no context, JVM test)
        // there is nothing to discover and no reason to start the camera
        // thread at all.
        val manager = cameraManager ?: return
        cameraHandler.post {
            try {
                val ids = manager.cameraIdList
                val list = ids.map { id ->
                    val c = manager.getCameraCharacteristics(id)
                    characteristics = c
                    val facing = c.get(CameraCharacteristics.LENS_FACING)
                        ?: CameraCharacteristics.LENS_FACING_BACK
                    val maxZoom = zoomRangeOf(c)?.upper ?: 1.0f
                    CameraDescriptor(
                        id = id,
                        lensFacing = facing ?: CameraCharacteristics.LENS_FACING_BACK,
                        logicalGroupIds = emptyList(),
                        hasPhysicalLens = false,
                        zoomRatioMax = maxZoom
                    )
                }
                // cameraIdList() is sorted with the rear logical camera
                // first on every device we target; open it as soon as it is
                // known so the viewfinder is live without an extra tap.
                val default = list.firstOrNull {
                    it.lensFacing == CameraCharacteristics.LENS_FACING_BACK
                } ?: list.firstOrNull()
                _ui.update { it.copy(availableCameras = list) }
                if (default != null && cameraDevice == null) openCamera(default.id)
            } catch (e: Exception) {
                _ui.update { it.copy(lastError = "Discovery failed: ${e.message}") }
            }
        }
    }

    // ---- lifecycle --------------------------------------------------------
    /**
     * Wired from the TextureView's SurfaceTextureListener. Also usable with
     * any Preview surface (SurfaceView, MediaCodec input).
     */
    /** The engine takes ownership of [surface] until it is replaced. */
    fun attachSurface(surface: Surface) {
        if (previewSurface === surface) return
        previewSurface = surface
        if (cameraDevice != null) cameraHandler.post { createSession() }
    }

    /**
     * Drops the preview surface; the session is rebuilt on the next attach.
     * Released on the camera thread so it cannot race a pending request.
     */
    fun detachSurface() {
        val old = previewSurface ?: return
        previewSurface = null
        cameraHandler.post {
            try { session?.close() } catch (_: Exception) {}
            session = null
            try { old.release() } catch (_: Exception) {}
        }
    }

    open fun openCamera(cameraId: String) {
        cameraHandler.post {
            val manager = cameraManager ?: run {
                _ui.update { it.copy(lastError = "CameraManager unavailable") }
                return@post
            }
            try {
                characteristics = manager.getCameraCharacteristics(cameraId)
                manager.openCamera(
                    cameraId,
                    HandlerExecutor(cameraHandler),
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(device: CameraDevice) {
                            cameraDevice = device
                            _ui.update {
                                it.copy(
                                    selectedCameraId = cameraId,
                                    zoomMin = getZoomMin(),
                                    zoomMax = getZoomMax(),
                                    zoomRatio = getZoomMin()
                                )
                            }
                            createSession()
                        }

                        override fun onDisconnected(device: CameraDevice) {
                            device.close()
                            cameraDevice = null
                            _ui.update { it.copy(lastError = "Camera disconnected") }
                        }

                        override fun onError(
                            device: CameraDevice,
                            error: Int
                        ) {
                            device.close()
                            cameraDevice = null
                            _ui.update { it.copy(lastError = "Camera error: $error") }
                        }
                    }
                )
            } catch (e: SecurityException) {
                _ui.update { it.copy(lastError = "Camera permission denied: ${e.message}") }
            } catch (e: Exception) {
                _ui.update { it.copy(lastError = "Open camera failed: ${e.message}") }
            }
        }
    }

    /** Camera-thread only. */
    private fun createSession() {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        if (session != null) return          // already configured for this device
        try {
            // ImageReader for burst YUV_420_888 output. Created once and kept
            // across sessions: only one reader may own the camera's output.
            val reader = imageReader ?: ImageReader.newInstance(
                1920, 1080,
                ImageFormat.YUV_420_888,
                8   // max frames buffered for burst
            ).also { imageReader = it }
            val targets = listOf<Surface>(surface, reader.surface)

            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                targets.map { OutputConfiguration(it) },
                HandlerExecutor(cameraHandler),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: android.hardware.camera2.CameraCaptureSession) {
                        this@CameraEngine.session = session
                        setRepeatingPreview()
                    }

                    override fun onConfigureFailed(
                        session: android.hardware.camera2.CameraCaptureSession
                    ) {
                        _ui.update { it.copy(lastError = "Session configure failed") }
                    }
                }
            )
            device.createCaptureSession(config)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Session creation failed: ${e.message}") }
        }
    }

    private fun setRepeatingPreview() {
        val session = session ?: return
        val device = cameraDevice ?: return
        try {
            val builder = device.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            builder.apply {
                previewSurface?.let { addTarget(it) }
                // Auto-focus + auto-exposure by default
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_AUTO
                )
                set(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON
                )
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Preview request failed: ${e.message}") }
        }
    }

    // ---- HUD controls -----------------------------------------------------
    open fun setZoom(ratio: Float) {
        val clamped = ratio.coerceIn(getZoomMin(), getZoomMax())
        _ui.update { it.copy(zoomRatio = clamped) }
        applyZoomToSession(clamped)
    }

    private fun applyZoomToSession(ratio: Float) {
        val session = session ?: return
        val device = cameraDevice ?: return
        if (Build.VERSION.SDK_INT < 29) return
        try {
            val builder = device.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            builder.apply {
                previewSurface?.let { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_ZOOM_RATIO,
                    ratio
                )
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    when (_ui.value.focusMode) {
                        FocusMode.Auto -> CaptureRequest.CONTROL_AF_MODE_AUTO
                        FocusMode.Locked -> CaptureRequest.CONTROL_AF_MODE_OFF
                        FocusMode.Manual -> CaptureRequest.CONTROL_AF_MODE_OFF
                    }
                )
                set(
                    CaptureRequest.CONTROL_AE_MODE,
                    if (_ui.value.exposureTimeNs > 0 || _ui.value.sensitivityIso > 100)
                        CaptureRequest.CONTROL_AE_MODE_OFF
                    else
                        CaptureRequest.CONTROL_AE_MODE_ON
                )
                if (_ui.value.exposureTimeNs > 0)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, _ui.value.exposureTimeNs)
                if (_ui.value.sensitivityIso > 100)
                    set(CaptureRequest.SENSOR_SENSITIVITY, _ui.value.sensitivityIso)
                set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    (_ui.value.evCompensation * 10).toInt()
                )
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Zoom/param apply failed: ${e.message}") }
        }
    }

    open fun setFocusMode(mode: FocusMode) {
        _ui.update { it.copy(focusMode = mode) }
        applyZoomToSession(_ui.value.zoomRatio)
    }

    open fun setManualFocus(distance: Float) {
        // distance in dioptres (m^-1); 0 = infinity, higher = closer
        val clamped = distance.coerceIn(0f, 10f)
        _ui.update { it.copy(focusDistance = clamped) }
        val session = session ?: return
        val device = cameraDevice ?: return
        try {
            val builder = device.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            builder.apply {
                previewSurface?.let { addTarget(it) }
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    clamped
                )
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Manual focus failed: ${e.message}") }
        }
    }

    open fun setExposure(timeNs: Long, iso: Int, ev: Float) {
        _ui.update {
            it.copy(
                exposureTimeNs = timeNs,
                sensitivityIso = iso,
                evCompensation = ev,
                shutterText = if (timeNs <= 0) "Auto" else "%.3f".format(timeNs / 1e9),
                isoText = if (iso <= 100) "Auto" else iso.toString(),
                evText = if (ev == 0f) "0.0" else "%+.1f".format(ev)
            )
        }
        applyZoomToSession(_ui.value.zoomRatio)
    }

    open fun setBurstCount(count: Int) {
        _ui.update { it.copy(burstCount = count.coerceIn(1, 8)) }
    }

    open fun setAiEnhance(enabled: Boolean) {
        _ui.update { it.copy(aiEnhanceEnabled = enabled) }
    }

    // ---- burst capture ----------------------------------------------------
    open fun captureBurst(onResult: (CaptureResult) -> Unit) {
        val session = session ?: run {
            _ui.update { it.copy(lastError = "Session not ready") }
            return
        }
        val device = cameraDevice ?: return
        val count = _ui.value.burstCount
        _ui.update { it.copy(processingState = ProcessingState.CapturingBurst) }

        val latch = CountDownLatch(count)
        val reader = imageReader ?: return
        val frameQueue = java.util.concurrent.ConcurrentLinkedQueue<android.media.Image>()

        val onImageAvailable = ImageReader.OnImageAvailableListener { r ->
            // The callback hands back the reader, not the frame: acquire it or
            // the reader never raises the event again (buffer stays claimed).
            val img = runCatching { r.acquireNextImage() }.getOrNull()
            if (img != null) {
                frameQueue.add(img)
                latch.countDown()
            }
        }
        reader.setOnImageAvailableListener(onImageAvailable, cameraHandler)

        cameraHandler.post {
            try {
                val builder = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE
                )
                builder.apply {
                    addTarget(reader.surface)
                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        when (_ui.value.focusMode) {
                            FocusMode.Auto -> CaptureRequest.CONTROL_AF_MODE_AUTO
                            FocusMode.Locked -> CaptureRequest.CONTROL_AF_MODE_OFF
                            FocusMode.Manual -> CaptureRequest.CONTROL_AF_MODE_OFF
                        }
                    )
                    val manual = _ui.value.exposureTimeNs > 0 ||
                                 _ui.value.sensitivityIso > 100
                    set(
                        CaptureRequest.CONTROL_AE_MODE,
                        if (manual) CaptureRequest.CONTROL_AE_MODE_OFF
                        else CaptureRequest.CONTROL_AE_MODE_ON
                    )
                    if (_ui.value.exposureTimeNs > 0)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, _ui.value.exposureTimeNs)
                    if (_ui.value.sensitivityIso > 100)
                        set(CaptureRequest.SENSOR_SENSITIVITY, _ui.value.sensitivityIso)
                    set(
                        CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        (_ui.value.evCompensation * 10).toInt()
                    )
                    if (Build.VERSION.SDK_INT >= 29)
                        set(CaptureRequest.CONTROL_ZOOM_RATIO, _ui.value.zoomRatio)
                    // Burst: capture N times rapidly
                    set(
                        CaptureRequest.JPEG_QUALITY,
                        95
                    )
                }
                val request = builder.build()
                repeat(count) {
                    session.capture(request, null, cameraHandler)
                }
            } catch (e: Exception) {
                _ui.update { it.copy(processingState = ProcessingState.Error, lastError = "Capture failed: ${e.message}") }
            }
        }

        // Wait for frames off the camera thread, then hand off to native.
        scope.launch(Dispatchers.IO) {
            val t0 = System.nanoTime()
            // Wait for the burst, but never forever: a stuck sensor must not
            // leave the UI in CapturingBurst.
            val got = latch.await(5, TimeUnit.SECONDS)
            reader.setOnImageAvailableListener(null, cameraHandler)

            val frames = mutableListOf<BurstFrame>()
        var frameW = 0
        var frameH = 0
            var closeError: Exception? = null
            // Drain whatever arrived (partial burst is fine — align/merge
            // handles as few as one frame). No early return: we must always
            // reach the onResult callback below or the UI hangs.
            while (true) {
                val img = frameQueue.poll() ?: break
                try {
                    if (frameW == 0) { frameW = img.width; frameH = img.height }
                    frames.add(toBurstFrame(img))
                } catch (e: Exception) {
                    closeError = e
                    try { img.close() } catch (_: Exception) {}
                }
            }
            if (!got) Log.w(TAG, "burst timed out after 5s — using ${frames.size} frames")

            // --- Phase 2: submit + align/merge on the IO dispatcher ------
            _ui.update { it.copy(processingState = ProcessingState.AligningAndMerging) }

            val result = processBurst(frames, frameW, frameH)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            Log.d(TAG, "captureBurst: frames=${frames.size} ok=${result != null} " +
                    "elapsed=${elapsedMs}ms")

            _ui.update {
                it.copy(
                    processingState = if (result != null) ProcessingState.Done else ProcessingState.Error,
                    lastError = if (result != null) null
                              else closeError?.message
                                   ?: if (frames.isEmpty()) "No frames captured"
                                      else _ui.value.lastError ?: "Processing failed",
                    processingProgress = if (result != null) 100 else 0
                )
            }
            onResult(result ?: CaptureResult(
                framesUsed = frames.size,
                cameraId = _ui.value.selectedCameraId,
                zoomRatio = _ui.value.zoomRatio,
                focusDistance = _ui.value.focusDistance,
                exposureTimeNs = _ui.value.exposureTimeNs,
                sensitivityIso = _ui.value.sensitivityIso,
                evCompensation = _ui.value.evCompensation
            ))
        }
    }

    /**
     * Exports the merged image of a job to a temp JPEG in the app cache dir.
     * The job's merged cv::Mat is converted to an ARGB_8888 Bitmap via JNI,
     * written to disk, and the Bitmap is recycled immediately so the review
     * screen only holds a path — never a native buffer or a large Bitmap.
     */
    private suspend fun exportMergedBitmap(jobId: Int, tag: String): String? {
        val ctx = appContext ?: return null
        return withContext(Dispatchers.IO) {
            val bmp = NativeBridge.retrieveMergedBitmap(jobId) ?: return@withContext null
            val path: String? = try {
                // Distinct names per stage — the "before" file must survive the
                // SR overwrite or the comparison shows the same image twice.
                val file = java.io.File(ctx.cacheDir, "magiccam_${tag}_${jobId}.jpg")
                java.io.FileOutputStream(file).use { out ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
                }
                file.absolutePath
            } catch (e: Exception) {
                Log.e(TAG, "exportMergedBitmap write failed: ${e.message}")
                null
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            path
        }
    }

    // ---- Phase 3: super-resolution ----------------------------------------
    /**
     * Initialises the NCNN super-resolution engine. The `.param` and `.bin`
     * model files are copied from app assets into the cache dir on first
     * call (idempotent). Runs on the IO dispatcher; safe to call multiple
     * times — subsequent calls are no-ops once initialised.
     */
    private suspend fun ensureSuperResInitialized(): Boolean {
        val ctx = appContext ?: return false
        return withContext(Dispatchers.IO) {
            if (srInitialized) return@withContext true
            if (!NativeBridge.isLoaded()) {
                Log.w(TAG, "Native not loaded — cannot init SR")
                return@withContext false
            }
            val t0 = System.nanoTime()
            val cacheDir = java.io.File(ctx.cacheDir, "magiccam_sr")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val paramName = "model.param"
            val binName = "model.bin"
            val paramFile = java.io.File(cacheDir, paramName)
            val binFile = java.io.File(cacheDir, binName)

            val ok = try {
                copyAssetToFile("magiccam_sr/$paramName", paramFile)
                copyAssetToFile("magiccam_sr/$binName", binFile)
                NativeBridge.initSuperRes(
                    modelDir = cacheDir.absolutePath,
                    paramName = paramName,
                    binName = binName,
                    scale = 2,
                    tileSize = 256,
                    overlap = 32,
                    numThreads = 4,
                    useGpu = true,
                    claheClip = 2.0f,
                    claheGrid = 8,
                    sharpenAmount = 0.35f
                )
            } catch (e: Exception) {
                Log.e(TAG, "SR init exception: ${e.message}")
                false
            }
            srInitialized = ok
            Log.d(TAG, "ensureSuperResInitialized: ok=$ok " +
                    "elapsed=${(System.nanoTime() - t0) / 1_000_000L}ms")
            ok
        }
    }

    private fun copyAssetToFile(assetPath: String, dest: java.io.File) {
        val ctx = appContext ?: throw IllegalStateException("no app context")
        ctx.assets.open(assetPath).use { input ->
            java.io.FileOutputStream(dest).use { out ->
                input.copyTo(out)
            }
        }
    }

    /**
     * Runs the Phase 3 super-resolution step on a stored job.
     * Returns the enhanced Bitmap on success, or null on any failure
     * (no model, inference error, empty result). The caller is responsible
     * for recycling the returned Bitmap.
     */
    private suspend fun runSuperResolution(jobId: Int): SuperResResult? {
        if (!NativeBridge.isLoaded()) return null
        val t0 = System.nanoTime()
        val sr = NativeBridge.runSuperResolution(jobId)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        if (sr == null || !sr.ok) {
            Log.w(TAG, "runSuperResolution failed: ok=${sr?.ok} " +
                    "backend=${sr?.backend} elapsed=${elapsedMs}ms")
            return null
        }
        Log.d(TAG, "runSuperResolution: backend=${sr.backend} " +
                "tiles=${sr.tilesProcessed} native=${"%.1f".format(sr.totalMs)}ms " +
                "kotlin=${elapsedMs}ms")
        return sr
    }

    /**
     * Phase 3 orchestration: after align+merge produces a job, optionally
     * run super-resolution and export the final result.
     *
     * Safe fallback: if AI is disabled, the model is unavailable, or SR
     * fails, the merged image is still exported and returned.
     */
    private suspend fun processBurst(
        frames: List<BurstFrame>, width: Int, height: Int
    ): CaptureResult? {
        if (frames.isEmpty()) return null
        if (!NativeBridge.isLoaded()) {
            Log.w(TAG, "Native library not loaded — skipping align/merge")
            return null
        }

        val jobId = NativeBridge.submitBurst(
            if (width > 0) width else _ui.value.previewSize.width,
            if (height > 0) height else _ui.value.previewSize.height,
            frames
        )
        if (jobId < 0) {
            Log.e(TAG, "submitBurst failed")
            return null
        }

        try {
            val am = NativeBridge.alignAndMerge(jobId)
                ?: run {
                    Log.e(TAG, "alignAndMerge failed for jobId=$jobId")
                    return null
                }

            val mergedPath = if (am.fallback != 2) exportMergedBitmap(jobId, "merged") else null

            // --- Phase 3: super-resolution --------------------------------
            var enhancedPath: String? = null
            var srMs = 0.0
            var srBackend = ""
            var srTiles = 0
            if (_ui.value.aiEnhanceEnabled) {
                _ui.update { it.copy(processingState = ProcessingState.EnhancingAI) }
                val sr = if (ensureSuperResInitialized()) {
                    runSuperResolution(jobId)
                } else {
                    Log.w(TAG, "SR model unavailable — falling back to merged image")
                    null
                }
                if (sr != null) {
                    srMs = sr.totalMs
                    srBackend = sr.backend
                    srTiles = sr.tilesProcessed
                    enhancedPath = exportMergedBitmap(jobId, "enhanced")
                    if (enhancedPath != null) {
                        Log.i(TAG, "SR complete: backend=${sr.backend} " +
                                "tiles=${sr.tilesProcessed} totalMs=${"%.1f".format(srMs)}")
                    } else {
                        Log.w(TAG, "SR succeeded but export failed — using merged")
                    }
                } else {
                    Log.w(TAG, "SR failed or unavailable — falling back to merged image")
                }
            } else {
                Log.d(TAG, "AI Enhance disabled — skipping super-resolution")
            }

            val state = when (am.fallback) {
                0 -> "merged"
                1 -> "single-best"
                2 -> "empty"
                else -> "unknown"
            }
            Log.d(TAG, "alignAndMerge: framesUsed=${am.framesUsed} " +
                    "fallback=$state totalMs=${"%.1f".format(am.totalMs)}")

            return CaptureResult(
                sourcePath = mergedPath ?: "",
                enhancedPath = enhancedPath ?: "",
                processingMs = (am.totalMs + srMs).toLong(),
                mergeMs = am.totalMs.toLong(),
                srMs = srMs.toLong(),
                srBackend = srBackend,
                srTiles = srTiles,
                framesUsed = am.framesUsed,
                cameraId = _ui.value.selectedCameraId,
                zoomRatio = _ui.value.zoomRatio,
                focusDistance = _ui.value.focusDistance,
                exposureTimeNs = _ui.value.exposureTimeNs,
                sensitivityIso = _ui.value.sensitivityIso,
                evCompensation = _ui.value.evCompensation
            )
        } finally {
            // Always free the native job — every exit path above lands here.
            NativeBridge.releaseJob(jobId)
        }
    }

    private fun toBurstFrame(image: android.media.Image): BurstFrame {
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        val frame = com.magiccam.native.BurstFrame(
            yBuffer = y.buffer,
            uBuffer = u.buffer,
            vBuffer = v.buffer,
            yStride = y.rowStride,
            uvStride = u.rowStride,
            timestampNs = image.timestamp
        )
        // Image must be closed by caller path; we close after native consumes.
        // Native copies during submitBurst, so close here.
        image.close()
        return frame
    }

    // ---- helpers ----------------------------------------------------------
    private fun getZoomMin(): Float = zoomRangeOf(characteristics)?.lower ?: 1.0f

    private fun getZoomMax(): Float = zoomRangeOf(characteristics)?.upper ?: 1.0f

    /** CONTROL_ZOOM_RATIO_RANGE landed in API 30; below that the ratio is fixed. */
    private fun zoomRangeOf(c: CameraCharacteristics?): android.util.Range<Float>? =
        if (Build.VERSION.SDK_INT >= 30) c?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        else null

    fun close() {
        cameraHandler.post {
            try { session?.close() } catch (_: Exception) {}
            try { cameraDevice?.close() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            session = null
            cameraDevice = null
            imageReader = null
            _ui.update { it.copy(processingState = ProcessingState.Idle) }
        }
    }

    fun release() {
        close()
        // Free the NCNN network (weights + Vulkan resources) so a long
        // session does not keep the GPU warm while idle.
        NativeBridge.shutdownSuperRes()
        srInitialized = false
        if (cameraStarted) cameraThread.quitSafely()
        scopeJob.cancel()
    }
}