// ZoomForge Cam — on-device AI super-resolution (Phase 3).
//
// Design:
//   * Backend: NCNN (Vulkan GPU preferred, CPU fallback). NCNN is chosen for
//     its small footprint, fast mobile GPU path, and per-layer in-place
//     memory policy — critical for avoiding OOM on 4K inputs.
//   * Tiled inference: a large input is split into overlapping tiles; each
//     tile is run through the model and the outputs are blended with a
//     feathered weight ramp across the overlap so seam artifacts vanish.
//   * Post-processing: light CLAHE + unsharp mask to bring out fine detail
//     on distant subjects without creating halos.
//
// Thread safety: this class is single-threaded by contract (same thread as
// the rest of the pipeline, i.e. Kotlin Dispatchers.IO). All state is held
// in the instance; no static globals.

#pragma once

#include <opencv2/core.hpp>
#include <cstdint>
#include <string>
#include <memory>
#include <vector>

namespace zoomforge {

struct SuperResConfig {
    int scale = 4;                // Expected model scale (2 or 4)
    int tileSize = 256;           // input tile size (model-dependent)
    int overlap = 32;             // overlap between adjacent tiles
    int numThreads = 4;           // CPU threads for NCNN
    bool useGpu = true;           // Vulkan when available
    std::uint64_t maxOutputPixels = 36'000'000ULL;  // Guard scaled output allocations
    float claheClip = 2.0f;       // CLAHE clip limit
    int claheGrid = 8;            // CLAHE grid size
    float sharpenAmount = 0.35f;  // unsharp mask amount (0 = off)
    bool DEBUG_SR = false;        // Optional debug artifact generation; disabled by default.
    std::string inputBlobName = "data";
    std::string outputBlobName = "output";
};

struct SuperResResult {
    bool ok = false;
    cv::Mat output;               // CV_8UC3 BGR, scaled-up, post-processed image
    cv::Mat rawOutput;            // Debug-only snapshot after tile blend, before post-processing.
    double totalMs = 0.0;
    double tileMs = 0.0;
    double postMs = 0.0;
    double debugSnapshotMs = 0.0;
    int tilesProcessed = 0;
    std::string error;
    std::string backend;          // "ncnn-vulkan" / "ncnn-cpu" / "none"
};

class SuperResEngine {
public:
    SuperResEngine() = default;
    virtual ~SuperResEngine() = default;

    SuperResEngine(const SuperResEngine&) = delete;
    SuperResEngine& operator=(const SuperResEngine&) = delete;

    // Initialise from an NCNN model directory (param + bin files) loaded
    // via AAssetManager. Returns 0 on success, -1 on failure.
    virtual int32_t init(const std::string& modelDir,
                         const std::string& paramName,
                         const std::string& binName,
                         const SuperResConfig& cfg) = 0;

    // Run super-resolution on a BGR CV_8UC3 image. Output is scale× larger.
    virtual SuperResResult process(const cv::Mat& inputBgr,
                                   const SuperResConfig& cfg) = 0;

    virtual bool isInitialized() const = 0;
    virtual void shutdown() = 0;
    virtual std::string lastError() const = 0;
};

struct SuperResRuntimeInfo {
    std::string ncnnVersion = "unknown";
    bool vulkanCompiled = false;
    int vulkanDeviceCount = 0;
};

struct SuperResBenchmarkCase {
    std::string caseId;
    std::string variant;
    std::string inputPath;
    std::string referencePath;
    std::string modelOutputPath;
    std::string bicubicOutputPath;
};

struct SuperResBenchmarkSample {
    std::string caseId;
    std::string variant;
    std::string backend;
    bool ok = false;
    int outputWidth = 0;
    int outputHeight = 0;
    int tilesProcessed = 0;
    double totalMs = 0.0;
    double tileMs = 0.0;
    double msPerTile = 0.0;
    double psnrSrDb = -1.0;
    double ssimSr = -1.0;
    double psnrBicubicDb = -1.0;
    double ssimBicubic = -1.0;
    double deltaPsnrVsBicubicDb = -1.0;
    std::string error;
};

struct SuperResBenchmarkBatchResult {
    bool initialized = false;
    std::string backend;
    std::string error;
    double initMs = 0.0;
    std::vector<SuperResBenchmarkSample> samples;
};

// Query build/runtime capabilities for the diagnostic harness.
SuperResRuntimeInfo getSuperResRuntimeInfo();

// Run a batch against a private temporary engine, isolated from the capture
// pipeline. Benchmark output is always model-scale (no capture ROI composite),
// and post-processing is disabled so model quality can be compared to bicubic.
SuperResBenchmarkBatchResult runSuperResBenchmarkBatch(
    const std::string& modelDir,
    const std::string& paramName,
    const std::string& binName,
    const std::vector<SuperResBenchmarkCase>& cases,
    const SuperResConfig& config);

// Factory: create the concrete engine. If NCNN is unavailable, returns a
// stub engine whose init/process methods report that reason to the caller.
std::unique_ptr<SuperResEngine> createSuperResEngine();

}  // namespace zoomforge