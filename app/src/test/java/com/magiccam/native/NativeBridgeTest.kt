package com.magiccam.native

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Verifies the JNI bridge contract without loading native code:
 *   - isLoaded() is false before loadLibrary()
 *   - submitBurst() returns -1 when not loaded
 */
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