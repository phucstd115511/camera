package com.magiccam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperResModelRegistryTest {
    @Test
    fun registryContainsOnlyTheVerifiedBundledModelAndResolvesItsDefault() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals(listOf(SuperResModelRegistry.DEFAULT_MODEL_ID),
            SuperResModelRegistry.models.map { it.id })
        assertEquals(model, SuperResModelRegistry.find(model.id))
        assertEquals(model, SuperResModelRegistry.requireModel(model.id))
        assertEquals(SuperResModelStatus.VERIFIED, model.verificationStatus)
        assertNull(SuperResModelRegistry.find("not-bundled"))
        assertEquals("realesr-general-x4v3", model.id)
        assertTrue(SuperResModelRegistry.registryEnabled)
    }

    @Test
    fun currentModelDescriptorPreservesVerifiedAssetAndInferenceContract() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals("Real-ESRGAN General x4v3", model.displayName)
        assertEquals("SRVGGNet compact", model.architecture)
        assertEquals("magiccam_sr/realesr-general-x4v3.param", model.paramAssetPath)
        assertEquals("magiccam_sr/realesr-general-x4v3.bin", model.binAssetPath)
        assertEquals(3, model.inputChannels)
        assertEquals(3, model.outputChannels)
        assertEquals("RGB", model.inputColorOrder)
        assertEquals("RGB", model.outputColorOrder)
        assertTrue(model.inputNormalization.contains("divided by 255"))
        assertTrue(model.outputNormalization.contains("0..255"))
        assertTrue(model.license.contains("BSD-3-Clause"))
        assertTrue(model.license.contains("MIT"))
        assertTrue(model.source.contains("b802b9a09062c5c3ba8f79cd16f33142663ed904"))
        assertEquals(SuperResModelTier.BASELINE, model.tier)
        assertEquals(SuperResModelStatus.VERIFIED, model.verificationStatus)
        assertNull(model.rejectionReason)
        assertEquals("7767517", model.paramMagic)
        assertEquals(6_339L, model.paramSizeHintBytes)
        assertEquals(2_435_272L, model.binSizeHintBytes)
        assertEquals(
            "77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3",
            model.paramSha256
        )
        assertEquals(
            "01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1",
            model.binSha256
        )
        assertEquals("data", model.inputBlob)
        assertEquals("output", model.outputBlob)
        assertEquals(4, model.scale)
        assertEquals(256, model.tileSize)
        assertEquals(32, model.overlap)
        assertEquals(4, model.numThreads)
        assertTrue(model.useGpu)
        assertEquals(2.0f, model.claheClip, 0.0f)
        assertEquals(8, model.claheGrid)
        assertEquals(0.35f, model.sharpenAmount, 0.0f)
        assertEquals(36_000_000L, model.maxOutputPixels)
        assertEquals(6_000_000L, model.captureRoiMaxOutputPixels)
    }

    @Test
    fun descriptorRejectsUnsafeIdsAndUnsupportedScales() {
        val model = SuperResModelRegistry.defaultModel

        assertThrows(IllegalArgumentException::class.java) { model.copy(id = "../outside") }
        assertThrows(IllegalArgumentException::class.java) { model.copy(scale = 3) }
    }

    @Test
    fun catalogAcceptsAnotherDescriptorWithoutModelSpecificRuntimeCode() {
        val defaultModel = SuperResModelRegistry.defaultModel
        val synthetic = defaultModel.copy(
            id = "synthetic-x2-test",
            displayName = "Synthetic registry test entry",
            paramAssetPath = "test_models/synthetic-x2.param",
            binAssetPath = "test_models/synthetic-x2.bin",
            paramSizeHintBytes = 1L,
            binSizeHintBytes = 1L,
            paramSha256 = "0".repeat(64),
            binSha256 = "0".repeat(64),
            scale = 2,
            recommendedTileSize = 128,
            license = "test fixture only; no model license asserted",
            licenseAssetPaths = listOf("test_models/LICENSE.txt"),
            source = "synthetic descriptor fixture; no weights are bundled",
            verificationStatus = SuperResModelStatus.UNVERIFIED
        )
        val catalog = SuperResModelCatalog(
            models = listOf(defaultModel, synthetic),
            defaultModelId = defaultModel.id
        )

        assertEquals(2, catalog.models.size)
        assertEquals(synthetic, catalog.requireModel(synthetic.id))
        assertEquals(SuperResModelStatus.UNVERIFIED,
            catalog.requireModel(synthetic.id).verificationStatus)
    }

    @Test
    fun runtimeRejectionRetainsAReasonAndCanFallBackToVerifiedDefault() {
        val model = SuperResModelRegistry.defaultModel
        try {
            val rejected = SuperResModelRegistry.reject(model.id, "fixture: wrong param magic")

            assertEquals(SuperResModelStatus.REJECTED, rejected.verificationStatus)
            assertEquals("fixture: wrong param magic", rejected.rejectionReason)
            assertEquals(SuperResModelStatus.REJECTED,
                SuperResModelRegistry.requireModel(model.id).verificationStatus)
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
        }
        assertEquals(SuperResModelStatus.VERIFIED,
            SuperResModelRegistry.defaultModel.verificationStatus)
    }

    @Test
    fun compatibilitySpecDelegatesToRegistryAndDiagnosticsRemainDefaultOff() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals(model.id, SuperResModelSpec.MODEL_ID)
        assertEquals(model.paramFile, SuperResModelSpec.PARAM_FILE)
        assertEquals(model.binFile, SuperResModelSpec.BIN_FILE)
        assertEquals(model.paramSha256, SuperResModelSpec.PARAM_SHA256)
        assertEquals(model.binSha256, SuperResModelSpec.BIN_SHA256)
        assertFalse(SuperResModelSpec.DEBUG_MODEL_TEST)
        assertTrue(SuperResModelRegistry.models.all { it.scale > 0 })
    }
}
