package com.magiccam.camera

import kotlin.math.ceil

/**
 * Selects the burst merge path without adding controls to the camera UI.
 * ROBUST is the requested default; CameraEngine logs when it must use the
 * currently available SIMPLE baseline until device validation is complete.
 */
enum class MergeMode {
    OFF,
    SIMPLE,
    ROBUST,
    SUPERRES
}

/**
 * Build-time/runtime switch for A/B runs. Set [mergeMode] from app code or a
 * test harness. Keep ROBUST selected by default until real-device comparison
 * establishes a satisfactory mode; effective fallback is logged separately.
 */
object BurstCaptureConfig {
    @Volatile
    var burstMergeEnabled: Boolean = true

    @Volatile
    var mergeMode: MergeMode = MergeMode.ROBUST

    const val MAX_FRAMES = 12
    const val MAX_RING_BUFFER_BYTES = 24L * 1024L * 1024L
    const val SAMPLE_INTERVAL_MS = 66L
    const val RECENT_FRAME_WINDOW_MS = 500L
    const val MIN_SHARPNESS_RATIO = 0.60
    const val LOW_LIGHT_ISO = 800
    const val LOW_LIGHT_EXPOSURE_NS = 20_000_000L

    fun formatNativeMergeError(rawError: String?): String {
        val trimmed = rawError?.trim().orEmpty()
        if (trimmed.isEmpty()) return "native merge failed without error detail"
        return when {
            trimmed.contains("FRAME_SIZE_MISMATCH") -> "frame size mismatch ($trimmed)"
            trimmed.contains("ALIGN_INSUFFICIENT_FEATURES") ->
                "align failed: insufficient features ($trimmed)"
            trimmed.contains("ALIGN_TRANSLATION_TOO_LARGE") ->
                "align failed: translation too large ($trimmed)"
            else -> trimmed
        }
    }

    fun elapsedDisplayMsFromNs(elapsedNs: Long): Long {
        if (elapsedNs <= 0L) return 0L
        return ((elapsedNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
    }

    fun measureMergeAttemptMs(
        startNs: Long,
        nowNs: Long = System.nanoTime(),
        nativeTotalMs: Double = 0.0
    ): Long {
        val wallMs = elapsedDisplayMsFromNs((nowNs - startNs).coerceAtLeast(0L))
        val nativeCeilMs = if (nativeTotalMs.isFinite() && nativeTotalMs > 0.0) {
            ceil(nativeTotalMs).toLong().coerceAtLeast(1L)
        } else {
            0L
        }
        return maxOf(wallMs, nativeCeilMs)
    }

    fun resolveTotalProcessingMs(
        captureStartNs: Long,
        nowNs: Long = System.nanoTime(),
        mergeMs: Long,
        srMs: Long
    ): Long {
        val wallTotalMs = elapsedDisplayMsFromNs((nowNs - captureStartNs).coerceAtLeast(0L))
        return maxOf(wallTotalMs, mergeMs + srMs)
    }

    fun isBurstMergeActive(): Boolean = burstMergeEnabled && mergeMode != MergeMode.OFF

    fun burstDisabledReason(): String = when {
        !burstMergeEnabled -> "burst skipped: burstMergeEnabled=false"
        mergeMode == MergeMode.OFF -> "burst skipped: MergeMode.OFF"
        else -> ""
    }

    fun formatMergeSkippedSrMessage(
        captureDimensions: Pair<Int, Int>?,
        analysisDimensions: Pair<Int, Int>? = null,
        frames: Int? = null,
        reason: String
    ): String = buildString {
        append("merge skipped, SR on capture image source=ImageCapture ")
        append("dimensions=${captureDimensions?.first}x${captureDimensions?.second} ")
        if (analysisDimensions != null) {
            append("analysis=${analysisDimensions.first}x${analysisDimensions.second} ")
        }
        if (frames != null) {
            append("frames=$frames ")
        }
        append("reason=$reason")
    }
}
