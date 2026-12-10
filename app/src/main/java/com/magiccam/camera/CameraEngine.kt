package com.magiccam.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.UseCase
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.magiccam.domain.CameraDescriptor
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureMode
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.FocusMode
import com.magiccam.domain.ProcessingState
import com.magiccam.native.BurstFrame
import com.magiccam.native.NativeBridge
import com.magiccam.native.SuperResResult
import com.magiccam.util.exifRotationDegrees
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

private const val TAG = "MagicCam/CameraX"
private const val SR_TAG = "MAGICCAM_SR"
private const val FLASH_OFF = 0
private const val FLASH_AUTO = 1
private const val FLASH_ON = 2
private const val BURST_FRAME_TIMEOUT_MS = 7_000L

/**
 * CameraX camera controller and post-capture native pipeline coordinator.
 * Preview and capture use cases are bound to the Activity lifecycle; all
 * CameraX controls are applied on the main executor.
 */
open class CameraEngine(appContext: Context?) {
    private val context: Context? = appContext?.applicationContext
    private val mainExecutor: Executor? by lazy {
        context?.let { ContextCompat.getMainExecutor(it) }
    }
    private val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ZoomForge-ImageAnalysis")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _ui = MutableStateFlow(CameraUiState())
    val ui: StateFlow<CameraUiState> = _ui.asStateFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var providerRequestStarted = false
    private var previewView: PreviewView? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var foregroundActive = false
    private var boundCamera: Camera? = null
    private var boundPreview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var boundLensFacing = CameraSelector.LENS_FACING_BACK
    private var boundMode: CaptureMode? = null
    private var selectedLensFacing = CameraSelector.LENS_FACING_BACK
    private var targetRotation = Surface.ROTATION_0
    private var physicalOrientationKnown = false
    private var zoomObserver: Observer<ZoomState>? = null
    private var recording: Recording? = null
    private var pendingVideoStart = false
    private var flashMode = FLASH_OFF
    private var nightModeEnabled = false
    @Volatile private var activeBurst: BurstCollector? = null

    /** Publish a permission, provider, or capture error to the viewfinder. */
    fun reportError(message: String) {
        Log.w(TAG, message)
        _ui.update { it.copy(lastError = message) }
    }

    /** CameraX provider discovery is asynchronous and safe to call repeatedly. */
    open fun discoverCameras() {
        ensureProvider()
    }

    /** Called by the Compose AndroidView when its PreviewView is created. */
    fun attachPreviewView(view: PreviewView, owner: LifecycleOwner) {
        if (previewView !== view || lifecycleOwner !== owner) {
            unbindUseCases()
            previewView = view
            lifecycleOwner = owner
        }
        view.scaleType = PreviewView.ScaleType.FILL_CENTER
        if (!physicalOrientationKnown) {
            targetRotation = view.display?.rotation ?: Surface.ROTATION_0
        }
        ensureProvider()
        bindWhenReady()
    }

    fun detachPreviewView(view: PreviewView) {
        if (previewView !== view) return
        stopVideo()
        unbindUseCases()
        previewView = null
        lifecycleOwner = null
    }

    /** Rebind after the Activity returns to the foreground. */
    fun resume() {
        foregroundActive = true
        ensureProvider()
        bindWhenReady()
    }

    /** Use the PreviewView display rotation until the physical sensor reports. */
    fun updateDisplayRotation(rotation: Int) {
        if (!physicalOrientationKnown) applyTargetRotation(rotation)
    }

    /** Converts physical device orientation into CameraX surface rotation. */
    fun updateDeviceOrientation(orientationDegrees: Int) {
        if (orientationDegrees < 0) return
        physicalOrientationKnown = true
        val rotation = when (orientationDegrees) {
            in 45..134 -> Surface.ROTATION_270
            in 135..224 -> Surface.ROTATION_180
            in 225..314 -> Surface.ROTATION_90
            else -> Surface.ROTATION_0
        }
        applyTargetRotation(rotation)
    }

    private fun applyTargetRotation(rotation: Int) {
        if (targetRotation == rotation) return
        targetRotation = rotation
        boundPreview?.targetRotation = rotation
        imageCapture?.targetRotation = rotation
        imageAnalysis?.targetRotation = rotation
        videoCapture?.targetRotation = rotation
    }

    private fun ensureProvider() {
        val ctx = context ?: return
        val executor = mainExecutor ?: return
        val existing = cameraProvider
        if (existing != null) {
            refreshAvailableCameras(existing)
            bindWhenReady()
            return
        }
        if (providerRequestStarted) return
        providerRequestStarted = true
        try {
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                try {
                    cameraProvider = future.get()
                    refreshAvailableCameras(cameraProvider!!)
                    bindWhenReady()
                } catch (error: Exception) {
                    providerRequestStarted = false
                    Log.e(TAG, "CameraX provider initialization failed", error)
                    reportError("Camera service unavailable: ${error.message ?: "unknown error"}")
                }
            }, executor)
        } catch (error: Exception) {
            providerRequestStarted = false
            Log.e(TAG, "Unable to request CameraX provider", error)
            reportError("Camera service unavailable: ${error.message ?: "unknown error"}")
        }
    }

    private fun refreshAvailableCameras(provider: ProcessCameraProvider) {
        try {
            val cameras = buildList {
                if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    add(cameraDescriptor(CameraSelector.LENS_FACING_BACK, "back"))
                }
                if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    add(cameraDescriptor(CameraSelector.LENS_FACING_FRONT, "front"))
                }
            }
            if (cameras.isEmpty()) {
                _ui.update {
                    it.copy(availableCameras = emptyList(), cameraReady = false,
                        lastError = "No usable camera was found")
                }
                Log.e(TAG, "CameraX reports no back or front camera")
                return
            }
            val current = cameras.firstOrNull { it.id == _ui.value.selectedCameraId }
                ?: cameras.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                ?: cameras.first()
            selectedLensFacing = current.lensFacing
            _ui.update {
                it.copy(
                    availableCameras = cameras,
                    selectedCameraId = current.id,
                    lastError = null
                )
            }
        } catch (error: Exception) {
            Log.e(TAG, "Camera discovery failed", error)
            _ui.update {
                it.copy(availableCameras = emptyList(), cameraReady = false,
                    lastError = "Camera discovery failed: ${error.message ?: "unknown error"}")
            }
        }
    }

    private fun cameraDescriptor(lensFacing: Int, id: String) = CameraDescriptor(
        id = id,
        lensFacing = lensFacing
    )

    private fun bindWhenReady() {
        if (!foregroundActive || cameraProvider == null || previewView == null) return
        val owner = lifecycleOwner ?: return
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        bindCamera()
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val view = previewView ?: return
        val owner = lifecycleOwner ?: return
        if (!foregroundActive || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (boundCamera != null && boundLensFacing == selectedLensFacing &&
            boundMode == _ui.value.captureMode
        ) return

        unbindUseCases()
        val selector = selectorFor(selectedLensFacing)
        try {
            if (!provider.hasCamera(selector)) {
                throw IllegalStateException("Requested camera is not available")
            }
            if (!physicalOrientationKnown) {
                targetRotation = view.display?.rotation ?: Surface.ROTATION_0
            }
            val aspectStrategy = when (_ui.value.captureMode) {
                CaptureMode.Photo -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                CaptureMode.Video -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            }
            val selectorResolution = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectStrategy)
                .build()
            val preview = Preview.Builder()
                .setResolutionSelector(selectorResolution)
                .setTargetRotation(targetRotation)
                .build()
                .also { it.setSurfaceProvider(view.surfaceProvider) }

            val useCases = mutableListOf<UseCase>(preview)
            var newImageCapture: ImageCapture? = null
            var newImageAnalysis: ImageAnalysis? = null
            var newVideoCapture: VideoCapture<Recorder>? = null

            if (_ui.value.captureMode == CaptureMode.Photo) {
                val stillCapture = ImageCapture.Builder()
                    .setResolutionSelector(selectorResolution)
                    .setTargetRotation(targetRotation)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setFlashMode(cameraXFlashMode(flashMode))
                    .build()
                newImageCapture = stillCapture
                useCases += stillCapture

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selectorResolution)
                    .setTargetRotation(targetRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                newImageAnalysis = analysis
                useCases += analysis
            } else {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.fromOrderedList(
                            listOf(Quality.FHD, Quality.HD, Quality.SD),
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .setAspectRatio(AspectRatio.RATIO_16_9)
                    .build()
                val videoUseCase = VideoCapture.withOutput(recorder).also {
                    it.targetRotation = targetRotation
                }
                newVideoCapture = videoUseCase
                useCases += videoUseCase
            }

            try {
                val camera = provider.bindToLifecycle(owner, selector, *useCases.toTypedArray())
                completeBinding(camera, preview, newImageCapture, newImageAnalysis, newVideoCapture)
            } catch (primaryError: Exception) {
                if (_ui.value.captureMode != CaptureMode.Photo || newImageAnalysis == null) {
                    throw primaryError
                }
                // Some legacy cameras cannot stream Preview + ImageCapture + Analysis
                // simultaneously. Keep normal photos available and degrade burst
                // processing gracefully on those devices.
                Log.w(TAG, "ImageAnalysis stream combination rejected; retrying without it", primaryError)
                runCatching { provider.unbindAll() }
                newImageAnalysis.clearAnalyzer()
                val camera = provider.bindToLifecycle(
                    owner,
                    selector,
                    preview,
                    newImageCapture ?: throw primaryError
                )
                completeBinding(camera, preview, newImageCapture, null, null)
            }
        } catch (error: SecurityException) {
            Log.e(TAG, "Camera permission denied while binding", error)
            _ui.update { it.copy(cameraReady = false, lastError = "Camera permission denied") }
        } catch (error: Exception) {
            Log.e(TAG, "CameraX bind failed", error)
            _ui.update {
                it.copy(cameraReady = false,
                    lastError = "Camera unavailable: ${error.message ?: "unable to bind use cases"}")
            }
        }
    }

    private fun completeBinding(
        camera: Camera,
        preview: Preview,
        newImageCapture: ImageCapture?,
        newImageAnalysis: ImageAnalysis?,
        newVideoCapture: VideoCapture<Recorder>?
    ) {
        boundCamera = camera
        boundPreview = preview
        imageCapture = newImageCapture
        imageAnalysis = newImageAnalysis
        videoCapture = newVideoCapture
        boundLensFacing = selectedLensFacing
        boundMode = _ui.value.captureMode
        val owner = lifecycleOwner
        if (newImageAnalysis != null) {
            newImageAnalysis.setAnalyzer(analysisExecutor, ::onImageProxy)
        }
        if (owner != null) {
            val observer = Observer<ZoomState> { zoom ->
                if (zoom != null && boundCamera === camera) {
                    _ui.update {
                        it.copy(
                            zoomRatio = zoom.zoomRatio,
                            zoomMin = zoom.minZoomRatio,
                            zoomMax = zoom.maxZoomRatio
                        )
                    }
                }
            }
            zoomObserver = observer
            camera.cameraInfo.zoomState.observe(owner, observer)
        }
        val hasFlash = runCatching { camera.cameraInfo.hasFlashUnit() }.getOrDefault(false)
        _ui.update {
            it.copy(
                selectedCameraId = if (selectedLensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back",
                cameraReady = true,
                hasFlashUnit = hasFlash,
                zoomRatio = camera.cameraInfo.zoomState.value?.zoomRatio ?: 1.0f,
                zoomMin = camera.cameraInfo.zoomState.value?.minZoomRatio ?: 1.0f,
                zoomMax = camera.cameraInfo.zoomState.value?.maxZoomRatio ?: 1.0f,
                lastError = null
            )
        }
        applyCameraSettings()
        applyFlashMode()
        applyExposureCompensation()
        Log.i(TAG, "Bound ${_ui.value.captureMode} use cases to ${_ui.value.selectedCameraId} camera")
        if (pendingVideoStart && _ui.value.captureMode == CaptureMode.Video) {
            pendingVideoStart = false
            startVideo()
        }
    }

    private fun selectorFor(lensFacing: Int): CameraSelector = CameraSelector.Builder()
        .requireLensFacing(lensFacing)
        .build()

    private fun unbindUseCases() {
        imageAnalysis?.clearAnalyzer()
        val oldCamera = boundCamera
        zoomObserver?.let { observer ->
            runCatching { oldCamera?.cameraInfo?.zoomState?.removeObserver(observer) }
        }
        zoomObserver = null
        if (oldCamera != null && runCatching { oldCamera.cameraInfo.hasFlashUnit() }.getOrDefault(false)) {
            runCatching { oldCamera.cameraControl.enableTorch(false) }
        }
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
        boundPreview = null
        imageCapture = null
        imageAnalysis = null
        videoCapture = null
        boundMode = null
        _ui.update { it.copy(cameraReady = false, hasFlashUnit = false) }
    }

    open fun openCamera(cameraId: String) {
        if (_ui.value.isRecording || recording != null || isProcessing()) return
        val facing = when (cameraId) {
            "front" -> CameraSelector.LENS_FACING_FRONT
            "back" -> CameraSelector.LENS_FACING_BACK
            else -> return
        }
        if (_ui.value.availableCameras.none { it.lensFacing == facing }) {
            reportError("Requested camera is not available")
            return
        }
        selectedLensFacing = facing
        _ui.update { it.copy(selectedCameraId = cameraId) }
        bindCamera()
    }

    open fun switchCamera() {
        if (_ui.value.isRecording || recording != null || isProcessing()) return
        val available = _ui.value.availableCameras
        if (available.size < 2) return
        val next = available.firstOrNull { it.lensFacing != selectedLensFacing } ?: return
        selectedLensFacing = next.lensFacing
        _ui.update { it.copy(selectedCameraId = next.id) }
        bindCamera()
    }

    fun setCaptureMode(mode: CaptureMode) {
        if (_ui.value.isRecording || recording != null || isProcessing() || _ui.value.captureMode == mode) return
        if (mode != CaptureMode.Video) pendingVideoStart = false
        _ui.update { it.copy(captureMode = mode, processingState = ProcessingState.Idle, lastError = null) }
        bindCamera()
    }

    open fun setZoom(ratio: Float) {
        val camera = boundCamera ?: return
        val zoom = camera.cameraInfo.zoomState.value ?: return
        val target = ratio.coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio)
        runCatching { camera.cameraControl.setZoomRatio(target) }
            .onFailure { error ->
                Log.e(TAG, "Zoom request rejected", error)
                reportError("Could not change zoom: ${error.message ?: "unsupported ratio"}")
            }
    }

    fun zoomBy(scaleFactor: Float) {
        if (!scaleFactor.isFinite() || scaleFactor <= 0f) return
        setZoom(_ui.value.zoomRatio * scaleFactor)
    }

    open fun setFlashMode(mode: Int) {
        flashMode = mode.coerceIn(FLASH_OFF, FLASH_ON)
        runOnMain {
            applyFlashMode()
        }
    }

    private fun applyFlashMode() {
        val camera = boundCamera ?: return
        val available = runCatching { camera.cameraInfo.hasFlashUnit() }.getOrDefault(false)
        if (!available) return
        if (_ui.value.captureMode == CaptureMode.Photo) {
            imageCapture?.flashMode = cameraXFlashMode(flashMode)
            runCatching { camera.cameraControl.enableTorch(false) }
        } else {
            runCatching { camera.cameraControl.enableTorch(flashMode == FLASH_ON) }
                .onFailure { error -> Log.w(TAG, "Could not change video torch", error) }
        }
    }

    private fun cameraXFlashMode(mode: Int): Int = when (mode) {
        FLASH_AUTO -> ImageCapture.FLASH_MODE_AUTO
        FLASH_ON -> ImageCapture.FLASH_MODE_ON
        else -> ImageCapture.FLASH_MODE_OFF
    }

    open fun setNightMode(enabled: Boolean) {
        nightModeEnabled = enabled
        applyExposureCompensation()
    }

    open fun setFocusMode(mode: FocusMode) {
        _ui.update { it.copy(focusMode = mode) }
        applyCameraSettings()
    }

    open fun setManualFocus(distance: Float) {
        _ui.update { it.copy(focusDistance = distance.coerceIn(0f, 10f)) }
        applyCameraSettings()
    }

    open fun setExposure(timeNs: Long, iso: Int, ev: Float) {
        _ui.update {
            it.copy(
                exposureTimeNs = timeNs.coerceAtLeast(0L),
                sensitivityIso = iso.coerceAtLeast(100),
                evCompensation = ev,
                shutterText = if (timeNs <= 0) "Auto" else "%.3f".format(timeNs / 1e9),
                isoText = if (iso <= 100) "Auto" else iso.toString(),
                evText = if (ev == 0f) "0.0" else "%+.1f".format(ev)
            )
        }
        applyCameraSettings()
        applyExposureCompensation()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    @Suppress("DEPRECATION")
    private fun applyCameraSettings() {
        val camera = boundCamera ?: return
        val camera2Control = runCatching { Camera2CameraControl.from(camera.cameraControl) }
            .getOrElse {
                Log.w(TAG, "Camera2 interop control is unavailable", it)
                return
            }
        val state = _ui.value
        val manualExposure = state.exposureTimeNs > 0L || state.sensitivityIso > 100
        val options = CaptureRequestOptions.Builder()
        if (state.focusMode != FocusMode.Auto) {
            options.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
            if (state.focusMode == FocusMode.Manual) {
                options.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, state.focusDistance)
            }
        }
        if (manualExposure) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            if (state.exposureTimeNs > 0L) {
                options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, state.exposureTimeNs)
            }
            if (state.sensitivityIso > 100) {
                options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, state.sensitivityIso)
            }
        }
        val hasInteropOptions = state.focusMode != FocusMode.Auto || manualExposure
        val executor = mainExecutor ?: return
        try {
            val clear = camera2Control.clearCaptureRequestOptions()
            clear.addListener({
                if (!hasInteropOptions || boundCamera !== camera) return@addListener
                runCatching {
                    camera2Control.setCaptureRequestOptions(options.build())
                }.onFailure { error ->
                    Log.w(TAG, "Camera2 advanced controls were rejected", error)
                }
            }, executor)
        } catch (error: Exception) {
            Log.w(TAG, "Could not apply Camera2 advanced controls", error)
        }
    }

    private fun applyExposureCompensation() {
        val camera = boundCamera ?: return
        val step = runCatching {
            camera.cameraInfo.exposureState.exposureCompensationStep.toFloat()
        }.getOrDefault(0f)
        if (step <= 0f) return
        val requestedEv = _ui.value.evCompensation + if (nightModeEnabled) 0.7f else 0f
        val range = camera.cameraInfo.exposureState.exposureCompensationRange
        val index = (requestedEv / step).roundToInt().coerceIn(range.lower, range.upper)
        runCatching { camera.cameraControl.setExposureCompensationIndex(index) }
            .onFailure { error -> Log.w(TAG, "Exposure compensation request failed", error) }
    }

    private fun runOnMain(block: () -> Unit) {
        val executor = mainExecutor ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) block() else executor.execute(block)
    }

    /** Use PreviewView's metering point factory for CameraX AF/AE metering. */
    fun focusAt(x: Float, y: Float) {
        val view = previewView ?: return
        val camera = boundCamera ?: return
        if (!_ui.value.cameraReady) return
        val action = runCatching {
            val point = view.meteringPointFactory.createPoint(x, y)
            FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        }.getOrElse { error ->
            Log.w(TAG, "Invalid focus point", error)
            return
        }
        runCatching { camera.cameraControl.startFocusAndMetering(action) }
            .onFailure { error -> Log.w(TAG, "Focus/metering request failed", error) }
    }

    open fun setBurstCount(count: Int) {
        _ui.update { it.copy(burstCount = count.coerceIn(1, 8)) }
    }

    open fun setAiEnhance(enabled: Boolean) {
        _ui.update { it.copy(aiEnhanceEnabled = enabled) }
    }

    open fun captureBurst(onResult: (CaptureResult) -> Unit) {
        val ctx = context
        if (Build.VERSION.SDK_INT <= 28 && ctx != null &&
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            reportError("Storage permission is required to save photos on this Android version")
            onResult(emptyCaptureResult())
            return
        }
        val stillCapture = imageCapture
        if (stillCapture == null || _ui.value.captureMode != CaptureMode.Photo) {
            reportError("Photo capture is not available in the current mode")
            onResult(emptyCaptureResult())
            return
        }
        if (isProcessing()) {
            onResult(emptyCaptureResult())
            return
        }

        val frameCollector = imageAnalysis?.let {
            BurstCollector(
                expectedFrames = _ui.value.burstCount,
                mirrorHorizontally = selectedLensFacing == CameraSelector.LENS_FACING_FRONT
            )
        }
        activeBurst = frameCollector
        _ui.update { it.copy(processingState = ProcessingState.CapturingBurst, lastError = null) }

        scope.launch(Dispatchers.IO) {
            var mediaUri: Uri? = null
            var callbackSent = false
            try {
                val photoDeferred = async { takePhotoToMediaStore(stillCapture) }
                val frameDeferred = frameCollector?.let { collector ->
                    async { withTimeoutOrNull(BURST_FRAME_TIMEOUT_MS) { collector.completed.await() } }
                }
                val photoResult = runCatching { photoDeferred.await() }
                photoResult.exceptionOrNull()?.let { error ->
                    Log.e(TAG, "CameraX ImageCapture failed", error)
                }
                mediaUri = photoResult.getOrNull()
                val batch = frameDeferred?.await()
                val batchFrameCount = batch?.frames?.size ?: 1

                val burstOutcome = batch?.let { processBurst(it) }
                val processed = burstOutcome?.capture
                val fallbackReason = when {
                    burstOutcome == null && _ui.value.aiEnhanceEnabled ->
                        "Burst analysis frames were unavailable; saved the CameraX still without AI."
                    burstOutcome == null ->
                        "AI enhancement was turned off; saved the CameraX still."
                    !burstOutcome.fallbackReason.isNullOrBlank() -> burstOutcome.fallbackReason.orEmpty()
                    else -> processed?.srFallbackReason.orEmpty()
                }
                val fallbackPath = mediaUri?.let { uri -> copyMediaStorePhotoToCache(uri) }
                // Keep the full-resolution CameraX still as the ordinary
                // result. Burst analysis frames are a separate SR source and
                // must not overwrite the saved photo on AI failure.
                var sourcePath = fallbackPath?.takeIf(String::isNotBlank)
                    ?: processed?.sourcePath?.takeIf(String::isNotBlank)

                if (sourcePath.isNullOrBlank() && processed != null) {
                    sourcePath = processed.sourcePath
                }
                if (sourcePath.isNullOrBlank()) {
                    throw IllegalStateException(
                        photoResult.exceptionOrNull()?.message
                            ?: "No still image or burst frames were captured"
                    )
                }

                if (mediaUri == null) {
                    mediaUri = insertPhotoIntoMediaStore(sourcePath!!)
                }

                val captureResult = processed?.copy(
                    sourcePath = sourcePath!!,
                    cameraId = _ui.value.selectedCameraId,
                    zoomRatio = _ui.value.zoomRatio,
                    focusDistance = _ui.value.focusDistance,
                    exposureTimeNs = _ui.value.exposureTimeNs,
                    sensitivityIso = _ui.value.sensitivityIso,
                    evCompensation = _ui.value.evCompensation,
                    mediaStoreUri = mediaUri?.toString().orEmpty(),
                    srFallbackReason = fallbackReason
                ) ?: CaptureResult(
                    sourcePath = sourcePath!!,
                    framesUsed = batchFrameCount,
                    cameraId = _ui.value.selectedCameraId,
                    zoomRatio = _ui.value.zoomRatio,
                    focusDistance = _ui.value.focusDistance,
                    exposureTimeNs = _ui.value.exposureTimeNs,
                    sensitivityIso = _ui.value.sensitivityIso,
                    evCompensation = _ui.value.evCompensation,
                    mediaStoreUri = mediaUri?.toString().orEmpty(),
                    srFallbackReason = fallbackReason
                )
                val aiFallbackStatus = if (captureResult.srFallbackReason.isNotBlank()) {
                    val savedFile = File(sourcePath!!)
                    Log.w(
                        SR_TAG,
                        "photo saved without AI path=${savedFile.absolutePath} bytes=${savedFile.length()} " +
                            "reason=${captureResult.srFallbackReason}"
                    )
                    "Ảnh đã lưu nhưng chưa tăng cường AI"
                } else {
                    null
                }
                _ui.update {
                    it.copy(processingState = ProcessingState.Done, processingProgress = 100,
                        lastError = aiFallbackStatus)
                }
                onResult(captureResult)
                callbackSent = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Photo/burst capture failed", error)
                _ui.update {
                    it.copy(processingState = ProcessingState.Error, processingProgress = 0,
                        lastError = error.message ?: "Photo capture failed")
                }
                onResult(emptyCaptureResult())
                callbackSent = true
            } catch (error: Throwable) {
                Log.e(
                    SR_TAG,
                    "Photo/burst capture failed with ${error.javaClass.simpleName}: ${error.message ?: "no detail"}",
                    error
                )
                _ui.update {
                    it.copy(processingState = ProcessingState.Error, processingProgress = 0,
                        lastError = "Photo capture failed: ${error.message ?: error.javaClass.simpleName}")
                }
                onResult(emptyCaptureResult())
                callbackSent = true
            } finally {
                if (activeBurst === frameCollector) activeBurst = null
                if (!callbackSent) onResult(emptyCaptureResult())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyPublicMediaPath(directoryName: String, displayName: String): String {
        val directory = File(Environment.getExternalStoragePublicDirectory(directoryName), "TenApp")
        if (!directory.isDirectory && !directory.mkdirs()) {
            Log.w(TAG, "Could not create legacy MediaStore directory: ${directory.absolutePath}")
        }
        return File(directory, displayName).absolutePath
    }

    private suspend fun takePhotoToMediaStore(capture: ImageCapture): Uri =
        suspendCancellableCoroutine { continuation ->
            val ctx = context
            val executor = mainExecutor
            if (ctx == null || executor == null) {
                continuation.resumeWithException(IllegalStateException("Camera context is unavailable"))
                return@suspendCancellableCoroutine
            }
            val displayName = "ZoomForge_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TenApp")
                } else {
                    put(
                        MediaStore.Images.Media.DATA,
                        legacyPublicMediaPath(Environment.DIRECTORY_PICTURES, displayName)
                    )
                }
            }
            val metadata = ImageCapture.Metadata().apply {
                isReversedHorizontal = selectedLensFacing == CameraSelector.LENS_FACING_FRONT
            }
            val options = ImageCapture.OutputFileOptions.Builder(
                ctx.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ).setMetadata(metadata).build()
            try {
                capture.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        val uri = output.savedUri
                        if (continuation.isActive && uri != null) continuation.resume(uri)
                        else if (continuation.isActive) {
                            continuation.resumeWithException(IllegalStateException("ImageCapture returned no MediaStore URI"))
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.e(TAG, "ImageCapture callback failed", exception)
                        if (continuation.isActive) continuation.resumeWithException(exception)
                    }
                })
            } catch (error: Exception) {
                Log.e(TAG, "ImageCapture request could not start", error)
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    private suspend fun copyMediaStorePhotoToCache(uri: Uri): String? = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext null
        var file: File? = null
        try {
            val input = ctx.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not read captured photo")
            val stagedFile = File(ctx.cacheDir, "magiccam_capture_${System.currentTimeMillis()}.jpg")
            file = stagedFile
            input.use { source -> FileOutputStream(stagedFile).use { output -> source.copyTo(output) } }
            val dimensions = imageFileDimensions(stagedFile.absolutePath)
            Log.i(
                SR_TAG,
                "capture input source=ImageCapture path=${stagedFile.name} dimensions=${dimensions?.first}x${dimensions?.second} " +
                    "bytes=${stagedFile.length()}"
            )
            stagedFile.absolutePath
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            file?.let { runCatching { it.delete() } }
            Log.e(
                SR_TAG,
                "Could not stage captured photo: ${error.message ?: error.javaClass.simpleName}",
                error
            )
            null
        }
    }

    private fun imageFileDimensions(path: String): Pair<Int, Int>? {
        return try {
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, options)
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        } catch (error: Throwable) {
            Log.w(SR_TAG, "Could not inspect image dimensions path=$path", error)
            null
        }
    }

    private suspend fun insertPhotoIntoMediaStore(path: String): Uri? = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext null
        var uri: Uri? = null
        try {
            val displayName = "ZoomForge_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TenApp")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                } else {
                    put(
                        MediaStore.Images.Media.DATA,
                        legacyPublicMediaPath(Environment.DIRECTORY_PICTURES, displayName)
                    )
                }
            }
            uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore photo")
            val output = ctx.contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Could not write MediaStore photo")
            output.use { stream -> File(path).inputStream().use { it.copyTo(stream) } }
            publishMediaStoreItem(uri)
            runCatching {
                ctx.contentResolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.Images.Media.ORIENTATION, exifRotationDegrees(path))
                    },
                    null,
                    null
                )
            }.onFailure { error -> Log.w(TAG, "Could not update MediaStore image orientation", error) }
            uri
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.e(
                SR_TAG,
                "Could not save fallback photo to MediaStore: ${error.message ?: error.javaClass.simpleName}",
                error
            )
            uri?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }
            null
        }
    }

    private fun publishMediaStoreItem(uri: Uri) {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT < 29) return
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, values, null, null)
    }

    fun startVideo() {
        val ctx = context ?: return reportError("Camera context is unavailable")
        if (_ui.value.captureMode != CaptureMode.Video) {
            pendingVideoStart = false
            reportError("Select video mode before recording")
            return
        }
        if (_ui.value.isRecording || recording != null) return
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            reportError("Microphone permission is required to record video with audio")
            return
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            reportError("Storage permission is required to save video on this Android version")
            return
        }
        val video = videoCapture
        if (video == null || !_ui.value.cameraReady) {
            if (_ui.value.availableCameras.isEmpty()) {
                reportError("Video capture is not ready because no camera is available")
                return
            }
            pendingVideoStart = true
            ensureProvider()
            bindWhenReady()
            Log.i(TAG, "Queued video start until CameraX finishes binding")
            return
        }
        pendingVideoStart = false
        try {
            val displayName = "ZoomForge_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/TenApp")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                } else {
                    put(
                        MediaStore.Video.Media.DATA,
                        legacyPublicMediaPath(Environment.DIRECTORY_MOVIES, displayName)
                    )
                }
            }
            val output = MediaStoreOutputOptions.Builder(
                ctx.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()
            val pending = video.output.prepareRecording(ctx, output).withAudioEnabled()
            recording = pending.start(mainExecutor ?: ContextCompat.getMainExecutor(ctx)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        _ui.update { it.copy(isRecording = true, lastError = null) }
                        Log.i(TAG, "Video recording started")
                    }
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        val uri = event.outputResults.outputUri
                        if (event.hasError()) {
                            Log.e(TAG, "Video recording finalized with error ${event.error}")
                            if (uri != Uri.EMPTY) runCatching { ctx.contentResolver.delete(uri, null, null) }
                            _ui.update {
                                it.copy(isRecording = false,
                                    lastError = "Video recording failed (${event.error})")
                            }
                        } else {
                            if (uri != Uri.EMPTY) runCatching { publishMediaStoreItem(uri) }
                            _ui.update {
                                it.copy(
                                    isRecording = false,
                                    lastVideoUri = uri.toString(),
                                    lastVideoTimestampMs = System.currentTimeMillis(),
                                    lastError = null
                                )
                            }
                            Log.i(TAG, "Video saved: $uri")
                        }
                    }
                    else -> Unit
                }
            }
        } catch (error: SecurityException) {
            Log.e(TAG, "Video permission denied", error)
            reportError("Microphone permission is required to record video")
        } catch (error: Exception) {
            Log.e(TAG, "Could not start video recording", error)
            reportError("Could not start video: ${error.message ?: "unknown error"}")
        }
    }

    fun stopVideo() {
        runOnMain {
            val active = recording ?: return@runOnMain
            runCatching { active.stop() }
                .onFailure { error -> Log.e(TAG, "Could not stop video recording", error) }
        }
    }

    private fun isProcessing(): Boolean = when (_ui.value.processingState) {
        ProcessingState.CapturingBurst, ProcessingState.AligningAndMerging, ProcessingState.EnhancingAI -> true
        else -> false
    }

    private fun emptyCaptureResult() = CaptureResult(
        cameraId = _ui.value.selectedCameraId,
        zoomRatio = _ui.value.zoomRatio,
        focusDistance = _ui.value.focusDistance,
        exposureTimeNs = _ui.value.exposureTimeNs,
        sensitivityIso = _ui.value.sensitivityIso,
        evCompensation = _ui.value.evCompensation
    )

    private data class BurstBatch(
        val frames: MutableList<BurstFrame>,
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        val mirrorHorizontally: Boolean
    )

    private class BurstCollector(
        val expectedFrames: Int,
        val mirrorHorizontally: Boolean
    ) {
        val frames = mutableListOf<BurstFrame>()
        var width = 0
        var height = 0
        var rotationDegrees = 0
        val completed = CompletableDeferred<BurstBatch>()
    }

    private fun onImageProxy(proxy: ImageProxy) {
        try {
            val collector = activeBurst ?: return
            synchronized(collector) {
                if (activeBurst !== collector || collector.completed.isCompleted ||
                    collector.frames.size >= collector.expectedFrames
                ) return
            }
            val frame = copyBurstFrame(proxy)
            synchronized(collector) {
                if (activeBurst !== collector || collector.completed.isCompleted ||
                    collector.frames.size >= collector.expectedFrames
                ) return
                if (collector.frames.isEmpty()) {
                    collector.width = proxy.width
                    collector.height = proxy.height
                    collector.rotationDegrees = proxy.imageInfo.rotationDegrees
                }
                if (collector.width != proxy.width || collector.height != proxy.height) return
                collector.frames += frame
                if (collector.frames.size == collector.expectedFrames) {
                    collector.completed.complete(
                        BurstBatch(
                            frames = collector.frames.toMutableList(),
                            width = collector.width,
                            height = collector.height,
                            rotationDegrees = collector.rotationDegrees,
                            mirrorHorizontally = collector.mirrorHorizontally
                        )
                    )
                    // The batch owns its list now; do not keep another set of
                    // direct YUV buffers alive in the collector during SR.
                    collector.frames.clear()
                }
            }
        } catch (error: Throwable) {
            val collector = activeBurst
            if (collector != null) {
                synchronized(collector) {
                    collector.frames.clear()
                    if (activeBurst === collector) activeBurst = null
                }
            }
            Log.e(
                SR_TAG,
                "Could not copy CameraX ImageAnalysis frame; retaining the CameraX still: " +
                    (error.message ?: error.javaClass.simpleName),
                error
            )
        } finally {
            proxy.close()
        }
    }

    private fun copyBurstFrame(proxy: ImageProxy): BurstFrame {
        val planes = proxy.planes
        require(planes.size == 3) { "ImageAnalysis did not provide YUV_420_888" }
        val y = copyToDirectBuffer(planes[0].buffer)
        val u = copyToDirectBuffer(planes[1].buffer)
        val v = copyToDirectBuffer(planes[2].buffer)
        return BurstFrame(
            yBuffer = y,
            uBuffer = u,
            vBuffer = v,
            yStride = planes[0].rowStride,
            yPixelStride = planes[0].pixelStride,
            uStride = planes[1].rowStride,
            uPixelStride = planes[1].pixelStride,
            vStride = planes[2].rowStride,
            vPixelStride = planes[2].pixelStride,
            timestampNs = proxy.imageInfo.timestamp
        )
    }

    private fun copyToDirectBuffer(buffer: ByteBuffer): ByteBuffer {
        val source = buffer.duplicate()
        val direct = ByteBuffer.allocateDirect(source.remaining())
        direct.put(source)
        direct.flip()
        return direct
    }

    /**
     * Exports either the merged or SR bitmap. Normal quarter-turn orientation
     * is stored in EXIF instead of rotating a full-resolution bitmap in Java;
     * only non-standard rotations require a pixel transform.
     */
    private suspend fun exportMergedBitmap(
        jobId: Int,
        tag: String,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean
    ): BitmapExportResult {
        val ctx = context ?: return BitmapExportResult(error = "application context is unavailable")
        return withContext(Dispatchers.IO) {
            var bitmap: android.graphics.Bitmap? = null
            var outputBitmap: android.graphics.Bitmap? = null
            var file: File? = null
            try {
                val sourceBitmap = NativeBridge.retrieveMergedBitmap(jobId)
                    ?: return@withContext BitmapExportResult(
                        error = NativeBridge.lastSuperResError() ?: "native bitmap retrieval returned no image"
                    )
                bitmap = sourceBitmap
                outputBitmap = sourceBitmap
                val rawWidth = sourceBitmap.width
                val rawHeight = sourceBitmap.height
                val orientation = exifOrientationForTransform(
                    rotationDegrees,
                    mirrorHorizontally
                ) ?: run {
                    val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
                    val transform = android.graphics.Matrix().apply {
                        postRotate(normalizedRotation.toFloat())
                        if (mirrorHorizontally) postScale(-1f, 1f)
                    }
                    val transformed = android.graphics.Bitmap.createBitmap(
                        sourceBitmap,
                        0,
                        0,
                        sourceBitmap.width,
                        sourceBitmap.height,
                        transform,
                        true
                    )
                    if (transformed !== sourceBitmap) {
                        sourceBitmap.recycle()
                        outputBitmap = transformed
                    }
                    // The unusual rotation has been applied to pixels.
                    android.media.ExifInterface.ORIENTATION_NORMAL
                }

                val outFile = File(ctx.cacheDir, "magiccam_${tag}_${jobId}.jpg")
                file = outFile
                FileOutputStream(outFile).use { output ->
                    check(outputBitmap!!.compress(
                        android.graphics.Bitmap.CompressFormat.JPEG,
                        92,
                        output
                    )) { "Could not encode merged photo" }
                }
                android.media.ExifInterface(outFile.absolutePath).apply {
                    setAttribute(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        orientation.toString()
                    )
                    saveAttributes()
                }
                val swapsAxes = orientation in setOf(
                    android.media.ExifInterface.ORIENTATION_TRANSPOSE,
                    android.media.ExifInterface.ORIENTATION_ROTATE_90,
                    android.media.ExifInterface.ORIENTATION_TRANSVERSE,
                    android.media.ExifInterface.ORIENTATION_ROTATE_270
                )
                val pixelWidth = outputBitmap!!.width
                val pixelHeight = outputBitmap!!.height
                val displayWidth = if (swapsAxes) pixelHeight else pixelWidth
                val displayHeight = if (swapsAxes) pixelWidth else pixelHeight
                Log.i(
                    SR_TAG,
                    "export stage=$tag job=$jobId nativeRaw=${rawWidth}x${rawHeight} " +
                        "jpegPixels=${pixelWidth}x${pixelHeight} display=${displayWidth}x${displayHeight} " +
                        "exifOrientation=$orientation " +
                        "rotationDegrees=$rotationDegrees mirrored=$mirrorHorizontally " +
                        "jpegQuality=92 bytes=${outFile.length()} path=${outFile.absolutePath}"
                )
                BitmapExportResult(path = outFile.absolutePath)
            } catch (error: Throwable) {
                val reason = error.message?.takeIf(String::isNotBlank)
                    ?: error.javaClass.simpleName
                Log.e(
                    SR_TAG,
                    "Could not export $tag bitmap job=$jobId reason=$reason; " +
                        "the ordinary photo remains available",
                    error
                )
                file?.let { runCatching { it.delete() } }
                BitmapExportResult(error = reason)
            } finally {
                if (outputBitmap != null && outputBitmap !== bitmap &&
                    !outputBitmap.isRecycled
                ) outputBitmap.recycle()
                bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private fun exifOrientationForTransform(
        rotationDegrees: Int,
        mirrorHorizontally: Boolean
    ): Int? {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        return when (rotation) {
            0 -> if (mirrorHorizontally) {
                android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL
            } else {
                android.media.ExifInterface.ORIENTATION_NORMAL
            }
            90 -> if (mirrorHorizontally) {
                android.media.ExifInterface.ORIENTATION_TRANSPOSE
            } else {
                android.media.ExifInterface.ORIENTATION_ROTATE_90
            }
            180 -> if (mirrorHorizontally) {
                android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL
            } else {
                android.media.ExifInterface.ORIENTATION_ROTATE_180
            }
            270 -> if (mirrorHorizontally) {
                android.media.ExifInterface.ORIENTATION_TRANSVERSE
            } else {
                android.media.ExifInterface.ORIENTATION_ROTATE_270
            }
            else -> null
        }
    }

    @Volatile private var srInitialized = false

    private data class SuperResAttempt(
        val result: SuperResResult?,
        val fallbackReason: String?,
        val elapsedMs: Long
    )

    private data class BitmapExportResult(
        val path: String? = null,
        val error: String? = null
    )

    private data class BurstProcessOutcome(
        val capture: CaptureResult?,
        val fallbackReason: String?
    )

    /** Returns null when an NCNN engine is ready, otherwise a diagnostic reason. */
    private suspend fun ensureSuperResInitialized(): String? {
        val ctx = context ?: run {
            val reason = "Application context is unavailable"
            Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason")
            return reason
        }
        return withContext(Dispatchers.IO) {
            if (srInitialized) {
                Log.i(SR_TAG, "ensureSuperResInitialized: ok=true backend=already-initialized")
                return@withContext null
            }
            if (!NativeBridge.isLoaded()) {
                val reason = "Native library/pipeline is not loaded"
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason")
                return@withContext reason
            }

            val modelDir = File(ctx.cacheDir, "magiccam_sr")
            if (!modelDir.isDirectory && !modelDir.mkdirs()) {
                val reason = "Could not create model cache directory ${modelDir.absolutePath}"
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason")
                return@withContext reason
            }

            val paramFile = File(modelDir, SuperResModelSpec.PARAM_FILE)
            val binFile = File(modelDir, SuperResModelSpec.BIN_FILE)
            val initStartNs = System.nanoTime()
            try {
                val (paramBytes, paramSha) = copyAssetToFile(
                    assetPath = "magiccam_sr/${SuperResModelSpec.PARAM_FILE}",
                    dest = paramFile,
                    expectedSizeHintBytes = SuperResModelSpec.PARAM_SIZE_HINT_BYTES,
                    expectedSha256 = SuperResModelSpec.PARAM_SHA256,
                    expectedMagic = SuperResModelSpec.PARAM_MAGIC
                )
                val (binBytes, binSha) = copyAssetToFile(
                    assetPath = "magiccam_sr/${SuperResModelSpec.BIN_FILE}",
                    dest = binFile,
                    expectedSizeHintBytes = SuperResModelSpec.BIN_SIZE_HINT_BYTES,
                    expectedSha256 = SuperResModelSpec.BIN_SHA256
                )
                Log.i(
                    SR_TAG,
                    "model assets ready " +
                        "param=${SuperResModelSpec.PARAM_FILE}[expectedSizeBytes=${SuperResModelSpec.PARAM_SIZE_HINT_BYTES} " +
                        "actualSizeBytes=$paramBytes expectedSha256=${SuperResModelSpec.PARAM_SHA256} " +
                        "actualSha256=$paramSha magic=${SuperResModelSpec.PARAM_MAGIC}]; " +
                        "bin=${SuperResModelSpec.BIN_FILE}[expectedSizeBytes=${SuperResModelSpec.BIN_SIZE_HINT_BYTES} " +
                        "actualSizeBytes=$binBytes expectedSha256=${SuperResModelSpec.BIN_SHA256} actualSha256=$binSha]"
                )

                fun initialize(useGpu: Boolean): Boolean = NativeBridge.initSuperRes(
                    modelDir = modelDir.absolutePath,
                    paramName = SuperResModelSpec.PARAM_FILE,
                    binName = SuperResModelSpec.BIN_FILE,
                    inputBlobName = SuperResModelSpec.INPUT_BLOB,
                    outputBlobName = SuperResModelSpec.OUTPUT_BLOB,
                    scale = SuperResModelSpec.SCALE,
                    tileSize = SuperResModelSpec.TILE_SIZE,
                    overlap = SuperResModelSpec.OVERLAP,
                    numThreads = SuperResModelSpec.NUM_THREADS,
                    useGpu = useGpu,
                    maxOutputPixels = SuperResModelSpec.MAX_OUTPUT_PIXELS,
                    claheClip = SuperResModelSpec.CLAHE_CLIP,
                    claheGrid = SuperResModelSpec.CLAHE_GRID,
                    sharpenAmount = SuperResModelSpec.SHARPEN_AMOUNT
                )

                if (initialize(SuperResModelSpec.USE_GPU)) {
                    srInitialized = true
                    Log.i(
                        SR_TAG,
                        "ensureSuperResInitialized: ok=true backend=vulkan-requested " +
                            "selfTest=64x64->${64 * SuperResModelSpec.SCALE}x${64 * SuperResModelSpec.SCALE} passed " +
                            "scale=${SuperResModelSpec.SCALE} tile=${SuperResModelSpec.TILE_SIZE} " +
                            "overlap=${SuperResModelSpec.OVERLAP} " +
                            "elapsedMs=${(System.nanoTime() - initStartNs) / 1_000_000L}"
                    )
                    null
                } else {
                    val gpuFailure = NativeBridge.lastSuperResError()
                        ?: "Vulkan-requested NCNN initialization failed without details"
                    Log.w(SR_TAG, "Vulkan init failed: $gpuFailure; retrying NCNN initialization on CPU")
                    if (initialize(useGpu = false)) {
                        srInitialized = true
                        Log.w(
                            SR_TAG,
                            "ensureSuperResInitialized: ok=true backend=cpu fallbackFrom=vulkan " +
                                "selfTest=64x64->${64 * SuperResModelSpec.SCALE}x${64 * SuperResModelSpec.SCALE} passed; " +
                                "scale=${SuperResModelSpec.SCALE} " +
                                "elapsedMs=${(System.nanoTime() - initStartNs) / 1_000_000L}"
                        )
                        null
                    } else {
                        val cpuFailure = NativeBridge.lastSuperResError()
                            ?: "CPU NCNN initialization failed without details"
                        srInitialized = false
                        val reason = "Vulkan initialization failed: $gpuFailure; CPU initialization failed: $cpuFailure"
                        Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason")
                        reason
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: UnsatisfiedLinkError) {
                srInitialized = false
                val reason = "Native SR entry point unavailable: ${error.message ?: "link error"}"
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason", error)
                reason
            } catch (error: Exception) {
                srInitialized = false
                val reason = "Model asset copy/verification or NCNN initialization failed: " +
                    (error.message ?: error.javaClass.simpleName)
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason", error)
                reason
            } catch (error: Throwable) {
                srInitialized = false
                val reason = "Model initialization failed with ${error.javaClass.simpleName}: " +
                    (error.message ?: "no detail")
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason", error)
                reason
            }
        }
    }

    private fun copyAssetToFile(
        assetPath: String,
        dest: File,
        expectedSizeHintBytes: Long,
        expectedSha256: String,
        expectedMagic: String? = null,
        requireNonEmpty: Boolean = true
    ): Pair<Long, String> {
        val ctx = context ?: throw IllegalStateException("No application context")
        val temp = File(dest.parentFile, "${dest.name}.tmp")

        for (attempt in 1..2) {
            var copiedBytes = 0L
            var cachedBytes = -1L
            var actualSha256 = "unavailable"
            var cachedSha256 = "unavailable"
            var actualMagic = if (expectedMagic == null) "n/a" else "unavailable"
            try {
                if (temp.exists()) temp.delete()
                val digest = MessageDigest.getInstance("SHA-256")
                ctx.assets.open(assetPath).use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copiedBytes += read
                        }
                    }
                }
                actualSha256 = digest.digest().joinToString(separator = "") { byte ->
                    "%02x".format(byte.toInt() and 0xff)
                }
                if (expectedMagic != null) {
                    actualMagic = temp.bufferedReader(Charsets.US_ASCII).use {
                        it.readLine()?.trim().orEmpty()
                    }
                }

                val sizeMatches = copiedBytes == expectedSizeHintBytes
                val hashMatches = actualSha256.equals(expectedSha256, ignoreCase = true)
                if (!sizeMatches || !hashMatches) {
                    Log.w(
                        SR_TAG,
                        "model asset reference differs asset=$assetPath " +
                            "expectedSizeBytes=$expectedSizeHintBytes actualSizeBytes=$copiedBytes " +
                            "expectedSha256=$expectedSha256 actualSha256=$actualSha256; " +
                            "continuing to NCNN magic/load/self-test checks"
                    )
                }
                check(!requireNonEmpty || copiedBytes > 0L) {
                    "empty model asset"
                }
                check(expectedMagic == null || actualMagic == expectedMagic) {
                    "NCNN param magic mismatch"
                }

                // Never reuse an older cached asset. Replace it with the bytes
                // just copied from the APK, then verify the cache copy itself.
                if (dest.exists() && !dest.delete()) {
                    throw IllegalStateException("Could not remove stale cached model file ${dest.absolutePath}")
                }
                if (!temp.renameTo(dest)) {
                    temp.copyTo(dest, overwrite = true)
                    check(temp.delete()) { "Could not remove temporary model file ${temp.absolutePath}" }
                }
                cachedBytes = if (dest.isFile) dest.length() else -1L
                cachedSha256 = if (dest.isFile) sha256File(dest) else "missing"
                if (cachedBytes != copiedBytes || cachedSha256 != actualSha256) {
                    val detail = "cache copy mismatch"
                    Log.e(
                        SR_TAG,
                        "model cache copy mismatch asset=$assetPath attempt=$attempt/2 " +
                            "expectedSizeBytes=$copiedBytes actualSizeBytes=$cachedBytes " +
                            "expectedSha256=$actualSha256 actualSha256=$cachedSha256 " +
                            "referenceSizeBytes=$expectedSizeHintBytes referenceSha256=$expectedSha256"
                    )
                    if (dest.exists() && !dest.delete()) {
                        throw IllegalStateException("Could not delete corrupt cached model file ${dest.absolutePath}")
                    }
                    temp.delete()
                    if (attempt == 1) continue
                    throw IllegalStateException("$detail for ${dest.name}")
                }

                Log.i(
                    SR_TAG,
                    "model asset copied asset=$assetPath path=${dest.absolutePath} attempt=$attempt/2 " +
                        "expectedSizeBytes=$expectedSizeHintBytes actualSizeBytes=$copiedBytes " +
                        "expectedSha256=$expectedSha256 actualSha256=$actualSha256 " +
                        "expectedMagic=${expectedMagic ?: "n/a"} actualMagic=$actualMagic"
                )
                return copiedBytes to actualSha256
            } catch (error: Exception) {
                temp.delete()
                if (dest.exists() && !dest.delete()) {
                    Log.e(SR_TAG, "Could not remove cached model after copy failure: ${dest.absolutePath}")
                }
                Log.e(
                    SR_TAG,
                    "model asset copy failed asset=$assetPath attempt=$attempt/2 " +
                        "expectedSizeBytes=$expectedSizeHintBytes actualSizeBytes=$copiedBytes " +
                        "cachedSizeBytes=$cachedBytes expectedSha256=$expectedSha256 " +
                        "actualSha256=$actualSha256 cachedSha256=$cachedSha256 " +
                        "expectedMagic=${expectedMagic ?: "n/a"} actualMagic=$actualMagic " +
                        "reason=${error.message ?: error.javaClass.simpleName}",
                    error
                )
                throw error
            }
        }
        throw IllegalStateException("Unable to copy model asset ${dest.name}")
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }

    private suspend fun runSuperResolution(jobId: Int): SuperResAttempt {
        if (!NativeBridge.isLoaded()) {
            val reason = "Native library/pipeline is not loaded before inference"
            srInitialized = false
            Log.e(SR_TAG, "runSuperResolution: failed job=$jobId reason=$reason; keeping merged image")
            return SuperResAttempt(null, reason, 0L)
        }
        val startNs = System.nanoTime()
        val result = try {
            NativeBridge.runSuperResolution(jobId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnsatisfiedLinkError) {
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            val reason = "Native SR entry point unavailable: ${error.message ?: "link error"}"
            srInitialized = false
            Log.e(SR_TAG, "runSuperResolution: failed job=$jobId elapsedMs=$elapsed reason=$reason", error)
            return SuperResAttempt(null, reason, elapsed)
        } catch (error: Exception) {
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            val reason = "NCNN inference threw ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
            srInitialized = false
            Log.e(SR_TAG, "runSuperResolution: failed job=$jobId elapsedMs=$elapsed reason=$reason", error)
            return SuperResAttempt(null, reason, elapsed)
        } catch (error: Throwable) {
            val elapsed = (System.nanoTime() - startNs) / 1_000_000L
            val reason = "NCNN inference failed with ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
            srInitialized = false
            Log.e(SR_TAG, "runSuperResolution: failed job=$jobId elapsedMs=$elapsed reason=$reason", error)
            return SuperResAttempt(null, reason, elapsed)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        if (result == null || !result.ok) {
            val reason = NativeBridge.lastSuperResError()
                ?: if (result == null) "Native SR inference returned no result" else "Native SR result reported failure"
            if (reason.contains("engine not initialised", ignoreCase = true) ||
                reason.contains("CPU initialization failed", ignoreCase = true)
            ) {
                srInitialized = false
            }
            Log.e(
                SR_TAG,
                "runSuperResolution: failed job=$jobId elapsedMs=$elapsedMs reason=$reason; keeping merged image"
            )
            return SuperResAttempt(null, reason, elapsedMs)
        }
        Log.i(
            SR_TAG,
            "runSuperResolution: completed job=$jobId backend=${result.backend} tiles=${result.tilesProcessed} " +
                "totalMs=${result.totalMs} tileMs=${result.tileMs} wallMs=$elapsedMs"
        )
        return SuperResAttempt(result, null, elapsedMs)
    }

    private suspend fun processBurst(batch: BurstBatch): BurstProcessOutcome {
        fun fallback(reason: String): BurstProcessOutcome {
            Log.e(SR_TAG, "fallback: ${batch.width}x${batch.height} reason=$reason")
            return BurstProcessOutcome(null, reason)
        }

        if (batch.frames.isEmpty()) return fallback("Burst contains no frames")
        if (!NativeBridge.isLoaded()) {
            return fallback("Native library/pipeline is not loaded; cannot align or run NCNN")
        }
        _ui.update { it.copy(processingState = ProcessingState.AligningAndMerging) }
        val submittedFrameCount = batch.frames.size
        Log.i(
            SR_TAG,
            "pipeline input source=ImageAnalysis YUV=${batch.width}x${batch.height} " +
                "frames=$submittedFrameCount preInferenceDownscale=false"
        )
        val jobId = try {
            NativeBridge.submitBurst(batch.width, batch.height, batch.frames)
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnsatisfiedLinkError) {
            return fallback("Native burst entry point unavailable: ${error.message ?: "link error"}")
        } catch (error: Exception) {
            return fallback("Burst submission threw ${error.javaClass.simpleName}: ${error.message ?: "no detail"}")
        } catch (error: Throwable) {
            return fallback("Burst submission failed with ${error.javaClass.simpleName}: ${error.message ?: "no detail"}")
        } finally {
            // submitBurst copies every required plane synchronously; the
            // analysis buffers are no longer needed after the JNI call.
            batch.frames.clear()
        }
        if (jobId < 0) {
            val reason = NativeBridge.lastSuperResError() ?: "Native bridge rejected burst frames"
            return fallback("Burst submission failed: $reason")
        }
        try {
            val merge = NativeBridge.alignAndMerge(jobId)
                ?: return fallback("Native align/merge returned no result: ${NativeBridge.lastSuperResError() ?: "no detail"}")
            if (merge.fallback == 2) {
                return fallback("Burst merge produced no image: ${merge.error ?: "no native detail"}")
            }
            val mergedExport = exportMergedBitmap(
                jobId,
                "merged",
                batch.rotationDegrees,
                batch.mirrorHorizontally
            )
            val mergedPath = mergedExport.path ?: return fallback(
                "Could not export the burst-merged image: " +
                    (mergedExport.error ?: "no export detail") + "; camera still will be retained"
            )
            val mergedFile = File(mergedPath)
            Log.i(
                SR_TAG,
                "merged image ready job=$jobId path=${mergedFile.absolutePath} bytes=${mergedFile.length()} " +
                    "frames=${merge.framesUsed} mergeMs=${merge.totalMs}"
            )

            var enhancedPath = ""
            var srMs = 0.0
            var srBackend = ""
            var srTiles = 0
            var srFallbackReason: String? = null
            if (_ui.value.aiEnhanceEnabled) {
                _ui.update { it.copy(processingState = ProcessingState.EnhancingAI) }
                val srStartedNs = System.nanoTime()
                val initFailure = ensureSuperResInitialized()
                if (initFailure != null) {
                    srMs = (System.nanoTime() - srStartedNs) / 1_000_000.0
                    srFallbackReason = "NCNN initialization failed: $initFailure"
                } else {
                    val attempt = runSuperResolution(jobId)
                    val sr = attempt.result
                    srMs = sr?.totalMs ?: attempt.elapsedMs.toDouble()
                    if (sr == null) {
                        srFallbackReason = attempt.fallbackReason ?: "NCNN inference failed without details"
                    } else {
                        srBackend = sr.backend
                        srTiles = sr.tilesProcessed
                        val enhancedExport = exportMergedBitmap(
                            jobId,
                            "enhanced",
                            batch.rotationDegrees,
                            batch.mirrorHorizontally
                        )
                        enhancedPath = enhancedExport.path.orEmpty()
                        if (enhancedPath.isBlank()) {
                            srFallbackReason = "NCNN produced output but enhanced export failed: " +
                                (enhancedExport.error ?: "no export detail")
                        } else {
                            val enhancedFile = File(enhancedPath)
                            Log.i(
                                SR_TAG,
                                "enhanced image saved job=$jobId path=${enhancedFile.absolutePath} " +
                                    "bytes=${enhancedFile.length()} backend=$srBackend tiles=$srTiles"
                            )
                        }
                    }
                }
            } else {
                srFallbackReason = "AI enhancement was turned off by the user"
            }

            if (!srFallbackReason.isNullOrBlank()) {
                Log.w(
                    SR_TAG,
                    "fallback job=$jobId saved=${mergedFile.absolutePath} bytes=${mergedFile.length()} " +
                        "reason=$srFallbackReason"
                )
            }
            val capture = CaptureResult(
                sourcePath = mergedPath,
                enhancedPath = enhancedPath,
                processingMs = (merge.totalMs + srMs).toLong(),
                mergeMs = merge.totalMs.toLong(),
                srMs = srMs.toLong(),
                srBackend = srBackend,
                srTiles = srTiles,
                framesUsed = merge.framesUsed,
                cameraId = _ui.value.selectedCameraId,
                zoomRatio = _ui.value.zoomRatio,
                focusDistance = _ui.value.focusDistance,
                exposureTimeNs = _ui.value.exposureTimeNs,
                sensitivityIso = _ui.value.sensitivityIso,
                evCompensation = _ui.value.evCompensation,
                srFallbackReason = srFallbackReason.orEmpty()
            )
            return BurstProcessOutcome(capture, srFallbackReason)
        } catch (error: CancellationException) {
            throw error
        } catch (error: UnsatisfiedLinkError) {
            val reason = "Native burst/SR entry point unavailable: ${error.message ?: "link error"}"
            Log.e(SR_TAG, "fallback job=$jobId reason=$reason", error)
            return BurstProcessOutcome(null, reason)
        } catch (error: Exception) {
            val reason = "Burst processing failed: ${error.message ?: error.javaClass.simpleName}"
            Log.e(SR_TAG, "fallback job=$jobId reason=$reason", error)
            return BurstProcessOutcome(null, reason)
        } catch (error: Throwable) {
            val reason = "Burst processing failed with ${error.javaClass.simpleName}: " +
                (error.message ?: "no detail")
            Log.e(SR_TAG, "fallback job=$jobId reason=$reason", error)
            return BurstProcessOutcome(null, reason)
        } finally {
            runCatching { NativeBridge.releaseJob(jobId) }
                .onFailure { error -> Log.e(SR_TAG, "job release failed job=$jobId: ${error.message}", error) }
        }
    }

    /**
     * Stops camera resources when the Activity leaves the foreground. CameraX
     * lifecycle binding will also stop automatically; explicit unbind avoids
     * retaining the sensor while ReviewActivity owns the foreground.
     */
    fun close() {
        foregroundActive = false
        pendingVideoStart = false
        stopVideo()
        activeBurst = null
        unbindUseCases()
        if (NativeBridge.isLoaded()) {
            NativeBridge.shutdownSuperRes()
            srInitialized = false
        }
        _ui.update { it.copy(isRecording = false, processingState = ProcessingState.Idle) }
    }

    fun release() {
        close()
        analysisExecutor.shutdown()
        scope.cancel()
    }
}
