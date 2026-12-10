package com.magiccam.native

import com.google.common.truth.Truth.assertThat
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
        assertThat(
            NativeBridge.initSuperRes(
                modelDir = "/cache/magiccam_sr",
                paramName = "realesr-general-x4v3.param",
                binName = "realesr-general-x4v3.bin",
                inputBlobName = "data",
                outputBlobName = "output",
                scale = 4,
                tileSize = 256,
                overlap = 32,
                numThreads = 4,
                useGpu = true,
                maxOutputPixels = 36_000_000L,
                claheClip = 2.0f,
                claheGrid = 8,
                sharpenAmount = 0.35f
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