package com.magiccam.native

import android.graphics.Bitmap
import android.util.Log
import com.magiccam.camera.BurstCaptureConfig

/**
 * JNI bridge to the C++ post-capture pipeline.
 *
 * Contract:
 *   - `loadLibrary()` must be called once before any other method.
 *   - All heavy work is synchronous from Kotlin's perspective but runs on the
 *     calling thread; callers must dispatch to a background dispatcher.
 *   - Byte buffers handed over are owned by native for the duration of the call.
 *   - Handles are 64-bit opaque values; 0L means "invalid".
 *
 * Phase 2 `alignAndMerge()` consumes a stored burst job and returns a
 * 4-element Object array: [framesUsed, fallback, totalMs, error].
 */
object NativeBridge {

    private const val TAG = "MagicCam/Native"
    private const val SR_TAG = "MAGICCAM_SR"
    @Volatile private var loaded = false
    @Volatile private var nativePtr: Long = 0L
    @Volatile private var burstSubmitError: String? = null

    // ---- lifecycle --------------------------------------------------------
    @Synchronized
    fun loadLibrary() {
        if (loaded) return
        System.loadLibrary("zoomforge_native")
        nativePtr = nativeCreate()
        loaded = nativePtr != 0L
        if (!loaded) Log.e(TAG, "nativeCreate() returned 0 — native init failed")
    }

    fun isLoaded(): Boolean = loaded && nativePtr != 0L

    fun lastBurstSubmitError(): String? = burstSubmitError

    private fun rejectBurstSubmit(reason: String): Int {
        burstSubmitError = reason
        Log.e(SR_TAG, "burst submission rejected: $reason")
        return -1
    }

    @Synchronized
    fun destroy() {
        if (nativePtr != 0L) {
            nativeDestroy(nativePtr)
            nativePtr = 0L
        }
        loaded = false
    }

    // ---- Phase 1: handoff -------------------------------------------------
    /**
     * Hands a burst of YUV_420_888 frames to native for later align/merge/AI.
     * Returns a job id (>=0) on success, -1 on failure.
     *
     * Each frame carries direct plane buffers plus independent row/pixel
     * strides and lengths. JNI copies all required bytes before returning.
     */
    fun submitBurst(
        width: Int,
        height: Int,
        frames: List<BurstFrame>,
        referenceFrameIndex: Int = 0
    ): Int {
        burstSubmitError = null
        if (!isLoaded()) return rejectBurstSubmit("native bridge is not loaded")
        if (width <= 0 || height <= 0 || (width and 1) != 0 || (height and 1) != 0) {
            return rejectBurstSubmit("YUV 4:2:0 dimensions must be positive and even")
        }
        if (frames.size < 2 || frames.size > BurstCaptureConfig.MAX_FRAMES) {
            return rejectBurstSubmit("burst frame count must be between 2 and ${BurstCaptureConfig.MAX_FRAMES}")
        }
        if (referenceFrameIndex !in frames.indices) {
            return rejectBurstSubmit("reference frame index $referenceFrameIndex is outside 0..${frames.lastIndex}")
        }
        if (frames.any { frame -> frame.width != width || frame.height != height }) {
            return rejectBurstSubmit("per-frame dimensions do not match the burst dimensions")
        }
        if (frames.any { frame ->
                !frame.yBuffer.isDirect || !frame.uBuffer.isDirect || !frame.vBuffer.isDirect ||
                    frame.yBuffer.remaining() <= 0 || frame.uBuffer.remaining() <= 0 ||
                    frame.vBuffer.remaining() <= 0
            }) {
            return rejectBurstSubmit("burst planes must be non-empty direct buffers")
        }

        val n = frames.size
        val yPtrs = LongArray(n)
        val uPtrs = LongArray(n)
        val vPtrs = LongArray(n)
        val yStrides = IntArray(n)
        val yPixelStrides = IntArray(n)
        val uStrides = IntArray(n)
        val uPixelStrides = IntArray(n)
        val vStrides = IntArray(n)
        val vPixelStrides = IntArray(n)
        val yLengths = LongArray(n)
        val uLengths = LongArray(n)
        val vLengths = LongArray(n)
        val timestampsNs = LongArray(n)
        val exposureTimesNs = LongArray(n)
        val sensitivitiesIso = IntArray(n)
        val frameDurationsNs = LongArray(n)
        val sharpnessScores = DoubleArray(n)
        val frameWidths = IntArray(n)
        val frameHeights = IntArray(n)
        frames.forEachIndexed { i, frame ->
            yPtrs[i] = nativeGetBufferAddress(frame.yBuffer)
            uPtrs[i] = nativeGetBufferAddress(frame.uBuffer)
            vPtrs[i] = nativeGetBufferAddress(frame.vBuffer)
            yStrides[i] = frame.yStride
            yPixelStrides[i] = frame.yPixelStride
            uStrides[i] = frame.uStride
            uPixelStrides[i] = frame.uPixelStride
            vStrides[i] = frame.vStride
            vPixelStrides[i] = frame.vPixelStride
            yLengths[i] = frame.yBuffer.remaining().toLong()
            uLengths[i] = frame.uBuffer.remaining().toLong()
            vLengths[i] = frame.vBuffer.remaining().toLong()
            timestampsNs[i] = frame.timestampNs
            exposureTimesNs[i] = frame.exposureTimeNs
            sensitivitiesIso[i] = frame.sensitivityIso
            frameDurationsNs[i] = frame.frameDurationNs
            sharpnessScores[i] = frame.sharpnessScore
            frameWidths[i] = frame.width
            frameHeights[i] = frame.height
        }
        if (yPtrs.any { it == 0L } || uPtrs.any { it == 0L } || vPtrs.any { it == 0L }) {
            return rejectBurstSubmit("could not obtain native addresses for burst planes")
        }
        val nativeCopyStartNs = System.nanoTime()
        val jobId = nativeSubmitBurst(
            nativePtr, width, height, n,
            yPtrs, uPtrs, vPtrs,
            yStrides, yPixelStrides,
            uStrides, uPixelStrides,
            vStrides, vPixelStrides,
            yLengths, uLengths, vLengths, timestampsNs,
            exposureTimesNs, sensitivitiesIso, frameDurationsNs,
            sharpnessScores, frameWidths, frameHeights, referenceFrameIndex
        )
        Log.i(
            SR_TAG,
            "burst submitted jobId=$jobId frames=$n dimensions=${width}x${height} " +
                "referenceIndex=$referenceFrameIndex planeBytes=${yLengths.sum() + uLengths.sum() + vLengths.sum()} " +
                "jniCopyMs=${(System.nanoTime() - nativeCopyStartNs) / 1_000_000.0}"
        )
        if (jobId < 0) {
            burstSubmitError = lastSuperResError() ?: "native pipeline rejected burst frames"
            Log.e(SR_TAG, "burst submission failed: $burstSubmitError")
        }
        return jobId
    }

    // ---- Phase 2: align + merge -------------------------------------------
    /**
     * Runs ECC alignment + weighted-average merge on a stored job.
     * Returns a structured result for success, partial fallback, and hard
     * failure so callers can keep merge diagnostics separate from SR fallback.
     *
     * Array layout: [framesUsed(Int), fallback(Int), totalMs(Double), error(String?)]
     *   fallback: 0 = merged, 1 = single best frame, 2 = empty or failed
     */
    fun alignAndMerge(jobId: Int): AlignMergeResult? {
        if (!isLoaded()) return null
        val arr = nativeAlignAndMerge(nativePtr, jobId) ?: return null
        val framesUsed = (arr[0] as? Number)?.toInt() ?: 0
        val fallback = (arr[1] as? Number)?.toInt() ?: 2
        val totalMs = (arr[2] as? Number)?.toDouble() ?: 0.0
        val error = arr[3] as? String
        if (fallback == 2) {
            val formatted = BurstCaptureConfig.formatNativeMergeError(error)
            Log.e(SR_TAG, "align/merge failed job=$jobId: $formatted")
            return AlignMergeResult(
                framesUsed = framesUsed,
                fallback = fallback,
                totalMs = totalMs,
                error = formatted
            )
        }
        if (fallback == 1 && !error.isNullOrBlank()) {
            val formatted = BurstCaptureConfig.formatNativeMergeError(error)
            Log.w(SR_TAG, "align/merge single-frame fallback job=$jobId: $formatted")
            return AlignMergeResult(
                framesUsed = framesUsed,
                fallback = fallback,
                totalMs = totalMs,
                error = formatted
            )
        }
        return AlignMergeResult(
            framesUsed = framesUsed,
            fallback = fallback,
            totalMs = totalMs,
            error = error
        )
    }

    /** Convenience: convert a Bitmap to a native-owned BGR Mat handle. */
    fun bitmapToNativeHandle(bitmap: Bitmap): Long {
        if (!isLoaded()) return 0L
        return nativeBitmapToHandle(nativePtr, bitmap)
    }

    fun freeNativeHandle(handle: Long) {
        if (handle == 0L || !isLoaded()) return
        nativeFreeHandle(nativePtr, handle)
    }

    // ---- Phase 3: super-resolution ----------------------------------------
    /**
     * Initialise the NCNN SR engine. The caller must have extracted the
     * `.param` / `.bin` files from assets into [modelDir] (typically the
     * app cache dir). Returns true on success.
     */
    fun initSuperRes(
        modelDir: String,
        paramName: String,
        binName: String,
        inputBlobName: String,
        outputBlobName: String,
        scale: Int,
        tileSize: Int,
        overlap: Int,
        numThreads: Int,
        useGpu: Boolean,
        maxOutputPixels: Long,
        claheClip: Float,
        claheGrid: Int,
        sharpenAmount: Float
    ): Boolean {
        if (!isLoaded()) {
            Log.e(SR_TAG, "init skipped: native library/pipeline is not loaded")
            return false
        }
        val rc = nativeInitSuperRes(
            nativePtr, modelDir, paramName, binName, inputBlobName, outputBlobName,
            maxOutputPixels, scale, tileSize, overlap, numThreads, useGpu,
            claheClip, claheGrid, sharpenAmount
        )
        if (rc != 0) Log.e(SR_TAG, "init failed: ${lastSuperResError() ?: "native error unavailable"}")
        return rc == 0
    }

    /** Last SR/native pipeline error, for diagnostics and a useful fallback reason. */
    fun lastSuperResError(): String? {
        if (!isLoaded()) return "native bridge is not loaded"
        return runCatching { nativeGetLastError(nativePtr) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /** Device/runtime facts used only by the default-off model-test harness. */
    fun superResRuntimeInfoJson(): String? {
        if (!isLoaded()) return null
        return runCatching { nativeGetSuperResRuntimeInfo(nativePtr) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * Benchmark a batch on an isolated native engine; this does not mutate the
     * live capture engine or invoke the capture fallback path.
     */
    fun runModelBenchmarkBatchJson(
        modelDir: String,
        paramName: String,
        binName: String,
        inputBlobName: String,
        outputBlobName: String,
        flattenedCases: Array<String>,
        useGpu: Boolean,
        scale: Int,
        tileSize: Int,
        overlap: Int,
        numThreads: Int,
        maxOutputPixels: Long
    ): String? {
        if (!isLoaded()) return null
        return runCatching {
            nativeRunModelBenchmarkBatch(
                nativePtr, modelDir, paramName, binName,
                inputBlobName, outputBlobName, flattenedCases,
                useGpu, scale, tileSize, overlap, numThreads, maxOutputPixels
            )
        }.getOrNull()
    }

    /**
     * Run tiled super-resolution on a stored job's merged image.
     * Returns null on hard failure; otherwise a [SuperResResult].
     */
    fun runSuperResolution(jobId: Int): SuperResResult? {
        if (!isLoaded()) {
            Log.e(SR_TAG, "inference skipped: native library/pipeline is not loaded")
            return null
        }
        val arr = nativeRunSuperResolution(nativePtr, jobId) ?: run {
            Log.e(SR_TAG, "inference returned no result: ${lastSuperResError() ?: "native error unavailable"}")
            return null
        }
        val ok = (arr[0] as? Boolean) ?: false
        val tiles = (arr[1] as? Number)?.toInt() ?: 0
        val totalMs = (arr[2] as? Number)?.toDouble() ?: 0.0
        val tileMs = (arr[3] as? Number)?.toDouble() ?: 0.0
        val backend = arr[4] as? String
        return SuperResResult(
            ok = ok,
            tilesProcessed = tiles,
            totalMs = totalMs,
            tileMs = tileMs,
            backend = backend ?: "none"
        )
    }

    /**
     * Run native-resolution capture-file SR without creating a Java Bitmap.
     * The native implementation limits x4 inference to a centered ROI and
     * writes the composited full-resolution image directly to [outputPath].
     */
    fun runSuperResolutionFile(
        inputPath: String,
        outputPath: String,
        maxOutputPixels: Long,
        debugSr: Boolean = false,
        debugDirectory: String = "",
        zoomRatio: Float = 1.0f
    ): ImageFileSuperResResult? {
        if (!isLoaded()) {
            Log.e(SR_TAG, "capture-file inference skipped: native pipeline is not loaded")
            return null
        }
        val arr = nativeRunSuperResolutionFile(
            nativePtr, inputPath, outputPath, maxOutputPixels,
            debugSr, debugDirectory, zoomRatio
        ) ?: run {
            Log.e(
                SR_TAG,
                "capture-file inference returned no result: ${lastSuperResError() ?: "native error unavailable"}"
            )
            return null
        }
        return ImageFileSuperResResult(
            ok = (arr[0] as? Boolean) ?: false,
            inputWidth = (arr[1] as? Number)?.toInt() ?: 0,
            inputHeight = (arr[2] as? Number)?.toInt() ?: 0,
            roiX = (arr[3] as? Number)?.toInt() ?: 0,
            roiY = (arr[4] as? Number)?.toInt() ?: 0,
            roiWidth = (arr[5] as? Number)?.toInt() ?: 0,
            roiHeight = (arr[6] as? Number)?.toInt() ?: 0,
            modelOutputWidth = (arr[7] as? Number)?.toInt() ?: 0,
            modelOutputHeight = (arr[8] as? Number)?.toInt() ?: 0,
            fileOutputWidth = (arr[9] as? Number)?.toInt() ?: 0,
            fileOutputHeight = (arr[10] as? Number)?.toInt() ?: 0,
            tilesProcessed = (arr[11] as? Number)?.toInt() ?: 0,
            totalMs = (arr[12] as? Number)?.toDouble() ?: 0.0,
            tileMs = (arr[13] as? Number)?.toDouble() ?: 0.0,
            encodeMs = (arr[14] as? Number)?.toDouble() ?: 0.0,
            backend = arr[15] as? String ?: "none",
            error = arr[16] as? String
        )
    }

    /** Export a stored merge without allocating a Java Bitmap. */
    fun exportMergedImageFile(
        jobId: Int,
        outputPath: String,
        jpegQuality: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean
    ): MergedImageFileResult? {
        if (!isLoaded()) {
            Log.e(SR_TAG, "merge export skipped for job=$jobId: native bridge is not loaded")
            return null
        }
        val arr = nativeExportMergedImageFile(
            nativePtr, jobId, outputPath, jpegQuality, rotationDegrees, mirrorHorizontally
        ) ?: run {
            Log.e(
                SR_TAG,
                "merge export returned no result for job=$jobId: " +
                    (lastSuperResError() ?: "native error unavailable")
            )
            return null
        }
        return MergedImageFileResult(
            ok = (arr[0] as? Boolean) ?: false,
            width = (arr[1] as? Number)?.toInt() ?: 0,
            height = (arr[2] as? Number)?.toInt() ?: 0,
            bytes = (arr[3] as? Number)?.toLong() ?: 0L,
            totalMs = (arr[4] as? Number)?.toDouble() ?: 0.0,
            error = arr[5] as? String
        )
    }

    /**
     * Retrieve the merged (or SR-enhanced) image of a job as an Android
     * Bitmap (ARGB_8888). Returns null on failure. The caller owns the
     * returned Bitmap and must recycle it.
     */
    fun retrieveMergedBitmap(jobId: Int): Bitmap? {
        if (!isLoaded()) {
            Log.e(SR_TAG, "bitmap retrieval skipped for job=$jobId: native bridge is not loaded")
            return null
        }
        return nativeRetrieveMergedBitmap(nativePtr, jobId).also { bitmap ->
            if (bitmap == null) {
                Log.e(SR_TAG, "bitmap retrieval failed for job=$jobId: ${lastSuperResError() ?: "native error unavailable"}")
            }
        }
    }

    /** Drops the NCNN network: weights, Vulkan/CPU allocator caches. */
    fun shutdownSuperRes() {
        if (!isLoaded()) return
        nativeShutdownSuperRes(nativePtr)
    }

    /** Frees a job's native buffers. Call once the job is fully consumed. */
    fun releaseJob(jobId: Int) {
        if (!isLoaded()) return
        nativeReleaseJob(nativePtr, jobId)
    }

    // ---- JNI --------------------------------------------------------------
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(ptr: Long)
    private external fun nativeGetBufferAddress(buffer: java.nio.ByteBuffer): Long
    private external fun nativeSubmitBurst(
        ptr: Long, width: Int, height: Int, frameCount: Int,
        yPtrs: LongArray, uPtrs: LongArray, vPtrs: LongArray,
        yStrides: IntArray, yPixelStrides: IntArray,
        uStrides: IntArray, uPixelStrides: IntArray,
        vStrides: IntArray, vPixelStrides: IntArray,
        yLengths: LongArray, uLengths: LongArray, vLengths: LongArray,
        timestampsNs: LongArray, exposureTimesNs: LongArray, sensitivitiesIso: IntArray,
        frameDurationsNs: LongArray, sharpnessScores: DoubleArray,
        frameWidths: IntArray, frameHeights: IntArray, referenceFrameIndex: Int
    ): Int
    private external fun nativeAlignAndMerge(ptr: Long, jobId: Int): Array<Any>?
    private external fun nativeBitmapToHandle(ptr: Long, bitmap: Bitmap): Long
    private external fun nativeFreeHandle(ptr: Long, handle: Long)
    private external fun nativeInitSuperRes(
        ptr: Long, modelDir: String, paramName: String, binName: String,
        inputBlobName: String, outputBlobName: String, maxOutputPixels: Long,
        scale: Int, tileSize: Int, overlap: Int, numThreads: Int,
        useGpu: Boolean, claheClip: Float, claheGrid: Int,
        sharpenAmount: Float
    ): Int
    private external fun nativeGetLastError(ptr: Long): String?
    private external fun nativeGetSuperResRuntimeInfo(ptr: Long): String?
    private external fun nativeRunModelBenchmarkBatch(
        ptr: Long, modelDir: String, paramName: String, binName: String,
        inputBlobName: String, outputBlobName: String, flattenedCases: Array<String>,
        useGpu: Boolean, scale: Int, tileSize: Int, overlap: Int,
        numThreads: Int, maxOutputPixels: Long
    ): String?
    private external fun nativeRunSuperResolution(ptr: Long, jobId: Int): Array<Any>?
    private external fun nativeRunSuperResolutionFile(
        ptr: Long, inputPath: String, outputPath: String, maxOutputPixels: Long,
        debugSr: Boolean, debugDirectory: String, zoomRatio: Float
    ): Array<Any>?
    private external fun nativeExportMergedImageFile(
        ptr: Long, jobId: Int, outputPath: String, jpegQuality: Int,
        rotationDegrees: Int, mirrorHorizontally: Boolean
    ): Array<Any>?
    private external fun nativeRetrieveMergedBitmap(ptr: Long, jobId: Int): Bitmap?
    private external fun nativeReleaseJob(ptr: Long, jobId: Int)
    private external fun nativeShutdownSuperRes(ptr: Long)
}

/**
 * A YUV_420_888 frame. Plane buffers must remain valid until submitBurst()
 * returns because JNI copies their contents synchronously.
 */
data class BurstFrame(
    val yBuffer: java.nio.ByteBuffer,
    val uBuffer: java.nio.ByteBuffer,
    val vBuffer: java.nio.ByteBuffer,
    val yStride: Int,
    val yPixelStride: Int,
    val uStride: Int,
    val uPixelStride: Int,
    val vStride: Int,
    val vPixelStride: Int,
    val timestampNs: Long,
    val width: Int,
    val height: Int,
    val exposureTimeNs: Long = 0L,
    val sensitivityIso: Int = 0,
    val frameDurationNs: Long = 0L,
    val sharpnessScore: Double = 0.0,
    val metadataMatched: Boolean = false,
    val sensorCropRegion: String = "",
    val cropRect: String = "",
    val zoomRatio: Float = 1.0f,
    val copyDurationNs: Long = 0L
)

/** Result of the Phase 2 align+merge step. */
data class AlignMergeResult(
    val framesUsed: Int,
    val fallback: Int,    // 0 = merged, 1 = single best, 2 = empty/failure
    val totalMs: Double,
    val error: String?
)

/** Result of the Phase 3 super-resolution step. */
data class SuperResResult(
    val ok: Boolean,
    val tilesProcessed: Int,
    val totalMs: Double,
    val tileMs: Double,
    val backend: String
)

data class MergedImageFileResult(
    val ok: Boolean,
    val width: Int,
    val height: Int,
    val bytes: Long,
    val totalMs: Double,
    val error: String?
)

data class ImageFileSuperResResult(
    val ok: Boolean,
    val inputWidth: Int,
    val inputHeight: Int,
    val roiX: Int,
    val roiY: Int,
    val roiWidth: Int,
    val roiHeight: Int,
    val modelOutputWidth: Int,
    val modelOutputHeight: Int,
    val fileOutputWidth: Int,
    val fileOutputHeight: Int,
    val tilesProcessed: Int,
    val totalMs: Double,
    val tileMs: Double,
    val encodeMs: Double,
    val backend: String,
    val error: String?
)