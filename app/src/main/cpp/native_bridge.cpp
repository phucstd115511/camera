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
#include <exception>
#include <cstring>
#include <cmath>
#include <iomanip>
#include <limits>
#include <mutex>
#include <new>
#include <sstream>
#include <utility>

#include "ai_super_res.h"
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

std::string jsonEscape(const std::string& value) {
    std::ostringstream escaped;
    for (unsigned char character : value) {
        switch (character) {
            case '"': escaped << "\\\""; break;
            case '\\': escaped << "\\\\"; break;
            case '\b': escaped << "\\b"; break;
            case '\f': escaped << "\\f"; break;
            case '\n': escaped << "\\n"; break;
            case '\r': escaped << "\\r"; break;
            case '\t': escaped << "\\t"; break;
            default:
                if (character < 0x20) {
                    escaped << "\\u00" << std::hex << std::setw(2)
                            << std::setfill('0') << static_cast<int>(character)
                            << std::dec << std::setfill(' ');
                } else {
                    escaped << static_cast<char>(character);
                }
        }
    }
    return escaped.str();
}

void appendJsonDouble(std::ostringstream& json, double value) {
    if (!std::isfinite(value)) {
        json << "null";
    } else {
        json << std::setprecision(10) << value;
    }
}

std::string benchmarkBatchJson(
    const zoomforge::SuperResBenchmarkBatchResult& result) {
    std::ostringstream json;
    json << "{\"initialized\":" << (result.initialized ? "true" : "false")
         << ",\"backend\":\"" << jsonEscape(result.backend) << "\""
         << ",\"error\":\"" << jsonEscape(result.error) << "\""
         << ",\"initMs\":";
    appendJsonDouble(json, result.initMs);
    json << ",\"samples\":[";
    for (size_t index = 0; index < result.samples.size(); ++index) {
        if (index != 0) json << ',';
        const auto& sample = result.samples[index];
        const auto appendSampleDouble = [&json, &sample](double value) {
            if (!sample.ok) json << "null";
            else appendJsonDouble(json, value);
        };
        json << "{\"caseId\":\"" << jsonEscape(sample.caseId)
             << "\",\"variant\":\"" << jsonEscape(sample.variant)
             << "\",\"backend\":\"" << jsonEscape(sample.backend)
             << "\",\"ok\":" << (sample.ok ? "true" : "false")
             << ",\"outputWidth\":" << sample.outputWidth
             << ",\"outputHeight\":" << sample.outputHeight
             << ",\"tilesProcessed\":" << sample.tilesProcessed
             << ",\"totalMs\":";
        appendSampleDouble(sample.totalMs);
        json << ",\"tileMs\":";
        appendSampleDouble(sample.tileMs);
        json << ",\"msPerTile\":";
        appendSampleDouble(sample.msPerTile);
        json << ",\"psnrSrDb\":";
        appendSampleDouble(sample.psnrSrDb);
        json << ",\"ssimSr\":";
        appendSampleDouble(sample.ssimSr);
        json << ",\"psnrBicubicDb\":";
        appendSampleDouble(sample.psnrBicubicDb);
        json << ",\"ssimBicubic\":";
        appendSampleDouble(sample.ssimBicubic);
        json << ",\"deltaPsnrVsBicubicDb\":";
        appendSampleDouble(sample.deltaPsnrVsBicubicDb);
        json << ",\"error\":\"" << jsonEscape(sample.error) << "\"}";
    }
    json << "]}";
    return json.str();
}

jstring newJavaStringNoException(JNIEnv* env, const std::string& value) {
    jstring result = env->NewStringUTF(value.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return result;
}

bool copyJavaString(JNIEnv* env, jstring value, std::string& output) {
    if (!value) return false;
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    try {
        output.assign(chars);
    } catch (...) {
        env->ReleaseStringUTFChars(value, chars);
        return false;
    }
    env->ReleaseStringUTFChars(value, chars);
    return true;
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
    jlongArray timestampsNs, jlongArray exposureTimesNs,
    jintArray sensitivitiesIso, jlongArray frameDurationsNs,
    jdoubleArray sharpnessScores, jintArray frameWidths,
    jintArray frameHeights, jint referenceFrameIndex) {
    clearJniException(self, env);
    (void)ptr;
    if (frameCount < 2 || frameCount > 12 || width <= 0 || height <= 0 ||
        (width & 1) != 0 || (height & 1) != 0 ||
        referenceFrameIndex < 0 || referenceFrameIndex >= frameCount ||
        !yPtrs || !uPtrs || !vPtrs || !yStrides ||
        !yPixelStrides || !uStrides || !uPixelStrides || !vStrides ||
        !vPixelStrides || !yLengths || !uLengths || !vLengths || !timestampsNs ||
        !exposureTimesNs || !sensitivitiesIso || !frameDurationsNs || !sharpnessScores ||
        !frameWidths || !frameHeights) {
        return -1;
    }

    const auto arrayLengthMatches = [env, frameCount](jarray array) {
        return array && env->GetArrayLength(array) == frameCount;
    };
    const bool arraysMatch =
        arrayLengthMatches(yPtrs) && arrayLengthMatches(uPtrs) &&
        arrayLengthMatches(vPtrs) && arrayLengthMatches(yStrides) &&
        arrayLengthMatches(yPixelStrides) && arrayLengthMatches(uStrides) &&
        arrayLengthMatches(uPixelStrides) && arrayLengthMatches(vStrides) &&
        arrayLengthMatches(vPixelStrides) && arrayLengthMatches(yLengths) &&
        arrayLengthMatches(uLengths) && arrayLengthMatches(vLengths) &&
        arrayLengthMatches(timestampsNs) && arrayLengthMatches(exposureTimesNs) &&
        arrayLengthMatches(sensitivitiesIso) && arrayLengthMatches(frameDurationsNs) &&
        arrayLengthMatches(sharpnessScores) && arrayLengthMatches(frameWidths) &&
        arrayLengthMatches(frameHeights);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    if (!arraysMatch) return -1;

    zoomforge::BurstPipeline* p = nullptr;
    try {
        p = pipeline();
        if (!p) return -1;

    std::vector<jlong> yAddresses(frameCount), uAddresses(frameCount), vAddresses(frameCount);
    std::vector<jlong> yBytes(frameCount), uBytes(frameCount), vBytes(frameCount);
    std::vector<jlong> timestamps(frameCount);
    std::vector<jlong> exposureTimes(frameCount), frameDurations(frameCount);
    std::vector<jint> sensitivities(frameCount), frameWidthValues(frameCount), frameHeightValues(frameCount);
    std::vector<jdouble> sharpness(frameCount);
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
    env->GetLongArrayRegion(exposureTimesNs, 0, frameCount, exposureTimes.data());
    env->GetIntArrayRegion(sensitivitiesIso, 0, frameCount, sensitivities.data());
    env->GetLongArrayRegion(frameDurationsNs, 0, frameCount, frameDurations.data());
    env->GetDoubleArrayRegion(sharpnessScores, 0, frameCount, sharpness.data());
    env->GetIntArrayRegion(frameWidths, 0, frameCount, frameWidthValues.data());
    env->GetIntArrayRegion(frameHeights, 0, frameCount, frameHeightValues.data());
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
        frame.width = frameWidthValues[i];
        frame.height = frameHeightValues[i];
        frame.exposureTimeNs = exposureTimes[i];
        frame.sensitivityIso = sensitivities[i];
        frame.frameDurationNs = frameDurations[i];
        frame.sharpnessScore = sharpness[i];
        frames.push_back(frame);
    }

    return p->submitBurst(width, height, frames, referenceFrameIndex);
    } catch (const std::bad_alloc&) {
        if (p) {
            try { p->setError("out of memory while preparing JNI burst metadata"); } catch (...) {}
        }
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "burst JNI failed: out of memory");
        return -1;
    } catch (const std::exception& error) {
        if (p) {
            try { p->setError(std::string("burst JNI failed: ") + error.what()); } catch (...) {}
        }
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "burst JNI failed: %s", error.what());
        return -1;
    } catch (...) {
        if (p) {
            try { p->setError("burst JNI failed with an unknown exception"); } catch (...) {}
        }
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "burst JNI failed with an unknown exception");
        return -1;
    }
}

// Returns a 4-element jobjectArray even on a merge failure:
//   [0] Int   framesUsed
//   [1] Int   fallbackReason (0=merged, 1=single best, 2=empty/failure)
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
        result.fallbackReason = 2;
        if (result.error.empty()) result.error = p->lastError();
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

jstring Java_com_magiccam_native_NativeBridge_nativeGetSuperResRuntimeInfo(
    JNIEnv* env, jobject self, jlong ptr) {
    clearJniException(self, env);
    (void)ptr;
    try {
        const zoomforge::SuperResRuntimeInfo info = zoomforge::getSuperResRuntimeInfo();
        std::ostringstream json;
        json << "{\"ncnnVersion\":\"" << jsonEscape(info.ncnnVersion)
             << "\",\"vulkanCompiled\":" << (info.vulkanCompiled ? "true" : "false")
             << ",\"vulkanDeviceCount\":" << info.vulkanDeviceCount
             << ",\"vulkanAvailable\":"
             << ((info.vulkanCompiled && info.vulkanDeviceCount > 0) ? "true" : "false")
             << "}";
        return newJavaStringNoException(env, json.str());
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return newJavaStringNoException(
            env,
            "{\"ncnnVersion\":\"unknown\",\"vulkanCompiled\":false,\"vulkanDeviceCount\":0,\"vulkanAvailable\":false}");
    }
}

jstring Java_com_magiccam_native_NativeBridge_nativeRunModelBenchmarkBatch(
    JNIEnv* env, jobject self, jlong ptr,
    jstring modelDir, jstring paramName, jstring binName,
    jstring inputBlobName, jstring outputBlobName,
    jobjectArray flattenedCases, jboolean useGpu,
    jint scale, jint tileSize, jint overlap, jint numThreads,
    jlong maxOutputPixels) {
    clearJniException(self, env);
    (void)ptr;
    (void)self;
    const auto makeFailureJson = [](const std::string& reason) {
        zoomforge::SuperResBenchmarkBatchResult failed;
        failed.error = reason;
        return benchmarkBatchJson(failed);
    };
    try {
        std::string modelDirValue;
        std::string paramNameValue;
        std::string binNameValue;
        std::string inputBlobValue;
        std::string outputBlobValue;
        if (!copyJavaString(env, modelDir, modelDirValue) ||
            !copyJavaString(env, paramName, paramNameValue) ||
            !copyJavaString(env, binName, binNameValue) ||
            !copyJavaString(env, inputBlobName, inputBlobValue) ||
            !copyJavaString(env, outputBlobName, outputBlobValue)) {
            const std::string json = makeFailureJson("could not read model benchmark JNI arguments");
            if (env->ExceptionCheck()) env->ExceptionClear();
            return newJavaStringNoException(env, json);
        }
        if (!flattenedCases || maxOutputPixels <= 0 || scale <= 0 ||
            tileSize <= 0 || numThreads <= 0) {
            const std::string json = makeFailureJson("invalid model benchmark JNI arguments");
            return newJavaStringNoException(env, json);
        }
        const jsize stringCount = env->GetArrayLength(flattenedCases);
        constexpr jsize kFieldsPerCase = 6;
        if (stringCount < 0 || stringCount % kFieldsPerCase != 0) {
            const std::string json = makeFailureJson(
                "model benchmark case array must contain six strings per case");
            if (env->ExceptionCheck()) env->ExceptionClear();
            return newJavaStringNoException(env, json);
        }

        std::vector<zoomforge::SuperResBenchmarkCase> cases;
        cases.reserve(static_cast<size_t>(stringCount / kFieldsPerCase));
        for (jsize offset = 0; offset < stringCount; offset += kFieldsPerCase) {
            std::string values[kFieldsPerCase];
            bool validCase = true;
            for (jsize field = 0; field < kFieldsPerCase; ++field) {
                auto value = static_cast<jstring>(
                    env->GetObjectArrayElement(flattenedCases, offset + field));
                if (!value || !copyJavaString(env, value, values[field])) {
                    validCase = false;
                }
                if (value) env->DeleteLocalRef(value);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    validCase = false;
                }
            }
            if (!validCase) {
                const std::string json = makeFailureJson(
                    "could not read a model benchmark case path from JNI");
                return newJavaStringNoException(env, json);
            }
            zoomforge::SuperResBenchmarkCase testCase;
            testCase.caseId = std::move(values[0]);
            testCase.variant = std::move(values[1]);
            testCase.inputPath = std::move(values[2]);
            testCase.referencePath = std::move(values[3]);
            testCase.modelOutputPath = std::move(values[4]);
            testCase.bicubicOutputPath = std::move(values[5]);
            cases.push_back(std::move(testCase));
        }

        zoomforge::SuperResConfig config;
        config.scale = scale;
        config.tileSize = tileSize;
        config.overlap = overlap;
        config.numThreads = numThreads;
        config.useGpu = useGpu == JNI_TRUE;
        config.maxOutputPixels = static_cast<std::uint64_t>(maxOutputPixels);
        config.inputBlobName = std::move(inputBlobValue);
        config.outputBlobName = std::move(outputBlobValue);
        config.claheClip = 0.0f;
        config.sharpenAmount = 0.0f;
        const auto result = zoomforge::runSuperResBenchmarkBatch(
            modelDirValue, paramNameValue, binNameValue, cases, config);
        const std::string json = benchmarkBatchJson(result);
        jstring output = env->NewStringUTF(json.c_str());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return nullptr;
        }
        return output;
    } catch (const std::bad_alloc&) {
        const std::string json = makeFailureJson("out of memory preparing model benchmark JNI call");
        if (env->ExceptionCheck()) env->ExceptionClear();
        return newJavaStringNoException(env, json);
    } catch (const std::exception& error) {
        const std::string json = makeFailureJson(
            std::string("model benchmark JNI exception: ") + error.what());
        if (env->ExceptionCheck()) env->ExceptionClear();
        return newJavaStringNoException(env, json);
    } catch (...) {
        const std::string json = makeFailureJson("model benchmark JNI failed with unknown exception");
        if (env->ExceptionCheck()) env->ExceptionClear();
        return newJavaStringNoException(env, json);
    }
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

// Run native-resolution ImageCapture SR and write the composited result to a
// JPEG path. Returns 17 entries matching NativeBridge.ImageFileSuperResResult,
// including a descriptive error entry when the native pipeline reports failure.
jobject Java_com_magiccam_native_NativeBridge_nativeRunSuperResolutionFile(
    JNIEnv* env, jobject self, jlong ptr,
    jstring inputPath, jstring outputPath, jlong maxOutputPixels,
    jboolean debugSr, jstring debugDirectory, jfloat zoomRatio) {
    clearJniException(self, env);
    (void)ptr;
    auto* p = pipeline();
    if (!p) return nullptr;
    if (!inputPath || !outputPath || maxOutputPixels <= 0) {
        p->setError("invalid capture-file SR JNI arguments");
        return nullptr;
    }

    const char* inputChars = env->GetStringUTFChars(inputPath, nullptr);
    if (!inputChars) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        p->setError("could not read ImageCapture input path from JNI");
        return nullptr;
    }
    const char* outputChars = env->GetStringUTFChars(outputPath, nullptr);
    if (!outputChars) {
        env->ReleaseStringUTFChars(inputPath, inputChars);
        if (env->ExceptionCheck()) env->ExceptionClear();
        p->setError("could not read ImageCapture output path from JNI");
        return nullptr;
    }

    bool effectiveDebugSr = debugSr == JNI_TRUE && debugDirectory != nullptr;
    const char* debugChars = nullptr;
    std::string debugPath;
    if (effectiveDebugSr) {
        debugChars = env->GetStringUTFChars(debugDirectory, nullptr);
        if (!debugChars || debugChars[0] == '\0') {
            effectiveDebugSr = false;
            if (debugChars) env->ReleaseStringUTFChars(debugDirectory, debugChars);
            debugChars = nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_WARN, "MAGICCAM_SR",
                                "DEBUG_SR disabled: debug directory could not be read");
        } else {
            try {
                debugPath.assign(debugChars);
            } catch (...) {
                effectiveDebugSr = false;
                debugPath.clear();
                __android_log_print(ANDROID_LOG_WARN, "MAGICCAM_SR",
                                    "DEBUG_SR disabled: could not copy debug directory path");
            }
        }
    }

    zoomforge::ImageFileSuperResResult result;
    int32_t rc = -1;
    try {
        rc = p->runSuperResolutionFile(
            inputChars, outputChars, static_cast<std::uint64_t>(maxOutputPixels),
            effectiveDebugSr, debugPath, zoomRatio, result);
    } catch (const std::exception& error) {
        result.error = std::string("capture-file SR JNI pipeline exception: ") + error.what();
        try { p->setError(result.error); } catch (...) {}
    } catch (...) {
        result.error = "capture-file SR JNI pipeline failed with an unknown exception";
        try { p->setError(result.error); } catch (...) {}
    }
    if (debugChars) env->ReleaseStringUTFChars(debugDirectory, debugChars);
    env->ReleaseStringUTFChars(inputPath, inputChars);
    env->ReleaseStringUTFChars(outputPath, outputChars);
    if (rc != 0 || !result.ok) {
        if (result.error.empty()) result.error = p->lastError();
        __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR",
                            "capture-file inference failed reason=%s",
                            result.error.c_str());
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    jclass objectCls = env->FindClass("java/lang/Object");
    jclass boolCls = env->FindClass("java/lang/Boolean");
    jclass intCls = env->FindClass("java/lang/Integer");
    jclass dblCls = env->FindClass("java/lang/Double");
    if (!objectCls || !boolCls || !intCls || !dblCls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jobjectArray arr = env->NewObjectArray(17, objectCls, nullptr);
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    const jmethodID boolCtor = env->GetMethodID(boolCls, "<init>", "(Z)V");
    const jmethodID intCtor = env->GetMethodID(intCls, "<init>", "(I)V");
    const jmethodID dblCtor = env->GetMethodID(dblCls, "<init>", "(D)V");
    if (!boolCtor || !intCtor || !dblCtor) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    const auto setInt = [env, arr, intCls, intCtor](jsize index, jint value) {
        jobject boxed = env->NewObject(intCls, intCtor, value);
        env->SetObjectArrayElement(arr, index, boxed);
        if (boxed) env->DeleteLocalRef(boxed);
    };
    const auto setDouble = [env, arr, dblCls, dblCtor](jsize index, jdouble value) {
        jobject boxed = env->NewObject(dblCls, dblCtor, value);
        env->SetObjectArrayElement(arr, index, boxed);
        if (boxed) env->DeleteLocalRef(boxed);
    };

    jobject boxedOk = env->NewObject(boolCls, boolCtor, result.ok ? JNI_TRUE : JNI_FALSE);
    env->SetObjectArrayElement(arr, 0, boxedOk);
    if (boxedOk) env->DeleteLocalRef(boxedOk);
    setInt(1, result.inputWidth);
    setInt(2, result.inputHeight);
    setInt(3, result.roiX);
    setInt(4, result.roiY);
    setInt(5, result.roiWidth);
    setInt(6, result.roiHeight);
    setInt(7, result.modelOutputWidth);
    setInt(8, result.modelOutputHeight);
    setInt(9, result.fileOutputWidth);
    setInt(10, result.fileOutputHeight);
    setInt(11, result.tilesProcessed);
    setDouble(12, result.totalMs);
    setDouble(13, result.tileMs);
    setDouble(14, result.encodeMs);
    env->SetObjectArrayElement(arr, 15,
        result.backend.empty() ? nullptr : env->NewStringUTF(result.backend.c_str()));
    env->SetObjectArrayElement(arr, 16,
        result.error.empty() ? nullptr : env->NewStringUTF(result.error.c_str()));

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return arr;
}

// Export the stored merge to a JPEG while keeping the native job registered.
// Returns [ok, width, height, bytes, totalMs, error] so failures do not rely on
// the pipeline-wide last-error string (SR may run on another thread).
jobject Java_com_magiccam_native_NativeBridge_nativeExportMergedImageFile(
    JNIEnv* env, jobject self, jlong ptr, jint jobId,
    jstring outputPath, jint jpegQuality, jint rotationDegrees,
    jboolean mirrorHorizontally) {
    clearJniException(self, env);
    (void)ptr;
    auto* p = pipeline();
    if (!p || !outputPath) return nullptr;

    const char* outputChars = env->GetStringUTFChars(outputPath, nullptr);
    if (!outputChars) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        p->setError("could not read merged-image output path from JNI");
        return nullptr;
    }
    zoomforge::MergedImageFileResult result;
    const int32_t rc = p->exportMergedImageFile(
        jobId, outputChars, jpegQuality, rotationDegrees,
        static_cast<bool>(mirrorHorizontally), result);
    env->ReleaseStringUTFChars(outputPath, outputChars);
    if (rc != 0 || !result.ok) {
        if (result.error.empty()) result.error = p->lastError();
        __android_log_print(ANDROID_LOG_ERROR, "ZoomForge/Native",
                            "merged image export failed job=%d reason=%s",
                            jobId, result.error.c_str());
    }

    jclass objectCls = env->FindClass("java/lang/Object");
    jclass boolCls = env->FindClass("java/lang/Boolean");
    jclass intCls = env->FindClass("java/lang/Integer");
    jclass longCls = env->FindClass("java/lang/Long");
    jclass dblCls = env->FindClass("java/lang/Double");
    if (!objectCls || !boolCls || !intCls || !longCls || !dblCls) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jobjectArray arr = env->NewObjectArray(6, objectCls, nullptr);
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    const jmethodID boolCtor = env->GetMethodID(boolCls, "<init>", "(Z)V");
    const jmethodID intCtor = env->GetMethodID(intCls, "<init>", "(I)V");
    const jmethodID longCtor = env->GetMethodID(longCls, "<init>", "(J)V");
    const jmethodID dblCtor = env->GetMethodID(dblCls, "<init>", "(D)V");
    if (!boolCtor || !intCtor || !longCtor || !dblCtor) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jobject boxedOk = env->NewObject(boolCls, boolCtor, result.ok ? JNI_TRUE : JNI_FALSE);
    jobject boxedWidth = env->NewObject(intCls, intCtor, result.width);
    jobject boxedHeight = env->NewObject(intCls, intCtor, result.height);
    jobject boxedBytes = env->NewObject(longCls, longCtor, static_cast<jlong>(result.bytes));
    jobject boxedTime = env->NewObject(dblCls, dblCtor, result.totalMs);
    env->SetObjectArrayElement(arr, 0, boxedOk);
    env->SetObjectArrayElement(arr, 1, boxedWidth);
    env->SetObjectArrayElement(arr, 2, boxedHeight);
    env->SetObjectArrayElement(arr, 3, boxedBytes);
    env->SetObjectArrayElement(arr, 4, boxedTime);
    env->SetObjectArrayElement(arr, 5,
        result.error.empty() ? nullptr : env->NewStringUTF(result.error.c_str()));
    if (boxedOk) env->DeleteLocalRef(boxedOk);
    if (boxedWidth) env->DeleteLocalRef(boxedWidth);
    if (boxedHeight) env->DeleteLocalRef(boxedHeight);
    if (boxedBytes) env->DeleteLocalRef(boxedBytes);
    if (boxedTime) env->DeleteLocalRef(boxedTime);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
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