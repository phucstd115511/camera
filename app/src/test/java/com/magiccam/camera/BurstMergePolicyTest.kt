package com.magiccam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BurstMergePolicyTest {
    @Test
    fun formatNativeMergeErrorPreservesRealNativeCauses() {
        val insufficient = BurstCaptureConfig.formatNativeMergeError(
            "ALIGN_INSUFFICIENT_FEATURES: ECC failed"
        )
        assertTrue(insufficient.startsWith("align failed: insufficient features"))
        assertTrue(insufficient.contains("ALIGN_INSUFFICIENT_FEATURES"))

        val translation = BurstCaptureConfig.formatNativeMergeError(
            "ALIGN_TRANSLATION_TOO_LARGE: translation exceeded maxTranslationFrac"
        )
        assertTrue(translation.startsWith("align failed: translation too large"))

        val mismatch = BurstCaptureConfig.formatNativeMergeError(
            "FRAME_SIZE_MISMATCH: expected 640x480 got 320x240"
        )
        assertTrue(mismatch.startsWith("frame size mismatch"))
        assertTrue(mismatch.contains("640x480"))

        assertEquals(
            "native merge failed without error detail",
            BurstCaptureConfig.formatNativeMergeError("   ")
        )
    }

    @Test
    fun mergeAndTotalTimingsUseMeasuredNanoTimeNeverHardcodedZero() {
        val mergeMs = BurstCaptureConfig.measureMergeAttemptMs(
            startNs = 1_000_000L,
            nowNs = 1_500_000L,
            nativeTotalMs = 3.2
        )
        assertEquals(4L, mergeMs)

        val wallOnlyMs = BurstCaptureConfig.measureMergeAttemptMs(
            startNs = 10_000_000L,
            nowNs = 22_000_000L,
            nativeTotalMs = 0.0
        )
        assertEquals(12L, wallOnlyMs)

        val totalMs = BurstCaptureConfig.resolveTotalProcessingMs(
            captureStartNs = 1_000_000L,
            nowNs = 45_000_000L,
            mergeMs = 12L,
            srMs = 15L
        )
        assertEquals(44L, totalMs)
    }
}
