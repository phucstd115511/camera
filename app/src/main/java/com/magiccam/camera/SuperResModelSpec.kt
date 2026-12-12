package com.magiccam.camera

/**
 * Compatibility facade for the currently selected registry entry. Runtime model
 * metadata lives in [SuperResModelRegistry]; callers that need another model
 * should resolve it by id instead of adding another set of global constants.
 */
internal object SuperResModelSpec {
    const val DEBUG_MODEL_TEST = false

    private val defaultModel: SuperResModelDescriptor
        get() = SuperResModelRegistry.defaultModel

    val MODEL_ID: String get() = defaultModel.id
    val PARAM_FILE: String get() = defaultModel.paramFile
    val BIN_FILE: String get() = defaultModel.binFile
    val INPUT_BLOB: String get() = defaultModel.inputBlob
    val OUTPUT_BLOB: String get() = defaultModel.outputBlob
    val PARAM_MAGIC: String get() = defaultModel.paramMagic

    val SCALE: Int get() = defaultModel.scale
    val TILE_SIZE: Int get() = defaultModel.tileSize
    val OVERLAP: Int get() = defaultModel.overlap
    val NUM_THREADS: Int get() = defaultModel.numThreads
    val USE_GPU: Boolean get() = defaultModel.useGpu
    val CLAHE_CLIP: Float get() = defaultModel.claheClip
    val CLAHE_GRID: Int get() = defaultModel.claheGrid
    val SHARPEN_AMOUNT: Float get() = defaultModel.sharpenAmount

    val MAX_OUTPUT_PIXELS: Long get() = defaultModel.maxOutputPixels
    val CAPTURE_ROI_MAX_OUTPUT_PIXELS: Long get() = defaultModel.captureRoiMaxOutputPixels
}
