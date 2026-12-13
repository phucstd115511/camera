package com.magiccam.camera

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CancellationException

internal enum class SuperResModelStatus {
    UNVERIFIED,
    VERIFIED,
    REJECTED
}

internal enum class SuperResModelTier {
    FAST,
    BALANCED,
    QUALITY
}

/** Immutable asset, graph, normalization, and runtime contract for one NCNN model. */
internal data class SuperResModelDescriptor(
    val id: String,
    val paramAsset: String,
    val binAsset: String,
    val scale: Int,
    val recommendedTileSize: Int,
    val norm: String,
    val license: String,
    val source: String,
    val status: SuperResModelStatus,
    val rejectReason: String? = null,
    val tier: SuperResModelTier,
    val displayName: String,
    val architecture: String,
    val inputBlob: String,
    val outputBlob: String,
    val paramMagic: String,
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
    val licenseAssetPaths: List<String>
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            "model id must be a filesystem-safe lowercase identifier: $id"
        }
        require(displayName.isNotBlank() && architecture.isNotBlank()) {
            "model $id must have a display name and architecture"
        }
        require(isSafeAssetPath(paramAsset) && paramAsset.contains('/') &&
            paramAsset.endsWith(".param")) {
            "model $id must define a safe NCNN .param asset path"
        }
        require(isSafeAssetPath(binAsset) && binAsset.contains('/') &&
            binAsset.endsWith(".bin")) {
            "model $id must define a safe NCNN .bin asset path"
        }
        require(paramAsset != binAsset) {
            "model $id must define distinct param and bin asset paths"
        }
        require(inputBlob.isNotBlank() && outputBlob.isNotBlank() && inputBlob != outputBlob) {
            "model $id must define distinct non-empty input/output blobs"
        }
        require(paramMagic.isNotBlank()) { "model $id must define the NCNN param magic" }
        require((scale == 2 || scale == 4) && recommendedTileSize > 0 &&
            overlap in 0 until recommendedTileSize && numThreads > 0) {
            "model $id has unsupported scale or invalid tile/thread settings"
        }
        require(inputChannels == 3 && outputChannels == 3 &&
            inputColorOrder.isNotBlank() && outputColorOrder.isNotBlank() &&
            norm.isNotBlank()) {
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
        require((status == SuperResModelStatus.REJECTED) ==
            !rejectReason.isNullOrBlank()) {
            "model $id must include a reason only when its status is REJECTED"
        }
    }

    val assetDirectory: String get() = paramAsset.substringBeforeLast('/')
    val paramFile: String get() = paramAsset.substringAfterLast('/')
    val binFile: String get() = binAsset.substringAfterLast('/')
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
 * Registry of packaged super-resolution models and runtime rejection state.
 * Contains only the bundled Real-ESRGAN general-x4v3 entry; runtime acceptance
 * validates asset presence, non-empty payloads, NCNN magic 7767517, native
 * load_param/load_model, and the 64x64 self-test without hardcoded hashes.
 */
internal object SuperResModelRegistry {
    const val DEFAULT_MODEL_ID = "realesr-general-x4v3"
    const val SR_LOG_TAG = "MAGICCAM_SR"

    @Volatile
    var registryEnabled: Boolean = true

    private val catalog = SuperResModelCatalog(
        models = listOf(
            SuperResModelDescriptor(
                id = DEFAULT_MODEL_ID,
                paramAsset = "magiccam_sr/realesr-general-x4v3.param",
                binAsset = "magiccam_sr/realesr-general-x4v3.bin",
                scale = 4,
                recommendedTileSize = 256,
                norm = "input: float32 planar RGB (BGR uint8 -> RGB / 255 -> [0..1]); " +
                    "output: float32 planar RGB (* 255 if <= 2.0 else direct 0..255, clamp 0..255 -> BGR uint8)",
                license = "Real-ESRGAN BSD-3-Clause (Xintao Wang); realesrgan-ncnn-vulkan MIT (Xintao Wang, nihui)",
                source = "TheSuperHackers/GeneralsTools@b802b9a09062c5c3ba8f79cd16f33142663ed904 " +
                    "(Real-ESRGAN-ncnn-vulkan v0.2.0)",
                status = SuperResModelStatus.VERIFIED,
                rejectReason = null,
                tier = SuperResModelTier.FAST,
                displayName = "Real-ESRGAN General x4v3",
                architecture = "SRVGGNet compact",
                inputBlob = "data",
                outputBlob = "output",
                paramMagic = "7767517",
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
                licenseAssetPaths = listOf(
                    "magiccam_sr/LICENSE-Real-ESRGAN.txt",
                    "magiccam_sr/LICENSE-realesrgan-ncnn-vulkan-MIT.txt"
                )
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
                status = SuperResModelStatus.REJECTED,
                rejectReason = reason
            )
        } ?: model
}

internal interface SuperResLogSink {
    fun info(tag: String, message: String)
    fun warn(tag: String, message: String, error: Throwable? = null)
    fun error(tag: String, message: String, error: Throwable? = null)
}

internal data class SuperResLoadResult(
    val ok: Boolean,
    val model: SuperResModelDescriptor,
    val modelDir: File? = null,
    val backend: String? = null,
    val errorReason: String? = null,
    val runtimeReady: Boolean = false
)

/**
 * Shared asset staging, NCNN magic validation, native load/self-test orchestration,
 * and rejection reporting for both runtime SR and the model test harness.
 */
internal object SuperResModelLoader {
    fun stageAsset(
        openAsset: (String) -> InputStream,
        assetPath: String,
        dest: File,
        expectedMagic: String? = null,
        logSink: SuperResLogSink
    ): Long {
        val parent = dest.parentFile
            ?: throw IllegalStateException("missing parent directory for ${dest.absolutePath}")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("could not create model cache directory ${parent.absolutePath}")
        }
        val temp = File(parent, "${dest.name}.tmp")
        if (temp.exists() && !temp.delete()) {
            throw IllegalStateException("could not clear temporary model file ${temp.absolutePath}")
        }

        var copiedBytes = 0L
        var actualMagic = if (expectedMagic == null) "n/a" else "unavailable"
        try {
            openAsset(assetPath).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        copiedBytes += read
                    }
                }
            }
            check(copiedBytes > 0L) {
                "empty model asset: $assetPath (0 bytes)"
            }
            if (expectedMagic != null) {
                actualMagic = temp.bufferedReader(Charsets.US_ASCII).use {
                    it.readLine()?.trim().orEmpty()
                }
                check(actualMagic == expectedMagic) {
                    "NCNN param magic mismatch asset=$assetPath " +
                        "expected=$expectedMagic actual=${actualMagic.ifEmpty { "<empty>" }}"
                }
            }
            if (dest.exists() && !dest.delete()) {
                throw IllegalStateException("could not remove stale cached model file ${dest.absolutePath}")
            }
            if (!temp.renameTo(dest)) {
                temp.copyTo(dest, overwrite = true)
                check(temp.delete()) { "could not remove temporary model file ${temp.absolutePath}" }
            }
            val cachedBytes = if (dest.isFile) dest.length() else -1L
            check(cachedBytes == copiedBytes && cachedBytes > 0L) {
                "cached model file size check failed asset=$assetPath expected=$copiedBytes actual=$cachedBytes"
            }
            logSink.info(
                SuperResModelRegistry.SR_LOG_TAG,
                "model asset staged asset=$assetPath path=${dest.absolutePath} " +
                    "bytes=$copiedBytes expectedMagic=${expectedMagic ?: "n/a"} actualMagic=$actualMagic"
            )
            return copiedBytes
        } catch (error: Throwable) {
            if (temp.exists() && !temp.delete()) {
                logSink.warn(
                    SuperResModelRegistry.SR_LOG_TAG,
                    "failed to delete temp model file ${temp.absolutePath}"
                )
            }
            if (dest.exists() && !dest.delete()) {
                logSink.warn(
                    SuperResModelRegistry.SR_LOG_TAG,
                    "failed to delete incomplete cached model file ${dest.absolutePath}"
                )
            }
            logSink.error(
                SuperResModelRegistry.SR_LOG_TAG,
                "model asset staging failed asset=$assetPath copiedBytes=$copiedBytes " +
                    "expectedMagic=${expectedMagic ?: "n/a"} actualMagic=$actualMagic " +
                    "reason=${error.message ?: error.javaClass.simpleName}",
                error
            )
            throw error
        }
    }

    fun prepareAssetsOnly(
        model: SuperResModelDescriptor,
        cacheRoot: File,
        openAsset: (String) -> InputStream,
        logSink: SuperResLogSink
    ): File {
        val modelDir = File(cacheRoot, model.id)
        if (!modelDir.isDirectory && !modelDir.mkdirs()) {
            throw IllegalStateException("could not create model cache directory ${modelDir.absolutePath}")
        }
        stageAsset(
            openAsset = openAsset,
            assetPath = model.paramAsset,
            dest = File(modelDir, model.paramFile),
            expectedMagic = model.paramMagic,
            logSink = logSink
        )
        stageAsset(
            openAsset = openAsset,
            assetPath = model.binAsset,
            dest = File(modelDir, model.binFile),
            expectedMagic = null,
            logSink = logSink
        )
        return modelDir
    }

    fun prepareAndInitialize(
        cacheRoot: File,
        openAsset: (String) -> InputStream,
        initNative: (model: SuperResModelDescriptor, modelDir: File, useGpu: Boolean) -> Pair<Boolean, String?>,
        logSink: SuperResLogSink,
        modelId: String = SuperResModelRegistry.DEFAULT_MODEL_ID,
        isAlreadyInitialized: Boolean = false
    ): SuperResLoadResult {
        val model = SuperResModelRegistry.requireModel(modelId)
        if (!SuperResModelRegistry.registryEnabled) {
            val reason = "SR model registry is disabled"
            logSink.warn(SuperResModelRegistry.SR_LOG_TAG, "model resolution skipped id=${model.id} reason=$reason")
            return SuperResLoadResult(ok = false, model = model, errorReason = reason)
        }
        if (model.status != SuperResModelStatus.VERIFIED) {
            val reason = model.rejectReason
                ?: "model ${model.id} status=${model.status.name}"
            logSink.error(
                SuperResModelRegistry.SR_LOG_TAG,
                "model unavailable id=${model.id} status=${model.status.name} reason=$reason"
            )
            return SuperResLoadResult(ok = false, model = model, errorReason = reason)
        }
        if (isAlreadyInitialized) {
            logSink.info(
                SuperResModelRegistry.SR_LOG_TAG,
                "ensureSuperResInitialized: ok=true model=${model.id} backend=already-initialized"
            )
            return SuperResLoadResult(
                ok = true,
                model = model,
                modelDir = File(cacheRoot, model.id),
                backend = "already-initialized",
                runtimeReady = true
            )
        }

        logSink.info(
            SuperResModelRegistry.SR_LOG_TAG,
            "model selected id=${model.id} status=${model.status.name} " +
                "tier=${model.tier.name} scale=${model.scale} " +
                "recommendedTileSize=${model.recommendedTileSize} " +
                "channels=${model.inputChannels}->${model.outputChannels} " +
                "norm=${model.norm} source=${model.source} license=${model.license}"
        )

        return try {
            val modelDir = prepareAssetsOnly(
                model = model,
                cacheRoot = cacheRoot,
                openAsset = openAsset,
                logSink = logSink
            )
            val (primaryOk, primaryDetail) = initNative(model, modelDir, model.useGpu)
            if (primaryOk) {
                val backend = if (model.useGpu) "vulkan" else "cpu"
                logSink.info(
                    SuperResModelRegistry.SR_LOG_TAG,
                    "runtime ready id=${model.id} backend=$backend " +
                        "selfTest=64x64->${64 * model.scale}x${64 * model.scale} passed"
                )
                SuperResLoadResult(
                    ok = true,
                    model = model,
                    modelDir = modelDir,
                    backend = backend,
                    runtimeReady = true
                )
            } else {
                val primaryFailure = primaryDetail?.takeIf { it.isNotBlank() }
                    ?: "${if (model.useGpu) "Vulkan" else "CPU"}-requested NCNN initialization failed without details"
                if (model.useGpu) {
                    logSink.warn(
                        SuperResModelRegistry.SR_LOG_TAG,
                        "Vulkan init failed id=${model.id} reason=$primaryFailure; retrying NCNN initialization on CPU"
                    )
                    val (cpuOk, cpuDetail) = initNative(model, modelDir, false)
                    if (cpuOk) {
                        logSink.warn(
                            SuperResModelRegistry.SR_LOG_TAG,
                            "runtime ready id=${model.id} backend=cpu fallbackFrom=vulkan " +
                                "selfTest=64x64->${64 * model.scale}x${64 * model.scale} passed"
                        )
                        return SuperResLoadResult(
                            ok = true,
                            model = model,
                            modelDir = modelDir,
                            backend = "cpu",
                            runtimeReady = true
                        )
                    }
                    val cpuFailure = cpuDetail?.takeIf { it.isNotBlank() }
                        ?: "CPU NCNN initialization failed without details"
                    val reason = "Vulkan initialization failed: $primaryFailure; CPU initialization failed: $cpuFailure"
                    val rejected = SuperResModelRegistry.reject(model.id, reason)
                    logSink.error(
                        SuperResModelRegistry.SR_LOG_TAG,
                        "model REJECTED id=${rejected.id} status=${rejected.status.name} reason=${rejected.rejectReason}"
                    )
                    return SuperResLoadResult(ok = false, model = rejected, modelDir = modelDir, errorReason = reason)
                }
                val reason = "CPU initialization failed: $primaryFailure"
                val rejected = SuperResModelRegistry.reject(model.id, reason)
                logSink.error(
                    SuperResModelRegistry.SR_LOG_TAG,
                    "model REJECTED id=${rejected.id} status=${rejected.status.name} reason=${rejected.rejectReason}"
                )
                SuperResLoadResult(ok = false, model = rejected, modelDir = modelDir, errorReason = reason)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val reason = error.message?.takeIf { it.isNotBlank() }
                ?: "${error.javaClass.simpleName} during model load"
            val rejected = SuperResModelRegistry.reject(model.id, reason)
            logSink.error(
                SuperResModelRegistry.SR_LOG_TAG,
                "model REJECTED id=${rejected.id} status=${rejected.status.name} reason=${rejected.rejectReason}",
                error
            )
            SuperResLoadResult(ok = false, model = rejected, errorReason = reason)
        }
    }
}
