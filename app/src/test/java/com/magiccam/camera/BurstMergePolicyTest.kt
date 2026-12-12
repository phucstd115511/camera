package com.magiccam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun mergeSkipLogUsesExactMagiccamSrFallbackPhrase() {
        val msg = BurstCaptureConfig.formatMergeSkippedSrMessage(
            captureDimensions = 3072 to 4096,
            analysisDimensions = 640 to 480,
            frames = 3,
            reason = "align failed: insufficient features"
        )
        assertTrue(msg.startsWith("merge skipped, SR on capture image "))
        assertTrue(msg.contains("dimensions=3072x4096"))
        assertTrue(msg.contains("analysis=640x480"))
        assertTrue(msg.contains("frames=3"))
        assertTrue(msg.contains("reason=align failed: insufficient features"))
    }

    @Test
    fun burstMergeEnabledFalseRoutesToCapturePlusSrOnly() {
        val prevEnabled = BurstCaptureConfig.burstMergeEnabled
        val prevMode = BurstCaptureConfig.mergeMode
        try {
            BurstCaptureConfig.burstMergeEnabled = true
            BurstCaptureConfig.mergeMode = MergeMode.ROBUST
            assertTrue(BurstCaptureConfig.isBurstMergeActive())
            assertEquals("", BurstCaptureConfig.burstDisabledReason())

            BurstCaptureConfig.burstMergeEnabled = false
            assertFalse(BurstCaptureConfig.isBurstMergeActive())
            assertEquals("burst skipped: burstMergeEnabled=false", BurstCaptureConfig.burstDisabledReason())

            BurstCaptureConfig.burstMergeEnabled = true
            BurstCaptureConfig.mergeMode = MergeMode.OFF
            assertFalse(BurstCaptureConfig.isBurstMergeActive())
            assertEquals("burst skipped: MergeMode.OFF", BurstCaptureConfig.burstDisabledReason())
        } finally {
            BurstCaptureConfig.burstMergeEnabled = prevEnabled
            BurstCaptureConfig.mergeMode = prevMode
        }
    }
}
