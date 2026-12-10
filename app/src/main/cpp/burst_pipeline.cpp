// ZoomForge Cam — native post-capture pipeline implementation.
//
// Burst submission copies the required YUV plane bytes into native-owned
// storage. Phase 2 aligns/merges those frames; Phase 3 optionally applies
// tiled NCNN super-resolution when a model/backend is configured.

#include "burst_pipeline.h"

#include <opencv2/imgproc.hpp>

#include <atomic>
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

#if defined(__ANDROID__)
#include <android/log.h>
#define ZF_LOG(...) __android_log_print(ANDROID_LOG_INFO, "ZoomForge/Native", __VA_ARGS__)
#else
#include <cstdio>
#define ZF_LOG(...) std::fprintf(stderr, __VA_ARGS__)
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
        job->merged = merge.merged;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }
        return 0;
    }

    int32_t retrieveMergedBitmap(int32_t jobId,
                                 std::vector<uint8_t>& outPixels,
                                 int32_t& outWidth,
                                 int32_t& outHeight) override {
        // Non-destructive: runSuperResolution() may still need the merged
        // image. The caller frees the job with releaseJob() after export.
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

        try {
            cv::Mat rgba;
            cv::cvtColor(merged, rgba, cv::COLOR_BGR2RGBA);
            if (!rgba.isContinuous()) rgba = rgba.clone();
            outWidth = rgba.cols;
            outHeight = rgba.rows;
            outPixels.assign(rgba.data, rgba.data + rgba.total() * rgba.elemSize());
            return 0;
        } catch (const cv::Exception& error) {
            setError(std::string("bitmap export failed: ") + error.what());
            return -1;
        } catch (const std::bad_alloc&) {
            setError("out of memory while exporting bitmap");
            return -1;
        }
    }

    int32_t initSuperRes(const std::string& modelDir,
                         const std::string& paramName,
                         const std::string& binName,
                         const SuperResConfig& cfg) override {
        std::lock_guard<std::mutex> lock(srMutex_);
        if (!srEngine_) srEngine_ = createSuperResEngine();
        if (!srEngine_) {
            setError("createSuperResEngine() returned null");
            return -1;
        }

        try {
            const int32_t result = srEngine_->init(modelDir, paramName, binName, cfg);
            if (result != 0) {
                setError("SR init failed: " + srEngine_->lastError());
                return -1;
            }
            srConfig_ = cfg;
            return 0;
        } catch (const std::exception& error) {
            setError(std::string("SR init exception: ") + error.what());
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
                setError("no merged image for job " + std::to_string(jobId));
                outResult.error = "no merged image";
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
                try {
                    result = srEngine_->process(job->merged, srConfig_);
                } catch (const std::exception& error) {
                    result.error = std::string("SR inference exception: ") + error.what();
                }
            }
        }

        if (!initialized) {
            outResult.error = "super-resolution engine not initialised";
            outResult.backend = "none";
            setError(outResult.error);
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }
        if (!result.ok) {
            outResult = std::move(result);
            setError(outResult.error.empty() ? "super-resolution failed" : outResult.error);
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }

        job->merged = result.output;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }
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
};

std::unique_ptr<BurstPipeline> createPipeline() {
    return std::make_unique<RealBurstPipeline>();
}

}  // namespace zoomforge
