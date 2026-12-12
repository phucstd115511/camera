package com.magiccam.camera

/** Single source of truth for the bundled Real-ESRGAN general-x4v3 NCNN pair. */
internal object SuperResModelSpec {
    const val PARAM_FILE = "realesr-general-x4v3.param"
    const val BIN_FILE = "realesr-general-x4v3.bin"
    const val INPUT_BLOB = "data"
    const val OUTPUT_BLOB = "output"

    const val PARAM_MAGIC = "7767517"
    // Reference sizes and hashes are diagnostics only; NCNN load/self-test checks gate AI use.
    const val PARAM_SIZE_HINT_BYTES = 6_339L
    const val BIN_SIZE_HINT_BYTES = 2_435_272L
    const val PARAM_SHA256 = "77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3"
    const val BIN_SHA256 = "01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1"

    // Diagnostic-only synthetic/model benchmark. Keep disabled in shipped builds;
    // enable explicitly in a debug build when collecting baseline measurements.
    const val DEBUG_MODEL_TEST = false

    const val SCALE = 4
    const val TILE_SIZE = 256
    const val OVERLAP = 32
    const val NUM_THREADS = 4
    const val USE_GPU = true
    const val CLAHE_CLIP = 2.0f
    const val CLAHE_GRID = 8
    const val SHARPEN_AMOUNT = 0.35f

    // Generic native jobs retain the established output guard. Full-resolution
    // ImageCapture SR uses a much tighter centered-ROI budget, then composites
    // that crop back into the original frame without a full-frame x4 bitmap.
    const val MAX_OUTPUT_PIXELS = 36_000_000L
    const val CAPTURE_ROI_MAX_OUTPUT_PIXELS = 6_000_000L
}
