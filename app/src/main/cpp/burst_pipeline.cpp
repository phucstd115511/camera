// ZoomForge Cam — native post-capture pipeline implementation (Phase 1).
//
// Phase 1 scope: accept a burst of YUV_420_888 frames, store them in native
// memory, and report the job id. Alignment/merge (Phase 2) and tiled AI
// super-resolution (Phase 3) extend this file.
//
// Thread safety: this implementation is single-threaded by contract; all
// calls must come from the same thread (the Kotlin Dispatchers.IO thread).

#include "burst_pipeline.h"
#include "ai_super_res.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/imgcodecs.hpp>

#include <cstring>
#include <memory>
#include <unordered_map>
#include <mutex>
#include <chrono>

#if defined(__ANDROID__)
#include <android/log.h>
#define ZF_LOG(...) __android_log_print(ANDROID_LOG_INFO, "MagicCam/Native", __VA_ARGS__)
#else
#include <cstdio>
#define ZF_LOG(...) fprintf(stderr, __VA_ARGS__)
#endif

namespace zoomforge {

// ---------------------------------------------------------------------------
// Real implementation
// ---------------------------------------------------------------------------
class RealBurstPipeline : public BurstPipeline {
public:
    RealBurstPipeline() = default;
    ~RealBurstPipeline() override {
        std::lock_guard<std::mutex> lk(m_);
        images_.clear();
        jobs_.clear();
    }

    int32_t submitBurst(
        int32_t width,
        int32_t height,
        const std::vector<BurstFrameRef>& frames
    ) override {
        if (width <= 0 || height <= 0) {
            setError("invalid dimensions");
            return -1;
        }
        if (frames.empty()) {
            setError("empty burst");
            return -1;
        }

        auto job = std::make_unique<StoredJob>();
        job->width = width;
        job->height = height;
        job->frames.reserve(frames.size());

        for (const auto& f : frames) {
            StoredFrame sf;
            sf.timestampNs = f.timestampNs;
            sf.yStride = f.yStride;
            sf.uvStride = f.uvStride;
            if (f.yPlane) {
                const size_t yBytes = static_cast<size_t>(f.yStride) * height;
                sf.y.assign(f.yPlane, f.yPlane + yBytes);
            }
            if (f.uPlane) {
                const size_t uvBytes = static_cast<size_t>(f.uvStride) * (height / 2 + 1);
                sf.u.assign(f.uPlane, f.uPlane + uvBytes);
            }
            if (f.vPlane) {
                const size_t uvBytes = static_cast<size_t>(f.uvStride) * (height / 2 + 1);
                sf.v.assign(f.vPlane, f.vPlane + uvBytes);
            }
            job->frames.push_back(std::move(sf));
        }

        const int32_t jobId = nextJobId_.fetch_add(1, std::memory_order_relaxed);
        job->jobId = jobId;

        {
            std::lock_guard<std::mutex> lk(m_);
            jobs_[jobId] = std::move(job);
        }

        ZF_LOG("submitBurst: jobId=%d frames=%d %dx%d (+%lld ms)",
               jobId, static_cast<int>(frames.size()), width, height,
               elapsedMs());
        return jobId;
    }

    NativeImageHandle bitmapToHandle(
        const uint8_t* argbPixels,
        int32_t width,
        int32_t height,
        int32_t stride
    ) override {
        if (!argbPixels || width <= 0 || height <= 0 || stride <= 0) {
            setError("invalid bitmap params");
            return 0;
        }
        // Copy ARGB_8888 into a native-owned buffer (Phase 2 converts to BGR).
        const size_t bytes = static_cast<size_t>(stride) * height;
        auto buf = std::make_shared<std::vector<uint8_t>>(
            argbPixels, argbPixels + bytes);
        const NativeImageHandle h = nextHandle_.fetch_add(1, std::memory_order_relaxed);
        {
            std::lock_guard<std::mutex> lk(m_);
            images_[h] = buf;
        }
        return h;
    }

    void freeImage(NativeImageHandle handle) override {
        std::lock_guard<std::mutex> lk(m_);
        images_.erase(handle);
    }

    // Phase 2: align + weighted-average merge the stored burst.
    int32_t alignAndMerge(int32_t jobId, AlignMergeResult& outResult) override {
        outResult.jobId = jobId;
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lk(m_);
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

        // Convert stored YUV planes to BGR.
        std::vector<cv::Mat> framesBgr;
        framesBgr.reserve(job->frames.size());
        for (const auto& f : job->frames) {
            cv::Mat bgr = yuv420ToBgr(
                f.y.data(), f.u.data(), f.v.data(),
                job->width, job->height, f.yStride, f.uvStride);
            if (!bgr.empty()) framesBgr.push_back(std::move(bgr));
        }

        if (framesBgr.empty()) {
            outResult.error = "all frames failed YUV->BGR";
            outResult.fallbackReason = 2;
            return -1;
        }

        // Default config; tune on device.
        AlignConfig cfg;
        // Explicitly qualified: this member is also named alignAndMerge, so an
        // unqualified call would find the member and fail to compile.
        const MergeResult mr = zoomforge::alignAndMerge(framesBgr, cfg);
        outResult.framesAligned = mr.framesAligned;
        outResult.fallbackReason = mr.fallbackReason;
        outResult.totalMs = mr.timings.totalMs;
        outResult.error = mr.error;

        // Store the merged BGR on the job so the JNI layer can retrieve it.
        job->merged = std::move(mr.merged);

        // Re-insert under the same id so the JNI layer can pull it out.
        {
            std::lock_guard<std::mutex> lk(m_);
            jobs_[jobId] = std::move(job);
        }
        return 0;
    }

    int32_t aiEnhance(int32_t jobId, int32_t scale) override {
        setError("aiEnhance not implemented (Phase 3)");
        return -1;
    }

    int32_t retrieveMergedBitmap(int32_t jobId,
                                 std::vector<uint8_t>& outPixels,
                                 int32_t& outWidth,
                                 int32_t& outHeight) override {
        // Non-destructive: the job stays alive so runSuperResolution() can
        // still read it. Callers release the job with releaseJob().
        cv::Mat merged;
        {
            std::lock_guard<std::mutex> lk(m_);
            auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                setError("no merged bitmap for job " + std::to_string(jobId));
                return -1;
            }
            merged = it->second->merged;  // ref-counted header copy, no pixel copy
        }
        outWidth = static_cast<int32_t>(merged.cols);
        outHeight = static_cast<int32_t>(merged.rows);
        // BGR -> RGBA (Android Bitmap expects ARGB_8888).
        cv::Mat rgba;
        cvtColor(merged, rgba, cv::COLOR_BGR2RGBA);
        const size_t bytes = static_cast<size_t>(rgba.cols) * rgba.rows * 4;
        outPixels.assign(rgba.datastart, rgba.datastart + bytes);
        return 0;
    }

    // Frees a job's native buffers. Safe to call on an unknown id.
    void shutdownSuperRes() override {
        std::lock_guard<std::mutex> lk(m_);
        if (srEngine_) {
            srEngine_->shutdown();
            srEngine_.reset();
        }
        srCfg_ = SuperResConfig{};
    }

    void releaseJob(int32_t jobId) override {
        std::lock_guard<std::mutex> lk(m_);
        jobs_.erase(jobId);
    }

    int32_t initSuperRes(const std::string& modelDir,
                                 const std::string& paramName,
                                 const std::string& binName,
                                 const SuperResConfig& cfg) override {
        std::lock_guard<std::mutex> lk(m_);
        if (!srEngine_) {
            srEngine_ = createSuperResEngine();
        }
        if (!srEngine_) {
            setError("createSuperResEngine() returned null");
            return -1;
        }
        const int32_t rc = srEngine_->init(modelDir, paramName, binName, cfg);
        if (rc != 0) {
            setError("SR init failed: " + srEngine_->lastError());
            return -1;
        }
        srCfg_ = cfg;
        return 0;
    }

    int32_t runSuperResolution(int32_t jobId,
                               const SuperResConfig& cfg,
                               SuperResResult& outResult) override {
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lk(m_);
            auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                setError("no merged image for job " + std::to_string(jobId));
                outResult.error = "no merged image";
                return -1;
            }
            job = std::move(it->second);
            jobs_.erase(it);
        }

        // Lazily create the SR engine on first use.
        if (!srEngine_) {
            srEngine_ = createSuperResEngine();
            if (srEngine_) {
                // Model files live in app assets; the JNI layer extracts them
                // to the cache dir before calling here. The init() call is
                // made from Kotlin (NativeBridge.initSuperRes) so the
                // AAssetManager path is available on the Java side.
                // For now, mark the engine as uninitialised and let the
                // caller fall back gracefully.
            }
        }

        if (!srEngine_ || !srEngine_->isInitialized()) {
            outResult.error = "super-resolution engine not initialised";
            outResult.backend = "none";
            // Keep the merged image on the job so the caller can still
            // retrieve it via retrieveMergedBitmap().
            {
                std::lock_guard<std::mutex> lk(m_);
                jobs_[jobId] = std::move(job);
            }
            return -1;
        }

        const SuperResResult sr = srEngine_->process(job->merged, cfg);
        if (!sr.ok) {
            outResult = sr;
            {
                std::lock_guard<std::mutex> lk(m_);
                jobs_[jobId] = std::move(job);
            }
            return -1;
        }

        // Store the enhanced image on the job.
        job->merged = std::move(sr.output);

        {
            std::lock_guard<std::mutex> lk(m_);
            jobs_[jobId] = std::move(job);
        }
        outResult = sr;
        return 0;
    }

    std::string lastError() const override {
        std::lock_guard<std::mutex> lk(m_);
        return error_;
    }

private:
    struct StoredFrame {
        int32_t yStride = 0;
        int32_t uvStride = 0;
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
        cv::Mat merged;            // result of alignAndMerge (BGR CV_8UC3)
        AlignMergeResult mergeResult;
    };

    int64_t elapsedMs() const {
        using clock = std::chrono::steady_clock;
        static const auto t0 = clock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(
            clock::now() - t0).count();
    }

    mutable std::mutex m_;
    std::unordered_map<int32_t, std::unique_ptr<StoredJob>> jobs_;
    std::unordered_map<NativeImageHandle, std::shared_ptr<std::vector<uint8_t>>> images_;
    std::atomic<int32_t> nextJobId_{0};
    std::atomic<NativeImageHandle> nextHandle_{1};
    std::unique_ptr<SuperResEngine> srEngine_;
    SuperResConfig srCfg_;
};

// Factory used by the JNI layer.
std::unique_ptr<BurstPipeline> createPipeline() {
    return std::make_unique<RealBurstPipeline>();
}

}  // namespace zoomforge