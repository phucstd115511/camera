package com.magiccam.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

class SuperResModelRegistryTest {
    private class RecordingLogSink : SuperResLogSink {
        data class Entry(val level: String, val tag: String, val message: String, val error: Throwable?)
        val entries = mutableListOf<Entry>()

        override fun info(tag: String, message: String) {
            entries += Entry("I", tag, message, null)
        }

        override fun warn(tag: String, message: String, error: Throwable?) {
            entries += Entry("W", tag, message, error)
        }

        override fun error(tag: String, message: String, error: Throwable?) {
            entries += Entry("E", tag, message, error)
        }
    }

    @Test
    fun registryContainsOnlyTheVerifiedBundledModelWithFastTier() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals(
            listOf(SuperResModelRegistry.DEFAULT_MODEL_ID),
            SuperResModelRegistry.models.map { it.id }
        )
        assertEquals(
            listOf(SuperResModelTier.FAST, SuperResModelTier.BALANCED, SuperResModelTier.QUALITY),
            SuperResModelTier.values().toList()
        )
        assertEquals(model, SuperResModelRegistry.find(model.id))
        assertEquals(model, SuperResModelRegistry.requireModel(model.id))
        assertNull(SuperResModelRegistry.find("not-bundled"))
        assertEquals("realesr-general-x4v3", model.id)
        assertEquals(4, model.scale)
        assertEquals(SuperResModelTier.FAST, model.tier)
        assertEquals(SuperResModelStatus.VERIFIED, model.status)
        assertNull(model.rejectReason)
        assertTrue(SuperResModelRegistry.registryEnabled)
    }

    @Test
    fun currentModelDescriptorMatchesBaselineConstantsAndMetadata() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals("Real-ESRGAN General x4v3", model.displayName)
        assertEquals("SRVGGNet compact", model.architecture)
        assertEquals("magiccam_sr/realesr-general-x4v3.param", model.paramAsset)
        assertEquals("magiccam_sr/realesr-general-x4v3.bin", model.binAsset)
        assertEquals("realesr-general-x4v3.param", model.paramFile)
        assertEquals("realesr-general-x4v3.bin", model.binFile)
        assertEquals("7767517", model.paramMagic)
        assertEquals("data", model.inputBlob)
        assertEquals("output", model.outputBlob)
        assertEquals(4, model.scale)
        assertEquals(256, model.recommendedTileSize)
        assertEquals(256, model.tileSize)
        assertEquals(32, model.overlap)
        assertEquals(4, model.numThreads)
        assertTrue(model.useGpu)
        assertEquals(2.0f, model.claheClip, 0.0f)
        assertEquals(8, model.claheGrid)
        assertEquals(0.35f, model.sharpenAmount, 0.0f)
        assertEquals(36_000_000L, model.maxOutputPixels)
        assertEquals(6_000_000L, model.captureRoiMaxOutputPixels)
        assertEquals(3, model.inputChannels)
        assertEquals(3, model.outputChannels)
        assertEquals("RGB", model.inputColorOrder)
        assertEquals("RGB", model.outputColorOrder)
        assertTrue(model.norm.contains("255"))
        assertTrue(model.norm.contains("input", ignoreCase = true))
        assertTrue(model.norm.contains("output", ignoreCase = true))
        assertTrue(model.license.contains("BSD-3-Clause"))
        assertTrue(model.license.contains("MIT"))
        assertTrue(model.source.contains("b802b9a09062c5c3ba8f79cd16f33142663ed904"))
    }

    @Test
    fun descriptorRejectsUnsafeIdsAndUnsupportedScales() {
        val model = SuperResModelRegistry.defaultModel

        assertThrows(IllegalArgumentException::class.java) { model.copy(id = "../outside") }
        assertThrows(IllegalArgumentException::class.java) { model.copy(scale = 3) }
    }

    @Test
    fun catalogAcceptsSyntheticSecondDescriptorWithoutAddingModelFiles() {
        val defaultModel = SuperResModelRegistry.defaultModel
        val synthetic = defaultModel.copy(
            id = "synthetic-x2-test",
            displayName = "Synthetic registry test entry",
            paramAsset = "test_models/synthetic-x2.param",
            binAsset = "test_models/synthetic-x2.bin",
            scale = 2,
            recommendedTileSize = 128,
            norm = "input: RGB float32 /255; output: RGB float32 *255",
            license = "test fixture only; no model license asserted",
            licenseAssetPaths = listOf("test_models/LICENSE.txt"),
            source = "synthetic descriptor fixture; no weights are bundled",
            status = SuperResModelStatus.UNVERIFIED,
            rejectReason = null,
            tier = SuperResModelTier.QUALITY
        )
        val catalog = SuperResModelCatalog(
            models = listOf(defaultModel, synthetic),
            defaultModelId = defaultModel.id
        )

        assertEquals(2, catalog.models.size)
        assertEquals(synthetic, catalog.requireModel(synthetic.id))
        assertEquals(SuperResModelTier.QUALITY, catalog.requireModel(synthetic.id).tier)
        assertEquals(SuperResModelStatus.UNVERIFIED, catalog.requireModel(synthetic.id).status)
    }

    @Test
    fun loadRejectsMissingAssetAndLogsMagiccamSrWithoutCrash() {
        val tempRoot = Files.createTempDirectory("sr_missing_test").toFile()
        val logs = RecordingLogSink()
        try {
            val result = SuperResModelLoader.prepareAndInitialize(
                cacheRoot = tempRoot,
                openAsset = { path -> throw FileNotFoundException("missing asset: $path") },
                initNative = { _, _, _ -> true to null },
                logSink = logs
            )

            assertFalse(result.ok)
            assertNotNull(result.errorReason)
            assertTrue(result.errorReason!!.contains("missing", ignoreCase = true))
            val rejected = SuperResModelRegistry.defaultModel
            assertEquals(SuperResModelStatus.REJECTED, rejected.status)
            assertEquals(result.errorReason, rejected.rejectReason)
            assertTrue(
                logs.entries.any {
                    it.level == "E" && it.tag == SuperResModelRegistry.SR_LOG_TAG &&
                        it.message.contains("REJECTED") && it.message.contains("missing", ignoreCase = true)
                }
            )
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun loadRejectsEmptyFileAndLogsMagiccamSr() {
        val tempRoot = Files.createTempDirectory("sr_empty_test").toFile()
        val logs = RecordingLogSink()
        val model = SuperResModelRegistry.defaultModel
        try {
            val result = SuperResModelLoader.prepareAndInitialize(
                cacheRoot = tempRoot,
                openAsset = { path ->
                    when (path) {
                        model.paramAsset -> ByteArrayInputStream("7767517\n".toByteArray())
                        model.binAsset -> ByteArrayInputStream(ByteArray(0))
                        else -> throw FileNotFoundException(path)
                    }
                },
                initNative = { _, _, _ -> true to null },
                logSink = logs
            )

            assertFalse(result.ok)
            assertTrue(result.errorReason!!.contains("empty", ignoreCase = true))
            assertEquals(SuperResModelStatus.REJECTED, SuperResModelRegistry.defaultModel.status)
            assertTrue(
                logs.entries.any {
                    it.level == "E" && it.tag == SuperResModelRegistry.SR_LOG_TAG &&
                        it.message.contains("empty", ignoreCase = true)
                }
            )
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun loadRejectsWrongParamMagicAndLogsMagiccamSr() {
        val tempRoot = Files.createTempDirectory("sr_magic_test").toFile()
        val logs = RecordingLogSink()
        val model = SuperResModelRegistry.defaultModel
        try {
            val result = SuperResModelLoader.prepareAndInitialize(
                cacheRoot = tempRoot,
                openAsset = { path ->
                    when (path) {
                        model.paramAsset -> ByteArrayInputStream("1234567\n1 1\n".toByteArray())
                        model.binAsset -> ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
                        else -> throw FileNotFoundException(path)
                    }
                },
                initNative = { _, _, _ -> true to null },
                logSink = logs
            )

            assertFalse(result.ok)
            assertTrue(result.errorReason!!.contains("magic", ignoreCase = true))
            assertEquals(SuperResModelStatus.REJECTED, SuperResModelRegistry.defaultModel.status)
            assertTrue(
                logs.entries.any {
                    it.level == "E" && it.tag == SuperResModelRegistry.SR_LOG_TAG &&
                        it.message.contains("magic", ignoreCase = true)
                }
            )
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun loadRejectsNativeLoadAndSelfTestFailureAndLogsMagiccamSr() {
        val failures = listOf(
            "NCNN load_param failed: result=-1",
            "NCNN load_model failed: result=-1",
            "64x64 NCNN self-test failed: expected=256x256 actual=0x0"
        )
        for (failureDetail in failures) {
            val tempRoot = Files.createTempDirectory("sr_native_fail_test").toFile()
            val logs = RecordingLogSink()
            val model = SuperResModelRegistry.defaultModel
            try {
                val result = SuperResModelLoader.prepareAndInitialize(
                    cacheRoot = tempRoot,
                    openAsset = { path ->
                        when (path) {
                            model.paramAsset -> ByteArrayInputStream("7767517\n1 1\n".toByteArray())
                            model.binAsset -> ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
                            else -> throw FileNotFoundException(path)
                        }
                    },
                    initNative = { _, _, _ -> false to failureDetail },
                    logSink = logs
                )

                assertFalse(result.ok)
                assertTrue(result.errorReason!!.contains(failureDetail))
                assertEquals(SuperResModelStatus.REJECTED, SuperResModelRegistry.defaultModel.status)
                assertEquals(result.errorReason, SuperResModelRegistry.defaultModel.rejectReason)
                assertTrue(
                    logs.entries.any {
                        it.level == "E" && it.tag == SuperResModelRegistry.SR_LOG_TAG &&
                            it.message.contains(failureDetail)
                    }
                )
            } finally {
                SuperResModelRegistry.resetRuntimeStatusForTests()
                tempRoot.deleteRecursively()
            }
        }
    }

    @Test
    fun loadRejectsUnexpectedThrowableAndLogsWithoutSwallowing() {
        val tempRoot = Files.createTempDirectory("sr_throwable_test").toFile()
        val logs = RecordingLogSink()
        val model = SuperResModelRegistry.defaultModel
        try {
            val result = SuperResModelLoader.prepareAndInitialize(
                cacheRoot = tempRoot,
                openAsset = { path ->
                    when (path) {
                        model.paramAsset -> ByteArrayInputStream("7767517\n1 1\n".toByteArray())
                        model.binAsset -> ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
                        else -> throw FileNotFoundException(path)
                    }
                },
                initNative = { _, _, _ -> throw IllegalStateException("simulated native crash") },
                logSink = logs
            )

            assertFalse(result.ok)
            assertTrue(result.errorReason!!.contains("simulated native crash"))
            assertEquals(SuperResModelStatus.REJECTED, SuperResModelRegistry.defaultModel.status)
            assertTrue(
                logs.entries.any {
                    it.level == "E" && it.tag == SuperResModelRegistry.SR_LOG_TAG &&
                        it.message.contains("simulated native crash") && it.error != null
                }
            )
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun loadAcceptsValidMagicAndNonEmptyWeightsWithoutHardcodedHash() {
        val tempRoot = Files.createTempDirectory("sr_no_hash_test").toFile()
        val logs = RecordingLogSink()
        val model = SuperResModelRegistry.defaultModel
        try {
            // CRLF line endings + arbitrary non-empty weight payload must pass
            // when magic is 7767517 and native init/self-test succeed.
            val result = SuperResModelLoader.prepareAndInitialize(
                cacheRoot = tempRoot,
                openAsset = { path ->
                    when (path) {
                        model.paramAsset -> ByteArrayInputStream("7767517\r\n2 2\r\n".toByteArray())
                        model.binAsset -> ByteArrayInputStream(byteArrayOf(9, 8, 7, 6, 5))
                        else -> throw FileNotFoundException(path)
                    }
                },
                initNative = { _, _, _ -> true to null },
                logSink = logs
            )

            assertTrue(result.ok)
            assertNull(result.errorReason)
            assertEquals(SuperResModelStatus.VERIFIED, SuperResModelRegistry.defaultModel.status)
            assertTrue(File(File(tempRoot, model.id), model.paramFile).isFile)
            assertTrue(File(File(tempRoot, model.id), model.binFile).isFile)
        } finally {
            SuperResModelRegistry.resetRuntimeStatusForTests()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun compatibilitySpecDelegatesToRegistryAndDiagnosticsRemainDefaultOff() {
        val model = SuperResModelRegistry.defaultModel

        assertEquals(model.id, SuperResModelSpec.MODEL_ID)
        assertEquals(model.paramFile, SuperResModelSpec.PARAM_FILE)
        assertEquals(model.binFile, SuperResModelSpec.BIN_FILE)
        assertEquals(model.inputBlob, SuperResModelSpec.INPUT_BLOB)
        assertEquals(model.outputBlob, SuperResModelSpec.OUTPUT_BLOB)
        assertEquals(model.paramMagic, SuperResModelSpec.PARAM_MAGIC)
        assertEquals(model.scale, SuperResModelSpec.SCALE)
        assertEquals(model.recommendedTileSize, SuperResModelSpec.TILE_SIZE)
        assertEquals(model.overlap, SuperResModelSpec.OVERLAP)
        assertEquals(model.numThreads, SuperResModelSpec.NUM_THREADS)
        assertEquals(model.useGpu, SuperResModelSpec.USE_GPU)
        assertEquals(model.claheClip, SuperResModelSpec.CLAHE_CLIP, 0.0f)
        assertEquals(model.claheGrid, SuperResModelSpec.CLAHE_GRID)
        assertEquals(model.sharpenAmount, SuperResModelSpec.SHARPEN_AMOUNT, 0.0f)
        assertEquals(model.maxOutputPixels, SuperResModelSpec.MAX_OUTPUT_PIXELS)
        assertEquals(model.captureRoiMaxOutputPixels, SuperResModelSpec.CAPTURE_ROI_MAX_OUTPUT_PIXELS)
        assertFalse(SuperResModelSpec.DEBUG_MODEL_TEST)
        assertTrue(SuperResModelRegistry.models.all { it.scale > 0 })
    }
}
