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
}
