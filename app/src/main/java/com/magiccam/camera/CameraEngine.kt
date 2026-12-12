package com.magiccam.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult as Camera2CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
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
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
import com.magiccam.BuildConfig
import com.magiccam.domain.CameraDescriptor
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureMode
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.FocusMode
import com.magiccam.domain.ProcessingState
import com.magiccam.native.BurstFrame
import com.magiccam.native.ImageFileSuperResResult
import com.magiccam.native.NativeBridge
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
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "MagicCam/CameraX"
private const val REGISTRY_TAG = "MAGICCAM_REG"
private const val SR_TAG = "MAGICCAM_SR"
// Explicit, default-off diagnostics switch. Enable only in a debug build when collecting SR artifacts.
private const val DEBUG_SR = false
private const val FLASH_OFF = 0
private const val FLASH_AUTO = 1
private const val FLASH_ON = 2
private const val BURST_FRAME_TIMEOUT_MS = 7_000L
private const val MAX_CAPTURE_RESULT_CACHE = 64
private const val ANALYSIS_SIZE_LOG_LIMIT = 24

private fun modelTestZoomLabel(zoomRatio: Float): String? {
    if (!zoomRatio.isFinite() || zoomRatio <= 0f) return null
    val targetLevels = listOf(1f to "1x", 5f to "5x", 10f to "10x")
    return targetLevels.firstOrNull { (target, _) ->
        abs(zoomRatio - target) <= maxOf(0.05f, target * 0.03f)
    }?.second
}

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
    private val burstRingLock = Any()
    private val analysisRingSlots = mutableListOf<AnalysisFrameSlot>()
    private var analysisRingWidth = 0
    private var analysisRingHeight = 0
    private var analysisRingPlaneCapacities = IntArray(0)
    private var analysisRingMemoryBytes = 0L
    private var analysisRingWriteIndex = 0
    private var lastAnalysisSampleNs = 0L
    private var lastLoggedAnalysisSize = ""
    private var lastRingFullLogNs = 0L
    private val captureResultLock = Any()
    private val captureResultsByTimestamp = linkedMapOf<Long, SensorFrameMetadata>()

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

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val view = previewView ?: return
        val owner = lifecycleOwner ?: return
        if (!foregroundActive || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (boundCamera != null && boundLensFacing == selectedLensFacing &&
            boundMode == _ui.value.captureMode
        ) return

        cancelActiveBurst("camera use cases are rebinding")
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

            if (_ui.value.captureMode == CaptureMode.Photo) {
                val stillCapture = ImageCapture.Builder()
                    .setResolutionSelector(selectorResolution)
                    .setTargetRotation(targetRotation)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setFlashMode(cameraXFlashMode(flashMode))
                    .build()
                bindPhotoUseCases(
                    provider = provider,
                    owner = owner,
                    selector = selector,
                    preview = preview,
                    stillCapture = stillCapture,
                    aspectStrategy = aspectStrategy
                )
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
                val camera = provider.bindToLifecycle(owner, selector, preview, videoUseCase)
                completeBinding(camera, preview, null, null, videoUseCase)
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

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindPhotoUseCases(
        provider: ProcessCameraProvider,
        owner: LifecycleOwner,
        selector: CameraSelector,
        preview: Preview,
        stillCapture: ImageCapture,
        aspectStrategy: AspectRatioStrategy
    ) {
        val candidates = listOf(Size(1920, 1440), Size(1280, 960), Size(640, 480))
        Log.i(
            SR_TAG,
            "ImageAnalysis resolution ladder=${candidates.joinToString { "${it.width}x${it.height}" }} " +
                "first-stage cap=1920x1440 until device stability is measured; Preview and ImageCapture selectors unchanged"
        )
        var lastAnalysisError: Exception? = null
        for (target in candidates) {
            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectStrategy)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                target,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()
                )
                .setTargetRotation(targetRotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            attachCaptureResultLogger(analysisBuilder)
            val analysis = analysisBuilder.build()
            try {
                val camera = provider.bindToLifecycle(owner, selector, preview, stillCapture, analysis)
                completeBinding(camera, preview, stillCapture, analysis, null)
                Log.i(SR_TAG, "ImageAnalysis bind succeeded requested=${target.width}x${target.height}")
                return
            } catch (error: SecurityException) {
                runCatching { provider.unbindAll() }
                analysis.clearAnalyzer()
                throw error
            } catch (error: Exception) {
                lastAnalysisError = error
                Log.w(
                    SR_TAG,
                    "ImageAnalysis combination rejected requested=${target.width}x${target.height}; " +
                        "retrying a smaller YUV stream reason=${error.message ?: error.javaClass.simpleName}"
                )
                runCatching { provider.unbindAll() }
                analysis.clearAnalyzer()
            }
        }

        val camera = provider.bindToLifecycle(owner, selector, preview, stillCapture)
        completeBinding(camera, preview, stillCapture, null, null)
        Log.e(
            SR_TAG,
            "burst skipped: Preview+ImageCapture+ImageAnalysis did not bind at 1920x1440, " +
                "1280x960, or 640x480; still capture remains available reason=" +
                (lastAnalysisError?.message ?: "unknown stream-combination error")
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun attachCaptureResultLogger(builder: ImageAnalysis.Builder) {
        Camera2Interop.Extender(builder).setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val timestampNs = result.get(Camera2CaptureResult.SENSOR_TIMESTAMP) ?: return
                    val metadata = SensorFrameMetadata(
                        timestampNs = timestampNs,
                        exposureTimeNs = result.get(Camera2CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                        iso = result.get(Camera2CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                        frameDurationNs = result.get(Camera2CaptureResult.SENSOR_FRAME_DURATION) ?: 0L,
                        sensorCropRegion = result.get(Camera2CaptureResult.SCALER_CROP_REGION)?.toShortString().orEmpty()
                    )
                    synchronized(captureResultLock) {
                        captureResultsByTimestamp[timestampNs] = metadata
                        while (captureResultsByTimestamp.size > MAX_CAPTURE_RESULT_CACHE) {
                            val oldest = captureResultsByTimestamp.entries.iterator()
                            if (!oldest.hasNext()) break
                            oldest.next()
                            oldest.remove()
                        }
                    }
                }
            }
        )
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
        logCameraStreamDiagnostics(camera, preview, newImageCapture, newImageAnalysis)
        applyCameraSettings()
        applyFlashMode()
        applyExposureCompensation()
        Log.i(TAG, "Bound ${_ui.value.captureMode} use cases to ${_ui.value.selectedCameraId} camera")
        if (pendingVideoStart && _ui.value.captureMode == CaptureMode.Video) {
            pendingVideoStart = false
            startVideo()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun logCameraStreamDiagnostics(
        camera: Camera,
        preview: Preview,
        capture: ImageCapture?,
        analysis: ImageAnalysis?
    ) {
        val previewSize = preview.resolutionInfo?.resolution?.let { "${it.width}x${it.height}" } ?: "unknown"
        val captureSize = capture?.resolutionInfo?.resolution
            ?.let { "${it.width}x${it.height}" } ?: "unbound"
        val analysisSize = analysis?.resolutionInfo?.resolution
            ?.let { "${it.width}x${it.height}" } ?: "unbound"
        Log.i(
            SR_TAG,
            "bound streams cameraId=${_ui.value.selectedCameraId} " +
                "preview=$previewSize imageCapture=$captureSize imageAnalysis=$analysisSize " +
                "tripleUseCaseBound=${analysis != null}; advertised YUV maxima do not guarantee a stream combination"
        )

        try {
            val camera2Info = Camera2CameraInfo.from(camera.cameraInfo)
            val map = camera2Info.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val hardwareLevel = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL
            )
            val capabilities = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
            ) ?: intArrayOf()
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
            val maximumYuv = yuvSizes.maxByOrNull { it.width.toLong() * it.height }
            val rawCapability = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val yuvList = yuvSizes
                .sortedByDescending { it.width.toLong() * it.height }
                .take(ANALYSIS_SIZE_LOG_LIMIT)
                .joinToString(separator = ",") { "${it.width}x${it.height}" }
            Log.i(
                SR_TAG,
                "camera characteristics camera2Id=${camera2Info.cameraId} " +
                    "hardwareLevel=${hardwareLevelName(hardwareLevel)}($hardwareLevel) " +
                    "rawSensor=${rawCapability && rawSizes.isNotEmpty()} rawCapability=$rawCapability " +
                    "rawSizes=${rawSizes.take(8).joinToString { "${it.width}x${it.height}" }} " +
                    "yuvCount=${yuvSizes.size} advertisedMaxYuv=${maximumYuv?.let { "${it.width}x${it.height}" } ?: "none"} " +
                    "yuvSizesLargestFirst=[$yuvList]"
            )
        } catch (error: Exception) {
            Log.e(SR_TAG, "camera characteristics query failed: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        null -> "UNKNOWN"
        else -> "OTHER"
    }

    private fun selectorFor(lensFacing: Int): CameraSelector = CameraSelector.Builder()
        .requireLensFacing(lensFacing)
        .build()

    private fun unbindUseCases() {
        cancelActiveBurst("camera use cases unbound")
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
        synchronized(captureResultLock) { captureResultsByTimestamp.clear() }
        synchronized(burstRingLock) { resetAnalysisRingLocked() }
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
            .onSuccess {
                Log.i(
                    SR_TAG,
                    "zoom request target=$target current=${_ui.value.zoomRatio}; " +
                        "analysis crop/sample and sensor crop are logged separately; still-crop equality is not assumed"
                )
            }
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
        val aiEnhancementRequested = _ui.value.aiEnhanceEnabled
        val zoomRatioAtShutter = _ui.value.zoomRatio
        val mergeMode = BurstCaptureConfig.mergeMode
        val frameCollector = if (imageAnalysis != null && mergeMode != MergeMode.OFF) {
            createBurstCollector(
                mergeMode = mergeMode,
                mirrorHorizontally = selectedLensFacing == CameraSelector.LENS_FACING_FRONT
            )
        } else {
            if (mergeMode == MergeMode.OFF) Log.i(SR_TAG, "burst skipped: MergeMode.OFF")
            null
        }
        _ui.update { it.copy(processingState = ProcessingState.CapturingBurst, lastError = null) }

        scope.launch(Dispatchers.IO) {
            var mediaUri: Uri? = null
            var callbackSent = false
            try {
                val photoDeferred = async { takePhotoToMediaStore(stillCapture) }
                val frameDeferred = frameCollector?.let { collector ->
                    async {
                        withTimeoutOrNull(BURST_FRAME_TIMEOUT_MS) {
                            collector.completed.await()
                        }.also { batch ->
                            if (batch == null) releaseBurstCollector(collector)
                        }
                    }
                }
                val photoResult: Result<Uri> = try {
                    Result.success(photoDeferred.await())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    Log.e(TAG, "CameraX ImageCapture failed", error)
                    Result.failure(error)
                }
                mediaUri = photoResult.getOrNull()
                val sourcePath = mediaUri?.let { uri -> copyMediaStorePhotoToCache(uri) }
                    ?.takeIf(String::isNotBlank)
                    ?: throw IllegalStateException(
                        photoResult.exceptionOrNull()?.message
                            ?: "Could not stage the full-resolution CameraX still"
                    )
                val captureDimensions = imageFileDimensions(sourcePath)
                Log.i(
                    SR_TAG,
                    "capture pipeline source=ImageCapture dimensions=${captureDimensions?.first}x${captureDimensions?.second} " +
                        "captureFileBytes=${File(sourcePath).length()} zoomRatio=$zoomRatioAtShutter " +
                        "analysisCropComparison=see burst frame cropRect/sensorCrop logs " +
                        "stillCropEquality=not-assumed path=${File(sourcePath).name}"
                )

                // Run SR directly from the full-resolution ImageCapture file
                // before waiting for or exporting any low-resolution analysis
                // merge. This makes merge success/failure irrelevant to SR.
                if (BuildConfig.DEBUG && SuperResModelSpec.DEBUG_MODEL_TEST && !aiEnhancementRequested) {
                    val testZoom = modelTestZoomLabel(zoomRatioAtShutter)
                    if (testZoom != null) {
                        Log.i(
                            SR_TAG,
                            "MODEL_TEST real capture diagnostics unavailable zoomLevel=$testZoom " +
                                "zoomRatio=$zoomRatioAtShutter reason=AI enhancement is off; " +
                                "no native SR output exists for comparison"
                        )
                    }
                }
                val aiStartNs = System.nanoTime()
                val aiAttempt = if (aiEnhancementRequested) {
                    try {
                        enhanceCapturedImage(sourcePath, zoomRatioAtShutter)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        val reason = "capture-file SR ${error.javaClass.simpleName}: " +
                            (error.message ?: "no detail")
                        val elapsedMs = elapsedDisplayMs(aiStartNs)
                        Log.e(SR_TAG, "SR failed; retaining ordinary ImageCapture still: $reason", error)
                        CaptureImageEnhancement(
                            elapsedMs = elapsedMs,
                            fallbackReason = reason
                        )
                    }
                } else {
                    CaptureImageEnhancement(
                        fallbackReason = "AI enhancement was turned off by the user"
                    )
                }

                // The low-resolution Analysis stream is diagnostic/optional
                // merge input only. It never becomes the SR input or fallback.
                val rawBatch = try {
                    frameDeferred?.await()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    Log.e(SR_TAG, "ImageAnalysis batch unavailable; retaining ImageCapture result", error)
                    null
                }
                if (rawBatch == null) frameCollector?.let(::releaseBurstCollector)
                val selection = rawBatch?.let(::selectBurstFrames)
                val batch = selection?.batch
                val mergeAttempt = if (batch != null) {
                    val mergeStartNs = System.nanoTime()
                    try {
                        processOptionalBurstMerge(batch, captureDimensions)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        val reason = "optional merge/export ${error.javaClass.simpleName}: " +
                            (error.message ?: "no detail")
                        Log.e(SR_TAG, "merge failed; SR result is independent: $reason", error)
                        MergeAttempt(
                            elapsedMs = elapsedDisplayMs(mergeStartNs),
                            error = reason
                        )
                    }
                } else {
                    val reason = selection?.skippedReason ?: when {
                        mergeMode == MergeMode.OFF -> "burst skipped: MergeMode.OFF"
                        imageAnalysis == null -> "burst skipped: ImageAnalysis stream could not be bound"
                        frameCollector == null -> "burst skipped: no burst collector was available"
                        else -> "burst skipped: ImageAnalysis frames did not arrive before timeout"
                    }
                    Log.w(
                        SR_TAG,
                        "merge skipped; SR on capture image source=ImageCapture " +
                            "dimensions=${captureDimensions?.first}x${captureDimensions?.second} reason=$reason"
                    )
                    MergeAttempt(error = reason)
                }

                val fallbackReason = aiAttempt.fallbackReason.orEmpty()
                val captureResult = CaptureResult(
                    sourcePath = sourcePath,
                    mergedPath = mergeAttempt.exportPath.orEmpty(),
                    enhancedPath = aiAttempt.path.orEmpty(),
                    processingMs = mergeAttempt.elapsedMs + aiAttempt.elapsedMs,
                    mergeMs = mergeAttempt.elapsedMs,
                    mergeFallbackReason = mergeAttempt.error.orEmpty(),
                    srMs = aiAttempt.elapsedMs,
                    srBackend = aiAttempt.result?.backend.orEmpty(),
                    srTiles = aiAttempt.result?.tilesProcessed ?: 0,
                    framesUsed = mergeAttempt.framesUsed,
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
                    val savedFile = File(sourcePath)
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
                if (BuildConfig.DEBUG && SuperResModelSpec.DEBUG_MODEL_TEST) {
                    val harnessContext = context
                    if (harnessContext != null) {
                        // Run after the ordinary capture result has been delivered;
                        // the isolated benchmark must not delay or replace it.
                        scope.launch(Dispatchers.IO) {
                            runCatching { DebugModelTestHarness.runOnce(harnessContext) }
                                .onFailure { error ->
                                    Log.e(SR_TAG, "MODEL_TEST harness failed safely after capture", error)
                                }
                        }
                    } else {
                        Log.w(SR_TAG, "MODEL_TEST harness skipped reason=application context unavailable")
                    }
                }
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
                releaseBurstCollector(frameCollector)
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

    private data class SensorFrameMetadata(
        val timestampNs: Long,
        val exposureTimeNs: Long,
        val iso: Int,
        val frameDurationNs: Long,
        val sensorCropRegion: String
    )

    private class AnalysisFrameSlot(
        val yBuffer: ByteBuffer,
        val uBuffer: ByteBuffer,
        val vBuffer: ByteBuffer
    ) {
        var valid = false
        var reserved = false
        var arrivalElapsedNs = 0L
        var timestampNs = 0L
        var width = 0
        var height = 0
        var rotationDegrees = 0
        var yStride = 0
        var yPixelStride = 1
        var uStride = 0
        var uPixelStride = 1
        var vStride = 0
        var vPixelStride = 1
        var exposureTimeNs = 0L
        var iso = 0
        var frameDurationNs = 0L
        var metadataMatched = false
        var sensorCropRegion = ""
        var cropRect = ""
        var zoomRatio = 1.0f
        var sharpnessScore = 0.0
        var copyDurationNs = 0L

        fun asBurstFrame(): BurstFrame = BurstFrame(
            yBuffer = yBuffer,
            uBuffer = uBuffer,
            vBuffer = vBuffer,
            yStride = yStride,
            yPixelStride = yPixelStride,
            uStride = uStride,
            uPixelStride = uPixelStride,
            vStride = vStride,
            vPixelStride = vPixelStride,
            timestampNs = timestampNs,
            width = width,
            height = height,
            exposureTimeNs = exposureTimeNs,
            sensitivityIso = iso,
            frameDurationNs = frameDurationNs,
            sharpnessScore = sharpnessScore,
            metadataMatched = metadataMatched,
            sensorCropRegion = sensorCropRegion,
            cropRect = cropRect,
            zoomRatio = zoomRatio,
            copyDurationNs = copyDurationNs
        )
    }

    private data class BurstBatch(
        val frames: List<BurstFrame>,
        val width: Int,
        val height: Int,
        val rotationDegrees: Int,
        val mirrorHorizontally: Boolean,
        val referenceFrameIndex: Int,
        val requestedMode: MergeMode
    )

    private class BurstCollector(
        val requestedFrames: Int,
        var expectedFrames: Int,
        val mirrorHorizontally: Boolean,
        val mergeMode: MergeMode
    ) {
        val slots = mutableListOf<AnalysisFrameSlot>()
        var width = 0
        var height = 0
        var rotationDegrees = 0
        val completed = CompletableDeferred<BurstBatch>()
    }

    private data class BurstSelectionAttempt(
        val batch: BurstBatch? = null,
        val skippedReason: String? = null
    )

    private fun createBurstCollector(
        mergeMode: MergeMode,
        mirrorHorizontally: Boolean
    ): BurstCollector? = synchronized(burstRingLock) {
        if (mergeMode == MergeMode.OFF) return@synchronized null
        if (activeBurst != null) {
            Log.w(SR_TAG, "burst skipped: another ImageAnalysis capture is still active")
            return@synchronized null
        }
        val recentReference = analysisRingSlots
            .asSequence()
            .filter { it.valid }
            .maxByOrNull { it.arrivalElapsedNs }
        val iso = recentReference?.iso?.takeIf { it > 0 }
        val exposureNs = recentReference?.exposureTimeNs?.takeIf { it > 0L }
        val expectedFrames = adaptiveBurstFrameCount(
            configuredCount = _ui.value.burstCount,
            iso = iso,
            exposureTimeNs = exposureNs,
            zoomRatio = _ui.value.zoomRatio,
            availableSlots = analysisRingSlots.size
        )
        if (expectedFrames < 2) {
            Log.w(
                SR_TAG,
                "burst skipped: memory-bounded ring has fewer than two slots " +
                    "poolSlots=${analysisRingSlots.size} frameBytes=$analysisRingMemoryBytes"
            )
            return@synchronized null
        }

        val collector = BurstCollector(
            requestedFrames = expectedFrames,
            expectedFrames = expectedFrames,
            mirrorHorizontally = mirrorHorizontally,
            mergeMode = mergeMode
        )
        val nowNs = System.nanoTime()
        val recentSlots = analysisRingSlots
            .filter { slot ->
                slot.valid && !slot.reserved && nowNs - slot.arrivalElapsedNs <=
                    TimeUnit.MILLISECONDS.toNanos(BurstCaptureConfig.RECENT_FRAME_WINDOW_MS) &&
                    (recentReference == null ||
                        (slot.width == recentReference.width && slot.height == recentReference.height &&
                            slot.rotationDegrees == recentReference.rotationDegrees))
            }
            .sortedByDescending { it.arrivalElapsedNs }
        val preCaptureLimit = minOf(expectedFrames / 2, (analysisRingSlots.size - 1).coerceAtLeast(0))
        val preCaptureSlots = recentSlots.take(preCaptureLimit).sortedBy { it.arrivalElapsedNs }
        preCaptureSlots.forEach { slot ->
            slot.reserved = true
            collector.slots += slot
        }
        preCaptureSlots.firstOrNull()?.let { first ->
            collector.width = first.width
            collector.height = first.height
            collector.rotationDegrees = first.rotationDegrees
        }
        activeBurst = collector
        Log.i(
            SR_TAG,
            "burst plan mode=$mergeMode effectiveMode=${if (mergeMode == MergeMode.SIMPLE) "SIMPLE" else "SIMPLE-baseline"} " +
                "requestedFrames=$expectedFrames preCaptureFrames=${preCaptureSlots.size} " +
                "poolSlots=${analysisRingSlots.size} poolBytes=$analysisRingMemoryBytes " +
                "iso=${iso ?: "unavailable"} exposureNs=${exposureNs ?: "unavailable"} " +
                "zoom=${_ui.value.zoomRatio}; post-shutter frames will fill remaining slots"
        )
        collector
    }

    private fun selectBurstFrames(batch: BurstBatch): BurstSelectionAttempt {
        val selection = selectSharpFrames(batch.frames.map { it.sharpnessScore })
        if (selection.referenceIndex < 0) {
            val reason = "burst skipped: no frame had a measurable Y-plane sharpness score"
            batch.frames.forEachIndexed { index, frame ->
                Log.w(
                    SR_TAG,
                    "frame selection index=$index selected=false reason=no measurable Y sharpness " +
                        "score=${frame.sharpnessScore} timestampNs=${frame.timestampNs}"
                )
            }
            return BurstSelectionAttempt(skippedReason = reason)
        }
        val selectedSet = selection.selectedIndices.toSet()
        batch.frames.forEachIndexed { index, frame ->
            val status = when {
                index == selection.referenceIndex -> "reference"
                index in selectedSet -> "selected"
                else -> "rejected"
            }
            val reason = selection.rejectionReasons[index]
                ?: if (index == selection.referenceIndex) "highest Y sharpness" else "at least 60% of best"
            Log.i(
                SR_TAG,
                "frame selection index=$index result=$status reason=$reason " +
                    "sharpness=${"%.3f".format(frame.sharpnessScore)} " +
                    "dimensions=${frame.width}x${frame.height} timestampNs=${frame.timestampNs} " +
                    "exposureNs=${frame.exposureTimeNs} iso=${frame.sensitivityIso} " +
                    "frameDurationNs=${frame.frameDurationNs} metadataMatched=${frame.metadataMatched} " +
                    "ringCopyMs=${frame.copyDurationNs / 1_000_000.0} " +
                    "strides=Y:${frame.yStride}/${frame.yPixelStride},U:${frame.uStride}/${frame.uPixelStride}," +
                    "V:${frame.vStride}/${frame.vPixelStride} cropRect=${frame.cropRect} " +
                    "sensorCrop=${frame.sensorCropRegion.ifBlank { "unknown" }} zoom=${frame.zoomRatio}"
            )
        }
        if (selection.selectedIndices.size < 2) {
            val reason = "burst skipped: only ${selection.selectedIndices.size} frame(s) met the 60% sharpness threshold; need at least 2"
            Log.w(SR_TAG, reason)
            return BurstSelectionAttempt(skippedReason = reason)
        }
        val selectedFrames = selection.selectedIndices.map(batch.frames::get)
        Log.i(
            SR_TAG,
            "frame selection complete input=${batch.frames.size} selected=${selectedFrames.size} " +
                "referenceInputIndex=${selection.referenceIndex} nativeReferenceIndex=0 " +
                "minSharpnessRatio=${BurstCaptureConfig.MIN_SHARPNESS_RATIO}"
        )
        return BurstSelectionAttempt(
            batch = batch.copy(frames = selectedFrames, referenceFrameIndex = 0)
        )
    }

    private fun onImageProxy(proxy: ImageProxy) {
        try {
            if (BurstCaptureConfig.mergeMode == MergeMode.OFF) return
            val nowNs = System.nanoTime()
            val planes = proxy.planes
            if (proxy.format != ImageFormat.YUV_420_888 || planes.size != 3 ||
                proxy.width <= 0 || proxy.height <= 0 || (proxy.width and 1) != 0 ||
                (proxy.height and 1) != 0
            ) {
                Log.w(
                    SR_TAG,
                    "burst skipped: invalid ImageAnalysis YUV frame format=${proxy.format} " +
                        "planes=${planes.size} dimensions=${proxy.width}x${proxy.height}"
                )
                return
            }
            synchronized(burstRingLock) {
                if (nowNs - lastAnalysisSampleNs < TimeUnit.MILLISECONDS.toNanos(BurstCaptureConfig.SAMPLE_INTERVAL_MS)) {
                    return
                }
                if (!ensureAnalysisRingLocked(proxy, planes)) return
                val slot = nextWritableRingSlotLocked()
                if (slot == null) {
                    if (nowNs - lastRingFullLogNs >= TimeUnit.SECONDS.toNanos(1)) {
                        lastRingFullLogNs = nowNs
                        Log.w(SR_TAG, "burst ring full: all ${analysisRingSlots.size} slots are reserved for the active capture")
                    }
                    return
                }
                val planeCopyStartNs = System.nanoTime()
                val ySource = planes[0].buffer.duplicate()
                val uSource = planes[1].buffer.duplicate()
                val vSource = planes[2].buffer.duplicate()
                if (!copyPlaneToSlot(ySource, slot.yBuffer) ||
                    !copyPlaneToSlot(uSource, slot.uBuffer) ||
                    !copyPlaneToSlot(vSource, slot.vBuffer)
                ) {
                    Log.w(SR_TAG, "burst skipped: YUV plane exceeded preallocated ring slot; current frame not retained")
                    return
                }

                slot.copyDurationNs = System.nanoTime() - planeCopyStartNs
                val sensorMetadata = synchronized(captureResultLock) {
                    captureResultsByTimestamp.remove(proxy.imageInfo.timestamp)
                }
                slot.valid = true
                slot.arrivalElapsedNs = nowNs
                slot.timestampNs = proxy.imageInfo.timestamp
                slot.width = proxy.width
                slot.height = proxy.height
                slot.rotationDegrees = proxy.imageInfo.rotationDegrees
                slot.yStride = planes[0].rowStride
                slot.yPixelStride = planes[0].pixelStride
                slot.uStride = planes[1].rowStride
                slot.uPixelStride = planes[1].pixelStride
                slot.vStride = planes[2].rowStride
                slot.vPixelStride = planes[2].pixelStride
                slot.exposureTimeNs = sensorMetadata?.exposureTimeNs ?: 0L
                slot.iso = sensorMetadata?.iso ?: 0
                slot.frameDurationNs = sensorMetadata?.frameDurationNs ?: 0L
                slot.metadataMatched = sensorMetadata != null
                slot.sensorCropRegion = sensorMetadata?.sensorCropRegion.orEmpty()
                slot.cropRect = proxy.cropRect.toShortString()
                slot.zoomRatio = _ui.value.zoomRatio
                slot.sharpnessScore = varianceOfLaplacianY(
                    slot.yBuffer,
                    slot.width,
                    slot.height,
                    slot.yStride,
                    slot.yPixelStride
                )
                slot.reserved = false
                lastAnalysisSampleNs = nowNs

                val sizeKey = "${proxy.width}x${proxy.height}"
                if (lastLoggedAnalysisSize != sizeKey) {
                    lastLoggedAnalysisSize = sizeKey
                    Log.i(
                        SR_TAG,
                        "ImageAnalysis ring active size=$sizeKey slots=${analysisRingSlots.size} " +
                            "poolBytes=$analysisRingMemoryBytes perFrameYuvBytes=${analysisRingPlaneCapacities.sum()} " +
                            "yStride=${planes[0].rowStride}/${planes[0].pixelStride} " +
                            "uStride=${planes[1].rowStride}/${planes[1].pixelStride} " +
                            "vStride=${planes[2].rowStride}/${planes[2].pixelStride}"
                    )
                }

                val collector = activeBurst ?: return
                if (collector.completed.isCompleted) return
                if (collector.width == 0) {
                    collector.width = slot.width
                    collector.height = slot.height
                    collector.rotationDegrees = slot.rotationDegrees
                }
                if (collector.width != slot.width || collector.height != slot.height ||
                    collector.rotationDegrees != slot.rotationDegrees
                ) {
                    Log.w(SR_TAG, "burst frame rejected: dimensions/rotation changed within capture")
                    return
                }
                slot.reserved = true
                collector.slots += slot
                Log.i(
                    SR_TAG,
                    "burst frame collected index=${collector.slots.lastIndex} timestampNs=${slot.timestampNs} " +
                        "dimensions=${slot.width}x${slot.height} iso=${slot.iso} exposureNs=${slot.exposureTimeNs} " +
                        "frameDurationNs=${slot.frameDurationNs} metadataMatched=${slot.metadataMatched} " +
                        "copyMs=${slot.copyDurationNs / 1_000_000.0} " +
                        "sharpness=${"%.3f".format(slot.sharpnessScore)} cropRect=${slot.cropRect} " +
                        "sensorCrop=${slot.sensorCropRegion.ifBlank { "unknown" }} zoom=${slot.zoomRatio}"
                )
                if (collector.slots.size >= collector.expectedFrames) completeBurstCollectorLocked(collector)
            }
        } catch (error: Throwable) {
            failActiveBurst(error)
            Log.e(
                SR_TAG,
                "Could not retain CameraX ImageAnalysis frame; capture still remains the fallback: " +
                    (error.message ?: error.javaClass.simpleName),
                error
            )
        } finally {
            proxy.close()
        }
    }

    private fun ensureAnalysisRingLocked(proxy: ImageProxy, planes: Array<ImageProxy.PlaneProxy>): Boolean {
        val sources = planes.map { it.buffer.duplicate() }
        val capacities = IntArray(3) { sources[it].remaining() }
        if (capacities.any { it <= 0 }) {
            Log.w(SR_TAG, "burst skipped: ImageAnalysis supplied an empty YUV plane")
            return false
        }
        val hasActiveReservations = analysisRingSlots.any { it.reserved }
        val geometryChanged = analysisRingWidth != 0 &&
            (analysisRingWidth != proxy.width || analysisRingHeight != proxy.height)
        val planeGrew = analysisRingPlaneCapacities.size == 3 &&
            capacities.indices.any { capacities[it] > analysisRingPlaneCapacities[it] }
        if (analysisRingSlots.isNotEmpty() && (geometryChanged || planeGrew)) {
            if (hasActiveReservations) {
                Log.w(SR_TAG, "burst skipped: ImageAnalysis geometry/stride changed while ring slots were reserved")
                return false
            }
            resetAnalysisRingLocked()
        }
        if (analysisRingSlots.isNotEmpty()) return true

        val bytesPerFrame = capacities.sumOf { it.toLong() }
        if (bytesPerFrame <= 0L) return false
        val slotCount = minOf(
            BurstCaptureConfig.MAX_FRAMES.toLong(),
            BurstCaptureConfig.MAX_RING_BUFFER_BYTES / bytesPerFrame
        ).toInt()
        if (slotCount < 2) {
            Log.e(
                SR_TAG,
                "burst skipped: YUV frame needs ${bytesPerFrame}B; ring budget=" +
                    "${BurstCaptureConfig.MAX_RING_BUFFER_BYTES}B permits fewer than two frames"
            )
            failActiveBurstLocked(IllegalStateException("burst skipped: ring memory budget permits fewer than two frames"))
            return false
        }
        try {
            repeat(slotCount) {
                analysisRingSlots += AnalysisFrameSlot(
                    yBuffer = ByteBuffer.allocateDirect(capacities[0]),
                    uBuffer = ByteBuffer.allocateDirect(capacities[1]),
                    vBuffer = ByteBuffer.allocateDirect(capacities[2])
                )
            }
        } catch (error: OutOfMemoryError) {
            resetAnalysisRingLocked()
            Log.e(SR_TAG, "burst skipped: unable to allocate pooled YUV ring buffers", error)
            failActiveBurstLocked(IllegalStateException("burst skipped: YUV ring allocation failed", error))
            return false
        }
        analysisRingWidth = proxy.width
        analysisRingHeight = proxy.height
        analysisRingPlaneCapacities = capacities
        analysisRingMemoryBytes = bytesPerFrame * slotCount
        analysisRingWriteIndex = 0
        val collector = activeBurst
        if (collector != null) {
            collector.expectedFrames = minOf(collector.requestedFrames, slotCount)
            if (collector.expectedFrames < 2) {
                failActiveBurstLocked(IllegalStateException("burst skipped: fewer than two pooled frames fit the memory budget"))
                return false
            }
        }
        Log.i(
            SR_TAG,
            "burst ring allocated dimensions=${proxy.width}x${proxy.height} slots=$slotCount " +
                "bytes=$analysisRingMemoryBytes budget=${BurstCaptureConfig.MAX_RING_BUFFER_BYTES}"
        )
        return true
    }

    private fun copyPlaneToSlot(source: ByteBuffer, destination: ByteBuffer): Boolean {
        if (source.remaining() > destination.capacity()) return false
        destination.clear()
        destination.put(source)
        destination.flip()
        return true
    }

    private fun nextWritableRingSlotLocked(): AnalysisFrameSlot? {
        if (analysisRingSlots.isEmpty()) return null
        repeat(analysisRingSlots.size) {
            val index = analysisRingWriteIndex % analysisRingSlots.size
            analysisRingWriteIndex = (index + 1) % analysisRingSlots.size
            val slot = analysisRingSlots[index]
            if (!slot.reserved) return slot
        }
        return null
    }

    private fun completeBurstCollectorLocked(collector: BurstCollector) {
        if (collector.slots.size < 2) {
            failActiveBurstLocked(IllegalStateException("burst skipped: fewer than two frames collected"))
            return
        }
        val frameList = collector.slots.map { it.asBurstFrame() }
        val batch = BurstBatch(
            frames = frameList,
            width = collector.width,
            height = collector.height,
            rotationDegrees = collector.rotationDegrees,
            mirrorHorizontally = collector.mirrorHorizontally,
            referenceFrameIndex = 0,
            requestedMode = collector.mergeMode
        )
        if (activeBurst === collector) activeBurst = null
        collector.completed.complete(batch)
        Log.i(
            SR_TAG,
            "burst ring snapshot complete frames=${frameList.size}/${collector.expectedFrames} " +
                "dimensions=${batch.width}x${batch.height} rotation=${batch.rotationDegrees} " +
                "mode=${batch.requestedMode} referenceCandidate=sharpest-Y-pending"
        )
    }

    private fun failActiveBurst(error: Throwable) {
        synchronized(burstRingLock) { failActiveBurstLocked(error) }
    }

    private fun failActiveBurstLocked(error: Throwable) {
        val collector = activeBurst ?: return
        activeBurst = null
        collector.slots.forEach { it.reserved = false }
        collector.slots.clear()
        collector.completed.completeExceptionally(error)
    }

    private fun cancelActiveBurst(reason: String) {
        synchronized(burstRingLock) {
            val collector = activeBurst ?: return
            Log.w(SR_TAG, "burst cancelled reason=$reason")
            failActiveBurstLocked(IllegalStateException("burst skipped: $reason"))
        }
    }

    private fun releaseBurstCollector(collector: BurstCollector?) {
        if (collector == null) return
        synchronized(burstRingLock) {
            if (activeBurst === collector) activeBurst = null
            collector.slots.forEach { it.reserved = false }
            collector.slots.clear()
        }
    }

    private fun resetAnalysisRingLocked() {
        analysisRingSlots.clear()
        analysisRingWidth = 0
        analysisRingHeight = 0
        analysisRingPlaneCapacities = IntArray(0)
        analysisRingMemoryBytes = 0L
        analysisRingWriteIndex = 0
        lastAnalysisSampleNs = 0L
        lastLoggedAnalysisSize = ""
        lastRingFullLogNs = 0L
    }

    @Volatile private var srInitialized = false

    private data class MergeAttempt(
        val framesUsed: Int = 0,
        val elapsedMs: Long = 0L,
        val error: String? = null,
        val exportPath: String? = null
    )

    private data class CaptureImageEnhancement(
        val path: String? = null,
        val elapsedMs: Long = 0L,
        val result: ImageFileSuperResResult? = null,
        val fallbackReason: String? = null
    )

    /** Returns null when an NCNN engine is ready, otherwise a diagnostic reason. */
    private suspend fun ensureSuperResInitialized(): String? {
        val ctx = context ?: run {
            val reason = "Application context is unavailable"
            Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason")
            return reason
        }
        return withContext(Dispatchers.IO) {
            if (!SuperResModelRegistry.registryEnabled) {
                val reason = "SR model registry is disabled"
                Log.w(REGISTRY_TAG, "model resolution skipped reason=$reason")
                return@withContext reason
            }
            val model = SuperResModelRegistry.defaultModel
            if (model.verificationStatus != SuperResModelStatus.VERIFIED) {
                val reason = model.rejectionReason
                    ?: "model ${model.id} status=${model.verificationStatus.name}"
                Log.e(REGISTRY_TAG, "model unavailable id=${model.id} status=${model.verificationStatus.name} reason=$reason")
                return@withContext reason
            }
            if (srInitialized) {
                Log.i(SR_TAG, "ensureSuperResInitialized: ok=true model=${model.id} backend=already-initialized")
                return@withContext null
            }
            if (!NativeBridge.isLoaded()) {
                val reason = "Native library/pipeline is not loaded"
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false model=${model.id} reason=$reason")
                return@withContext reason
            }
            val modelRoot = File(ctx.cacheDir, "magiccam_sr")
            val modelDir = File(modelRoot, model.id)
            if (!modelDir.isDirectory && !modelDir.mkdirs()) {
                val reason = "Could not create model cache directory ${modelDir.absolutePath}"
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false model=${model.id} reason=$reason")
                return@withContext reason
            }

            Log.i(
                REGISTRY_TAG,
                "model selected id=${model.id} status=${model.verificationStatus.name} " +
                    "tier=${model.tier.name} scale=${model.scale} " +
                    "recommendedTileSize=${model.recommendedTileSize} " +
                    "channels=${model.inputChannels}->${model.outputChannels} " +
                    "normalization=${model.inputNormalization} source=${model.source} " +
                    "license=${model.license}"
            )
            val paramFile = File(modelDir, model.paramFile)
            val binFile = File(modelDir, model.binFile)
            val initStartNs = System.nanoTime()
            try {
                val (paramBytes, paramSha) = copyAssetToFile(
                    assetPath = model.paramAssetPath,
                    dest = paramFile,
                    expectedSizeHintBytes = model.paramSizeHintBytes,
                    expectedSha256 = model.paramSha256,
                    expectedMagic = model.paramMagic
                )
                val (binBytes, binSha) = copyAssetToFile(
                    assetPath = model.binAssetPath,
                    dest = binFile,
                    expectedSizeHintBytes = model.binSizeHintBytes,
                    expectedSha256 = model.binSha256
                )
                Log.i(
                    SR_TAG,
                    "model assets ready id=${model.id} " +
                        "param=${model.paramFile}[expectedSizeBytes=${model.paramSizeHintBytes} " +
                        "actualSizeBytes=$paramBytes expectedSha256=${model.paramSha256} " +
                        "actualSha256=$paramSha magic=${model.paramMagic}]; " +
                        "bin=${model.binFile}[expectedSizeBytes=${model.binSizeHintBytes} " +
                        "actualSizeBytes=$binBytes expectedSha256=${model.binSha256} actualSha256=$binSha]"
                )

                fun initialize(useGpu: Boolean): Boolean = NativeBridge.initSuperRes(
                    modelDir = modelDir.absolutePath,
                    paramName = model.paramFile,
                    binName = model.binFile,
                    inputBlobName = model.inputBlob,
                    outputBlobName = model.outputBlob,
                    scale = model.scale,
                    tileSize = model.tileSize,
                    overlap = model.overlap,
                    numThreads = model.numThreads,
                    useGpu = useGpu,
                    maxOutputPixels = model.maxOutputPixels,
                    claheClip = model.claheClip,
                    claheGrid = model.claheGrid,
                    sharpenAmount = model.sharpenAmount
                )

                if (initialize(model.useGpu)) {
                    srInitialized = true
                    Log.i(
                        REGISTRY_TAG,
                        "model verified id=${model.id} status=${model.verificationStatus.name} " +
                            "selfTest=passed param=${model.paramAssetPath} bin=${model.binAssetPath}"
                    )
                    val requestedBackend = if (model.useGpu) "vulkan-requested" else "cpu"
                    Log.i(
                        SR_TAG,
                        "ensureSuperResInitialized: ok=true model=${model.id} backend=$requestedBackend " +
                            "selfTest=64x64->${64 * model.scale}x${64 * model.scale} passed " +
                            "scale=${model.scale} tile=${model.tileSize} overlap=${model.overlap} " +
                            "elapsedMs=${(System.nanoTime() - initStartNs) / 1_000_000L}"
                    )
                    null
                } else {
                    val primaryFailure = NativeBridge.lastSuperResError()
                        ?: "${if (model.useGpu) "Vulkan" else "CPU"}-requested NCNN initialization failed without details"
                    if (model.useGpu) {
                        Log.w(SR_TAG, "Vulkan init failed: $primaryFailure; retrying NCNN initialization on CPU")
                    }
                    if (model.useGpu && initialize(useGpu = false)) {
                        srInitialized = true
                        Log.i(
                            REGISTRY_TAG,
                            "model verified id=${model.id} status=${model.verificationStatus.name} " +
                                "selfTest=passed backend=cpu-fallback"
                        )
                        Log.w(
                            SR_TAG,
                            "ensureSuperResInitialized: ok=true model=${model.id} backend=cpu fallbackFrom=vulkan " +
                                "selfTest=64x64->${64 * model.scale}x${64 * model.scale} passed; " +
                                "scale=${model.scale} tile=${model.tileSize} overlap=${model.overlap} " +
                                "elapsedMs=${(System.nanoTime() - initStartNs) / 1_000_000L}"
                        )
                        null
                    } else {
                        srInitialized = false
                        val reason = if (model.useGpu) {
                            val cpuFailure = NativeBridge.lastSuperResError()
                                ?: "CPU NCNN initialization failed without details"
                            "Vulkan initialization failed: $primaryFailure; CPU initialization failed: $cpuFailure"
                        } else {
                            "CPU initialization failed: $primaryFailure"
                        }
                        val rejected = SuperResModelRegistry.reject(model.id, reason)
                        Log.e(
                            REGISTRY_TAG,
                            "model rejected id=${rejected.id} status=${rejected.verificationStatus.name} " +
                                "reason=${rejected.rejectionReason}"
                        )
                        Log.e(SR_TAG, "ensureSuperResInitialized: ok=false model=${model.id} reason=$reason")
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
                val rejected = SuperResModelRegistry.reject(model.id, reason)
                Log.e(
                    REGISTRY_TAG,
                    "model rejected id=${rejected.id} status=${rejected.verificationStatus.name} " +
                        "reason=${rejected.rejectionReason}",
                    error
                )
                Log.e(SR_TAG, "ensureSuperResInitialized: ok=false reason=$reason", error)
                reason
            } catch (error: Throwable) {
                srInitialized = false
                val reason = "Model initialization failed with ${error.javaClass.simpleName}: " +
                    (error.message ?: "no detail")
                val rejected = SuperResModelRegistry.reject(model.id, reason)
                Log.e(
                    REGISTRY_TAG,
                    "model rejected id=${rejected.id} status=${rejected.verificationStatus.name} " +
                        "reason=${rejected.rejectionReason}",
                    error
                )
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
                check(!requireNonEmpty || copiedBytes > 0L) {
                    "empty model asset: $assetPath"
                }
                check(sizeMatches) {
                    "model asset size mismatch asset=$assetPath " +
                        "expected=$expectedSizeHintBytes actual=$copiedBytes"
                }
                check(hashMatches) {
                    "model asset SHA-256 mismatch asset=$assetPath " +
                        "expected=$expectedSha256 actual=$actualSha256"
                }
                check(expectedMagic == null || actualMagic == expectedMagic) {
                    "NCNN param magic mismatch asset=$assetPath " +
                        "expected=$expectedMagic actual=$actualMagic"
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

    private fun elapsedDisplayMs(startNs: Long): Long {
        val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        if (elapsedNs == 0L) return 0L
        return ((elapsedNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
    }

    /** Best-effort analysis merge/export; it never becomes the SR input. */
    private suspend fun processOptionalBurstMerge(
        batch: BurstBatch,
        captureDimensions: Pair<Int, Int>?
    ): MergeAttempt {
        val startNs = System.nanoTime()
        val frameCount = batch.frames.size
        var exportFile: File? = null
        var keepExport = false
        fun skipped(
            reason: String,
            elapsedMs: Long = elapsedDisplayMs(startNs)
        ): MergeAttempt {
            exportFile?.let { runCatching { it.delete() } }
            Log.w(
                SR_TAG,
                "merge skipped, SR on capture image source=ImageCapture " +
                    "dimensions=${captureDimensions?.first}x${captureDimensions?.second} " +
                    "analysis=${batch.width}x${batch.height} frames=$frameCount reason=$reason"
            )
            return MergeAttempt(elapsedMs = elapsedMs, error = reason)
        }

        if (frameCount < 2) return skipped("burst skipped: native merge requires at least two selected frames")
        if (batch.requestedMode == MergeMode.OFF) return skipped("burst skipped: MergeMode.OFF")
        if (!NativeBridge.isLoaded()) {
            return skipped("native bridge is not loaded")
        }
        if (batch.requestedMode != MergeMode.SIMPLE) {
            Log.w(
                SR_TAG,
                "merge mode requested=${batch.requestedMode} is staged for a later phase; " +
                    "executing current SIMPLE baseline only"
            )
        }

        Log.i(
            SR_TAG,
            "merge optional input source=ImageAnalysis YUV=${batch.width}x${batch.height} " +
                "frames=$frameCount referenceIndex=${batch.referenceFrameIndex} mode=${batch.requestedMode} " +
                "captureSource=ImageCapture captureDimensions=${captureDimensions?.first}x${captureDimensions?.second} " +
                "mergeResultUsedForSR=false"
        )
        val jobId = try {
            NativeBridge.submitBurst(
                batch.width,
                batch.height,
                batch.frames,
                referenceFrameIndex = batch.referenceFrameIndex
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return skipped(
                "burst submission ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
            )
        } finally {
            // Native copies the plane bytes synchronously; reserved pool slots
            // remain protected until captureBurst releases this batch.
        }
        if (jobId < 0) {
            return skipped(
                "burst submission failed: ${NativeBridge.lastBurstSubmitError() ?: "native rejected frames"}"
            )
        }

        try {
            val merge = try {
                NativeBridge.alignAndMerge(jobId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                return skipped(
                    "alignAndMerge ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
                )
            } ?: return skipped(
                "alignAndMerge returned no result: ${NativeBridge.lastSuperResError() ?: "no detail"}"
            )
            if (merge.fallback == 2) {
                return skipped(
                    merge.error?.takeIf(String::isNotBlank)
                        ?: NativeBridge.lastSuperResError()
                        ?: "merge produced no image"
                )
            }

            val ctx = context ?: return skipped("application context is unavailable for merge export")
            exportFile = File(
                ctx.cacheDir,
                "magiccam_merge_${System.currentTimeMillis()}_${System.nanoTime()}.jpg"
            )
            if (exportFile!!.exists() && !exportFile!!.delete()) {
                return skipped("could not clear the previous merged JPEG")
            }
            val exported = try {
                NativeBridge.exportMergedImageFile(
                    jobId = jobId,
                    outputPath = exportFile!!.absolutePath,
                    jpegQuality = 92,
                    rotationDegrees = batch.rotationDegrees,
                    mirrorHorizontally = batch.mirrorHorizontally
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                return skipped(
                    "merged JPEG export ${error.javaClass.simpleName}: " +
                        (error.message ?: "no detail")
                )
            } ?: return skipped(
                "merged JPEG export returned no result: " +
                    (NativeBridge.lastSuperResError() ?: "no detail")
            )
            if (!exported.ok) {
                return skipped(
                    exported.error?.takeIf(String::isNotBlank)
                        ?: "native merge export failed without a reason"
                )
            }
            if (!exportFile!!.isFile || exportFile!!.length() <= 0L) {
                return skipped("native merge export reported success but wrote no JPEG")
            }
            val exportedDimensions = imageFileDimensions(exportFile!!.absolutePath)
            if (exportedDimensions == null ||
                exportedDimensions.first != exported.width ||
                exportedDimensions.second != exported.height ||
                exportFile!!.length() != exported.bytes
            ) {
                return skipped(
                    "merged JPEG dimensions/size validation failed " +
                        "native=${exported.width}x${exported.height}/${exported.bytes} " +
                        "file=${exportedDimensions?.first}x${exportedDimensions?.second}/${exportFile!!.length()}"
                )
            }

            val elapsedMs = elapsedDisplayMs(startNs)
            val partialFallbackReason = if (merge.fallback == 1) {
                merge.error?.takeIf(String::isNotBlank)
                    ?: "merge exported the single best ImageAnalysis frame"
            } else {
                null
            }
            keepExport = true
            Log.i(
                SR_TAG,
                "merge optional export completed job=$jobId framesUsed=${merge.framesUsed} " +
                    "fallback=${merge.fallback} nativeMergeMs=${"%.3f".format(merge.totalMs)} " +
                    "nativeExportMs=${"%.3f".format(exported.totalMs)} wallMs=$elapsedMs " +
                    "dimensions=${exported.width}x${exported.height} bytes=${exported.bytes} " +
                    "resultStored=true resultExported=true resultUsedForSR=false " +
                    "rotation=${batch.rotationDegrees} mirrored=${batch.mirrorHorizontally} " +
                    "path=${exportFile!!.absolutePath}"
            )
            return MergeAttempt(
                framesUsed = merge.framesUsed,
                elapsedMs = elapsedMs,
                error = partialFallbackReason,
                exportPath = exportFile!!.absolutePath
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return skipped(
                "merge/export failed ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
            )
        } finally {
            if (!keepExport) exportFile?.let { runCatching { it.delete() } }
            runCatching { NativeBridge.releaseJob(jobId) }
                .onFailure { error ->
                    Log.e(SR_TAG, "optional merge job release failed job=$jobId", error)
                }
        }
    }

    /** Run x4 tiled SR from the staged, original ImageCapture JPEG into a file. */
    private suspend fun enhanceCapturedImage(
        sourcePath: String,
        zoomRatioAtCapture: Float
    ): CaptureImageEnhancement {
        val startNs = System.nanoTime()
        val model = SuperResModelRegistry.defaultModel
        val modelTestZoom = if (BuildConfig.DEBUG && SuperResModelSpec.DEBUG_MODEL_TEST) {
            modelTestZoomLabel(zoomRatioAtCapture)
        } else {
            null
        }
        val runModelTestCaptureDiagnostics = modelTestZoom != null
        if (BuildConfig.DEBUG && SuperResModelSpec.DEBUG_MODEL_TEST && modelTestZoom == null) {
            Log.i(
                SR_TAG,
                "MODEL_TEST real capture diagnostics skipped zoomRatio=$zoomRatioAtCapture " +
                    "reason=only captures near 1x, 5x, and 10x are sampled"
            )
        }
        var outputFile: File? = null
        fun failed(reason: String): CaptureImageEnhancement {
            outputFile?.let { runCatching { it.delete() } }
            val elapsedMs = elapsedDisplayMs(startNs)
            Log.e(
                SR_TAG,
                "capture-file SR fallback source=ImageCapture path=${File(sourcePath).name} " +
                    "elapsedMs=$elapsedMs reason=$reason"
            )
            if (runModelTestCaptureDiagnostics) {
                Log.w(
                    SR_TAG,
                    "MODEL_TEST real capture diagnostics unavailable zoomLevel=$modelTestZoom " +
                        "zoomRatio=$zoomRatioAtCapture reason=$reason"
                )
            }
            return CaptureImageEnhancement(
                elapsedMs = elapsedMs,
                fallbackReason = reason
            )
        }

        if (!SuperResModelRegistry.registryEnabled) {
            val reason = "SR model registry is disabled"
            Log.w(REGISTRY_TAG, "SR capture skipped reason=$reason")
            return failed(reason)
        }
        if (model.verificationStatus != SuperResModelStatus.VERIFIED) {
            val reason = model.rejectionReason
                ?: "model ${model.id} status=${model.verificationStatus.name}"
            return failed(reason)
        }
        if (!NativeBridge.isLoaded()) {
            srInitialized = false
            return failed("Native library/pipeline is not loaded")
        }
        _ui.update { it.copy(processingState = ProcessingState.EnhancingAI) }
        val initFailure = try {
            ensureSuperResInitialized()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return failed(
                "NCNN initialization threw ${error.javaClass.simpleName}: " +
                    (error.message ?: "no detail")
            )
        }
        if (initFailure != null) return failed("NCNN initialization failed: $initFailure")

        val ctx = context ?: return failed("Application context is unavailable")
        val requestDebugArtifacts = BuildConfig.DEBUG && (DEBUG_SR || runModelTestCaptureDiagnostics)
        val debugDirectory = if (requestDebugArtifacts) {
            runCatching {
                val timestamp = "${System.currentTimeMillis()}_${System.nanoTime()}"
                val directory = if (runModelTestCaptureDiagnostics) {
                    val root = ctx.getExternalFilesDir("model_test")
                        ?: File(ctx.filesDir, "model_test")
                    File(root, "captures/${modelTestZoom}_$timestamp")
                } else {
                    File(ctx.cacheDir, "sr_debug/$timestamp")
                }
                directory.also {
                    if (!it.mkdirs() && !it.isDirectory) {
                        throw IllegalStateException("Could not create SR debug directory")
                    }
                }
            }.onFailure { error ->
                Log.w(
                    SR_TAG,
                    "debug SR artifacts disabled for this capture: ${error.message ?: error.javaClass.simpleName}",
                    error
                )
            }.getOrNull()
        } else {
            null
        }
        val debugSr = debugDirectory != null
        if (runModelTestCaptureDiagnostics && !debugSr) {
            Log.w(
                SR_TAG,
                "MODEL_TEST real capture diagnostics disabled zoomLevel=$modelTestZoom " +
                    "reason=diagnostic directory could not be created"
            )
        }
        val captureFileBytes = File(sourcePath).length()
        Log.i(
            SR_TAG,
            "capture-file SR request zoomRatio=$zoomRatioAtCapture captureFileBytes=$captureFileBytes " +
                "DEBUG_SR=$debugSr MODEL_TEST_CAPTURE=$runModelTestCaptureDiagnostics " +
                "debugDirectory=${debugDirectory?.absolutePath ?: "disabled"} worker=Dispatchers.IO"
        )
        outputFile = File(
            ctx.cacheDir,
            "magiccam_sr_${System.currentTimeMillis()}_${System.nanoTime()}.jpg"
        )
        if (outputFile!!.exists() && !outputFile!!.delete()) {
            return failed("could not clear the previous enhanced output file")
        }

        val result = try {
            NativeBridge.runSuperResolutionFile(
                inputPath = sourcePath,
                outputPath = outputFile!!.absolutePath,
                maxOutputPixels = model.captureRoiMaxOutputPixels,
                debugSr = debugSr,
                debugDirectory = debugDirectory?.absolutePath.orEmpty(),
                zoomRatio = zoomRatioAtCapture
            )
        } catch (error: CancellationException) {
            outputFile?.let { runCatching { it.delete() } }
            throw error
        } catch (error: Throwable) {
            return failed(
                "capture-file NCNN threw ${error.javaClass.simpleName}: " +
                    (error.message ?: "no detail")
            )
        }
        if (result == null || !result.ok) {
            val reason = result?.error?.takeIf(String::isNotBlank)
                ?: NativeBridge.lastSuperResError()
                ?: "native capture-file inference returned no result"
            return failed(reason)
        }
        if (!outputFile!!.isFile || outputFile!!.length() <= 0L) {
            return failed("native SR reported success but wrote no enhanced JPEG")
        }

        val savedDimensions = imageFileDimensions(outputFile!!.absolutePath)
        if (savedDimensions == null ||
            savedDimensions.first != result.fileOutputWidth ||
            savedDimensions.second != result.fileOutputHeight
        ) {
            return failed(
                "enhanced JPEG dimension validation failed native=${result.fileOutputWidth}x${result.fileOutputHeight} " +
                    "file=${savedDimensions?.first}x${savedDimensions?.second}"
            )
        }
        Log.i(
            SR_TAG,
            "capture-file SR saved source=ImageCapture input=${result.inputWidth}x${result.inputHeight} " +
                "roi=${result.roiX},${result.roiY},${result.roiWidth},${result.roiHeight} " +
                "modelOutput=${result.modelOutputWidth}x${result.modelOutputHeight} " +
                "fileOutput=${result.fileOutputWidth}x${result.fileOutputHeight} " +
                "jpegBounds=${savedDimensions?.first}x${savedDimensions?.second} " +
                "model=${model.id} scale=${model.scale} tiles=${result.tilesProcessed} " +
                "tileMs=${"%.3f".format(result.tileMs)} encodeMs=${"%.3f".format(result.encodeMs)} " +
                "nativeTotalMs=${"%.3f".format(result.totalMs)} " +
                "wallMs=${elapsedDisplayMs(startNs)} backend=${result.backend} " +
                "strategy=center-ROI-composited-to-full-frame bytes=${outputFile!!.length()} " +
                "path=${outputFile!!.absolutePath}"
        )
        return CaptureImageEnhancement(
            path = outputFile!!.absolutePath,
            elapsedMs = elapsedDisplayMs(startNs),
            result = result
        )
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
        cancelActiveBurst("camera closed")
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
