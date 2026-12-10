// ZoomForge Cam — JNI bridge between Kotlin (NativeBridge) and the C++
// post-capture pipeline. Exposes a clean, exception-free surface.
//
// Conventions:
//   * All JNI calls are wrapped so a pending exception is cleared before
//     returning to Kotlin (avoids undefined behavior in subsequent calls).
//   * ByteBuffers passed in are accessed via GetDirectBufferAddress; the
//     caller retains ownership and may free them after the call returns.
//   * Handles are 64-bit opaque values; 0L means "invalid".

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <limits>
#include <mutex>

#include "burst_pipeline.h"

namespace {

// Clear any pending JNI exception before returning to Kotlin. A pending
// exception leaking across a JNI call boundary is undefined behavior.
void clearJniException(jobject self, JNIEnv* env) {
    (void)self;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

}  // namespace

// ---------------------------------------------------------------------------
// Pipeline singleton
// ---------------------------------------------------------------------------
namespace {

std::unique_ptr<zoomforge::BurstPipeline> gPipeline;
std::mutex gPipelineMutex;

zoomforge::BurstPipeline* pipeline() {
    std::lock_guard<std::mutex> lk(gPipelineMutex);
    if (!gPipeline) {
        gPipeline = zoomforge::createPipeline();
    }
    return gPipeline.get();
}

}  // namespace

// ---------------------------------------------------------------------------
// JNI exports
// ---------------------------------------------------------------------------

extern "C" {

jlong Java_com_magiccam_native_NativeBridge_nativeCreate(
    JNIEnv* env, jobject self) {
    clearJniException(self, env);
    // Nonzero sentinel: nativeCreate returns 1L to signal "pipeline ready".
    // The Kotlin side checks != 0.
    return 1L;
}

void Java_com_magiccam_native_NativeBridge_nativeDestroy(
    JNIEnv* env, jobject self, jlong ptr) {
    clearJniException(self, env);
    (void)ptr;
    std::lock_guard<std::mutex> lk(gPipelineMutex);
    gPipeline.reset();
}

jlong Java_com_magiccam_native_NativeBridge_nativeGetBufferAddress(
    JNIEnv* env, jobject self, jobject buffer) {
    clearJniException(self, env);
    if (!buffer) return 0L;
    auto* address = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (!address || capacity <= 0) return 0L;

    // GetDirectBufferAddress returns the start of the direct buffer region;
    // honor its current position so the pointer and Kotlin remaining() length
    // describe the same byte range. Validate the offset against JNI's direct
    // buffer capacity before doing pointer arithmetic.
    jclass bufferClass = env->GetObjectClass(buffer);
    if (!bufferClass) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 0L;
    }
    const jmethodID positionMethod = env->GetMethodID(bufferClass, "position", "()I");
    if (!positionMethod) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bufferClass);
        return 0L;
    }
    const jint position = env->CallIntMethod(buffer, positionMethod);
    env->DeleteLocalRef(bufferClass);
    if (env->ExceptionCheck() || position < 0 || position >= capacity) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 0L;
    }
    return reinterpret_cast<jlong>(address + static_cast<size_t>(position));
}

jint Java_com_magiccam_native_NativeBridge_nativeSubmitBurst(
    JNIEnv* env, jobject self, jlong ptr,
    jint width, jint height, jint frameCount,
    jlongArray yPtrs, jlongArray uPtrs, jlongArray vPtrs,
    jintArray yStrides, jintArray yPixelStrides,
    jintArray uStrides, jintArray uPixelStrides,
    jintArray vStrides, jintArray vPixelStrides,
    jlongArray yLengths, jlongArray uLengths, jlongArray vLengths,
    jlongArray timestampsNs) {
    clearJniException(self, env);
    (void)ptr;
    if (frameCount <= 0 || frameCount > 16 || width <= 0 || height <= 0 ||
        (width & 1) != 0 || (height & 1) != 0 ||
        !yPtrs || !uPtrs || !vPtrs || !yStrides ||
        !yPixelStrides || !uStrides || !uPixelStrides || !vStrides ||
        !vPixelStrides || !yLengths || !uLengths || !vLengths || !timestampsNs) {
        return -1;
    }

    const auto arrayLengthMatches = [env, frameCount](jarray array) {
        return array && env->GetArrayLength(array) == frameCount;
    };
    if (!arrayLengthMatches(yPtrs) || !arrayLengthMatches(uPtrs) ||
        !arrayLengthMatches(vPtrs) || !arrayLengthMatches(yStrides) ||
        !arrayLengthMatches(yPixelStrides) || !arrayLengthMatches(uStrides) ||
        !arrayLengthMatches(uPixelStrides) || !arrayLengthMatches(vStrides) ||
        !arrayLengthMatches(vPixelStrides) || !arrayLengthMatches(yLengths) ||
        !arrayLengthMatches(uLengths) || !arrayLengthMatches(vLengths) ||
        !arrayLengthMatches(timestampsNs)) {
        return -1;
    }

    auto* p = pipeline();
    if (!p) return -1;

    std::vector<jlong> yAddresses(frameCount), uAddresses(frameCount), vAddresses(frameCount);
    std::vector<jlong> yBytes(frameCount), uBytes(frameCount), vBytes(frameCount);
    std::vector<jlong> timestamps(frameCount);
    std::vector<jint> yRows(frameCount), yPixels(frameCount);
    std::vector<jint> uRows(frameCount), uPixels(frameCount);
    std::vector<jint> vRows(frameCount), vPixels(frameCount);

    env->GetLongArrayRegion(yPtrs, 0, frameCount, yAddresses.data());
    env->GetLongArrayRegion(uPtrs, 0, frameCount, uAddresses.data());
    env->GetLongArrayRegion(vPtrs, 0, frameCount, vAddresses.data());
    env->GetIntArrayRegion(yStrides, 0, frameCount, yRows.data());
    env->GetIntArrayRegion(yPixelStrides, 0, frameCount, yPixels.data());
    env->GetIntArrayRegion(uStrides, 0, frameCount, uRows.data());
    env->GetIntArrayRegion(uPixelStrides, 0, frameCount, uPixels.data());
    env->GetIntArrayRegion(vStrides, 0, frameCount, vRows.data());
    env->GetIntArrayRegion(vPixelStrides, 0, frameCount, vPixels.data());
    env->GetLongArrayRegion(yLengths, 0, frameCount, yBytes.data());
    env->GetLongArrayRegion(uLengths, 0, frameCount, uBytes.data());
    env->GetLongArrayRegion(vLengths, 0, frameCount, vBytes.data());
    env->GetLongArrayRegion(timestampsNs, 0, frameCount, timestamps.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }

    std::vector<zoomforge::BurstFrameRef> frames;
    frames.reserve(static_cast<size_t>(frameCount));
    for (jint i = 0; i < frameCount; ++i) {
        if (yAddresses[i] == 0 || uAddresses[i] == 0 || vAddresses[i] == 0 ||
            yBytes[i] <= 0 || uBytes[i] <= 0 || vBytes[i] <= 0) {
            return -1;
        }
        zoomforge::BurstFrameRef frame;
        frame.yPlane = reinterpret_cast<const uint8_t*>(yAddresses[i]);
        frame.uPlane = reinterpret_cast<const uint8_t*>(uAddresses[i]);
        frame.vPlane = reinterpret_cast<const uint8_t*>(vAddresses[i]);
        frame.yStride = yRows[i];
        frame.yPixelStride = yPixels[i];
        frame.uStride = uRows[i];
        frame.uPixelStride = uPixels[i];
        frame.vStride = vRows[i];
        frame.vPixelStride = vPixels[i];
        frame.yBytes = static_cast<size_t>(yBytes[i]);
        frame.uBytes = static_cast<size_t>(uBytes[i]);
        frame.vBytes = static_cast<size_t>(vBytes[i]);
        frame.timestampNs = timestamps[i];
        frames.push_back(frame);
    }

    return p->submitBurst(width, height, frames);
}

// Returns a 4-element jobjectArray:
//   [0] Int   framesUsed
//   [1] Int   fallbackReason (0=merged, 1=single best, 2=empty)
//   [2] Double totalMs
//   [3] String error (or null)
jobject Java_com_magiccam_native_NativeBridge_nativeAlignAndMerge(
    JNIEnv* env, jobject self, jlong ptr, jint jobId) {
    clearJniException(self, env);
    (void)ptr;
    auto* p = pipeline();
    if (!p) return nullptr;

    zoomforge::AlignMergeResult result;
    const int32_t rc = p->alignAndMerge(jobId, result);
    if (rc != 0) {
        // Any nonzero status is a hard failure; do not surface the default
        // result struct as if a merge had completed.
        return nullptr;
    }

    jclass intCls = env->FindClass("java/lang/Integer");
    jclass dblCls = env->FindClass("java/lang/Double");
    jobjectArray arr = env->NewObjectArray(4, env->FindClass("java/lang/Object"), nullptr);

    env->SetObjectArrayElement(arr, 0,
        env->NewObject(intCls, env->GetMethodID(intCls, "<init>", "(I)V"),
                       result.framesAligned));
    env->SetObjectArrayElement(arr, 1,
        env->NewObject(intCls, env->GetMethodID(intCls, "<init>", "(I)V"),
                       result.fallbackReason));
    env->SetObjectArrayElement(arr, 2,
        env->NewObject(dblCls, env->GetMethodID(dblCls, "<init>", "(D)V"),
                       result.totalMs));
    env->SetObjectArrayElement(arr, 3,
        result.error.empty() ? nullptr
                             : env->NewStringUTF(result.error.c_str()));

    if (env->ExceptionCheck()) env->ExceptionClear();
    return arr;
}

jlong Java_com_magiccam_native_NativeBridge_nativeBitmapToHandle(
    JNIEnv* env, jobject self, jlong ptr, jobject bitmap) {
    clearJniException(self, env);
    (void)ptr;
    if (!bitmap) return 0L;

    // Lock the bitmap so we get a stable pointer to its pixels.
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) < 0) {
        if (auto* p = pipeline()) p->setError("AndroidBitmap_getInfo failed");
        return 0L;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 ||
        info.height == 0 ||
        info.width > static_cast<uint32_t>(std::numeric_limits<int32_t>::max()) ||
        info.height > static_cast<uint32_t>(std::numeric_limits<int32_t>::max()) ||
        info.stride > static_cast<uint32_t>(std::numeric_limits<int32_t>::max()) ||
        static_cast<uint64_t>(info.stride) < static_cast<uint64_t>(info.width) * 4) {
        if (auto* p = pipeline()) p->setError("bitmap must be valid RGBA_8888 with a safe row stride");
        return 0L;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) {
        return 0L;
    }

    auto* p = pipeline();
    if (!p) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return 0L;
    }

    const zoomforge::NativeImageHandle h = p->bitmapToHandle(
        reinterpret_cast<const uint8_t*>(pixels),
        static_cast<jint>(info.width),
        static_cast<jint>(info.height),
        static_cast<jint>(info.stride));

    AndroidBitmap_unlockPixels(env, bitmap);
    return h;
}

void Java_com_magiccam_native_NativeBridge_nativeShutdownSuperRes(
    JNIEnv* env, jobject self, jlong ptr) {
    clearJniException(self, env);
    (void)self;
    (void)ptr;
    if (auto* p = pipeline()) p->shutdownSuperRes();
}

void Java_com_magiccam_native_NativeBridge_nativeReleaseJob(
    JNIEnv* env, jobject self, jlong ptr, jint jobId) {
    clearJniException(self, env);
    (void)self;
    (void)ptr;
    if (auto* p = pipeline()) p->releaseJob(jobId);
}

void Java_com_magiccam_native_NativeBridge_nativeFreeHandle(
    JNIEnv* env, jobject self, jlong ptr, jlong handle) {
    clearJniException(self, env);
    (void)ptr;
    if (handle == 0L) return;
    auto* p = pipeline();
    if (p) p->freeImage(static_cast<zoomforge::NativeImageHandle>(handle));
}

// Initialise the SR engine. The Kotlin side extracts .param/.bin from assets
// into a cache directory and passes that dir + file names here.
//
// Returns 0 on success, -1 on failure.
jint Java_com_magiccam_native_NativeBridge_nativeInitSuperRes(
    JNIEnv* env, jobject self, jlong ptr,
    jstring modelDir, jstring paramName, jstring binName,
    jstring inputBlobName, jstring outputBlobName, jlong maxOutputPixels,
    jint scale, jint tileSize, jint overlap, jint numThreads,
    jboolean useGpu, jfloat claheClip, jint claheGrid,
    jfloat sharpenAmount) {
    clearJniException(self, env);
    (void)self;
    (void)ptr;
    auto* p = pipeline();
    if (!p) return -1;
    if (maxOutputPixels <= 0) {
        p->setError("invalid super-resolution output-pixel limit");
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "init failed: maxOutputPixels=%lld",
                            static_cast<long long>(maxOutputPixels));
        return -1;
    }

    zoomforge::SuperResConfig cfg;
    cfg.scale = scale;
    cfg.tileSize = tileSize;
    cfg.overlap = overlap;
    cfg.numThreads = numThreads;
    cfg.useGpu = static_cast<bool>(useGpu);
    cfg.maxOutputPixels = static_cast<std::uint64_t>(maxOutputPixels);
    cfg.claheClip = claheClip;
    cfg.claheGrid = claheGrid;
    cfg.sharpenAmount = sharpenAmount;

    const char* md = modelDir ? env->GetStringUTFChars(modelDir, nullptr) : nullptr;
    const char* pn = paramName ? env->GetStringUTFChars(paramName, nullptr) : nullptr;
    const char* bn = binName ? env->GetStringUTFChars(binName, nullptr) : nullptr;
    const char* in = inputBlobName ? env->GetStringUTFChars(inputBlobName, nullptr) : nullptr;
    const char* out = outputBlobName ? env->GetStringUTFChars(outputBlobName, nullptr) : nullptr;
    if (!md || !pn || !bn || !in || !out) {
        if (md) env->ReleaseStringUTFChars(modelDir, md);
        if (pn) env->ReleaseStringUTFChars(paramName, pn);
        if (bn) env->ReleaseStringUTFChars(binName, bn);
        if (in) env->ReleaseStringUTFChars(inputBlobName, in);
        if (out) env->ReleaseStringUTFChars(outputBlobName, out);
        if (env->ExceptionCheck()) env->ExceptionClear();
        p->setError("could not read SR model paths/blob names from JNI");
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "init failed: could not read JNI model configuration");
        return -1;
    }
    cfg.inputBlobName = in;
    cfg.outputBlobName = out;

    const int32_t rc = p->initSuperRes(md, pn, bn, cfg);
    if (rc == 0) {
        __android_log_print(ANDROID_LOG_INFO, "MAGICCAM_SR",
                            "init succeeded: model=%s param=%s bin=%s input=%s output=%s "
                            "scale=%d tile=%d overlap=%d maxOutputPixels=%lld backend=%s "
                            "selfTest=64x64->%dx%d passed",
                            md, pn, bn, in, out, cfg.scale, cfg.tileSize, cfg.overlap,
                            static_cast<long long>(cfg.maxOutputPixels),
                            cfg.useGpu ? "vulkan-requested" : "cpu",
                            64 * cfg.scale, 64 * cfg.scale);
    } else {
        const std::string reason = p->lastError();
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "init failed: model=%s param=%s bin=%s reason=%s",
                            md, pn, bn, reason.c_str());
    }
    env->ReleaseStringUTFChars(modelDir, md);
    env->ReleaseStringUTFChars(paramName, pn);
    env->ReleaseStringUTFChars(binName, bn);
    env->ReleaseStringUTFChars(inputBlobName, in);
    env->ReleaseStringUTFChars(outputBlobName, out);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return rc;
}

jstring Java_com_magiccam_native_NativeBridge_nativeGetLastError(
    JNIEnv* env, jobject self, jlong ptr) {
    clearJniException(self, env);
    (void)ptr;
    auto* p = pipeline();
    const std::string error = p ? p->lastError() : "native pipeline unavailable";
    jstring result = env->NewStringUTF(error.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return result;
}

// Run super-resolution on a stored job. Returns a 5-element jobjectArray:
//   [0] Boolean ok
//   [1] Int     tilesProcessed
//   [2] Double  totalMs
//   [3] Double  tileMs
//   [4] String  backend (or null)
// Returns nullptr on hard failure.
jobject Java_com_magiccam_native_NativeBridge_nativeRunSuperResolution(
    JNIEnv* env, jobject self, jlong ptr, jint jobId) {
    clearJniException(self, env);
    (void)self;
    (void)ptr;
    auto* p = pipeline();
    if (!p) return nullptr;

    zoomforge::SuperResResult result;
    const int32_t rc = p->runSuperResolution(jobId, result);
    if (rc != 0 && !result.ok) {
        const std::string reason = !result.error.empty() ? result.error : p->lastError();
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "inference failed: %s", reason.c_str());
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    jclass boolCls = env->FindClass("java/lang/Boolean");
    jclass intCls = env->FindClass("java/lang/Integer");
    jclass dblCls = env->FindClass("java/lang/Double");
    jobjectArray arr = env->NewObjectArray(5, env->FindClass("java/lang/Object"), nullptr);

    env->SetObjectArrayElement(arr, 0,
        env->NewObject(boolCls, env->GetMethodID(boolCls, "<init>", "(Z)V"),
                       result.ok));
    env->SetObjectArrayElement(arr, 1,
        env->NewObject(intCls, env->GetMethodID(intCls, "<init>", "(I)V"),
                       result.tilesProcessed));
    env->SetObjectArrayElement(arr, 2,
        env->NewObject(dblCls, env->GetMethodID(dblCls, "<init>", "(D)V"),
                       result.totalMs));
    env->SetObjectArrayElement(arr, 3,
        env->NewObject(dblCls, env->GetMethodID(dblCls, "<init>", "(D)V"),
                       result.tileMs));
    env->SetObjectArrayElement(arr, 4,
        result.backend.empty() ? nullptr
                               : env->NewStringUTF(result.backend.c_str()));

    if (env->ExceptionCheck()) env->ExceptionClear();
    return arr;
}

// Retrieve the merged image from a completed job as an Android Bitmap.
//
// Pipeline: job must have been processed by alignAndMerge() first. The
// merged cv::Mat (BGR CV_8UC3) is converted to RGBA CV_8UC4 and copied into
// a newly created android.graphics.Bitmap (ARGB_8888). Row-by-row copy is
// used so a cv::Mat stride that differs from the Bitmap stride does not
// produce a skewed image.
//
// Returns the Bitmap on success, nullptr on any failure (caller must not
// free a returned Bitmap — Android GC owns it).
jobject Java_com_magiccam_native_NativeBridge_nativeRetrieveMergedBitmap(
    JNIEnv* env, jobject self, jlong ptr, jint jobId) {
    clearJniException(self, env);
    (void)ptr;

    auto* p = pipeline();
    if (!p) return nullptr;

    const auto logBitmapFailure = [p, jobId](const std::string& reason) {
        p->setError(reason);
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "bitmap retrieval failed job=%d reason=%s",
                            jobId, reason.c_str());
    };
    const auto lastErrorOr = [p](const char* fallback) {
        const std::string error = p->lastError();
        return error.empty() ? std::string(fallback) : error;
    };

    int32_t width = 0;
    int32_t height = 0;
    if (p->getMergedBitmapDimensions(jobId, width, height) != 0 ||
        width <= 0 || height <= 0 ||
        static_cast<size_t>(width) > std::numeric_limits<size_t>::max() / 4) {
        logBitmapFailure(lastErrorOr("native pipeline returned invalid bitmap dimensions"));
        return nullptr;
    }
    const size_t rowBytes = static_cast<size_t>(width) * 4;

    // Allocate only the final Android bitmap. The native pipeline writes
    // BGR->RGBA directly into its locked pixels; no full-frame RGBA Mat or
    // vector is created alongside it.
    jclass bitmapCls = env->FindClass("android/graphics/Bitmap");
    if (!bitmapCls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        logBitmapFailure("could not resolve android.graphics.Bitmap");
        return nullptr;
    }
    jmethodID createMethod = env->GetStaticMethodID(
        bitmapCls, "createBitmap",
        "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    if (!createMethod) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmapCls);
        logBitmapFailure("could not resolve Bitmap.createBitmap");
        return nullptr;
    }

    jclass configCls = env->FindClass("android/graphics/Bitmap$Config");
    if (!configCls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmapCls);
        logBitmapFailure("could not resolve Bitmap.Config");
        return nullptr;
    }
    jfieldID argbField = env->GetStaticFieldID(
        configCls, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    if (!argbField) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(configCls);
        env->DeleteLocalRef(bitmapCls);
        logBitmapFailure("could not resolve Bitmap.Config.ARGB_8888");
        return nullptr;
    }
    jobject config = env->GetStaticObjectField(configCls, argbField);
    if (!config || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (config) env->DeleteLocalRef(config);
        env->DeleteLocalRef(configCls);
        env->DeleteLocalRef(bitmapCls);
        logBitmapFailure("could not read Bitmap.Config.ARGB_8888");
        return nullptr;
    }

    jobject bitmap = env->CallStaticObjectMethod(bitmapCls, createMethod,
                                                  width, height, config);
    env->DeleteLocalRef(config);
    env->DeleteLocalRef(configCls);
    env->DeleteLocalRef(bitmapCls);
    if (!bitmap || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (bitmap) env->DeleteLocalRef(bitmap);
        logBitmapFailure("Android Bitmap allocation failed (memory pressure/OOM possible)");
        return nullptr;
    }

    AndroidBitmapInfo info{};
    const int infoResult = AndroidBitmap_getInfo(env, bitmap, &info);
    if (infoResult < 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width != static_cast<uint32_t>(width) ||
        info.height != static_cast<uint32_t>(height) ||
        static_cast<size_t>(info.stride) < rowBytes || info.stride == 0 ||
        static_cast<size_t>(height) >
            std::numeric_limits<size_t>::max() / static_cast<size_t>(info.stride)) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmap);
        logBitmapFailure("Android Bitmap info/format/stride did not match native output");
        return nullptr;
    }
    const size_t destinationStride = static_cast<size_t>(info.stride);
    const size_t destinationCapacity = destinationStride * static_cast<size_t>(height);

    void* destination = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &destination) < 0 || !destination) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bitmap);
        logBitmapFailure("AndroidBitmap_lockPixels failed");
        return nullptr;
    }

    const int32_t copyResult = p->copyMergedBitmapRgba(
        jobId, static_cast<uint8_t*>(destination), destinationCapacity,
        destinationStride, width, height);
    const int32_t unlockResult = AndroidBitmap_unlockPixels(env, bitmap);
    if (copyResult != 0 || unlockResult < 0 || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        const std::string reason = copyResult != 0
            ? lastErrorOr("native pixel copy failed")
            : (unlockResult < 0 ? "AndroidBitmap_unlockPixels failed"
                                : "exception after copying native pixels");
        env->DeleteLocalRef(bitmap);
        logBitmapFailure(reason);
        return nullptr;
    }
    return bitmap;
}
}  // extern "C"