package com.magiccam.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.magiccam.camera.CameraEngine
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureMode
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.ProcessingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "MagicCam/VM"

/**
 * Holds the [CameraUiState] and orchestrates capture → native handoff.
 * The heavy lifting (CameraX callbacks, native JNI) runs off the UI thread;
 * this ViewModel only mutates state from the main dispatcher.
 */
class CameraViewModel(val engine: CameraEngine?) : ViewModel() {

    // Single source of truth: the engine owns CameraUiState. When there is
    // no engine (JVM tests), fall back to a local flow so the VM still works.
    private val _fallbackUi = MutableStateFlow(CameraUiState())
    val ui: StateFlow<CameraUiState> = engine?.ui ?: _fallbackUi.asStateFlow()

    private val _capture = MutableStateFlow<CaptureResult?>(null)
    /** Latest finished capture; the UI consumes it to open Review. */
    val capture: StateFlow<CaptureResult?> = _capture.asStateFlow()

    private val _lastCapture = MutableStateFlow<CaptureResult?>(null)
    /** Most recent usable photo, retained when the user returns from Review. */
    val lastCapture: StateFlow<CaptureResult?> = _lastCapture.asStateFlow()

    /** Clears [capture] once the UI has navigated, so it fires once. */
    fun consumeCapture() { _capture.value = null }

    private val busy = AtomicBoolean(false)

    init {
        engine?.discoverCameras()
    }

    fun discoverCameras() = engine?.discoverCameras()

    fun openCamera(id: String) = engine?.openCamera(id)

    fun switchCamera() = engine?.switchCamera()

    fun setCaptureMode(mode: CaptureMode) = engine?.setCaptureMode(mode)

    fun startVideo() {
        engine?.startVideo()
    }

    fun stopVideo() {
        engine?.stopVideo()
    }

    fun setFlashMode(mode: Int) = engine?.setFlashMode(mode)

    fun setNightMode(enabled: Boolean) = engine?.setNightMode(enabled)

    fun setZoom(ratio: Float) = engine?.setZoom(ratio)

    fun setFocusMode(mode: com.magiccam.domain.FocusMode) = engine?.setFocusMode(mode)

    fun setManualFocus(distance: Float) = engine?.setManualFocus(distance)

    fun setExposure(timeNs: Long, iso: Int, ev: Float) = engine?.setExposure(timeNs, iso, ev)

    fun setBurstCount(count: Int) {
        engine?.setBurstCount(count)
    }

    fun setAiEnhance(enabled: Boolean) {
        engine?.setAiEnhance(enabled)
    }

    fun captureBurst() {
        if (busy.compareAndSet(false, true)) {
            engine?.captureBurst(::onCaptureResult)
                ?: run { busy.set(false) }
        }
    }

    private fun onCaptureResult(result: CaptureResult) {
        busy.set(false)
        if (result.sourcePath.isNotBlank() || result.enhancedPath.isNotBlank()) {
            _lastCapture.value = result
        }
        _capture.value = result
        // Engine already published Done/Error; only the no-engine path needs
        // to update state here.
        if (engine == null) {
            _fallbackUi.update { it.copy(processingState = result.processingState()) }
        }
    }

    private fun CaptureResult.processingState(): ProcessingState =
        if (framesUsed > 0) ProcessingState.Done else ProcessingState.Error

    override fun onCleared() {
        super.onCleared()
        // Activity is gone for good: close the camera and drop the NCNN
        // engine so the GPU/CPU and its weights are released (heat + RAM).
        engine?.release()
    }

    /**
     * Builds a VM backed by [engine]. Top-level, not nested in the companion:
     * classes inside a companion object are not reachable as `Outer.Nested`.
     */
    class Factory(private val engine: CameraEngine?) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            CameraViewModel(engine) as T
    }
}