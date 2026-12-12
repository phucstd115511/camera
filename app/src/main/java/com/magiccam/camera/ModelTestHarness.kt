package com.magiccam.camera

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.util.Log
import com.magiccam.BuildConfig
import com.magiccam.native.NativeBridge
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Default-off, on-device baseline harness. It iterates the packaged model registry;
 * the registry currently contains only the verified Real-ESRGAN x4v3 model.
 */
internal object DebugModelTestHarness {
    private const val TAG = "MAGICCAM_SR"
    private const val REGISTRY_TAG = "MAGICCAM_REG"
    private const val TRUTH_SIZE = 1024
    private const val JPEG_QUALITY = 80
    private val started = AtomicBoolean(false)

    private val csvColumns = listOf(
        "modelId", "architecture", "tileSize", "scale", "backendRequested", "backendActual", "scene", "variant",
        "ok", "outputWidth", "outputHeight", "psnrSrDb", "ssimSrLuma11", "psnrBicubicDb", "ssimBicubicLuma11",
        "deltaPsnrVsBicubicDb", "tileMs", "tilesProcessed", "msPerTile",
        "initMs", "batchWallMs", "peakProcessPssKb", "peakDeltaPssKb",
        "peakNativeHeapBytes", "batteryTempBeforeC", "batteryTempAfterC", "error"
    )

    private data class SyntheticScene(
        val id: String,
        val reference: File,
        val cleanInput: File,
        val compressedInput: File
    )

    private data class BenchmarkInput(
        val caseId: String,
        val variant: String,
        val input: File,
        val reference: File,
        val modelOutput: File,
        val bicubicOutput: File
    )

    private data class MemoryReading(
        val baselinePssKb: Long,
        val peakPssKb: Long,
        val peakNativeHeapBytes: Long
    ) {
        val peakDeltaPssKb: Long get() = max(0L, peakPssKb - baselinePssKb)
    }

    /** Called on an IO worker after a completed capture, only when enabled. */
    fun runOnce(context: Context) {
        if (!BuildConfig.DEBUG || !SuperResModelSpec.DEBUG_MODEL_TEST ||
            !SuperResModelRegistry.registryEnabled ||
            !started.compareAndSet(false, true)
        ) return

        val sessionId = "${System.currentTimeMillis()}_${System.nanoTime()}"
        val reportRoot = context.getExternalFilesDir("model_test")
            ?: File(context.filesDir, "model_test")
        val sessionDir = File(reportRoot, sessionId)
        val rows = JSONArray()
        val backendReports = JSONArray()
        val registryEntries = SuperResModelRegistry.models
        val registryModels = registryEntries.filter {
            it.verificationStatus == SuperResModelStatus.VERIFIED
        }
        val defaultModel = SuperResModelRegistry.defaultModel
        val initialBatteryTempC = batteryTemperatureC(context)
        val runtimeInfo = parseJson(NativeBridge.superResRuntimeInfoJson())
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val systemMemory = ActivityManager.MemoryInfo().also { info ->
            runCatching { activityManager?.getMemoryInfo(info) }
        }
        val device = JSONObject()
            .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("javaArch", System.getProperty("os.arch") ?: "unknown")
            .put("availableProcessors", Runtime.getRuntime().availableProcessors())
            .put("memoryClassMb", activityManager?.memoryClass ?: JSONObject.NULL)
            .put("largeMemoryClassMb", activityManager?.largeMemoryClass ?: JSONObject.NULL)
            .put("totalDeviceRamMb", if (systemMemory.totalMem > 0L) systemMemory.totalMem / (1024L * 1024L) else JSONObject.NULL)
            .put("ncnnVersion", runtimeInfo?.optString("ncnnVersion", "unknown") ?: "unknown")
            .put("vulkanCompiled", runtimeInfo?.optBoolean("vulkanCompiled", false) ?: false)
            .put("vulkanDeviceCount", runtimeInfo?.optInt("vulkanDeviceCount", 0) ?: 0)
            .put("vulkanAvailable", runtimeInfo?.optBoolean("vulkanAvailable", false) ?: false)
            .put("batteryTempInitialC", initialBatteryTempC ?: JSONObject.NULL)
        val report = JSONObject()
            .put("createdAtEpochMs", System.currentTimeMillis())
            .put("device", device)
            .put("syntheticTest", JSONObject()
                .put("referenceWidthPx", TRUTH_SIZE)
                .put("referenceHeightPx", TRUTH_SIZE)
                .put("inputDimensions", "reference dimensions divided by the registered model scale")
                .put("downsample", "exact model.scale x model.scale pixel area average")
                .put("jpegQuality", JPEG_QUALITY))
            .put("model", modelMetadata(defaultModel)
                .put("postProcessing", "disabled for model-capacity PSNR/SSIM measurement"))
            .put("modelRegistry", JSONObject()
                .put("registryEnabled", SuperResModelRegistry.registryEnabled)
                .put("defaultModelId", defaultModel.id)
                .put("modelCount", registryEntries.size)
                .put("verifiedModelCount", registryModels.size)
                .put("models", JSONArray(registryEntries.map(::modelMetadata)))
                .put("benchmarkScope", "all VERIFIED packaged entries in SuperResModelRegistry"))
            .put("metricsDefinition", JSONObject()
                .put("psnr", "RGB 8-bit PSNR against generated high-resolution reference")
                .put("ssim", "11x11 Gaussian-window SSIM on luma, sigma=1.5")
                .put("bicubic", "OpenCV INTER_CUBIC from the input generated for each registered model scale")
                .put("downsample", "exact model.scale by model.scale pixel area average")
                .put("psnrGain", "deltaPsnrVsBicubicDb = SR PSNR minus bicubic PSNR; positive values favor SR on this synthetic reference")
                .put("memory", "sampled process PSS and native heap; GPU-driver allocations may not be included"))

        Log.i(
            TAG,
            "MODEL_TEST device abi=${Build.SUPPORTED_ABIS.joinToString()} " +
                "cores=${Runtime.getRuntime().availableProcessors()} " +
                "memoryClassMb=${activityManager?.memoryClass} " +
                "largeMemoryClassMb=${activityManager?.largeMemoryClass} " +
                "totalDeviceRamMb=${device.optLong("totalDeviceRamMb", -1L)} " +
                "ncnnVersion=${device.optString("ncnnVersion")} " +
                "vulkanCompiled=${device.optBoolean("vulkanCompiled")} " +
                "vulkanDeviceCount=${device.optInt("vulkanDeviceCount")} " +
                "vulkanAvailable=${device.optBoolean("vulkanAvailable")} " +
                "batteryTempInitialC=${formatNullable(initialBatteryTempC)}"
        )

        try {
            check(sessionDir.mkdirs() || sessionDir.isDirectory) {
                "could not create model-test report directory"
            }
            writeJson(File(sessionDir, "device.json"), device)
            check(registryModels.isNotEmpty()) { "no VERIFIED super-resolution models are registered" }
            val scenesByModel = registryModels.associate { model ->
                model.id to generateSyntheticScenes(
                    directory = File(File(sessionDir, "synthetic"), model.id),
                    scale = model.scale
                )
            }
            val modelCacheRoot = File(context.cacheDir, "magiccam_sr")
            for (model in registryModels) {
                val scenes = scenesByModel.getValue(model.id)
                val modelDir = File(modelCacheRoot, model.id)
                try {
                    prepareBundledModelFiles(context, model, modelDir)
                } catch (error: Throwable) {
                    val reason = "benchmark asset validation failed: " +
                        (error.message ?: error.javaClass.simpleName)
                    val rejected = SuperResModelRegistry.reject(model.id, reason)
                    Log.e(
                        REGISTRY_TAG,
                        "model rejected id=${rejected.id} status=${rejected.verificationStatus.name} " +
                            "reason=${rejected.rejectionReason}",
                        error
                    )
                    throw error
                }
                val benchmarkInputs = buildBenchmarkInputs(
                    scenes = scenes,
                    outputRoot = File(File(sessionDir, "outputs"), model.id),
                    model = model
                )

                listOf(true to "vulkan", false to "cpu").forEach { (useGpu, backendName) ->
                    val flatCases = flattenCases(benchmarkInputs, backendName)
                    val temperatureBeforeC = batteryTemperatureC(context)
                    val sampler = PssSampler().also(PssSampler::start)
                    val batchStartNs = System.nanoTime()
                    val nativeJson = try {
                        NativeBridge.runModelBenchmarkBatchJson(
                            modelDir = modelDir.absolutePath,
                            paramName = model.paramFile,
                            binName = model.binFile,
                            inputBlobName = model.inputBlob,
                            outputBlobName = model.outputBlob,
                            flattenedCases = flatCases,
                            useGpu = useGpu,
                            scale = model.scale,
                            tileSize = model.tileSize,
                            overlap = model.overlap,
                            numThreads = model.numThreads,
                            maxOutputPixels = model.maxOutputPixels
                        )
                    } catch (error: Throwable) {
                        Log.e(TAG, "MODEL_TEST native batch threw model=${model.id} backend=$backendName", error)
                        null
                    }
                    val batchWallMs = (System.nanoTime() - batchStartNs) / 1_000_000.0
                    val memory = sampler.finish()
                    val temperatureAfterC = batteryTemperatureC(context)
                    val nativeResult = parseJson(nativeJson)
                    val initialized = nativeResult?.optBoolean("initialized", false) ?: false
                    val backendError = when {
                        nativeResult == null && nativeJson.isNullOrBlank() -> "native benchmark returned no report"
                        nativeResult == null -> "native benchmark returned malformed JSON"
                        else -> nativeResult.optString("error").takeIf(String::isNotBlank).orEmpty()
                    }
                    val initMs = nativeResult?.optDouble("initMs", Double.NaN) ?: Double.NaN
                    val samples = nativeResult?.optJSONArray("samples")
                    val rowsBefore = rows.length()
                    if (samples != null && samples.length() > 0) {
                        for (index in 0 until samples.length()) {
                            val sample = samples.optJSONObject(index) ?: continue
                            val row = benchmarkRow(
                                model = model,
                                sample = sample,
                                backendRequested = backendName,
                                initialized = initialized,
                                initMs = initMs,
                                batchWallMs = batchWallMs,
                                memory = memory,
                                temperatureBeforeC = temperatureBeforeC,
                                temperatureAfterC = temperatureAfterC
                            )
                            rows.put(row)
                            Log.i(
                                TAG,
                                "MODEL_TEST sample model=${model.id} " +
                                    "backendRequested=$backendName backendActual=${row.optString("backendActual")} " +
                                    "scene=${row.optString("scene")} variant=${row.optString("variant")} " +
                                    "ok=${row.optBoolean("ok")} PSNR_SR_dB=${formatJsonNumber(row, "psnrSrDb")} " +
                                    "SSIM_SR=${formatJsonNumber(row, "ssimSrLuma11")} " +
                                    "PSNR_bicubic_dB=${formatJsonNumber(row, "psnrBicubicDb")} " +
                                    "beatsBicubic_dB=${formatJsonNumber(row, "deltaPsnrVsBicubicDb")} " +
                                    "msPerTile=${formatJsonNumber(row, "msPerTile")} " +
                                    "peakPssKb=${row.optLong("peakProcessPssKb", -1L)} " +
                                    "batteryTempBeforeC=${formatJsonNumber(row, "batteryTempBeforeC")} " +
                                    "batteryTempAfterC=${formatJsonNumber(row, "batteryTempAfterC")} " +
                                    "reason=${row.optString("error")}"
                            )
                        }
                    }
                    if (rows.length() == rowsBefore) {
                        rows.put(failedRow(
                            model = model,
                            backendRequested = backendName,
                            error = backendError.ifBlank {
                                if (!initialized) "backend initialization failed" else "native benchmark returned no samples"
                            },
                            initMs = initMs,
                            batchWallMs = batchWallMs,
                            memory = memory,
                            temperatureBeforeC = temperatureBeforeC,
                            temperatureAfterC = temperatureAfterC
                        ))
                    }
                    val backendReport = JSONObject()
                        .put("modelId", model.id)
                        .put("backendRequested", backendName)
                        .put("initialized", initialized)
                        .put("error", backendError)
                        .put("initMs", finiteOrNull(initMs))
                        .put("batchWallMs", batchWallMs)
                        .put("peakProcessPssKb", memory.peakPssKb)
                        .put("peakDeltaPssKb", memory.peakDeltaPssKb)
                        .put("peakNativeHeapBytes", memory.peakNativeHeapBytes)
                        .put("batteryTempBeforeC", temperatureBeforeC ?: JSONObject.NULL)
                        .put("batteryTempAfterC", temperatureAfterC ?: JSONObject.NULL)
                    backendReports.put(backendReport)
                    Log.i(
                        TAG,
                        "MODEL_TEST backend completed model=${model.id} requested=$backendName initialized=$initialized " +
                            "initMs=${formatNullable(initMs.takeIf(Double::isFinite))} " +
                            "wallMs=${String.format(Locale.US, "%.2f", batchWallMs)} " +
                            "peakPssKb=${memory.peakPssKb} peakDeltaPssKb=${memory.peakDeltaPssKb} " +
                            "peakNativeHeapBytes=${memory.peakNativeHeapBytes} " +
                            "batteryTempBeforeC=${formatNullable(temperatureBeforeC)} " +
                            "batteryTempAfterC=${formatNullable(temperatureAfterC)} " +
                            "reason=$backendError"
                    )
                }
            }
            report.put("syntheticScenes", JSONArray(scenesByModel[defaultModel.id].orEmpty().map { it.id }))
            report.put("syntheticScenesByModel", JSONArray(registryModels.map { model ->
                JSONObject()
                    .put("modelId", model.id)
                    .put("downsampleFactor", model.scale)
                    .put("sceneIds", JSONArray(scenesByModel.getValue(model.id).map { it.id }))
            }))
            report.put("modelsBenchmarked", JSONArray(registryModels.map { it.id }))
            report.put("backendRuns", backendReports)
            report.put("samples", rows)
            report.put("sessionDirectory", sessionDir.absolutePath)
            writeJson(File(sessionDir, "model_report.json"), report)
            writeCsv(File(sessionDir, "model_report.csv"), rows)
            Log.i(
                TAG,
                "MODEL_TEST report saved json=${File(sessionDir, "model_report.json").absolutePath} " +
                    "csv=${File(sessionDir, "model_report.csv").absolutePath} " +
                    "samples=${rows.length()} models=${registryModels.joinToString { it.id }}"
            )
        } catch (error: Throwable) {
            Log.e(TAG, "MODEL_TEST harness failed; capture path is unaffected", error)
            report.put("error", error.message ?: error.javaClass.simpleName)
            report.put("backendRuns", backendReports)
            report.put("samples", rows)
            report.put("sessionDirectory", sessionDir.absolutePath)
            runCatching {
                if (!sessionDir.exists()) sessionDir.mkdirs()
                writeJson(File(sessionDir, "model_report.json"), report)
                writeCsv(File(sessionDir, "model_report.csv"), rows)
            }.onFailure { writeError ->
                Log.w(TAG, "MODEL_TEST partial report could not be saved", writeError)
            }
        }
    }

    private fun modelMetadata(model: SuperResModelDescriptor): JSONObject = JSONObject()
        .put("id", model.id)
        .put("displayName", model.displayName)
        .put("architecture", model.architecture)
        .put("assetDirectory", model.assetDirectory)
        .put("paramAssetPath", model.paramAssetPath)
        .put("binAssetPath", model.binAssetPath)
        .put("paramFile", model.paramFile)
        .put("binFile", model.binFile)
        .put("inputBlob", model.inputBlob)
        .put("outputBlob", model.outputBlob)
        .put("inputChannels", model.inputChannels)
        .put("outputChannels", model.outputChannels)
        .put("inputColorOrder", model.inputColorOrder)
        .put("outputColorOrder", model.outputColorOrder)
        .put("inputNormalization", model.inputNormalization)
        .put("outputNormalization", model.outputNormalization)
        .put("license", model.license)
        .put("licenseAssetPaths", JSONArray(model.licenseAssetPaths))
        .put("source", model.source)
        .put("verificationStatus", model.verificationStatus.name)
        .put("rejectionReason", model.rejectionReason ?: JSONObject.NULL)
        .put("tier", model.tier.name)
        .put("paramMagic", model.paramMagic)
        .put("paramSizeHintBytes", model.paramSizeHintBytes)
        .put("binSizeHintBytes", model.binSizeHintBytes)
        .put("paramSha256", model.paramSha256)
        .put("binSha256", model.binSha256)
        .put("scale", model.scale)
        .put("benchmarkInputWidthPx", TRUTH_SIZE / model.scale)
        .put("benchmarkInputHeightPx", TRUTH_SIZE / model.scale)
        .put("downsampleFactor", model.scale)
        .put("tileSize", model.tileSize)
        .put("recommendedTileSize", model.recommendedTileSize)
        .put("overlap", model.overlap)
        .put("numThreads", model.numThreads)
        .put("useGpuByDefault", model.useGpu)

    private fun prepareBundledModelFiles(
        context: Context,
        model: SuperResModelDescriptor,
        modelDir: File
    ) {
        check(modelDir.mkdirs() || modelDir.isDirectory) {
            "could not create model-test cache directory: ${modelDir.absolutePath}"
        }
        val paramFile = File(modelDir, model.paramFile)
        val binFile = File(modelDir, model.binFile)
        if (assetMismatch(paramFile, model.paramSizeHintBytes, model.paramSha256, model.paramMagic) != null) {
            copyBundledAsset(context, model.paramAssetPath, paramFile)
        }
        if (assetMismatch(binFile, model.binSizeHintBytes, model.binSha256) != null) {
            copyBundledAsset(context, model.binAssetPath, binFile)
        }
        val paramMismatch = assetMismatch(
            paramFile, model.paramSizeHintBytes, model.paramSha256, model.paramMagic
        )
        check(paramMismatch == null) {
            "model-test param verification failed model=${model.id}: $paramMismatch"
        }
        val binMismatch = assetMismatch(binFile, model.binSizeHintBytes, model.binSha256)
        check(binMismatch == null) {
            "model-test bin verification failed model=${model.id}: $binMismatch"
        }
    }

    private fun assetMismatch(
        file: File,
        expectedSizeBytes: Long,
        expectedSha256: String,
        expectedMagic: String? = null
    ): String? {
        if (!file.isFile) return "missing file ${file.name}"
        if (file.length() != expectedSizeBytes) {
            return "size mismatch expected=$expectedSizeBytes actual=${file.length()}"
        }
        val actualSha256 = sha256File(file)
        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            return "SHA-256 mismatch expected=$expectedSha256 actual=$actualSha256"
        }
        if (expectedMagic != null) {
            val actualMagic = runCatching {
                file.bufferedReader(Charsets.US_ASCII).use { it.readLine()?.trim().orEmpty() }
            }.getOrElse { return "could not read NCNN param magic: ${it.message}" }
            if (actualMagic != expectedMagic) {
                return "NCNN param magic mismatch expected=$expectedMagic actual=$actualMagic"
            }
        }
        return null
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }

    private fun copyBundledAsset(context: Context, assetPath: String, destination: File) {
        val temporary = File(destination.parentFile, "${destination.name}.model_test.tmp")
        runCatching { temporary.delete() }
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            check(temporary.isFile && temporary.length() > 0L) {
                "bundled model asset is empty: $assetPath"
            }
            if (destination.exists()) {
                check(destination.delete()) { "could not replace cached model file: ${destination.name}" }
            }
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                check(temporary.delete()) { "could not remove temporary model file: ${temporary.name}" }
            }
            check(destination.isFile && destination.length() > 0L) {
                "could not prepare bundled model file: ${destination.absolutePath}"
            }
        } catch (error: Throwable) {
            runCatching { temporary.delete() }
            throw IllegalStateException("could not copy bundled model asset $assetPath: ${error.message}", error)
        }
    }

    private fun generateSyntheticScenes(directory: File, scale: Int): List<SyntheticScene> {
        require((scale == 2 || scale == 4) && TRUTH_SIZE % scale == 0) {
            "synthetic reference size $TRUTH_SIZE must be divisible by supported model scale $scale"
        }
        check(directory.mkdirs() || directory.isDirectory) { "could not create synthetic scene directory" }
        val sceneGenerators: List<Pair<String, () -> Bitmap>> = listOf(
            "siemens_star" to ::createSiemensStar,
            "square_grid" to ::createSquareGrid,
            "text_sizes" to ::createTextChart,
            "color_gradient" to ::createGradient,
            "grain_noise" to ::createNoiseField,
            "leaf_texture" to ::createLeafTexture
        )
        return sceneGenerators.map { (id, generator) ->
            val sceneDir = File(directory, id).also {
                check(it.mkdirs() || it.isDirectory) { "could not create scene directory: $id" }
            }
            val truth = generator()
            val truthFile = File(sceneDir, "truth_${scale}x.png")
            savePng(truth, truthFile)

            val clean = downsampleArea(truth, scale)
            val cleanFile = File(sceneDir, "input_clean_x${scale}.png")
            savePng(clean, cleanFile)

            val jpegFile = File(sceneDir, "input_jpeg_q80_x${scale}.jpg")
            FileOutputStream(jpegFile).use { output ->
                check(clean.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                    "could not encode q80 synthetic input: $id"
                }
            }
            val jpegDecoded = BitmapFactory.decodeFile(jpegFile.absolutePath)
                ?: throw IllegalStateException("could not decode q80 synthetic input: $id")
            val jpegPngFile = File(sceneDir, "input_jpeg_q80_x${scale}_decoded.png")
            savePng(jpegDecoded, jpegPngFile)

            truth.recycle()
            clean.recycle()
            jpegDecoded.recycle()
            SyntheticScene(id, truthFile, cleanFile, jpegFile)
        }
    }

    private fun buildBenchmarkInputs(
        scenes: List<SyntheticScene>,
        outputRoot: File,
        model: SuperResModelDescriptor
    ): List<BenchmarkInput> {
        check(outputRoot.mkdirs() || outputRoot.isDirectory) { "could not create benchmark output directory" }
        return scenes.flatMap { scene ->
            listOf(
                "clean" to scene.cleanInput,
                "jpeg_q80" to scene.compressedInput
            ).map { (variant, input) ->
                val outputDir = File(outputRoot, "${scene.id}_$variant")
                check(outputDir.mkdirs() || outputDir.isDirectory) {
                    "could not create output directory for ${scene.id}/$variant"
                }
                BenchmarkInput(
                    caseId = scene.id,
                    variant = variant,
                    input = input,
                    reference = scene.reference,
                    modelOutput = File(outputDir, "sr_${model.id}_x${model.scale}.png"),
                    bicubicOutput = File(outputDir, "bicubic_x${model.scale}.png")
                )
            }
        }
    }

    private fun flattenCases(inputs: List<BenchmarkInput>, backend: String): Array<String> {
        val flattened = Array(inputs.size * 6) { "" }
        inputs.forEachIndexed { index, input ->
            val offset = index * 6
            flattened[offset] = input.caseId
            flattened[offset + 1] = input.variant
            flattened[offset + 2] = input.input.absolutePath
            flattened[offset + 3] = input.reference.absolutePath
            flattened[offset + 4] = File(
                input.modelOutput.parentFile,
                "${backend}_${input.modelOutput.name}"
            ).absolutePath
            flattened[offset + 5] = input.bicubicOutput.absolutePath
        }
        return flattened
    }

    private fun benchmarkRow(
        model: SuperResModelDescriptor,
        sample: JSONObject,
        backendRequested: String,
        initialized: Boolean,
        initMs: Double,
        batchWallMs: Double,
        memory: MemoryReading,
        temperatureBeforeC: Double?,
        temperatureAfterC: Double?
    ): JSONObject {
        val row = JSONObject()
            .put("modelId", model.id)
            .put("architecture", model.architecture)
            .put("tileSize", model.tileSize)
            .put("scale", model.scale)
            .put("backendRequested", backendRequested)
            .put("backendActual", sample.optString("backend", backendRequested))
            .put("scene", sample.optString("caseId", "unknown"))
            .put("variant", sample.optString("variant", "unknown"))
            .put("ok", initialized && sample.optBoolean("ok", false))
            .put("outputWidth", sample.optInt("outputWidth", 0))
            .put("outputHeight", sample.optInt("outputHeight", 0))
            .put("tilesProcessed", sample.optInt("tilesProcessed", 0))
            .put("peakProcessPssKb", memory.peakPssKb)
            .put("peakDeltaPssKb", memory.peakDeltaPssKb)
            .put("peakNativeHeapBytes", memory.peakNativeHeapBytes)
            .put("initMs", finiteOrNull(initMs))
            .put("batchWallMs", batchWallMs)
            .put("batteryTempBeforeC", temperatureBeforeC ?: JSONObject.NULL)
            .put("batteryTempAfterC", temperatureAfterC ?: JSONObject.NULL)
            .put("error", sample.optString("error", ""))
        copyNumber(sample, row, "psnrSrDb", "psnrSrDb")
        copyNumber(sample, row, "ssimSr", "ssimSrLuma11")
        copyNumber(sample, row, "psnrBicubicDb", "psnrBicubicDb")
        copyNumber(sample, row, "ssimBicubic", "ssimBicubicLuma11")
        copyNumber(sample, row, "deltaPsnrVsBicubicDb", "deltaPsnrVsBicubicDb")
        copyNumber(sample, row, "tileMs", "tileMs")
        copyNumber(sample, row, "msPerTile", "msPerTile")
        return row
    }

    private fun failedRow(
        model: SuperResModelDescriptor,
        backendRequested: String,
        error: String,
        initMs: Double,
        batchWallMs: Double,
        memory: MemoryReading,
        temperatureBeforeC: Double?,
        temperatureAfterC: Double?
    ) = JSONObject()
        .put("modelId", model.id)
        .put("architecture", model.architecture)
        .put("tileSize", model.tileSize)
        .put("scale", model.scale)
        .put("backendRequested", backendRequested)
        .put("backendActual", "unavailable")
        .put("scene", "*")
        .put("variant", "*")
        .put("ok", false)
        .put("outputWidth", 0)
        .put("outputHeight", 0)
        .put("psnrSrDb", JSONObject.NULL)
        .put("ssimSrLuma11", JSONObject.NULL)
        .put("psnrBicubicDb", JSONObject.NULL)
        .put("ssimBicubicLuma11", JSONObject.NULL)
        .put("deltaPsnrVsBicubicDb", JSONObject.NULL)
        .put("tileMs", JSONObject.NULL)
        .put("tilesProcessed", 0)
        .put("msPerTile", JSONObject.NULL)
        .put("initMs", finiteOrNull(initMs))
        .put("batchWallMs", batchWallMs)
        .put("peakProcessPssKb", memory.peakPssKb)
        .put("peakDeltaPssKb", memory.peakDeltaPssKb)
        .put("peakNativeHeapBytes", memory.peakNativeHeapBytes)
        .put("batteryTempBeforeC", temperatureBeforeC ?: JSONObject.NULL)
        .put("batteryTempAfterC", temperatureAfterC ?: JSONObject.NULL)
        .put("error", error)

    private fun copyNumber(source: JSONObject, destination: JSONObject, from: String, to: String) {
        val value = if (source.isNull(from)) JSONObject.NULL else source.optDouble(from, Double.NaN)
        destination.put(to, if (value is Double) finiteOrNull(value) else value)
    }

    private fun writeCsv(file: File, rows: JSONArray) {
        file.parentFile?.let { check(it.mkdirs() || it.isDirectory) }
        val output = StringBuilder()
        output.append(csvColumns.joinToString(",") { csv(it) }).append('\n')
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            output.append(csvColumns.joinToString(",") { column ->
                csv(if (row.isNull(column)) "" else row.optString(column, ""))
            }).append('\n')
        }
        file.writeText(output.toString(), Charsets.UTF_8)
    }

    private fun writeJson(file: File, json: JSONObject) {
        file.parentFile?.let { check(it.mkdirs() || it.isDirectory) }
        file.writeText(json.toString(2), Charsets.UTF_8)
    }

    private fun csv(value: String): String = "\"${value.replace("\"", "\"\"")}\""

    private fun parseJson(text: String?): JSONObject? =
        text?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun formatJsonNumber(json: JSONObject, key: String): String {
        if (json.isNull(key)) return "unavailable"
        val value = json.optDouble(key, Double.NaN)
        return if (value.isFinite()) String.format(Locale.US, "%.4f", value) else "unavailable"
    }

    private fun formatNullable(value: Double?): String =
        value?.takeIf(Double::isFinite)?.let { String.format(Locale.US, "%.2f", it) } ?: "unavailable"

    private fun finiteOrNull(value: Double): Any =
        if (value.isFinite()) value else JSONObject.NULL

    private fun batteryTemperatureC(context: Context): Double? = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenthsC >= 0) tenthsC / 10.0 else null
    } catch (error: Throwable) {
        Log.w(TAG, "MODEL_TEST battery temperature unavailable", error)
        null
    }

    private fun savePng(bitmap: Bitmap, file: File) {
        file.parentFile?.let { check(it.mkdirs() || it.isDirectory) }
        FileOutputStream(file).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                "could not save PNG: ${file.name}"
            }
        }
    }

    private fun downsampleArea(source: Bitmap, factor: Int): Bitmap {
        require(factor > 0 && source.width % factor == 0 && source.height % factor == 0)
        val sourcePixels = IntArray(source.width * source.height)
        source.getPixels(sourcePixels, 0, source.width, 0, 0, source.width, source.height)
        val outputWidth = source.width / factor
        val outputHeight = source.height / factor
        val outputPixels = IntArray(outputWidth * outputHeight)
        val area = factor * factor
        for (outY in 0 until outputHeight) {
            val sourceY = outY * factor
            for (outX in 0 until outputWidth) {
                val sourceX = outX * factor
                var red = 0
                var green = 0
                var blue = 0
                for (dy in 0 until factor) {
                    val rowOffset = (sourceY + dy) * source.width + sourceX
                    for (dx in 0 until factor) {
                        val pixel = sourcePixels[rowOffset + dx]
                        red += Color.red(pixel)
                        green += Color.green(pixel)
                        blue += Color.blue(pixel)
                    }
                }
                outputPixels[outY * outputWidth + outX] = Color.rgb(
                    (red + area / 2) / area,
                    (green + area / 2) / area,
                    (blue + area / 2) / area
                )
            }
        }
        return Bitmap.createBitmap(outputPixels, outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
    }

    private fun createSiemensStar(): Bitmap = bitmapFromPixels { x, y ->
        val center = (TRUTH_SIZE - 1) / 2.0
        val dx = x - center
        val dy = y - center
        val radius = sqrt(dx * dx + dy * dy)
        if (radius > TRUTH_SIZE * 0.47) {
            Color.rgb(224, 224, 224)
        } else if (radius < 14.0) {
            Color.rgb(128, 128, 128)
        } else {
            val phase = (atan2(dy, dx) + PI) / (2.0 * PI)
            val sector = floor(phase * 64.0).toInt()
            if (sector % 2 == 0) Color.WHITE else Color.BLACK
        }
    }

    private fun createSquareGrid(): Bitmap = bitmapFromPixels { x, y ->
        val cell = 32
        val lineWidth = 3
        if (x % cell < lineWidth || y % cell < lineWidth) Color.BLACK else Color.WHITE
    }

    private fun createTextChart(): Bitmap {
        val bitmap = Bitmap.createBitmap(TRUTH_SIZE, TRUTH_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(232, 232, 232))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val lines = listOf(
            28f to "Small 0123456789 OIl1 rn m",
            48f to "Medium ABCDEFG abcdefg 0123",
            82f to "LARGE ZoomForge SR 2026"
        )
        var baseline = 180f
        for ((size, text) in lines) {
            paint.textSize = size
            canvas.drawText(text, 48f, baseline, paint)
            baseline += size * 2.0f
        }
        canvas.drawRect(48f, 690f, 976f, 944f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(40, 40, 40)
        })
        paint.color = Color.WHITE
        paint.textSize = 36f
        canvas.drawText("White-on-black: 5x 10x", 72f, 770f, paint)
        paint.textSize = 22f
        canvas.drawText("Fine strokes | punctuation: . , : ; ! ? /", 72f, 850f, paint)
        return bitmap
    }

    private fun createGradient(): Bitmap = bitmapFromPixels { x, y ->
        val red = x * 255 / (TRUTH_SIZE - 1)
        val green = y * 255 / (TRUTH_SIZE - 1)
        val blue = (red + green) / 2
        Color.rgb(red, green, blue)
    }

    private fun createNoiseField(): Bitmap {
        val random = Random(0x5EEDC0DEL)
        return bitmapFromPixels {
                _, _ ->
            val base = 128 + random.nextInt(81) - 40
            Color.rgb(
                base.coerceIn(0, 255),
                (base + random.nextInt(25) - 12).coerceIn(0, 255),
                (base + random.nextInt(31) - 15).coerceIn(0, 255)
            )
        }
    }

    private fun createLeafTexture(): Bitmap {
        val bitmap = Bitmap.createBitmap(TRUTH_SIZE, TRUTH_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(16, 56, 34))
        val random = Random(0x1EAFC0DEL)
        val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(104, 145, 73)
            strokeWidth = 5f
            style = Paint.Style.STROKE
        }
        val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val veinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(194, 207, 117)
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        for (row in 0 until 8) {
            val stemX = 70f + row * 126f
            canvas.drawLine(stemX, 70f, stemX + 55f, 956f, stemPaint)
            for (leafIndex in 0 until 9) {
                val y = 120f + leafIndex * 96f + random.nextInt(38)
                val side = if (leafIndex % 2 == 0) -1f else 1f
                val x = stemX + side * (48f + random.nextInt(34))
                val length = 84f + random.nextInt(52)
                val width = 32f + random.nextInt(22)
                canvas.save()
                canvas.rotate(side * (18f + random.nextInt(22)), x, y)
                leafPaint.color = Color.rgb(
                    35 + random.nextInt(70),
                    96 + random.nextInt(112),
                    30 + random.nextInt(48)
                )
                canvas.drawOval(RectF(x - width, y - length, x + width, y + length), leafPaint)
                canvas.drawLine(x, y + length * 0.78f, x, y - length * 0.78f, veinPaint)
                for (vein in 1..4) {
                    val veinY = y - length * 0.55f + vein * length * 0.22f
                    val reach = width * (0.35f + 0.1f * vein)
                    canvas.drawLine(x, veinY, x - reach, veinY - length * 0.12f, veinPaint)
                    canvas.drawLine(x, veinY, x + reach, veinY - length * 0.12f, veinPaint)
                }
                canvas.restore()
            }
        }
        return bitmap
    }

    private inline fun bitmapFromPixels(crossinline colorAt: (Int, Int) -> Int): Bitmap {
        val pixels = IntArray(TRUTH_SIZE * TRUTH_SIZE)
        for (y in 0 until TRUTH_SIZE) {
            val row = y * TRUTH_SIZE
            for (x in 0 until TRUTH_SIZE) pixels[row + x] = colorAt(x, y)
        }
        return Bitmap.createBitmap(pixels, TRUTH_SIZE, TRUTH_SIZE, Bitmap.Config.ARGB_8888)
    }

    private class PssSampler {
        private val running = AtomicBoolean(false)
        private val lock = Any()
        @Volatile private var baselinePssKb = 0L
        @Volatile private var peakPssKb = 0L
        @Volatile private var peakNativeHeapBytes = 0L
        private val worker = Thread({
            while (running.get()) {
                sample()
                try {
                    Thread.sleep(40L)
                } catch (_: InterruptedException) {
                    break
                }
            }
            sample()
        }, "MagicCam-ModelTest-Memory")

        fun start() {
            running.set(true)
            sample()
            baselinePssKb = peakPssKb
            worker.start()
        }

        fun finish(): MemoryReading {
            running.set(false)
            runCatching { worker.join(2_000L) }
            sample()
            return MemoryReading(baselinePssKb, peakPssKb, peakNativeHeapBytes)
        }

        private fun sample() {
            try {
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                val pss = info.totalPss.toLong().coerceAtLeast(0L)
                val nativeHeap = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0L)
                synchronized(lock) {
                    peakPssKb = max(peakPssKb, pss)
                    peakNativeHeapBytes = max(peakNativeHeapBytes, nativeHeap)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "MODEL_TEST memory sample unavailable", error)
            }
        }
    }
}
