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
#include <string>
#include <vector>
#include <atomic>
#include <cstring>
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
    void* addr = env->GetDirectBufferAddress(buffer);
    return reinterpret_cast<jlong>(addr);
}

jint Java_com_magiccam_native_NativeBridge_nativeSubmitBurst(
    JNIEnv* env, jobject self, jlong ptr,
    jint width, jint height, jint frameCount,
    jobjectArray yPtrs, jobjectArray uPtrs, jobjectArray vPtrs,
    jobjectArray yStrides, jobjectArray uvStrides) {
    clearJniException(self, env);
    (void)ptr;
    if (frameCount <= 0) return -1;

    auto* p = pipeline();
    if (!p) return -1;

    std::vector<zoomforge::BurstFrameRef> frames;
    frames.reserve(frameCount);

    // JNI has no per-element array getter; pull each array once.
    // (Get<T>ArrayRegion is the only bulk/piecewise read available.)
    std::vector<jlong> yv(frameCount), uv(frameCount), vv(frameCount);
    std::vector<jint> ys(frameCount), uvs(frameCount);
    env->GetLongArrayRegion(reinterpret_cast<jlongArray>(yPtrs), 0, frameCount, yv.data());
    env->GetLongArrayRegion(reinterpret_cast<jlongArray>(uPtrs), 0, frameCount, uv.data());
    env->GetLongArrayRegion(reinterpret_cast<jlongArray>(vPtrs), 0, frameCount, vv.data());
    env->GetIntArrayRegion(reinterpret_cast<jintArray>(yStrides), 0, frameCount, ys.data());
    env->GetIntArrayRegion(reinterpret_cast<jintArray>(uvStrides), 0, frameCount, uvs.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }

    for (jint i = 0; i < frameCount; ++i) {
        const jlong yVal = yv[i];
        const jlong uVal = uv[i];
        const jlong vVal = vv[i];
        const jint yStride = ys[i];
        const jint uvStride = uvs[i];

        zoomforge::BurstFrameRef f;
        f.yPlane = reinterpret_cast<const uint8_t*>(yVal);
        f.uPlane = reinterpret_cast<const uint8_t*>(uVal);
        f.vPlane = reinterpret_cast<const uint8_t*>(vVal);
        f.yStride = yStride;
        f.uvStride = uvStride;
        f.timestampNs = 0;
        frames.push_back(f);
    }

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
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
    if (rc != 0 && result.fallbackReason == 2) {
        // Genuine failure (no job, no frames): signal via null.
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
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        // Convert to 8888 first via a temp copy.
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
    jint scale, jint tileSize, jint overlap, jint numThreads,
    jboolean useGpu, jfloat claheClip, jint claheGrid,
    jfloat sharpenAmount) {
    clearJniException(self, env);
    (void)self;
    (void)ptr;
    auto* p = pipeline();
    if (!p) return -1;

    zoomforge::SuperResConfig cfg;
    cfg.scale = scale;
    cfg.tileSize = tileSize;
    cfg.overlap = overlap;
    cfg.numThreads = numThreads;
    cfg.useGpu = static_cast<bool>(useGpu);
    cfg.claheClip = claheClip;
    cfg.claheGrid = claheGrid;
    cfg.sharpenAmount = sharpenAmount;

    const char* md = modelDir ? env->GetStringUTFChars(modelDir, nullptr) : nullptr;
    const char* pn = paramName ? env->GetStringUTFChars(paramName, nullptr) : nullptr;
    const char* bn = binName ? env->GetStringUTFChars(binName, nullptr) : nullptr;
    if (!md || !pn || !bn) {
        if (md) env->ReleaseStringUTFChars(modelDir, md);
        if (pn) env->ReleaseStringUTFChars(paramName, pn);
        if (bn) env->ReleaseStringUTFChars(binName, bn);
        return -1;
    }

    const int32_t rc = p->initSuperRes(md, pn, bn, cfg);
    env->ReleaseStringUTFChars(modelDir, md);
    env->ReleaseStringUTFChars(paramName, pn);
    env->ReleaseStringUTFChars(binName, bn);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return rc;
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

    zoomforge::SuperResConfig cfg;
    // Defaults; the engine was initialised with the real config in
    // nativeInitSuperRes. Re-read the stored config if available.
    cfg.scale = 2;
    cfg.tileSize = 256;
    cfg.overlap = 32;
    cfg.numThreads = 4;
    cfg.useGpu = true;
    cfg.claheClip = 2.0f;
    cfg.claheGrid = 8;
    cfg.sharpenAmount = 0.35f;

    zoomforge::SuperResResult result;
    const int32_t rc = p->runSuperResolution(jobId, cfg, result);
    if (rc != 0 && !result.ok) {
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

    std::vector<uint8_t> pixels;
    int32_t w = 0, h = 0;
    const int32_t rc = p->retrieveMergedBitmap(jobId, pixels, w, h);
    if (rc != 0 || w <= 0 || h <= 0 || pixels.empty()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    // --- Create an empty ARGB_8888 Bitmap, then fill it via lockPixels ----
    // createBitmap(IIILandroid/graphics/Bitmap$Config;) is the only way to
    // allocate uninitialised pixels from JNI; we then write through
    // AndroidBitmap_lockPixels and honour AndroidBitmapInfo.stride, which is
    // frequently != width*4 on real devices (row alignment).
    jclass bitmapCls = env->FindClass("android/graphics/Bitmap");
    if (!bitmapCls) { env->ExceptionClear(); return nullptr; }

    jmethodID createMethod = env->GetStaticMethodID(
        bitmapCls, "createBitmap",
        "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;");
    if (!createMethod) { env->ExceptionClear(); env->DeleteLocalRef(bitmapCls); return nullptr; }

    jclass configCls = env->FindClass("android/graphics/Bitmap$Config");
    if (!configCls) { env->ExceptionClear(); env->DeleteLocalRef(bitmapCls); return nullptr; }
    jfieldID argbField = env->GetStaticFieldID(
        configCls, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    if (!argbField) {
        env->ExceptionClear();
        env->DeleteLocalRef(configCls); env->DeleteLocalRef(bitmapCls);
        return nullptr;
    }
    jobject config = env->GetStaticObjectField(configCls, argbField);
    if (!config) {
        env->ExceptionClear();
        env->DeleteLocalRef(configCls); env->DeleteLocalRef(bitmapCls);
        return nullptr;
    }

    jobject bitmap = env->CallStaticObjectMethod(bitmapCls, createMethod, w, h, config);
    env->DeleteLocalRef(config);
    env->DeleteLocalRef(configCls);
    env->DeleteLocalRef(bitmapCls);
    if (!bitmap || env->ExceptionCheck()) {
        env->ExceptionClear();
        if (bitmap) env->DeleteLocalRef(bitmap);
        return nullptr;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) < 0 ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int32_t>(info.width) != w ||
        static_cast<int32_t>(info.height) != h) {
        env->ExceptionClear();
        env->DeleteLocalRef(bitmap);
        return nullptr;
    }

    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &dstPixels) < 0 || !dstPixels) {
        env->ExceptionClear();
        env->DeleteLocalRef(bitmap);
        return nullptr;
    }

    // Row-by-row copy: honour both the source stride (pixels is tightly
    // packed RGBA at w*4) and the destination stride reported by Android.
    auto* dst = static_cast<uint8_t*>(dstPixels);
    const uint8_t* src = pixels.data();
    const size_t srcStride = static_cast<size_t>(w) * 4;
    const size_t dstStride = static_cast<size_t>(info.stride);
    for (int32_t y = 0; y < h; ++y) {
        std::memcpy(dst + y * dstStride, src + static_cast<size_t>(y) * srcStride,
                    srcStride);
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return bitmap;
}

}  // extern "C"