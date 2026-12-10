package com.magiccam.native

import android.graphics.Bitmap
import android.util.Log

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
        frames: List<BurstFrame>
    ): Int {
        if (!isLoaded() || width <= 0 || height <= 0 || frames.isEmpty()) return -1
        if (frames.any { frame ->
                !frame.yBuffer.isDirect || !frame.uBuffer.isDirect || !frame.vBuffer.isDirect ||
                    frame.yBuffer.remaining() <= 0 || frame.uBuffer.remaining() <= 0 ||
                    frame.vBuffer.remaining() <= 0
            }) return -1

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
        }
        if (yPtrs.any { it == 0L } || uPtrs.any { it == 0L } || vPtrs.any { it == 0L }) {
            return -1
        }
        return nativeSubmitBurst(
            nativePtr, width, height, n,
            yPtrs, uPtrs, vPtrs,
            yStrides, yPixelStrides,
            uStrides, uPixelStrides,
            vStrides, vPixelStrides,
            yLengths, uLengths, vLengths, timestampsNs
        )
    }

    // ---- Phase 2: align + merge -------------------------------------------
    /**
     * Runs ECC alignment + weighted-average merge on a stored job.
     * Returns null on hard failure (no job / no frames). On partial success
     * (single-best fallback) it still returns an array so the caller can
     * degrade gracefully.
     *
     * Array layout: [framesUsed(Int), fallback(Int), totalMs(Double), error(String?)]
     *   fallback: 0 = merged, 1 = single best frame, 2 = empty
     */
    fun alignAndMerge(jobId: Int): AlignMergeResult? {
        if (!isLoaded()) return null
        val arr = nativeAlignAndMerge(nativePtr, jobId) ?: return null
        val framesUsed = (arr[0] as? Number)?.toInt() ?: 0
        val fallback = (arr[1] as? Number)?.toInt() ?: 2
        val totalMs = (arr[2] as? Number)?.toDouble() ?: 0.0
        val error = arr[3] as? String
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
        timestampsNs: LongArray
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
    private external fun nativeRunSuperResolution(ptr: Long, jobId: Int): Array<Any>?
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
    val timestampNs: Long
)

/** Result of the Phase 2 align+merge step. */
data class AlignMergeResult(
    val framesUsed: Int,
    val fallback: Int,    // 0 = merged, 1 = single best, 2 = empty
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