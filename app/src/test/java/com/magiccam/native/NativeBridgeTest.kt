package com.magiccam.native

import com.google.common.truth.Truth.assertThat
import com.magiccam.camera.SuperResModelRegistry
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies the JNI bridge contract without loading native code:
 *   - isLoaded() is false before loadLibrary()
 *   - submitBurst() returns -1 when not loaded
 *   - SR initialization/inference fail cleanly when native code is not loaded
 */
@RunWith(RobolectricTestRunner::class)
class NativeBridgeContractTest {

    @Test
    fun notLoaded_beforeLoadLibrary() {
        // Reset the singleton for test isolation.
        resetForTest()
        assertThat(NativeBridge.isLoaded()).isFalse()
    }

    @Test
    fun submitBurst_returnsNegative_whenNotLoaded() {
        resetForTest()
        val result = NativeBridge.submitBurst(
            width = 1920,
            height = 1080,
            frames = emptyList()
        )
        assertThat(result).isLessThan(0)
    }

    @Test
    fun alignAndMerge_returnsNull_whenNotLoaded() {
        resetForTest()
        assertThat(NativeBridge.alignAndMerge(0)).isNull()
    }

    @Test
    fun retrieveMergedBitmap_returnsNull_whenNotLoaded() {
        resetForTest()
        assertThat(NativeBridge.retrieveMergedBitmap(0)).isNull()
    }

    @Test
    fun initSuperRes_returnsFalse_whenNotLoaded() {
        resetForTest()
        val model = SuperResModelRegistry.defaultModel
        assertThat(
            NativeBridge.initSuperRes(
                modelDir = "/cache/magiccam_sr/${model.id}",
                paramName = model.paramFile,
                binName = model.binFile,
                inputBlobName = model.inputBlob,
                outputBlobName = model.outputBlob,
                scale = model.scale,
                tileSize = model.tileSize,
                overlap = model.overlap,
                numThreads = model.numThreads,
                useGpu = model.useGpu,
                maxOutputPixels = model.maxOutputPixels,
                claheClip = model.claheClip,
                claheGrid = model.claheGrid,
                sharpenAmount = model.sharpenAmount
            )
        ).isFalse()
    }

    @Test
    fun runSuperResolution_returnsNull_whenNotLoaded() {
        resetForTest()
        assertThat(NativeBridge.runSuperResolution(0)).isNull()
    }

    @Test
    fun lastSuperResError_reportsBridgeNotLoaded() {
        resetForTest()
        assertThat(NativeBridge.lastSuperResError()).isEqualTo("native bridge is not loaded")
    }

    private fun resetForTest() {
        // Use reflection to clear the loaded flag for deterministic tests.
        val loadedField = NativeBridge::class.java.getDeclaredField("loaded").apply {
            isAccessible = true
        }
        loadedField.setBoolean(NativeBridge, false)

        val ptrField = NativeBridge::class.java.getDeclaredField("nativePtr").apply {
            isAccessible = true
        }
        ptrField.setLong(NativeBridge, 0L)
    }
}