package com.magiccam.camera

import java.util.concurrent.ConcurrentHashMap

internal enum class SuperResModelStatus {
    UNVERIFIED,
    VERIFIED,
    REJECTED
}

/** Coarse suitability label; it does not claim a measured quality ranking. */
internal enum class SuperResModelTier {
    BASELINE
}

/** Immutable asset, graph, preprocessing, and runtime contract for one NCNN model. */
internal data class SuperResModelDescriptor(
    val id: String,
    val displayName: String,
    val architecture: String,
    val paramAssetPath: String,
    val binAssetPath: String,
    val inputBlob: String,
    val outputBlob: String,
    val paramMagic: String,
    val paramSizeHintBytes: Long,
    val binSizeHintBytes: Long,
    val paramSha256: String,
    val binSha256: String,
    val scale: Int,
    val recommendedTileSize: Int,
    val overlap: Int,
    val numThreads: Int,
    val useGpu: Boolean,
    val claheClip: Float,
    val claheGrid: Int,
    val sharpenAmount: Float,
    val maxOutputPixels: Long,
    val captureRoiMaxOutputPixels: Long,
    val inputChannels: Int,
    val outputChannels: Int,
    val inputColorOrder: String,
    val outputColorOrder: String,
    val inputNormalization: String,
    val outputNormalization: String,
    val license: String,
    val licenseAssetPaths: List<String>,
    val source: String,
    val verificationStatus: SuperResModelStatus,
    val tier: SuperResModelTier,
    val rejectionReason: String? = null
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            "model id must be a filesystem-safe lowercase identifier: $id"
        }
        require(displayName.isNotBlank() && architecture.isNotBlank()) {
            "model $id must have a display name and architecture"
        }
        require(isSafeAssetPath(paramAssetPath) && paramAssetPath.contains('/') &&
            paramAssetPath.endsWith(".param")) {
            "model $id must define a safe NCNN .param asset path"
        }
        require(isSafeAssetPath(binAssetPath) && binAssetPath.contains('/') &&
            binAssetPath.endsWith(".bin")) {
            "model $id must define a safe NCNN .bin asset path"
        }
        require(paramAssetPath != binAssetPath) {
            "model $id must define distinct param and bin asset paths"
        }
        require(inputBlob.isNotBlank() && outputBlob.isNotBlank() && inputBlob != outputBlob) {
            "model $id must define distinct non-empty input/output blobs"
        }
        require(paramMagic.isNotBlank()) { "model $id must define the NCNN param magic" }
        require(paramSizeHintBytes > 0L && binSizeHintBytes > 0L) {
            "model $id must define positive reference asset sizes"
        }
        require(paramSha256.matches(Regex("[A-Fa-f0-9]{64}")) &&
            binSha256.matches(Regex("[A-Fa-f0-9]{64}"))) {
            "model $id must define SHA-256 asset references"
        }
        require((scale == 2 || scale == 4) && recommendedTileSize > 0 &&
            overlap in 0 until recommendedTileSize && numThreads > 0) {
            "model $id has unsupported scale or invalid tile/thread settings"
        }
        require(inputChannels == 3 && outputChannels == 3 &&
            inputColorOrder.isNotBlank() && outputColorOrder.isNotBlank() &&
            inputNormalization.isNotBlank() && outputNormalization.isNotBlank()) {
            "model $id must define supported 3-channel input/output normalization"
        }
        require(claheClip.isFinite() && claheClip >= 0f && claheGrid > 0 &&
            sharpenAmount.isFinite() && sharpenAmount >= 0f) {
            "model $id has invalid post-processing settings"
        }
        require(maxOutputPixels > 0L && captureRoiMaxOutputPixels > 0L) {
            "model $id must define positive output-pixel budgets"
        }
        require(license.isNotBlank() && licenseAssetPaths.isNotEmpty() &&
            licenseAssetPaths.all { isSafeAssetPath(it) }) {
            "model $id must define license metadata and safe license asset paths"
        }
        require(source.isNotBlank()) { "model $id must define asset provenance" }
        require((verificationStatus == SuperResModelStatus.REJECTED) ==
            !rejectionReason.isNullOrBlank()) {
            "model $id must include a reason only when its status is REJECTED"
        }
    }

    val assetDirectory: String get() = paramAssetPath.substringBeforeLast('/')
    val paramFile: String get() = paramAssetPath.substringAfterLast('/')
    val binFile: String get() = binAssetPath.substringAfterLast('/')
    val tileSize: Int get() = recommendedTileSize

    companion object {
        private fun isSafeAssetPath(path: String): Boolean =
            path.matches(Regex("[A-Za-z0-9._/-]+")) &&
                !path.startsWith('/') &&
                path.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }
}

/**
 * Validated lookup table shared by runtime and diagnostics. It accepts additional
 * descriptors without model-specific branches, so a future entry only needs its
 * registry metadata and packaged assets.
 */
internal class SuperResModelCatalog(
    models: List<SuperResModelDescriptor>,
    private val defaultModelId: String
) {
    val models: List<SuperResModelDescriptor> = models.toList()
    private val modelsById: Map<String, SuperResModelDescriptor> =
        this.models.associateBy(SuperResModelDescriptor::id)

    init {
        require(this.models.isNotEmpty()) { "at least one packaged super-resolution model is required" }
        require(modelsById.size == this.models.size) { "super-resolution model ids must be unique" }
        require(defaultModelId in modelsById) {
            "default model $defaultModelId must exist in the packaged model registry"
        }
    }

    val defaultModel: SuperResModelDescriptor get() = modelsById.getValue(defaultModelId)

    fun find(modelId: String): SuperResModelDescriptor? = modelsById[modelId]

    fun requireModel(modelId: String): SuperResModelDescriptor =
        find(modelId) ?: throw IllegalArgumentException("Unknown super-resolution model id: $modelId")
}

/**
 * Registry of packaged models with verified NCNN assets and runtime contracts.
 * Keep the sole bundled entry verified; only add a model after its weights,
 * graph, normalization, license, provenance, and checksums are independently checked.
 */
internal object SuperResModelRegistry {
    const val DEFAULT_MODEL_ID = "realesr-general-x4v3"

    @Volatile
    var registryEnabled: Boolean = true

    private val catalog = SuperResModelCatalog(
        models = listOf(
            SuperResModelDescriptor(
                id = DEFAULT_MODEL_ID,
                displayName = "Real-ESRGAN General x4v3",
                architecture = "SRVGGNet compact",
                paramAssetPath = "magiccam_sr/realesr-general-x4v3.param",
                binAssetPath = "magiccam_sr/realesr-general-x4v3.bin",
                inputBlob = "data",
                outputBlob = "output",
                paramMagic = "7767517",
                paramSizeHintBytes = 6_339L,
                binSizeHintBytes = 2_435_272L,
                paramSha256 = "77e97ac977c2572ca9d94374a098407845f4fc76eed82cf03c70c9c829b61af3",
                binSha256 = "01450f4a79b81c0f1f3eeefc31121167886125c25e41a6d4773e8ec8062528a1",
                scale = 4,
                recommendedTileSize = 256,
                overlap = 32,
                numThreads = 4,
                useGpu = true,
                claheClip = 2.0f,
                claheGrid = 8,
                sharpenAmount = 0.35f,
                maxOutputPixels = 36_000_000L,
                captureRoiMaxOutputPixels = 6_000_000L,
                inputChannels = 3,
                outputChannels = 3,
                inputColorOrder = "RGB",
                outputColorOrder = "RGB",
                inputNormalization = "float32 planar RGB; BGR uint8 converted to RGB and divided by 255",
                outputNormalization = "float32 planar RGB; unit range scaled to 0..255, direct byte range accepted, then clamped",
                license = "Real-ESRGAN BSD-3-Clause; bundled NCNN release MIT",
                licenseAssetPaths = listOf(
                    "magiccam_sr/LICENSE-Real-ESRGAN.txt",
                    "magiccam_sr/LICENSE-realesrgan-ncnn-vulkan-MIT.txt"
                ),
                source = "TheSuperHackers/GeneralsTools@b802b9a09062c5c3ba8f79cd16f33142663ed904",
                verificationStatus = SuperResModelStatus.VERIFIED,
                tier = SuperResModelTier.BASELINE
            )
        ),
        defaultModelId = DEFAULT_MODEL_ID
    )
    private val rejectedReasons = ConcurrentHashMap<String, String>()

    val models: List<SuperResModelDescriptor>
        get() = catalog.models.map(::withRuntimeStatus)

    val defaultModel: SuperResModelDescriptor
        get() = requireModel(DEFAULT_MODEL_ID)

    fun find(modelId: String): SuperResModelDescriptor? =
        catalog.find(modelId)?.let(::withRuntimeStatus)

    fun requireModel(modelId: String): SuperResModelDescriptor =
        find(modelId) ?: throw IllegalArgumentException("Unknown super-resolution model id: $modelId")

    fun reject(modelId: String, reason: String): SuperResModelDescriptor {
        requireModel(modelId)
        val normalizedReason = reason.trim().ifBlank { "model validation failed without a reason" }
        rejectedReasons[modelId] = normalizedReason
        return requireModel(modelId)
    }

    internal fun resetRuntimeStatusForTests() {
        rejectedReasons.clear()
    }

    private fun withRuntimeStatus(model: SuperResModelDescriptor): SuperResModelDescriptor =
        rejectedReasons[model.id]?.let { reason ->
            model.copy(
                verificationStatus = SuperResModelStatus.REJECTED,
                rejectionReason = reason
            )
        } ?: model
}
