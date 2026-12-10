package com.magiccam.camera

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
class SuperResAssetContractTest {
    // Strict repository-asset contract only: runtime uses these sizes/hashes
    // as diagnostics and accepts models through magic/load/self-test instead.
    @Test
    fun bundledX4v3Pair_hasExpectedSizeChecksumAndGraph() {
        val assets = RuntimeEnvironment.getApplication().assets
        val param = assets.open("magiccam_sr/${SuperResModelSpec.PARAM_FILE}")
            .use { it.readBytes() }
        val bin = assets.open("magiccam_sr/${SuperResModelSpec.BIN_FILE}")
            .use { it.readBytes() }
        val realEsrganLicense = assets.open("magiccam_sr/LICENSE-Real-ESRGAN.txt")
            .bufferedReader().use { it.readText() }
        val releaseBundleLicense = assets
            .open("magiccam_sr/LICENSE-realesrgan-ncnn-vulkan-MIT.txt")
            .bufferedReader().use { it.readText() }

        assertBundledAssetMatchesReference(
            filename = SuperResModelSpec.PARAM_FILE,
            bytes = param,
            expectedSizeBytes = SuperResModelSpec.PARAM_SIZE_HINT_BYTES,
            expectedSha256 = SuperResModelSpec.PARAM_SHA256
        )
        assertBundledAssetMatchesReference(
            filename = SuperResModelSpec.BIN_FILE,
            bytes = bin,
            expectedSizeBytes = SuperResModelSpec.BIN_SIZE_HINT_BYTES,
            expectedSha256 = SuperResModelSpec.BIN_SHA256
        )
        assertTrue(
            "Model asset line-ending check failed file=${SuperResModelSpec.PARAM_FILE} " +
                "expectedCRBytes=0 actualCRBytes=${param.count { it.toInt() == 13 }}",
            param.none { it.toInt() == 13 }
        )
        assertThat(realEsrganLicense).contains("BSD 3-Clause License")
        assertThat(releaseBundleLicense)
            .contains("Copyright (c) 2021 Xintao Wang")
        assertThat(releaseBundleLicense)
            .contains("Copyright (c) 2019 nihui")
        assertThat(releaseBundleLicense)
            .contains("Permission is hereby granted, free of charge")

        val graphLines = String(param, Charsets.UTF_8)
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList()
        assertThat(graphLines[0]).isEqualTo(SuperResModelSpec.PARAM_MAGIC)
        assertThat(graphLines[1]).isEqualTo("72 73")
        assertThat(graphLines.size - 2).isEqualTo(72)
        assertThat(graphLines.single { it.startsWith("Input ") }
            .split(Regex("\\s+")).last()).isEqualTo(SuperResModelSpec.INPUT_BLOB)
        assertThat(graphLines.single { it.startsWith("BinaryOp ") }
            .split(Regex("\\s+")).last { it == SuperResModelSpec.OUTPUT_BLOB })
            .isEqualTo(SuperResModelSpec.OUTPUT_BLOB)
        assertThat(graphLines.single { it.startsWith("PixelShuffle ") })
            .contains("0=4")
        assertThat(graphLines.single { it.startsWith("Interp ") })
            .contains("1=4.000000e+00")
        assertThat(graphLines.single { it.startsWith("Interp ") })
            .contains("2=4.000000e+00")
    }

    @Test
    fun configuredScaleAndMemoryBudget_matchModelContract() {
        assertThat(SuperResModelSpec.SCALE).isEqualTo(4)
        assertThat(SuperResModelSpec.TILE_SIZE).isEqualTo(256)
        assertThat(SuperResModelSpec.OVERLAP).isEqualTo(32)
        assertThat(SuperResModelSpec.INPUT_BLOB).isEqualTo("data")
        assertThat(SuperResModelSpec.OUTPUT_BLOB).isEqualTo("output")
        assertThat(SuperResModelSpec.MAX_OUTPUT_PIXELS).isEqualTo(36_000_000L)
    }

    private fun assertBundledAssetMatchesReference(
        filename: String,
        bytes: ByteArray,
        expectedSizeBytes: Long,
        expectedSha256: String
    ) {
        val actualSizeBytes = bytes.size.toLong()
        val actualSha256 = sha256(bytes)
        assertTrue(
            "Bundled model reference mismatch file=$filename " +
                "expectedSizeBytes=$expectedSizeBytes actualSizeBytes=$actualSizeBytes " +
                "expectedSha256=$expectedSha256 actualSha256=$actualSha256",
            actualSizeBytes == expectedSizeBytes &&
                actualSha256.equals(expectedSha256, ignoreCase = true)
        )
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
