package com.magiccam.camera

import java.nio.ByteBuffer
import kotlin.math.max

internal data class BurstFrameSelection(
    val referenceIndex: Int,
    val selectedIndices: List<Int>,
    val rejectionReasons: Map<Int, String>
)

/**
 * A low-cost Y-plane sharpness score. The four-neighbour Laplacian is sampled
 * on a grid capped at roughly 320 by 320 points; row and pixel strides are
 * honored so padded or non-packed Y planes are safe.
 */
internal fun varianceOfLaplacianY(
    y: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int
): Double {
    if (width < 3 || height < 3 || rowStride <= 0 || pixelStride <= 0) return 0.0
    val lastRequired = (height - 1).toLong() * rowStride + (width - 1).toLong() * pixelStride
    if (lastRequired < 0L || lastRequired >= y.limit()) return 0.0

    val samplingStep = max(1, max(width, height) / 320)
    var sum = 0.0
    var sumSquares = 0.0
    var samples = 0
    for (row in 1 until (height - 1) step samplingStep) {
        val rowOffset = row.toLong() * rowStride
        val aboveOffset = rowOffset - rowStride
        val belowOffset = rowOffset + rowStride
        for (column in 1 until (width - 1) step samplingStep) {
            val centerOffset = rowOffset + column.toLong() * pixelStride
            val leftOffset = centerOffset - pixelStride
            val rightOffset = centerOffset + pixelStride
            val laplacian =
                unsignedByte(y, aboveOffset + column.toLong() * pixelStride) +
                    unsignedByte(y, belowOffset + column.toLong() * pixelStride) +
                    unsignedByte(y, leftOffset) +
                    unsignedByte(y, rightOffset) -
                    4 * unsignedByte(y, centerOffset)
            val value = laplacian.toDouble()
            sum += value
            sumSquares += value * value
            samples++
        }
    }
    if (samples == 0) return 0.0
    val mean = sum / samples
    return (sumSquares / samples - mean * mean).coerceAtLeast(0.0)
}

private fun unsignedByte(buffer: ByteBuffer, index: Long): Int =
    buffer.get(index.toInt()).toInt() and 0xff

internal fun selectSharpFrames(
    scores: List<Double>,
    minimumRelativeScore: Double = BurstCaptureConfig.MIN_SHARPNESS_RATIO
): BurstFrameSelection {
    if (scores.isEmpty()) return BurstFrameSelection(-1, emptyList(), emptyMap())
    val safeScores = scores.map { if (it.isFinite() && it > 0.0) it else 0.0 }
    val bestIndex = safeScores.indices.maxByOrNull { safeScores[it] } ?: -1
    if (bestIndex < 0 || safeScores[bestIndex] <= 0.0) {
        return BurstFrameSelection(
            referenceIndex = -1,
            selectedIndices = emptyList(),
            rejectionReasons = scores.indices.associateWith { "no measurable Y sharpness" }
        )
    }

    val threshold = safeScores[bestIndex] * minimumRelativeScore.coerceIn(0.0, 1.0)
    val selected = mutableListOf(bestIndex)
    val rejected = linkedMapOf<Int, String>()
    for (index in safeScores.indices) {
        if (index == bestIndex) continue
        if (safeScores[index] >= threshold) {
            selected += index
        } else {
            rejected[index] = "sharpness ${safeScores[index]} below ${minimumRelativeScore * 100.0}% of best ${safeScores[bestIndex]}"
        }
    }
    return BurstFrameSelection(bestIndex, selected, rejected)
}

/**
 * Chooses a memory-bounded frame count using the latest real CaptureResult
 * metadata when available. Missing metadata never gets interpreted as a
 * measured low-light exposure.
 */
internal fun adaptiveBurstFrameCount(
    configuredCount: Int,
    iso: Int?,
    exposureTimeNs: Long?,
    zoomRatio: Float,
    availableSlots: Int
): Int {
    val lowLight = (iso != null && iso >= BurstCaptureConfig.LOW_LIGHT_ISO) ||
        (exposureTimeNs != null && exposureTimeNs >= BurstCaptureConfig.LOW_LIGHT_EXPOSURE_NS)
    val regularCount = configuredCount.coerceIn(4, 6)
    var desired = if (lowLight) max(8, configuredCount) else regularCount
    if (zoomRatio.isFinite() && zoomRatio >= 2.0f) desired += 2
    desired = desired.coerceIn(2, BurstCaptureConfig.MAX_FRAMES)
    if (availableSlots <= 0) return desired
    return desired.coerceAtMost(availableSlots)
}
