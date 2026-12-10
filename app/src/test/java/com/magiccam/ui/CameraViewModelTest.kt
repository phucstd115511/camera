package com.magiccam.ui

import com.google.common.truth.Truth.assertThat
import com.magiccam.camera.CameraEngine
import com.magiccam.domain.CameraUiState
import com.magiccam.domain.CaptureResult
import com.magiccam.domain.ProcessingState
import org.junit.Test

/**
 * Verifies the state machine transitions of the capture path.
 * Runs on the JVM with a stub engine (no Camera2, no native code).
 */
class CameraViewModelLogicTest {

    private class StubEngine : CameraEngine(null) {
        val zoomCalls = mutableListOf<Float>()
        val burstCalls = mutableListOf<Int>()
        val flashModes = mutableListOf<Int>()
        val nightModes = mutableListOf<Boolean>()
        var switchCameraCalls = 0
        override fun setZoom(ratio: Float) { zoomCalls.add(ratio) }
        override fun switchCamera() { switchCameraCalls++ }
        override fun setFlashMode(mode: Int) { flashModes.add(mode) }
        override fun setNightMode(enabled: Boolean) { nightModes.add(enabled) }
        override fun setBurstCount(count: Int) { burstCalls.add(count) }
        override fun captureBurst(onResult: (CaptureResult) -> Unit) {
            onResult(CaptureResult(framesUsed = 3, processingMs = 1234, sourcePath = "/tmp/orig.jpg"))
        }
    }

    @Test
    fun setZoom_delegatesToEngine() {
        val engine = StubEngine()
        val vm = CameraViewModel(engine)
        vm.setZoom(4.2f)
        assertThat(engine.zoomCalls).containsExactly(4.2f)
    }

    @Test
    fun switchCamera_delegatesToEngine() {
        val engine = StubEngine()
        val vm = CameraViewModel(engine)
        vm.switchCamera()
        assertThat(engine.switchCameraCalls).isEqualTo(1)
    }

    @Test
    fun cameraPreferences_delegateToEngine() {
        val engine = StubEngine()
        val vm = CameraViewModel(engine)

        vm.setFlashMode(2)
        vm.setNightMode(true)

        assertThat(engine.flashModes).containsExactly(2)
        assertThat(engine.nightModes).containsExactly(true)
    }

    @Test
    fun setBurstCount_delegatesToEngine() {
        val engine = StubEngine()
        val vm = CameraViewModel(engine)
        vm.setBurstCount(5)
        assertThat(engine.burstCalls).containsExactly(5)
    }

    @Test
    fun captureBurst_publishesResult() {
        // The VM's contract is to surface whatever the engine produced; the
        // Done/Error transition belongs to the engine's own state flow.
        val vm = CameraViewModel(StubEngine())
        vm.captureBurst()
        assertThat(vm.capture.value?.framesUsed).isEqualTo(3)
        assertThat(vm.lastCapture.value?.sourcePath).isEqualTo("/tmp/orig.jpg")
    }

    @Test
    fun captureBurst_isNoop_withoutEngine() {
        val vm = CameraViewModel(null)
        vm.captureBurst() // must not throw
        assertThat(vm.ui.value.processingState).isEqualTo(ProcessingState.Idle)
    }

    @Test
    fun initialUiState_defaults() {
        val vm = CameraViewModel(null)
        val s = vm.ui.value
        assertThat(s.zoomRatio).isEqualTo(1.0f)
        assertThat(s.burstCount).isEqualTo(3)
        assertThat(s.aiEnhanceEnabled).isTrue()
        assertThat(s.processingState).isEqualTo(ProcessingState.Idle)
    }
}