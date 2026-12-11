// ZoomForge Cam — post-capture pipeline (native C++17).
//
// Design:
//   * Camera frames are copied into native-owned memory during submitBurst().
//   * Handles/job ids are opaque to Kotlin; callers release each job once done.
//   * Alignment, merge and optional SR run synchronously on a Kotlin IO worker.

#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "align_merge.h"
#include "ai_super_res.h"

namespace zoomforge {

struct BurstFrameRef {
    const uint8_t* yPlane = nullptr;
    const uint8_t* uPlane = nullptr;
    const uint8_t* vPlane = nullptr;
    int32_t yStride = 0;
    int32_t yPixelStride = 1;
    int32_t uStride = 0;
    int32_t uPixelStride = 1;
    int32_t vStride = 0;
    int32_t vPixelStride = 1;
    size_t yBytes = 0;
    size_t uBytes = 0;
    size_t vBytes = 0;
    int64_t timestampNs = 0;
    int32_t width = 0;
    int32_t height = 0;
    int64_t exposureTimeNs = 0;
    int32_t sensitivityIso = 0;
    int64_t frameDurationNs = 0;
    double sharpnessScore = 0.0;
};

struct BurstSubmitResult {
    int32_t jobId = -1;         // >=0 on success, -1 on failure
    int32_t frameCount = 0;
    int32_t width = 0;
    int32_t height = 0;
};

// Opaque handle to a native-owned BGR, 8UC3 image buffer.
using NativeImageHandle = uint64_t;

// Result of running align+merge on a stored job.
struct AlignMergeResult {
    int32_t jobId = -1;
    int32_t framesInput = 0;
    int32_t framesAligned = 0;
    int32_t fallbackReason = 0;   // 0=merged, 1=single best, 2=empty/failure
    double totalMs = 0.0;
    std::string error;
};

struct ImageFileSuperResResult {
    bool ok = false;
    int32_t inputWidth = 0;
    int32_t inputHeight = 0;
    int32_t roiX = 0;
    int32_t roiY = 0;
    int32_t roiWidth = 0;
    int32_t roiHeight = 0;
    int32_t modelOutputWidth = 0;
    int32_t modelOutputHeight = 0;
    int32_t fileOutputWidth = 0;
    int32_t fileOutputHeight = 0;
    int32_t tilesProcessed = 0;
    double totalMs = 0.0;
    double tileMs = 0.0;
    double encodeMs = 0.0;
    std::string backend;
    std::string error;
};

struct MergedImageFileResult {
    bool ok = false;
    int32_t width = 0;
    int32_t height = 0;
    std::int64_t bytes = 0;
    double totalMs = 0.0;
    std::string error;
};

class BurstPipeline {
public:
    BurstPipeline() = default;
    virtual ~BurstPipeline() = default;

    BurstPipeline(const BurstPipeline&) = delete;
    BurstPipeline& operator=(const BurstPipeline&) = delete;

    // Submit a burst of YUV_420_888 frames. Native copies the required plane
    // bytes before returning, so the caller may then close each Android Image.
    // Returns a job id on success, -1 on failure.
    virtual int32_t submitBurst(
        int32_t width,
        int32_t height,
        const std::vector<BurstFrameRef>& frames,
        int32_t referenceFrameIndex
    ) = 0;

    // Convert an Android Bitmap (RGBA_8888) into a native-owned BGR buffer.
    // Returns a handle that must be released with freeImage().
    virtual NativeImageHandle bitmapToHandle(
        const uint8_t* rgbaPixels,
        int32_t width,
        int32_t height,
        int32_t stride
    ) = 0;

    virtual void freeImage(NativeImageHandle handle) = 0;

    // Align + weighted-average merge the stored burst. Returns 0 on success
    // (including the single-best-frame fallback), -1 on invalid input/error.
    virtual int32_t alignAndMerge(int32_t jobId, AlignMergeResult& outResult) = 0;

    // Query dimensions and copy the merged (or SR-enhanced) image directly
    // into an Android Bitmap's RGBA_8888 pixel buffer. This avoids allocating
    // a full-frame intermediate RGBA Mat/vector during export.
    virtual int32_t getMergedBitmapDimensions(int32_t jobId,
                                              int32_t& outWidth,
                                              int32_t& outHeight) = 0;
    virtual int32_t copyMergedBitmapRgba(int32_t jobId,
                                         uint8_t* destination,
                                         size_t destinationCapacity,
                                         size_t destinationStride,
                                         int32_t expectedWidth,
                                         int32_t expectedHeight) = 0;

    // Export the stored merge result to a JPEG file without allocating an
    // Android Bitmap. The result remains registered under jobId until the
    // caller releases the job after this synchronous export completes.
    virtual int32_t exportMergedImageFile(int32_t jobId,
                                          const std::string& outputPath,
                                          int32_t jpegQuality,
                                          int32_t rotationDegrees,
                                          bool mirrorHorizontally,
                                          MergedImageFileResult& outResult) = 0;

    // Initialise the optional SR engine. Returns 0 on success, -1 otherwise.
    virtual int32_t initSuperRes(const std::string& modelDir,
                                 const std::string& paramName,
                                 const std::string& binName,
                                 const SuperResConfig& cfg) = 0;

    // Run tiled SR using the config supplied to initSuperRes(). The merged
    // image must already exist. Returns 0 on success, -1 on failure.
    virtual int32_t runSuperResolution(int32_t jobId,
                                       SuperResResult& outResult) = 0;

    // Decode an ImageCapture file at native resolution, run x4 tiled SR on a
    // centered ROI bounded by maxOutputPixels, composite that enhanced ROI
    // back into the full-resolution original, and write a JPEG directly to a
    // file. No full-resolution Android Bitmap or x4 full-frame canvas is made.
    virtual int32_t runSuperResolutionFile(
        const std::string& inputPath,
        const std::string& outputPath,
        std::uint64_t maxOutputPixels,
        bool debugSr,
        const std::string& debugDirectory,
        float zoomRatio,
        ImageFileSuperResResult& outResult) = 0;

    virtual void shutdownSuperRes() = 0;
    virtual void releaseJob(int32_t jobId) = 0;

    virtual std::string lastError() const {
        std::lock_guard<std::mutex> lock(errorMutex_);
        return error_;
    }

    void setError(const std::string& msg) {
        std::lock_guard<std::mutex> lock(errorMutex_);
        error_ = msg;
    }

protected:
    mutable std::mutex errorMutex_;
    std::string error_;
};

// Factory: create the concrete pipeline implementation.
std::unique_ptr<BurstPipeline> createPipeline();

}  // namespace zoomforge
