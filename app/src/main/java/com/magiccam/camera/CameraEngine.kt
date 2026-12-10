package com.magiccam.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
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

private const val FLASH_OFF = 0
private const val FLASH_AUTO = 1
private const val FLASH_ON = 2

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
    private var previewTexture: SurfaceTexture? = null
    private var previewViewWidth = 0
    private var previewViewHeight = 0
    @Volatile private var previewDisplayRotation = android.view.Surface.ROTATION_0
    private var openingCameraId: String? = null

    private var characteristics: CameraCharacteristics? = null
    @Volatile private var flashMode = FLASH_OFF
    @Volatile private var nightModeEnabled = false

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
                    val maxZoom = zoomMaxOf(c)
                    CameraDescriptor(
                        id = id,
                        lensFacing = facing,
                        logicalGroupIds = emptyList(),
                        hasPhysicalLens = false,
                        zoomRatioMax = maxZoom
                    )
                }
                // cameraIdList() is sorted with the rear logical camera
                // first on every device we target; open it as soon as it is
                // known so the viewfinder is live without an extra tap.
                val default = list.firstOrNull { it.id == _ui.value.selectedCameraId }
                    ?: list.firstOrNull {
                        it.lensFacing == CameraCharacteristics.LENS_FACING_BACK
                    }
                    ?: list.firstOrNull()
                _ui.update { it.copy(availableCameras = list) }
                if (default != null && cameraDevice == null && openingCameraId == null) {
                    openCameraOnCameraThread(default.id)
                }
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
    fun attachSurface(
        surface: Surface,
        texture: SurfaceTexture? = null,
        viewWidth: Int = 0,
        viewHeight: Int = 0,
        displayRotation: Int = android.view.Surface.ROTATION_0
    ) {
        cameraHandler.post {
            if (viewWidth > 0) previewViewWidth = viewWidth
            if (viewHeight > 0) previewViewHeight = viewHeight
            previewDisplayRotation = displayRotation
            if (previewSurface === surface) return@post
            val oldSurface = previewSurface
            try { session?.close() } catch (_: Exception) {}
            session = null
            previewSurface = surface
            previewTexture = texture
            try { oldSurface?.release() } catch (_: Exception) {}
            createSession()
        }
    }

    /** Updates display geometry used for preview framing and saved-photo orientation. */
    fun updatePreviewViewport(width: Int, height: Int, displayRotation: Int) {
        if (width <= 0 || height <= 0) return
        cameraHandler.post {
            previewViewWidth = width
            previewViewHeight = height
            previewDisplayRotation = displayRotation
        }
    }

    /**
     * Drops the preview surface; the session is rebuilt on the next attach.
     * Surface and session ownership stay on the camera thread.
     */
    fun detachSurface() {
        cameraHandler.post {
            val old = previewSurface ?: return@post
            previewSurface = null
            previewTexture = null
            try { session?.close() } catch (_: Exception) {}
            session = null
            try { old.release() } catch (_: Exception) {}
        }
    }

    open fun openCamera(cameraId: String) {
        cameraHandler.post { openCameraOnCameraThread(cameraId) }
    }

    /** Switches to the next discovered lens, closing camera-owned resources first. */
    open fun switchCamera() {
        cameraHandler.post {
            val currentState = _ui.value
            if (currentState.processingState == ProcessingState.CapturingBurst ||
                currentState.processingState == ProcessingState.AligningAndMerging ||
                currentState.processingState == ProcessingState.EnhancingAI) {
                return@post
            }
            val cameras = currentState.availableCameras
            if (cameras.size < 2) return@post
            val currentIndex = cameras.indexOfFirst { it.id == currentState.selectedCameraId }
            val nextCamera = cameras[(currentIndex + 1).mod(cameras.size)]
            if (cameraDevice?.id == nextCamera.id || openingCameraId == nextCamera.id) return@post

            val oldSession = session
            val oldDevice = cameraDevice
            session = null
            cameraDevice = null
            openingCameraId = null
            try { oldSession?.close() } catch (_: Exception) {}
            try { oldDevice?.close() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            imageReader = null
            openCameraOnCameraThread(nextCamera.id)
        }
    }

    /** Camera-thread only. Guards concurrent discovery/resume calls. */
    private fun openCameraOnCameraThread(cameraId: String) {
        if (cameraDevice != null || openingCameraId != null) return
        val manager = cameraManager ?: run {
            _ui.update { it.copy(lastError = "CameraManager unavailable") }
            return
        }
        openingCameraId = cameraId
        try {
            characteristics = manager.getCameraCharacteristics(cameraId)
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (openingCameraId != cameraId) {
                        device.close()
                        return
                    }
                    openingCameraId = null
                    cameraDevice = device
                    _ui.update {
                        it.copy(
                            selectedCameraId = cameraId,
                            zoomMin = getZoomMin(),
                            zoomMax = getZoomMax(),
                            zoomRatio = 1.0f.coerceIn(getZoomMin(), getZoomMax()),
                            sensorOrientation = characteristics?.get(
                                CameraCharacteristics.SENSOR_ORIENTATION
                            ) ?: 90,
                            lastError = null
                        )
                    }
                    createSession()
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    if (openingCameraId == cameraId) openingCameraId = null
                    _ui.update { it.copy(lastError = "Camera disconnected") }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    if (openingCameraId == cameraId) openingCameraId = null
                    _ui.update { it.copy(lastError = "Camera error: $error") }
                }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                manager.openCamera(cameraId, HandlerExecutor(cameraHandler), callback)
            } else {
                @Suppress("DEPRECATION")
                manager.openCamera(cameraId, callback, cameraHandler)
            }
        } catch (error: SecurityException) {
            openingCameraId = null
            _ui.update { it.copy(lastError = "Camera permission denied: ${error.message}") }
        } catch (error: Exception) {
            openingCameraId = null
            _ui.update { it.copy(lastError = "Open camera failed: ${error.message}") }
        }
    }

    /** Pick a supported SurfaceTexture stream that matches the visible viewfinder. */
    private fun choosePreviewSize(): android.util.Size {
        val supported = characteristics
            ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)
            ?.filter { it.width > 0 && it.height > 0 }
            .orEmpty()
        if (supported.isEmpty()) return chooseCaptureSize()

        val viewWidth = previewViewWidth.takeIf { it > 0 } ?: 1080
        val viewHeight = previewViewHeight.takeIf { it > 0 } ?: 1920
        val rotated = cameraRelativeRotation() % 180 != 0
        val targetRatio = if (rotated) {
            viewHeight.toDouble() / viewWidth
        } else {
            viewWidth.toDouble() / viewHeight
        }
        val requiredWidth = if (rotated) viewHeight else viewWidth
        val requiredHeight = if (rotated) viewWidth else viewHeight
        val targetPixels = 1920L * 1080L
        val aspectMatched = supported.filter {
            kotlin.math.abs(it.width.toDouble() / it.height - targetRatio) < 0.1
        }
        val candidates = aspectMatched.ifEmpty { supported }
        val largeEnough = candidates.filter {
            it.width >= requiredWidth && it.height >= requiredHeight
        }.ifEmpty { candidates }
        return largeEnough.minWithOrNull(
            compareBy<android.util.Size> {
                kotlin.math.abs(it.width.toDouble() / it.height - targetRatio)
            }.thenBy {
                kotlin.math.abs(it.width.toLong() * it.height - targetPixels)
            }
        ) ?: android.util.Size(1920, 1080)
    }

    /** Choose a YUV stream with the preview aspect and a resolution near 1080p. */
    private fun chooseCaptureSize(targetRatio: Double = 16.0 / 9.0): android.util.Size {
        val supported = characteristics
            ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width > 0 && it.height > 0 && it.width % 2 == 0 && it.height % 2 == 0 }
            .orEmpty()
        val targetPixels = 1920L * 1080L
        return supported.minWithOrNull(
            compareBy<android.util.Size> {
                kotlin.math.abs(it.width.toDouble() / it.height - targetRatio)
            }.thenBy {
                kotlin.math.abs(it.width.toLong() * it.height - targetPixels)
            }
        ) ?: android.util.Size(1920, 1080)
    }

    /** Camera-thread only. */
    private fun createSession() {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        if (session != null) return          // already configured for this device
        try {
            val previewSize = choosePreviewSize()
            val captureSize = chooseCaptureSize(
                previewSize.width.toDouble() / previewSize.height
            )
            previewTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
            _ui.update {
                it.copy(previewSize = Size(previewSize.width, previewSize.height))
            }
            // ImageReader for burst YUV_420_888 output. Created once and kept
            // across sessions: only one reader may own the camera's output.
            val reader = imageReader ?: ImageReader.newInstance(
                captureSize.width, captureSize.height,
                ImageFormat.YUV_420_888,
                8   // max frames buffered for burst
            ).also { imageReader = it }
            val targets = listOf<Surface>(surface, reader.surface)

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    this@CameraEngine.session = session
                    setRepeatingPreview()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    _ui.update { it.copy(lastError = "Session configure failed") }
                }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    targets.map { OutputConfiguration(it) },
                    HandlerExecutor(cameraHandler),
                    callback
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(targets, callback, cameraHandler)
            }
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
            previewSurface?.let { builder.addTarget(it) }
            applyCameraRequestControls(builder, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Preview request failed: ${e.message}") }
        }
    }

    /** Applies the same camera settings to preview and still requests. */
    private fun applyCameraRequestControls(
        builder: CaptureRequest.Builder,
        isStillCapture: Boolean
    ) {
        val ui = _ui.value
        val manualExposure = ui.exposureTimeNs > 0 || ui.sensitivityIso > 100
        val availableAeModes = characteristics?.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES
        )
        val availableAfModes = characteristics?.get(
            CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
        )
        val flashAvailable = characteristics?.get(
            CameraCharacteristics.FLASH_INFO_AVAILABLE
        ) == true
        val availableControlModes = characteristics?.get(
            CameraCharacteristics.CONTROL_AVAILABLE_MODES
        )
        val availableSceneModes = characteristics?.get(
            CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES
        )
        val useNightScene = nightModeEnabled && !manualExposure && flashMode == FLASH_OFF &&
            availableAeModes?.contains(CaptureRequest.CONTROL_AE_MODE_ON) == true &&
            availableControlModes?.contains(CaptureRequest.CONTROL_MODE_USE_SCENE_MODE) == true &&
            availableSceneModes?.contains(CaptureRequest.CONTROL_SCENE_MODE_NIGHT) == true

        builder.set(
            CaptureRequest.CONTROL_MODE,
            if (useNightScene) CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
            else CaptureRequest.CONTROL_MODE_AUTO
        )
        if (useNightScene) {
            builder.set(
                CaptureRequest.CONTROL_SCENE_MODE,
                CaptureRequest.CONTROL_SCENE_MODE_NIGHT
            )
        }

        val desiredAeMode = when {
            manualExposure -> CaptureRequest.CONTROL_AE_MODE_OFF
            flashMode == FLASH_AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            flashMode == FLASH_ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
            else -> CaptureRequest.CONTROL_AE_MODE_ON
        }
        val aeMode = when {
            availableAeModes == null -> desiredAeMode
            desiredAeMode in availableAeModes -> desiredAeMode
            CaptureRequest.CONTROL_AE_MODE_ON in availableAeModes -> CaptureRequest.CONTROL_AE_MODE_ON
            else -> availableAeModes.firstOrNull() ?: CaptureRequest.CONTROL_AE_MODE_ON
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
        val afMode = when {
            ui.focusMode != FocusMode.Auto -> CaptureRequest.CONTROL_AF_MODE_OFF
            availableAfModes == null -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAfModes ->
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in availableAfModes ->
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            CaptureRequest.CONTROL_AF_MODE_AUTO in availableAfModes ->
                CaptureRequest.CONTROL_AF_MODE_AUTO
            else -> availableAfModes.firstOrNull() ?: CaptureRequest.CONTROL_AF_MODE_OFF
        }
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        if (ui.focusMode == FocusMode.Manual) {
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, ui.focusDistance)
        }

        if (manualExposure) {
            if (ui.exposureTimeNs > 0) {
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ui.exposureTimeNs)
            }
            if (ui.sensitivityIso > 100) {
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, ui.sensitivityIso)
            }
        } else {
            // If the camera lacks a dedicated Night scene, nudge auto exposure
            // brighter by one compensation step while retaining the user's EV.
            val nightBias = if (nightModeEnabled && !useNightScene) 0.1f else 0f
            val requestedCompensation = ((ui.evCompensation + nightBias) * 10).toInt()
            val compensationRange = characteristics?.get(
                CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE
            )
            val compensation = compensationRange?.let {
                requestedCompensation.coerceIn(it.lower, it.upper)
            } ?: requestedCompensation
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        }

        // Most devices expose flash through AE modes. Use torch/single-flash as
        // a fallback for devices that have a flash unit but no always-flash AE.
        if (flashMode == FLASH_ON && flashAvailable &&
            (manualExposure || aeMode != CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (isStillCapture && manualExposure) CaptureRequest.FLASH_MODE_SINGLE
                else CaptureRequest.FLASH_MODE_TORCH
            )
        }
        applyZoom(builder, ui.zoomRatio)
    }

    // ---- HUD controls -----------------------------------------------------
    open fun setZoom(ratio: Float) {
        val clamped = ratio.coerceIn(getZoomMin(), getZoomMax())
        _ui.update { it.copy(zoomRatio = clamped) }
        applyZoomToSession()
    }

    private fun applyZoomToSession() {
        val session = session ?: return
        val device = cameraDevice ?: return
        try {
            val builder = device.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            previewSurface?.let { builder.addTarget(it) }
            applyCameraRequestControls(builder, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Zoom/param apply failed: ${e.message}") }
        }
    }

    open fun setFocusMode(mode: FocusMode) {
        _ui.update { it.copy(focusMode = mode) }
        applyZoomToSession()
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
            previewSurface?.let { builder.addTarget(it) }
            applyCameraRequestControls(builder, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            _ui.update { it.copy(lastError = "Manual focus failed: ${e.message}") }
        }
    }

    open fun setFlashMode(mode: Int) {
        flashMode = mode.coerceIn(FLASH_OFF, FLASH_ON)
        cameraHandler.post { applyZoomToSession() }
    }

    open fun setNightMode(enabled: Boolean) {
        nightModeEnabled = enabled
        cameraHandler.post { applyZoomToSession() }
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
        applyZoomToSession()
    }

    open fun setBurstCount(count: Int) {
        _ui.update { it.copy(burstCount = count.coerceIn(1, 8)) }
    }

    open fun setAiEnhance(enabled: Boolean) {
        _ui.update { it.copy(aiEnhanceEnabled = enabled) }
    }

    // ---- burst capture ----------------------------------------------------
    open fun captureBurst(onResult: (CaptureResult) -> Unit) {
        fun errorResult(message: String) {
            _ui.update { it.copy(processingState = ProcessingState.Error, lastError = message) }
            onResult(
                CaptureResult(
                    cameraId = _ui.value.selectedCameraId,
                    zoomRatio = _ui.value.zoomRatio,
                    focusDistance = _ui.value.focusDistance,
                    exposureTimeNs = _ui.value.exposureTimeNs,
                    sensitivityIso = _ui.value.sensitivityIso,
                    evCompensation = _ui.value.evCompensation
                )
            )
        }

        val captureSession = session ?: run {
            errorResult("Session not ready")
            return
        }
        val device = cameraDevice ?: run {
            errorResult("Camera not ready")
            return
        }
        val reader = imageReader ?: run {
            errorResult("ImageReader not ready")
            return
        }
        val count = _ui.value.burstCount
        val photoRotationDegrees = cameraRelativeRotation()
        _ui.update { it.copy(processingState = ProcessingState.CapturingBurst) }

        val latch = CountDownLatch(count)
        val frameQueue = java.util.ArrayDeque<android.media.Image>()
        val imageLock = Any()
        var acceptingImages = true
        val onImageAvailable = ImageReader.OnImageAvailableListener { source ->
            // Each ImageReader buffer must be acquired and closed. Keep the
            // images alive until submitBurst() has copied their plane bytes.
            val image = runCatching { source.acquireNextImage() }.getOrNull()
            if (image != null) {
                synchronized(imageLock) {
                    if (acceptingImages) {
                        frameQueue.addLast(image)
                        latch.countDown()
                    } else {
                        image.close()
                    }
                }
            }
        }
        reader.setOnImageAvailableListener(onImageAvailable, cameraHandler)

        cameraHandler.post {
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                builder.addTarget(reader.surface)
                applyCameraRequestControls(builder, isStillCapture = true)
                val request = builder.build()
                repeat(count) { captureSession.capture(request, null, cameraHandler) }
            } catch (error: Exception) {
                _ui.update {
                    it.copy(
                        processingState = ProcessingState.Error,
                        lastError = "Capture failed: ${error.message}"
                    )
                }
                repeat(count) { latch.countDown() }
            }
        }

        // Wait for frames off the camera thread, then submit them to native.
        scope.launch(Dispatchers.IO) {
            val startNs = System.nanoTime()
            val images = mutableListOf<android.media.Image>()
            var imagesReleased = false
            var callbackSent = false
            var closeError: Exception? = null
            val closeImages = {
                if (!imagesReleased) {
                    imagesReleased = true
                    images.forEach { image -> runCatching { image.close() } }
                }
            }

            try {
                // A stuck sensor must not leave the capture UI busy forever.
                val gotBurst = latch.await(5, TimeUnit.SECONDS)
                synchronized(imageLock) { acceptingImages = false }
                reader.setOnImageAvailableListener(null, cameraHandler)

                var frameWidth = 0
                var frameHeight = 0
                while (true) {
                    val image = synchronized(imageLock) {
                        if (frameQueue.isEmpty()) null else frameQueue.removeFirst()
                    } ?: break
                    if (frameWidth == 0) {
                        frameWidth = image.width
                        frameHeight = image.height
                    }
                    images.add(image)
                }
                if (!gotBurst) {
                    Log.w(TAG, "burst timed out after 5s — using ${images.size} frames")
                }

                _ui.update { it.copy(processingState = ProcessingState.AligningAndMerging) }
                val result = try {
                    processBurst(
                        images,
                        frameWidth,
                        frameHeight,
                        photoRotationDegrees,
                        closeImages
                    )
                } catch (error: Exception) {
                    closeError = error
                    Log.e(TAG, "Burst processing failed: ${error.message}", error)
                    null
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                Log.d(TAG, "captureBurst: frames=${images.size} ok=${result != null} " +
                    "elapsed=${elapsedMs}ms")

                _ui.update {
                    it.copy(
                        processingState = if (result != null) ProcessingState.Done
                        else ProcessingState.Error,
                        lastError = if (result != null) null
                        else closeError?.message
                            ?: if (images.isEmpty()) "No frames captured"
                            else _ui.value.lastError ?: "Processing failed",
                        processingProgress = if (result != null) 100 else 0
                    )
                }
                onResult(result ?: CaptureResult(
                    framesUsed = images.size,
                    cameraId = _ui.value.selectedCameraId,
                    zoomRatio = _ui.value.zoomRatio,
                    focusDistance = _ui.value.focusDistance,
                    exposureTimeNs = _ui.value.exposureTimeNs,
                    sensitivityIso = _ui.value.sensitivityIso,
                    evCompensation = _ui.value.evCompensation
                ))
                callbackSent = true
            } catch (error: Exception) {
                closeError = error
                Log.e(TAG, "Burst capture failed: ${error.message}", error)
                _ui.update {
                    it.copy(
                        processingState = ProcessingState.Error,
                        lastError = error.message ?: "Burst capture failed",
                        processingProgress = 0
                    )
                }
                if (!callbackSent) {
                    onResult(CaptureResult(cameraId = _ui.value.selectedCameraId))
                    callbackSent = true
                }
            } finally {
                synchronized(imageLock) {
                    acceptingImages = false
                    while (frameQueue.isNotEmpty()) {
                        runCatching { frameQueue.removeFirst().close() }
                    }
                }
                reader.setOnImageAvailableListener(null, cameraHandler)
                closeImages()
                if (!callbackSent) onResult(CaptureResult(cameraId = _ui.value.selectedCameraId))
            }
        }
    }

    /**
     * Exports the merged image of a job to a temp JPEG in the app cache dir.
     * The job's merged cv::Mat is converted to an ARGB_8888 Bitmap via JNI,
     * written to disk, and the Bitmap is recycled immediately so the review
     * screen only holds a path — never a native buffer or a large Bitmap.
     */
    private suspend fun exportMergedBitmap(
        jobId: Int,
        tag: String,
        rotationDegrees: Int
    ): String? {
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
                if (rotationDegrees % 360 != 0) {
                    runCatching {
                        val orientation = when ((rotationDegrees % 360 + 360) % 360) {
                            90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
                            180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
                            270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
                            else -> android.media.ExifInterface.ORIENTATION_NORMAL
                        }
                        android.media.ExifInterface(file.absolutePath).apply {
                            setAttribute(
                                android.media.ExifInterface.TAG_ORIENTATION,
                                orientation.toString()
                            )
                            saveAttributes()
                        }
                    }.onFailure { error ->
                        Log.w(TAG, "Could not store photo orientation: ${error.message}")
                    }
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
            val paramName = "realesr-general-x4v3.param"
            val binName = "realesr-general-x4v3.bin"
            val paramFile = java.io.File(cacheDir, paramName)
            val binFile = java.io.File(cacheDir, binName)

            val ok = try {
                copyAssetToFile("magiccam_sr/$paramName", paramFile)
                copyAssetToFile("magiccam_sr/$binName", binFile)
                NativeBridge.initSuperRes(
                    modelDir = cacheDir.absolutePath,
                    paramName = paramName,
                    binName = binName,
                    scale = 4,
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

    /** Runs tiled super-resolution on a stored job; null means use the merge fallback. */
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
        images: List<android.media.Image>,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        releaseImages: () -> Unit
    ): CaptureResult? {
        try {
            if (images.isEmpty()) return null
            if (!NativeBridge.isLoaded()) {
                Log.w(TAG, "Native library not loaded — skipping align/merge")
                return null
            }

            // Image.Plane buffers are valid only while their parent Image is
            // open. NativeBridge copies them synchronously; release the camera
            // buffers immediately after that call instead of after inference.
            val frames = images.map(::toBurstFrame)
            val jobId = try {
                NativeBridge.submitBurst(
                    if (width > 0) width else _ui.value.previewSize.width,
                    if (height > 0) height else _ui.value.previewSize.height,
                    frames
                )
            } finally {
                releaseImages()
            }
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
                if (am.fallback == 2) {
                    Log.e(TAG, "alignAndMerge returned an empty result for jobId=$jobId")
                    return null
                }

                val mergedPath = exportMergedBitmap(jobId, "merged", rotationDegrees)
                if (mergedPath == null) {
                    Log.e(TAG, "Could not export merged image for jobId=$jobId")
                    return null
                }

                // --- Phase 3: optional tiled super-resolution ---------------
                var enhancedPath: String? = null
                var srMs = 0.0
                var srBackend = ""
                var srTiles = 0
                if (_ui.value.aiEnhanceEnabled) {
                    _ui.update { it.copy(processingState = ProcessingState.EnhancingAI) }
                    val sr = if (ensureSuperResInitialized()) {
                        runSuperResolution(jobId)
                    } else {
                        Log.w(TAG, "SR model unavailable — using the merged image")
                        null
                    }
                    if (sr != null) {
                        srMs = sr.totalMs
                        srBackend = sr.backend
                        srTiles = sr.tilesProcessed
                        enhancedPath = exportMergedBitmap(jobId, "enhanced", rotationDegrees)
                        if (enhancedPath != null) {
                            Log.i(TAG, "SR complete: backend=${sr.backend} " +
                                "tiles=${sr.tilesProcessed} totalMs=${"%.1f".format(srMs)}")
                        } else {
                            Log.w(TAG, "SR export failed — retaining the merged image")
                        }
                    } else {
                        Log.w(TAG, "SR failed or unavailable — using the merged image")
                    }
                } else {
                    Log.d(TAG, "AI Enhance disabled — skipping super-resolution")
                }

                val fallback = when (am.fallback) {
                    0 -> "merged"
                    1 -> "single-best"
                    else -> "unknown"
                }
                Log.d(TAG, "alignAndMerge: framesUsed=${am.framesUsed} " +
                    "fallback=$fallback totalMs=${"%.1f".format(am.totalMs)}")

                return CaptureResult(
                    sourcePath = mergedPath,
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
                NativeBridge.releaseJob(jobId)
            }
        } finally {
            // Also covers empty input, failed native loading and exceptions
            // before the JNI copy has been started.
            releaseImages()
        }
    }

    private fun toBurstFrame(image: android.media.Image): BurstFrame {
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        return BurstFrame(
            yBuffer = y.buffer,
            uBuffer = u.buffer,
            vBuffer = v.buffer,
            yStride = y.rowStride,
            yPixelStride = y.pixelStride,
            uStride = u.rowStride,
            uPixelStride = u.pixelStride,
            vStride = v.rowStride,
            vPixelStride = v.pixelStride,
            timestampNs = image.timestamp
        )
    }

    // ---- helpers ----------------------------------------------------------
    private fun getZoomMin(): Float = zoomRangeOf(characteristics)?.lower ?: 1.0f

    private fun getZoomMax(): Float = zoomMaxOf(characteristics)

    private fun zoomMaxOf(c: CameraCharacteristics?): Float =
        zoomRangeOf(c)?.upper
            ?: c?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.coerceAtLeast(1f)
            ?: 1.0f

    /** CONTROL_ZOOM_RATIO_RANGE landed in API 30. */
    private fun zoomRangeOf(c: CameraCharacteristics?): android.util.Range<Float>? =
        if (Build.VERSION.SDK_INT >= 30) c?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        else null

    private fun applyZoom(builder: CaptureRequest.Builder, ratio: Float) {
        if (Build.VERSION.SDK_INT >= 30 && zoomRangeOf(characteristics) != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
            return
        }
        val activeArray = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: return
        val safeRatio = ratio.coerceAtLeast(1f)
        val cropWidth = (activeArray.width() / safeRatio).toInt().coerceAtLeast(1)
        val cropHeight = (activeArray.height() / safeRatio).toInt().coerceAtLeast(1)
        val left = activeArray.left + (activeArray.width() - cropWidth) / 2
        val top = activeArray.top + (activeArray.height() - cropHeight) / 2
        builder.set(
            CaptureRequest.SCALER_CROP_REGION,
            android.graphics.Rect(left, top, left + cropWidth, top + cropHeight)
        )
    }

    private fun cameraRelativeRotation(): Int {
        val sensorOrientation = characteristics?.get(
            CameraCharacteristics.SENSOR_ORIENTATION
        ) ?: 0
        val displayDegrees = when (previewDisplayRotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        val facing = characteristics?.get(CameraCharacteristics.LENS_FACING)
            ?: CameraCharacteristics.LENS_FACING_BACK
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }
    }

    fun close() {
        cameraHandler.post {
            try { session?.close() } catch (_: Exception) {}
            try { cameraDevice?.close() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            session = null
            cameraDevice = null
            openingCameraId = null
            imageReader = null
            _ui.update { it.copy(processingState = ProcessingState.Idle) }
            // Keep potentially blocking NCNN/Vulkan teardown off the UI thread.
            // The next enhancement initializes a fresh engine.
            NativeBridge.shutdownSuperRes()
            srInitialized = false
        }
    }

    fun release() {
        close()
        if (cameraStarted) cameraThread.quitSafely()
        scopeJob.cancel()
    }
}