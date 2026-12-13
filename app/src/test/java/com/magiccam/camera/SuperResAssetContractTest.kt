package com.magiccam.camera

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SuperResAssetContractTest {
    // Repository asset structure and license contract; runtime validates presence,
    // non-empty weights, NCNN magic 7767517, load_param/load_model, and 64x64 self-test.
    @Test
    fun bundledX4v3Pair_hasExpectedMagicLicenseAndGraph() {
        val assets = RuntimeEnvironment.getApplication().assets
        val model = SuperResModelRegistry.defaultModel
        val param = assets.open(model.paramAsset).use { it.readBytes() }
        val bin = assets.open(model.binAsset).use { it.readBytes() }
        val realEsrganLicense = assets.open(model.licenseAssetPaths[0])
            .bufferedReader().use { it.readText() }
        val releaseBundleLicense = assets.open(model.licenseAssetPaths[1])
            .bufferedReader().use { it.readText() }

        assertThat(param.isNotEmpty()).isTrue()
        assertThat(bin.isNotEmpty()).isTrue()
        assertThat(realEsrganLicense).contains("BSD 3-Clause License")
        assertThat(releaseBundleLicense).contains("Copyright (c) 2021 Xintao Wang")
        assertThat(releaseBundleLicense).contains("Copyright (c) 2019 nihui")
        assertThat(releaseBundleLicense).contains("Permission is hereby granted, free of charge")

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
    fun configuredScaleAndMemoryBudget_matchBaselineContract() {
        assertThat(SuperResModelSpec.SCALE).isEqualTo(4)
        assertThat(SuperResModelSpec.TILE_SIZE).isEqualTo(256)
        assertThat(SuperResModelSpec.OVERLAP).isEqualTo(32)
        assertThat(SuperResModelSpec.NUM_THREADS).isEqualTo(4)
        assertThat(SuperResModelSpec.USE_GPU).isTrue()
        assertThat(SuperResModelSpec.CLAHE_CLIP).isEqualTo(2.0f)
        assertThat(SuperResModelSpec.CLAHE_GRID).isEqualTo(8)
        assertThat(SuperResModelSpec.SHARPEN_AMOUNT).isEqualTo(0.35f)
        assertThat(SuperResModelSpec.INPUT_BLOB).isEqualTo("data")
        assertThat(SuperResModelSpec.OUTPUT_BLOB).isEqualTo("output")
        assertThat(SuperResModelSpec.MAX_OUTPUT_PIXELS).isEqualTo(36_000_000L)
        assertThat(SuperResModelSpec.CAPTURE_ROI_MAX_OUTPUT_PIXELS).isEqualTo(6_000_000L)
    }
}
