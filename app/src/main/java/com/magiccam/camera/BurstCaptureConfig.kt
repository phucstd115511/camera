package com.magiccam.camera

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
}
