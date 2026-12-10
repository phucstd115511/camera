// ZoomForge Cam — Post-capture AI pipeline (native C++17)
//
// Design:
//   * All heavy work (YUV->RGB, burst align/merge, AI inference) runs on the
//     calling thread (a Kotlin Dispatchers.IO thread). No own threads here.
//   * Handles are opaque 64-bit values owned by native; Kotlin never derefs.
//   * Memory is reference-counted: every handle must be freed exactly once.
//
// Phase 1 contract: submitBurst() stores the burst for later processing.
// Phase 2/3 will add align/merge + tiled AI super-resolution.

#pragma once

#include <cstdint>
#include <cstddef>
#include <vector>
#include <string>
#include <memory>

#include "align_merge.h"
#include "ai_super_res.h"

namespace zoomforge {

struct BurstFrameRef {
    const uint8_t* yPlane;
    const uint8_t* uPlane;
    const uint8_t* vPlane;
    int32_t yStride;
    int32_t uvStride;
    int64_t timestampNs;
};

struct BurstSubmitResult {
    int32_t jobId;          // >=0 on success, -1 on failure
    int32_t frameCount;
    int32_t width;
    int32_t height;
};

// Opaque handle to a native-owned image buffer (BGR, 8UC3).
using NativeImageHandle = uint64_t;

// Result of running align+merge on a stored job.
struct AlignMergeResult {
    int32_t jobId = -1;
    int32_t framesInput = 0;
    int32_t framesAligned = 0;
    int32_t fallbackReason = 0;   // 0=merged, 1=single best, 2=empty
    double totalMs = 0.0;
    std::string error;
};

class BurstPipeline {
public:
    BurstPipeline() = default;
    virtual ~BurstPipeline() = default;

    BurstPipeline(const BurstPipeline&) = delete;
    BurstPipeline& operator=(const BurstPipeline&) = delete;

    // Submit a burst of YUV_420_888 frames. Native copies the plane data
    // (no zero-copy) so the caller may free the buffers immediately.
    // Returns a job id on success, -1 on failure.
    virtual int32_t submitBurst(
        int32_t width,
        int32_t height,
        const std::vector<BurstFrameRef>& frames
    ) = 0;

    // Convert an Android Bitmap (ARGB_8888) into a native BGR buffer.
    // Returns a handle that must be released with freeImage().
    virtual NativeImageHandle bitmapToHandle(
        const uint8_t* argbPixels,
        int32_t width,
        int32_t height,
        int32_t stride
    ) = 0;

    virtual void freeImage(NativeImageHandle handle) = 0;

    // Phase 2: align + weighted-average merge the stored burst.
    // Returns 0 on success (result in outResult), -1 on failure.
    virtual int32_t alignAndMerge(int32_t jobId, AlignMergeResult& outResult) = 0;

    // Retrieve the merged BGR image from a completed job as an ARGB_8888
// bitmap (row-major, stride = width * 4). The job must have been processed
// by alignAndMerge() first. Returns 0 on success, -1 on failure.
virtual int32_t retrieveMergedBitmap(int32_t jobId,
                                     std::vector<uint8_t>& outPixels,
                                     int32_t& outWidth,
                                     int32_t& outHeight) = 0;

    // Initialise the SR engine from a model directory on disk. The caller
    // (JNI) is responsible for extracting the .param/.bin from assets into
    // a cache directory first. Returns 0 on success, -1 on failure.
    virtual int32_t initSuperRes(const std::string& modelDir,
                                 const std::string& paramName,
                                 const std::string& binName,
                                 const SuperResConfig& cfg) = 0;

    // Phase 3: run tiled super-resolution on the merged image of a job.
    // The merged image must already exist (alignAndMerge() called first).
    // Returns 0 on success (result in outResult), -1 on failure.
    virtual int32_t runSuperResolution(int32_t jobId,
                                       const SuperResConfig& cfg,
                                       SuperResResult& outResult) = 0;

    // Release the SR engine and its model weights.
    virtual void shutdownSuperRes() = 0;

    // Free a job's native buffers. Call once the caller is done with the
    // job (after retrieveMergedBitmap / runSuperResolution). Idempotent.
    virtual void releaseJob(int32_t jobId) = 0;

    // Phase 3 hook (stubbed, returns -1 until implemented).
    virtual int32_t aiEnhance(int32_t jobId, int32_t scale) { return -1; }
    virtual std::string lastError() const { return error_; }

    // Diagnostics are settable by the JNI layer and by subclasses.
    void setError(const std::string& msg) { error_ = msg; }

protected:
    std::string error_;
};

// Factory: create the concrete pipeline implementation.
std::unique_ptr<BurstPipeline> createPipeline();

}  // namespace zoomforge