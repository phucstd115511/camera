// Host-side lifecycle and error-contract tests for RealBurstPipeline (B2, B3).
#include "burst_pipeline.h"
#include "align_merge.h"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <cstdio>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#if !defined(ZOOMFORGE_HOST_HAS_IMGCODECS)
// Host OpenCV archive lacks libjxl/libOpenEXR required by libopencv_imgcodecs.so;
// provide a minimal binary writer stub so RealBurstPipeline::exportMergedImageFile
// can be exercised end-to-end on the host without skipping export validation.
namespace cv {
bool imwrite(const String& filename, InputArray img, const std::vector<int>&) {
    const cv::Mat mat = img.getMat();
    if (mat.empty()) return false;
    std::ofstream out(filename, std::ios::binary);
    if (!out.is_open()) return false;
    const std::string header = "P6\n" + std::to_string(mat.cols) + " " +
                               std::to_string(mat.rows) + "\n255\n";
    out.write(header.data(), static_cast<std::streamsize>(header.size()));
    out.write(reinterpret_cast<const char*>(mat.data),
              static_cast<std::streamsize>(mat.total() * mat.elemSize()));
    return out.good();
}
Mat imread(const String&, int) { return Mat(); }
bool imencode(const String&, InputArray, std::vector<uchar>&,
              const std::vector<int>&) { return false; }
}  // namespace cv
#endif

#define CHECK(cond, msg) do { \
    if (!(cond)) { std::fprintf(stderr, "FAIL: %s\n", msg); return 1; } \
} while (0)

static zoomforge::BurstFrameRef makeTexturedYuvFrame(std::vector<uint8_t>& y,
                                                      std::vector<uint8_t>& u,
                                                      std::vector<uint8_t>& v,
                                                      int w, int h,
                                                      int shiftX, int shiftY) {
    y.assign(static_cast<size_t>(w) * h, 40);
    u.assign(static_cast<size_t>(w / 2) * (h / 2), 128);
    v.assign(static_cast<size_t>(w / 2) * (h / 2), 128);
    for (int row = 20 + shiftY; row < 70 + shiftY; ++row) {
        for (int col = 20 + shiftX; col < 70 + shiftX; ++col) {
            if (row >= 0 && row < h && col >= 0 && col < w) {
                y[static_cast<size_t>(row) * w + col] =
                    ((row * 3 + col * 5) % 13 < 6) ? 225 : 95;
            }
        }
    }
    zoomforge::BurstFrameRef ref;
    ref.yPlane = y.data();
    ref.uPlane = u.data();
    ref.vPlane = v.data();
    ref.yStride = w;
    ref.yPixelStride = 1;
    ref.uStride = w / 2;
    ref.uPixelStride = 1;
    ref.vStride = w / 2;
    ref.vPixelStride = 1;
    ref.yBytes = y.size();
    ref.uBytes = u.size();
    ref.vBytes = v.size();
    ref.width = w;
    ref.height = h;
    return ref;
}

int main(int argc, char** argv) {
    const char* envDir = std::getenv("BURST_TEST_OUT_DIR");
    const std::string outDir = (argc > 1 && argv[1] && argv[1][0] != '\0')
        ? std::string(argv[1])
        : (envDir && envDir[0] != '\0' ? std::string(envDir) : std::string("."));
    const std::string logFile = outDir + "/burst_pipeline_stderr.log";
    std::FILE* redirected = std::freopen(logFile.c_str(), "w", stderr);
    if (!redirected) return 2;

    auto pipeline = zoomforge::createPipeline();
    CHECK(pipeline != nullptr, "createPipeline returns non-null");

    // 1. B2: submitBurst -> alignAndMerge (releases frame copies) -> lookup/export with same jobId
    const int w = 96;
    const int h = 96;
    std::vector<uint8_t> y0, u0, v0, y1, u1, v1, y2, u2, v2;
    std::vector<zoomforge::BurstFrameRef> frames = {
        makeTexturedYuvFrame(y0, u0, v0, w, h, 0, 0),
        makeTexturedYuvFrame(y1, u1, v1, w, h, 1, 0),
        makeTexturedYuvFrame(y2, u2, v2, w, h, 0, 1),
    };

    const int32_t jobId = pipeline->submitBurst(w, h, frames, 0);
    CHECK(jobId >= 0, "submitBurst returns valid jobId");

    zoomforge::AlignMergeResult mergeRes;
    CHECK(pipeline->alignAndMerge(jobId, mergeRes) == 0, "alignAndMerge succeeds");
    CHECK(mergeRes.jobId == jobId, "result jobId matches submitted jobId");
    CHECK(mergeRes.fallbackReason == 0, "valid burst merges without fallback");
    CHECK(mergeRes.framesAligned >= 2, "at least 2 frames aligned");

    int32_t outW = 0;
    int32_t outH = 0;
    CHECK(pipeline->getMergedBitmapDimensions(jobId, outW, outH) == 0,
          "getMergedBitmapDimensions succeeds for jobId after frame copy release");
    CHECK(outW == w && outH == h, "merged dimensions match burst dimensions");

    std::vector<uint8_t> rgba(static_cast<size_t>(w) * h * 4, 0);
    CHECK(pipeline->copyMergedBitmapRgba(
              jobId, rgba.data(), rgba.size(), static_cast<size_t>(w) * 4, w, h) == 0,
          "copyMergedBitmapRgba succeeds for jobId");

    zoomforge::MergedImageFileResult exportRes;
    const std::string outPath = "/tmp/phase2_host_test/b2_export.ppm";
    std::remove(outPath.c_str());
    CHECK(pipeline->exportMergedImageFile(jobId, outPath, 92, 0, false, exportRes) == 0,
          "exportMergedImageFile succeeds for jobId");
    CHECK(exportRes.ok && exportRes.bytes > 0, "exported file is non-empty");
    std::remove(outPath.c_str());

    pipeline->releaseJob(jobId);
    CHECK(pipeline->getMergedBitmapDimensions(jobId, outW, outH) != 0,
          "lookup after releaseJob fails cleanly");

    // 2. B3: submitBurst with mismatched frame size -> FRAME_SIZE_MISMATCH error
    std::vector<uint8_t> yBad, uBad, vBad;
    auto badFrame = makeTexturedYuvFrame(yBad, uBad, vBad, 64, 64, 0, 0);
    CHECK(pipeline->submitBurst(w, h, {frames[0], badFrame}, 0) < 0,
          "submitBurst rejects mismatched frame dimensions");
    CHECK(pipeline->lastError().find("FRAME_SIZE_MISMATCH") != std::string::npos,
          "submitBurst reports FRAME_SIZE_MISMATCH");

    // 3. B3: alignAndMerge on missing jobId -> clear error
    zoomforge::AlignMergeResult missingRes;
    CHECK(pipeline->alignAndMerge(9999, missingRes) != 0,
          "alignAndMerge fails on unknown jobId");
    CHECK(missingRes.fallbackReason == 2 &&
              missingRes.error.find("job not found") != std::string::npos,
          "missing jobId returns fallbackReason=2 and specific reason");

    std::fflush(stderr);
    std::ifstream in(logFile);
    const std::string logs(
        (std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    const std::string expectedReady =
        "merged bitmap ready job=" + std::to_string(jobId) + " 96x96";
    CHECK(logs.find(expectedReady) != std::string::npos,
          "native log contains 'merged bitmap ready job=<id> WxH'");

    std::printf("PASS  b2_b3_burst_pipeline_lifecycle (jobId=%d, %dx%d, exported=%lldB)\n",
                jobId, w, h, static_cast<long long>(exportRes.bytes));
    return 0;
}
