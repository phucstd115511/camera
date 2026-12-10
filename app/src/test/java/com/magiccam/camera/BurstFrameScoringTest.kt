package com.magiccam.camera

import com.google.common.truth.Truth.assertThat
import java.nio.ByteBuffer
import org.junit.Test

class BurstFrameScoringTest {
    @Test
    fun laplacianScoreIsZeroForFlatFrameAndPositiveForTexture() {
        val width = 64
        val height = 48
        val rowStride = width + 8
        val flat = ByteBuffer.allocateDirect(rowStride * height)
        for (row in 0 until height) {
            for (column in 0 until width) flat.put(row * rowStride + column, 128.toByte())
        }
        val texture = ByteBuffer.allocateDirect(rowStride * height)
        for (row in 0 until height) {
            for (column in 0 until width) {
                val value = if ((row / 4 + column / 4) % 2 == 0) 32 else 220
                texture.put(row * rowStride + column, value.toByte())
            }
        }

        assertThat(varianceOfLaplacianY(flat, width, height, rowStride, 1)).isEqualTo(0.0)
        assertThat(varianceOfLaplacianY(texture, width, height, rowStride, 1)).isGreaterThan(0.0)
    }

    @Test
    fun selectionKeepsBestAndFramesAtLeastSixtyPercentAsSharp() {
        val selection = selectSharpFrames(listOf(100.0, 70.0, 59.0, 0.0))

        assertThat(selection.referenceIndex).isEqualTo(0)
        assertThat(selection.selectedIndices).containsExactly(0, 1).inOrder()
        assertThat(selection.rejectionReasons.keys).containsExactly(2, 3)
    }

    @Test
    fun robustMergeModeRemainsTheDefaultUntilDeviceValidation() {
        assertThat(BurstCaptureConfig.mergeMode).isEqualTo(MergeMode.ROBUST)
    }

    @Test
    fun adaptiveCountRespondsToExposureZoomAndMemoryCapacity() {
        assertThat(adaptiveBurstFrameCount(3, 100, 10_000_000L, 1.0f, 12)).isEqualTo(4)
        assertThat(adaptiveBurstFrameCount(3, 1600, 10_000_000L, 1.0f, 12)).isEqualTo(8)
        assertThat(adaptiveBurstFrameCount(3, 100, 30_000_000L, 3.0f, 12)).isEqualTo(10)
        assertThat(adaptiveBurstFrameCount(3, 1600, 30_000_000L, 3.0f, 6)).isEqualTo(6)
        assertThat(adaptiveBurstFrameCount(3, null, null, 1.0f, 0)).isEqualTo(4)
    }
}
