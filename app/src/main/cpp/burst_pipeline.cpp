// ZoomForge Cam — native post-capture pipeline implementation.
//
// Burst submission copies the required YUV plane bytes into native-owned
// storage. Phase 2 aligns/merges those frames; Phase 3 optionally applies
// tiled NCNN super-resolution when a model/backend is configured.

#include "burst_pipeline.h"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <exception>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>
#include <sys/stat.h>

#if defined(__ANDROID__)
#include <android/log.h>
#define ZF_LOG(...) __android_log_print(ANDROID_LOG_INFO, "ZoomForge/Native", __VA_ARGS__)
#define SR_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR", __VA_ARGS__)
#else
#include <cstdio>
#define ZF_LOG(...) std::fprintf(stderr, __VA_ARGS__)
#define SR_LOGI(...) do { std::fprintf(stderr, "MAGICCAM_SR I: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define SR_LOGW(...) do { std::fprintf(stderr, "MAGICCAM_SR W: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define SR_LOGE(...) do { std::fprintf(stderr, "MAGICCAM_SR E: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

bool requiredPlaneBytes(int rows, int columns, int rowStride, int pixelStride,
                        size_t& requiredBytes) {
    if (rows <= 0 || columns <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return false;
    }
    const size_t maxSize = std::numeric_limits<size_t>::max();
    const size_t columnOffset = static_cast<size_t>(columns - 1);
    const size_t pixelSize = static_cast<size_t>(pixelStride);
    if (columnOffset > (maxSize - 1) / pixelSize) return false;
    const size_t bytesInLastRow = columnOffset * pixelSize + 1;
    const size_t stride = static_cast<size_t>(rowStride);
    if (stride < bytesInLastRow) return false;

    const size_t precedingRows = static_cast<size_t>(rows - 1);
    if (precedingRows > (maxSize - bytesInLastRow) / stride) return false;
    requiredBytes = precedingRows * stride + bytesInLastRow;
    return true;
}

long long fileSizeOrMinusOne(const std::string& path) {
    struct stat info {};
    if (stat(path.c_str(), &info) != 0 || info.st_size < 0) return -1;
    return static_cast<long long>(info.st_size);
}

bool shouldRetrySuperResOnCpu(const std::string& error) {
    const auto contains = [&error](const char* needle) {
        const size_t needleLength = std::char_traits<char>::length(needle);
        return std::search(error.begin(), error.end(), needle, needle + needleLength,
            [](unsigned char lhs, unsigned char rhs) {
                return std::tolower(lhs) == std::tolower(rhs);
            }) != error.end();
    };
    // CPU retry cannot fix model/configuration errors and can worsen memory
    // pressure. Match memory diagnostics case-insensitively across OpenCV and
    // NCNN error formats before deciding to retry.
    return !contains("pixel guard") &&
           !contains("output scale") &&
           !contains("model output") &&
           !contains("configured model scale") &&
           !contains("invalid super-resolution") &&
           !contains("invalid input") &&
           !contains("out of memory") &&
           !contains("insufficient memory") &&
           !contains("failed to allocate") &&
           !contains("allocation failed") &&
           !contains("bad_alloc") &&
           !contains("bad alloc");
}

}  // namespace

namespace zoomforge {

class RealBurstPipeline : public BurstPipeline {
public:
    RealBurstPipeline() = default;

    ~RealBurstPipeline() override {
        shutdownSuperRes();
        std::lock_guard<std::mutex> lock(mutex_);
        images_.clear();
        jobs_.clear();
    }

    int32_t submitBurst(int32_t width, int32_t height,
                        const std::vector<BurstFrameRef>& frames) override {
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            setError("YUV 4:2:0 dimensions must be positive and even");
            return -1;
        }
        if (frames.empty()) {
            setError("empty burst");
            return -1;
        }

        const int chromaWidth = width / 2;
        const int chromaHeight = height / 2;
        auto job = std::make_unique<StoredJob>();
        job->width = width;
        job->height = height;
        job->frames.reserve(frames.size());

        try {
            for (const BurstFrameRef& frame : frames) {
                size_t yRequired = 0;
                size_t uRequired = 0;
                size_t vRequired = 0;
                if (!frame.yPlane || !frame.uPlane || !frame.vPlane ||
                    !requiredPlaneBytes(height, width, frame.yStride,
                                        frame.yPixelStride, yRequired) ||
                    !requiredPlaneBytes(chromaHeight, chromaWidth, frame.uStride,
                                        frame.uPixelStride, uRequired) ||
                    !requiredPlaneBytes(chromaHeight, chromaWidth, frame.vStride,
                                        frame.vPixelStride, vRequired) ||
                    frame.yBytes < yRequired || frame.uBytes < uRequired ||
                    frame.vBytes < vRequired) {
                    setError("invalid or truncated YUV plane");
                    return -1;
                }

                StoredFrame stored;
                stored.timestampNs = frame.timestampNs;
                stored.yStride = frame.yStride;
                stored.yPixelStride = frame.yPixelStride;
                stored.uStride = frame.uStride;
                stored.uPixelStride = frame.uPixelStride;
                stored.vStride = frame.vStride;
                stored.vPixelStride = frame.vPixelStride;
                stored.y.assign(frame.yPlane, frame.yPlane + yRequired);
                stored.u.assign(frame.uPlane, frame.uPlane + uRequired);
                stored.v.assign(frame.vPlane, frame.vPlane + vRequired);
                job->frames.push_back(std::move(stored));
            }
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying burst planes");
            return -1;
        }

        const int32_t jobId = nextJobId_.fetch_add(1, std::memory_order_relaxed);
        job->jobId = jobId;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }

        ZF_LOG("submitBurst: jobId=%d frames=%d %dx%d (+%lld ms)",
               jobId, static_cast<int>(frames.size()), width, height,
               static_cast<long long>(elapsedMs()));
        return jobId;
    }

    NativeImageHandle bitmapToHandle(const uint8_t* rgbaPixels,
                                     int32_t width,
                                     int32_t height,
                                     int32_t stride) override {
        if (!rgbaPixels || width <= 0 || height <= 0 || stride <= 0 ||
            static_cast<int64_t>(stride) < static_cast<int64_t>(width) * 4) {
            setError("invalid bitmap params");
            return 0;
        }
        try {
            cv::Mat rgba(height, width, CV_8UC4,
                         const_cast<uint8_t*>(rgbaPixels), static_cast<size_t>(stride));
            cv::Mat bgr;
            cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
            auto buffer = std::make_shared<std::vector<uint8_t>>(
                bgr.data, bgr.data + bgr.total() * bgr.elemSize());
            const NativeImageHandle handle =
                nextHandle_.fetch_add(1, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lock(mutex_);
            images_[handle] = std::move(buffer);
            return handle;
        } catch (const cv::Exception& error) {
            setError(std::string("bitmap conversion failed: ") + error.what());
            return 0;
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying bitmap");
            return 0;
        }
    }

    void freeImage(NativeImageHandle handle) override {
        std::lock_guard<std::mutex> lock(mutex_);
        images_.erase(handle);
    }

    int32_t alignAndMerge(int32_t jobId, AlignMergeResult& outResult) override {
        outResult = AlignMergeResult{};
        outResult.jobId = jobId;
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            auto it = jobs_.find(jobId);
            if (it == jobs_.end()) {
                setError("job not found: " + std::to_string(jobId));
                outResult.error = "job not found";
                return -1;
            }
            job = std::move(it->second);
            jobs_.erase(it);
        }

        outResult.framesInput = static_cast<int32_t>(job->frames.size());
        const auto conversionStart = std::chrono::steady_clock::now();
        std::vector<cv::Mat> framesBgr;
        framesBgr.reserve(job->frames.size());
        for (const StoredFrame& frame : job->frames) {
            try {
                cv::Mat bgr = yuv420ToBgr(
                    frame.y.data(), frame.u.data(), frame.v.data(),
                    job->width, job->height,
                    frame.yStride, frame.yPixelStride,
                    frame.uStride, frame.uPixelStride,
                    frame.vStride, frame.vPixelStride);
                if (!bgr.empty()) framesBgr.push_back(std::move(bgr));
            } catch (const cv::Exception& error) {
                ZF_LOG("YUV conversion skipped a frame: %s", error.what());
            }
        }
        const double conversionMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - conversionStart).count();

        if (framesBgr.empty()) {
            outResult.error = "all frames failed YUV->BGR";
            outResult.fallbackReason = 2;
            setError(outResult.error);
            return -1;
        }

        const MergeResult merge = zoomforge::alignAndMerge(framesBgr, AlignConfig{});
        if (merge.merged.empty()) {
            outResult.error = merge.error.empty() ? "alignment produced no image" : merge.error;
            outResult.fallbackReason = 2;
            setError(outResult.error);
            return -1;
        }

        outResult.framesAligned = merge.framesAligned;
        outResult.fallbackReason = merge.fallbackReason;
        outResult.totalMs = conversionMs + merge.timings.totalMs;
        outResult.error = merge.error;
        const size_t mergedFrames = job->frames.size();
        job->frames.clear();
        ZF_LOG("alignAndMerge: jobId=%d released %zu copied YUV frames after merge",
               jobId, mergedFrames);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }
        return 0;
    }

    int32_t getMergedBitmapDimensions(int32_t jobId,
                                      int32_t& outWidth,
                                      int32_t& outHeight) override {
        std::lock_guard<std::mutex> lock(mutex_);
        const auto it = jobs_.find(jobId);
        if (it == jobs_.end() || it->second->merged.empty()) {
            setError("no merged bitmap for job " + std::to_string(jobId));
            return -1;
        }
        const cv::Mat& merged = it->second->merged;
        if (merged.type() != CV_8UC3 || merged.cols <= 0 || merged.rows <= 0) {
            setError("merged bitmap has invalid dimensions or pixel format");
            return -1;
        }
        outWidth = merged.cols;
        outHeight = merged.rows;
        return 0;
    }

    int32_t copyMergedBitmapRgba(int32_t jobId,
                                 uint8_t* destination,
                                 size_t destinationCapacity,
                                 size_t destinationStride,
                                 int32_t expectedWidth,
                                 int32_t expectedHeight) override {
        const size_t maxSize = std::numeric_limits<size_t>::max();
        if (!destination || expectedWidth <= 0 || expectedHeight <= 0 ||
            static_cast<size_t>(expectedWidth) > maxSize / 4) {
            setError("invalid destination for merged bitmap export");
            return -1;
        }
        const size_t rowBytes = static_cast<size_t>(expectedWidth) * 4;
        if (destinationStride < rowBytes || destinationStride == 0 ||
            static_cast<size_t>(expectedHeight) > destinationCapacity / destinationStride) {
            setError("merged bitmap destination stride/capacity is too small");
            return -1;
        }

        cv::Mat merged;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                setError("no merged bitmap for job " + std::to_string(jobId));
                return -1;
            }
            merged = it->second->merged;
        }
        if (merged.type() != CV_8UC3 || merged.cols != expectedWidth ||
            merged.rows != expectedHeight) {
            setError("merged bitmap dimensions changed during export");
            return -1;
        }

        try {
            for (int32_t y = 0; y < expectedHeight; ++y) {
                const cv::Vec3b* sourceRow = merged.ptr<cv::Vec3b>(y);
                uint8_t* destinationRow = destination +
                    static_cast<size_t>(y) * destinationStride;
                for (int32_t x = 0; x < expectedWidth; ++x) {
                    const cv::Vec3b& bgr = sourceRow[x];
                    const size_t offset = static_cast<size_t>(x) * 4;
                    destinationRow[offset] = bgr[2];
                    destinationRow[offset + 1] = bgr[1];
                    destinationRow[offset + 2] = bgr[0];
                    destinationRow[offset + 3] = 255;
                }
            }
            return 0;
        } catch (const cv::Exception& error) {
            setError(std::string("bitmap pixel copy failed: ") + error.what());
            return -1;
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying bitmap pixels");
            return -1;
        } catch (const std::exception& error) {
            setError(std::string("bitmap pixel copy exception: ") + error.what());
            return -1;
        }
    }

    int32_t initSuperRes(const std::string& modelDir,
                         const std::string& paramName,
                         const std::string& binName,
                         const SuperResConfig& cfg) override {
        std::lock_guard<std::mutex> lock(srMutex_);
        const std::string paramPath = modelDir + "/" + paramName;
        const std::string binPath = modelDir + "/" + binName;
        SR_LOGI("init requested modelDir=%s param=%s bytes=%lld bin=%s bytes=%lld "
                "input=%s output=%s scale=%d tile=%d overlap=%d threads=%d "
                "useGpu=%d maxOutputPixels=%llu",
                modelDir.c_str(), paramPath.c_str(), fileSizeOrMinusOne(paramPath),
                binPath.c_str(), fileSizeOrMinusOne(binPath),
                cfg.inputBlobName.c_str(), cfg.outputBlobName.c_str(), cfg.scale,
                cfg.tileSize, cfg.overlap, cfg.numThreads, cfg.useGpu ? 1 : 0,
                static_cast<unsigned long long>(cfg.maxOutputPixels));
        if (!srEngine_) srEngine_ = createSuperResEngine();
        if (!srEngine_) {
            setError("createSuperResEngine() returned null");
            SR_LOGE("init failed: createSuperResEngine() returned null");
            return -1;
        }

        try {
            const int32_t result = srEngine_->init(modelDir, paramName, binName, cfg);
            if (result != 0) {
                const std::string reason = srEngine_->lastError();
                setError("SR init failed: " + reason);
                SR_LOGE("init failed model=%s reason=%s", paramName.c_str(), reason.c_str());
                return -1;
            }
            srConfig_ = cfg;
            srModelDir_ = modelDir;
            srParamName_ = paramName;
            srBinName_ = binName;
            setError("");
            SR_LOGI("init ready model=%s backend=%s scale=%d tile=%d overlap=%d "
                    "maxOutputPixels=%llu",
                    paramName.c_str(), cfg.useGpu ? "vulkan-requested" : "cpu",
                    cfg.scale, cfg.tileSize, cfg.overlap,
                    static_cast<unsigned long long>(cfg.maxOutputPixels));
            return 0;
        } catch (const std::exception& error) {
            const std::string reason = std::string("SR init exception: ") + error.what();
            setError(reason);
            SR_LOGE("init exception model=%s reason=%s", paramName.c_str(), reason.c_str());
            return -1;
        }
    }

    int32_t runSuperResolution(int32_t jobId,
                               SuperResResult& outResult) override {
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                const std::string reason = "no merged image for job " + std::to_string(jobId);
                setError(reason);
                outResult.error = reason;
                SR_LOGE("fallback job=%d reason=%s", jobId, reason.c_str());
                return -1;
            }
            job = std::move(it->second);
            jobs_.erase(it);
        }

        SuperResResult result;
        bool initialized = false;
        {
            // Serialize with init/shutdown; the NCNN net and its allocators
            // must not be destroyed while inference is running.
            std::lock_guard<std::mutex> lock(srMutex_);
            initialized = srEngine_ && srEngine_->isInitialized();
            if (initialized) {
                SR_LOGI("inference start job=%d input=%dx%d model=%s backend=%s "
                        "scale=%d tile=%d overlap=%d maxOutputPixels=%llu",
                        jobId, job->merged.cols, job->merged.rows,
                        srParamName_.c_str(),
                        srConfig_.useGpu ? "vulkan-requested" : "cpu",
                        srConfig_.scale, srConfig_.tileSize, srConfig_.overlap,
                        static_cast<unsigned long long>(srConfig_.maxOutputPixels));
                try {
                    result = srEngine_->process(job->merged, srConfig_);
                } catch (const std::bad_alloc&) {
                    result.error = "out of memory during SR inference";
                } catch (const std::exception& error) {
                    result.error = std::string("SR inference exception: ") + error.what();
                }

                if (!result.ok && srConfig_.useGpu &&
                    shouldRetrySuperResOnCpu(result.error)) {
                    const std::string gpuError = result.error.empty()
                        ? "Vulkan inference failed without details" : result.error;
                    SR_LOGW("Vulkan inference failed for job=%d: %s; retrying on CPU",
                            jobId, gpuError.c_str());
                    const SuperResConfig cpuConfig = [&]() {
                        SuperResConfig copy = srConfig_;
                        copy.useGpu = false;
                        return copy;
                    }();
                    try {
                        srEngine_->shutdown();
                        const int32_t cpuInit = srEngine_->init(
                            srModelDir_, srParamName_, srBinName_, cpuConfig);
                        if (cpuInit != 0) {
                            result.error = "Vulkan inference failed: " + gpuError +
                                "; CPU initialization failed: " + srEngine_->lastError();
                        } else {
                            srConfig_ = cpuConfig;
                            SuperResResult cpuResult = srEngine_->process(
                                job->merged, srConfig_);
                            if (cpuResult.ok) {
                                result = std::move(cpuResult);
                                SR_LOGW("CPU retry succeeded for job=%d tiles=%d "
                                        "totalMs=%.2f",
                                        jobId, result.tilesProcessed, result.totalMs);
                            } else {
                                const std::string cpuError = cpuResult.error.empty()
                                    ? "CPU inference failed without details" : cpuResult.error;
                                result.error = "Vulkan inference failed: " + gpuError +
                                    "; CPU retry failed: " + cpuError;
                                result.backend = "ncnn-cpu";
                            }
                        }
                    } catch (const std::bad_alloc&) {
                        result.error = "Vulkan inference failed: " + gpuError +
                            "; out of memory during CPU retry";
                        result.backend = "ncnn-cpu";
                    } catch (const std::exception& error) {
                        result.error = "Vulkan inference failed: " + gpuError +
                            "; CPU retry exception: " + error.what();
                        result.backend = "ncnn-cpu";
                    }
                }
            }
        }

        if (!initialized) {
            outResult.error = "super-resolution engine not initialised";
            outResult.backend = "none";
            setError(outResult.error);
            SR_LOGE("fallback job=%d input=%dx%d reason=%s; keeping merged image",
                    jobId, job->merged.cols, job->merged.rows, outResult.error.c_str());
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }
        if (!result.ok) {
            outResult = std::move(result);
            if (outResult.error.empty()) outResult.error = "super-resolution failed";
            setError(outResult.error);
            SR_LOGE("fallback job=%d input=%dx%d reason=%s; keeping merged image",
                    jobId, job->merged.cols, job->merged.rows, outResult.error.c_str());
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }

        job->merged = result.output;
        SR_LOGI("inference succeeded job=%d backend=%s input=%dx%d output=%dx%d "
                "tiles=%d totalMs=%.2f tileMs=%.2f postMs=%.2f",
                jobId, result.backend.c_str(),
                job->width, job->height, job->merged.cols, job->merged.rows,
                result.tilesProcessed, result.totalMs, result.tileMs, result.postMs);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }
        setError("");
        outResult = std::move(result);
        return 0;
    }

    void shutdownSuperRes() override {
        std::lock_guard<std::mutex> lock(srMutex_);
        if (srEngine_) {
            srEngine_->shutdown();
            srEngine_.reset();
        }
        srConfig_ = SuperResConfig{};
        srModelDir_.clear();
        srParamName_.clear();
        srBinName_.clear();
        SR_LOGI("super-resolution engine shut down");
    }

    void releaseJob(int32_t jobId) override {
        std::lock_guard<std::mutex> lock(mutex_);
        jobs_.erase(jobId);
    }

    std::string lastError() const override {
        return BurstPipeline::lastError();
    }

private:
    struct StoredFrame {
        int32_t yStride = 0;
        int32_t yPixelStride = 1;
        int32_t uStride = 0;
        int32_t uPixelStride = 1;
        int32_t vStride = 0;
        int32_t vPixelStride = 1;
        int64_t timestampNs = 0;
        std::vector<uint8_t> y;
        std::vector<uint8_t> u;
        std::vector<uint8_t> v;
    };

    struct StoredJob {
        int32_t jobId = -1;
        int32_t width = 0;
        int32_t height = 0;
        std::vector<StoredFrame> frames;
        cv::Mat merged;            // CV_8UC3 BGR, replaced by SR output on success
    };

    int64_t elapsedMs() const {
        using SteadyClock = std::chrono::steady_clock;
        static const auto start = SteadyClock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(
            SteadyClock::now() - start).count();
    }

    mutable std::mutex mutex_;
    mutable std::mutex srMutex_;
    std::unordered_map<int32_t, std::unique_ptr<StoredJob>> jobs_;
    std::unordered_map<NativeImageHandle,
                       std::shared_ptr<std::vector<uint8_t>>> images_;
    std::atomic<int32_t> nextJobId_{0};
    std::atomic<NativeImageHandle> nextHandle_{1};
    std::unique_ptr<SuperResEngine> srEngine_;
    SuperResConfig srConfig_;
    std::string srModelDir_;
    std::string srParamName_;
    std::string srBinName_;
};

std::unique_ptr<BurstPipeline> createPipeline() {
    return std::make_unique<RealBurstPipeline>();
}

}  // namespace zoomforge
