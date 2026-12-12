// ZoomForge Cam — NCNN-based super-resolution engine (Phase 3).
//
// Build requirements:
//   * NCNN Android SDK (https://github.com/Tencent/ncnn) linked via CMake.
//   * Vulkan is preferred; the app retries a CPU-only NCNN build/backend if
//     Vulkan is unavailable or inference fails.
//
// This TU is #ifdef-guarded so the build without NCNN still compiles and
// returns a descriptive stub engine for the graceful non-AI fallback.

#include "ai_super_res.h"
#include "super_res_model_contract.h"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <exception>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>
#include <limits>

#if defined(__ANDROID__)
#include <android/log.h>
#define SR_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR", __VA_ARGS__)
#else
#define SR_LOGI(...) ((void)0)
#define SR_LOGW(...) ((void)0)
#define SR_LOGE(...) ((void)0)
#endif

#ifndef ZOOMFORGE_NCNN_VERSION
#define ZOOMFORGE_NCNN_VERSION "unknown"
#endif

#ifndef ZOOMFORGE_MAX_TILE_SIZE
#define ZOOMFORGE_MAX_TILE_SIZE 512
#endif

#if defined(ZOOMFORGE_HAVE_NCNN)
#include <ncnn/net.h>
#include <ncnn/mat.h>
#include <ncnn/option.h>
#if NCNN_VULKAN
#include <ncnn/gpu.h>
#endif
#endif

namespace {

using Clock = std::chrono::steady_clock;

double nowMs() {
    static const auto t0 = Clock::now();
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

// Feathered weight ramp for tile blending. At distance d from the tile
// edge (within the overlap region), weight goes from 0 -> 1 smoothly.
// Cosine ramp: w = 0.5 - 0.5*cos(pi * d / overlap).
inline float featherWeight(float d, float overlap) {
    if (overlap <= 0.0f) return 1.0f;
    const float t = d / overlap;
    if (t <= 0.0f) return 0.0f;
    if (t >= 1.0f) return 1.0f;
    constexpr float kPi = 3.14159265358979323846f;
    return 0.5f - 0.5f * std::cos(kPi * t);
}

// Light CLAHE on the L channel of a BGR image. Reuse the Lab allocation for
// the final BGR conversion to avoid another full-resolution 3-channel copy.
cv::Mat applyClahe(const cv::Mat& bgr, float clip, int grid) {
    if (bgr.empty()) return bgr;
    cv::Mat lab;
    cv::cvtColor(bgr, lab, cv::COLOR_BGR2Lab);
    cv::Mat lightness;
    cv::extractChannel(lab, lightness, 0);
    cv::Ptr<cv::CLAHE> clahe = cv::createCLAHE();
    clahe->setClipLimit(clip);
    clahe->setTilesGridSize(cv::Size(grid, grid));
    clahe->apply(lightness, lightness);
    cv::insertChannel(lightness, lab, 0);
    lightness.release();
    cv::cvtColor(lab, lab, cv::COLOR_Lab2BGR);
    return lab;
}

// Unsharp mask: out = img + amount * (img - blurred). Keep the operation in
// 8-bit space and write back into the unique post-processing canvas so a
// second full-resolution output copy is not retained.
cv::Mat applyUnsharp(cv::Mat bgr, float amount) {
    if (bgr.empty() || amount <= 0.0f) return bgr;
    cv::Mat blur;
    cv::GaussianBlur(bgr, blur, cv::Size(0, 0), 1.0);
    cv::addWeighted(bgr, 1.0 + amount, blur, -amount, 0.0, bgr, CV_8U);
    return bgr;
}

cv::Size sharpnessComparisonSize(int width, int height) {
    constexpr int kMaxEdge = 1024;
    if (width <= 0 || height <= 0) return cv::Size();
    const int longestEdge = std::max(width, height);
    if (longestEdge <= kMaxEdge) return cv::Size(width, height);
    const double ratio = static_cast<double>(kMaxEdge) / longestEdge;
    return cv::Size(std::max(1, static_cast<int>(std::lround(width * ratio))),
                    std::max(1, static_cast<int>(std::lround(height * ratio))));
}

// Measure both images at the same bounded comparison size. This is diagnostic
// only: the original input remains untouched for tiled inference. CV_16S keeps
// the Laplacian buffer smaller than a full-frame CV_32F/CV_64F allocation.
double laplacianVarianceAtSize(const cv::Mat& bgr, const cv::Size& comparisonSize) {
    try {
        if (bgr.empty() || bgr.type() != CV_8UC3 ||
            comparisonSize.width <= 0 || comparisonSize.height <= 0) {
            return -1.0;
        }
        cv::Mat sampled;
        if (bgr.size() == comparisonSize) sampled = bgr;
        else cv::resize(bgr, sampled, comparisonSize, 0.0, 0.0, cv::INTER_AREA);
        cv::Mat gray;
        cv::cvtColor(sampled, gray, cv::COLOR_BGR2GRAY);
        cv::Mat laplacian;
        cv::Laplacian(gray, laplacian, CV_16S, 3);

        const double count = static_cast<double>(laplacian.rows) * laplacian.cols;
        if (count <= 0.0) return -1.0;
        double sum = 0.0;
        double sumSquares = 0.0;
        for (int y = 0; y < laplacian.rows; ++y) {
            const std::int16_t* row = laplacian.ptr<std::int16_t>(y);
            for (int x = 0; x < laplacian.cols; ++x) {
                const double value = row[x];
                sum += value;
                sumSquares += value * value;
            }
        }
        const double mean = sum / count;
        const double variance = std::max(0.0, sumSquares / count - mean * mean);
        return std::isfinite(variance) ? variance : -1.0;
    } catch (...) {
        // A failed diagnostic must never turn an otherwise successful SR
        // inference into a fallback or crash.
        return -1.0;
    }
}

}  // namespace

namespace zoomforge {

// ---------------------------------------------------------------------------
// NCNN implementation
// ---------------------------------------------------------------------------
#if defined(ZOOMFORGE_HAVE_NCNN)

class NcnnSuperResEngine : public SuperResEngine {
public:
    NcnnSuperResEngine() = default;
    ~NcnnSuperResEngine() override { shutdown(); }

    int32_t init(const std::string& modelDir,
                 const std::string& paramName,
                 const std::string& binName,
                 const SuperResConfig& cfg) override {
        std::lock_guard<std::mutex> lk(m_);
        net_.clear();
        initialized_ = false;
        backend_.clear();
        inputName_.clear();
        outputName_.clear();
        error_.clear();
        if (paramName.empty() || binName.empty()) {
            error_ = "empty model file names";
            return -1;
        }
        int vulkanDeviceCount = 0;
#if NCNN_VULKAN
        vulkanDeviceCount = ncnn::get_gpu_count();
#endif
        SR_LOGI("NCNN version=%s Vulkan device count=%d",
                ZOOMFORGE_NCNN_VERSION, vulkanDeviceCount);
        if (cfg.useGpu) {
#if NCNN_VULKAN
            if (vulkanDeviceCount <= 0) {
                error_ = "NCNN Vulkan requested but no Vulkan GPU is available";
                SR_LOGE("Vulkan initialization rejected: device count=%d",
                        vulkanDeviceCount);
                return -1;
            }
#else
            error_ = "NCNN was built without Vulkan support";
            return -1;
#endif
        }

        ncnn::Option opt;
        opt.num_threads = cfg.numThreads;
        opt.use_vulkan_compute = cfg.useGpu;
        opt.use_fp16_arithmetic = true;
        opt.use_fp16_storage = true;
        opt.use_packing_layout = true;
        // NCNN 2026xxxx removed Option::use_spirv_compile/linux_multithread
        // and Net::set_option(); the option is now a public Net member that
        // must be assigned before loading the model.
        net_.opt = opt;

        // NCNN expects the model directory plus param/bin filenames. The
        // Kotlin camera engine copies the bundled assets into app cache and
        // passes this directory and the matching filenames through JNI.
        const std::string paramPath = modelDir + "/" + paramName;
        const std::string binPath = modelDir + "/" + binName;
        std::ifstream paramFile(paramPath, std::ios::binary);
        if (!paramFile.is_open()) {
            error_ = "could not open NCNN param file: " + paramPath;
            return -1;
        }
        std::string paramMagic;
        if (!std::getline(paramFile, paramMagic)) {
            error_ = "could not read NCNN param magic (expected=7767517 actual=<empty>): " +
                     paramPath;
            return -1;
        }
        paramFile.close();
        if (!paramMagic.empty() && paramMagic.back() == '\r') paramMagic.pop_back();
        if (paramMagic != "7767517") {
            error_ = "NCNN param magic mismatch: expected=7767517 actual=" +
                     paramMagic + " path=" + paramPath;
            return -1;
        }

        const int loadParamResult = net_.load_param(paramPath.c_str());
        SR_LOGI("load_param path=%s result=%d", paramPath.c_str(), loadParamResult);
        if (loadParamResult != 0) {
            SR_LOGE("load_param failed: path=%s result=%d",
                    paramPath.c_str(), loadParamResult);
            error_ = "NCNN load_param failed: path=" + paramPath +
                     " result=" + std::to_string(loadParamResult);
            return -1;
        }
        std::ifstream binFile(binPath, std::ios::binary | std::ios::ate);
        if (!binFile.is_open()) {
            error_ = "could not open NCNN bin file: " + binPath;
            SR_LOGE("%s", error_.c_str());
            return -1;
        }
        const std::streamoff binSize = binFile.tellg();
        binFile.close();
        if (binSize <= 0) {
            error_ = "empty NCNN bin file: " + binPath;
            SR_LOGE("%s", error_.c_str());
            return -1;
        }
        const int loadModelResult = net_.load_model(binPath.c_str());
        SR_LOGI("load_model path=%s result=%d", binPath.c_str(), loadModelResult);
        if (loadModelResult != 0) {
            SR_LOGE("load_model failed: path=%s result=%d",
                    binPath.c_str(), loadModelResult);
            error_ = "NCNN load_model failed: path=" + binPath +
                     " result=" + std::to_string(loadModelResult);
            return -1;
        }

        // Extractor keys are blob names, not layer names. Query NCNN's
        // declared graph inputs/outputs and prefer the configured names when
        // present; otherwise accept the sole input/output of a compatible
        // single-image SR model.
        const auto& inputNames = net_.input_names();
        const auto& outputNames = net_.output_names();
        const auto chooseBlob = [](const std::vector<const char*>& names,
                                   const std::string& preferred) -> std::string {
            for (const char* name : names) {
                if (name && preferred == name) return name;
            }
            if (names.size() == 1 && names.front()) return names.front();
            return {};
        };
        inputName_ = chooseBlob(inputNames, cfg.inputBlobName);
        outputName_ = chooseBlob(outputNames, cfg.outputBlobName);
        if (inputName_.empty() || outputName_.empty()) {
            error_ = "could not resolve a single NCNN SR input/output blob";
            return -1;
        }

        if (cfg.scale <= 0 || cfg.scale > 8) {
            error_ = "invalid super-resolution scale for 64x64 self-test: " +
                     std::to_string(cfg.scale);
            return -1;
        }
        cfg_ = cfg;
        const int expectedDimension = 64 * cfg.scale;
        cv::Mat selfTestOutput;
        try {
            const cv::Mat selfTestInput = cv::Mat::zeros(64, 64, CV_8UC3);
            selfTestOutput = runTile(selfTestInput, true);
        } catch (const std::exception& exception) {
            error_ = "64x64 NCNN self-test threw: " + std::string(exception.what());
            return -1;
        }
        if (selfTestOutput.empty() ||
            selfTestOutput.cols != expectedDimension ||
            selfTestOutput.rows != expectedDimension ||
            selfTestOutput.type() != CV_8UC3) {
            const std::string inferenceError = error_;
            error_ = "64x64 NCNN self-test failed: expected=" +
                     std::to_string(expectedDimension) + "x" +
                     std::to_string(expectedDimension) + " CV_8UC3 actual=" +
                     std::to_string(selfTestOutput.cols) + "x" +
                     std::to_string(selfTestOutput.rows) +
                     (inferenceError.empty() ? std::string() :
                      " reason=" + inferenceError);
            SR_LOGE("%s", error_.c_str());
            return -1;
        }
        SR_LOGI("NCNN self-test passed input=64x64 output=%dx%d scale=%d",
                selfTestOutput.cols, selfTestOutput.rows, cfg.scale);
        error_.clear();
        initialized_ = true;
        backend_ = cfg.useGpu ? "ncnn-vulkan" : "ncnn-cpu";
        return 0;
    }

    SuperResResult process(const cv::Mat& inputBgr,
                           const SuperResConfig& cfg) override {
        SuperResResult res;
        if (!initialized_) {
            res.error = "engine not initialised";
            return res;
        }
        if (inputBgr.empty() || inputBgr.type() != CV_8UC3) {
            res.error = "invalid input (need CV_8UC3 BGR)";
            return res;
        }
        error_.clear();
        if (cfg.scale <= 0 || cfg.scale > 8 ||
            cfg.tileSize <= 0 || cfg.tileSize > ZOOMFORGE_MAX_TILE_SIZE ||
            cfg.overlap < 0 || cfg.overlap >= cfg.tileSize || cfg.numThreads <= 0 ||
            cfg.maxOutputPixels == 0 ||
            (cfg.claheClip > 0.0f && cfg.claheGrid <= 0)) {
            res.error = "invalid super-resolution scale/tile/post-processing config";
            return res;
        }
        if (!superResOutputPixelsWithinLimit(inputBgr.cols, inputBgr.rows,
                                             cfg.scale, cfg.maxOutputPixels)) {
            const std::uint64_t outputWidth =
                static_cast<std::uint64_t>(inputBgr.cols) * cfg.scale;
            const std::uint64_t outputHeight =
                static_cast<std::uint64_t>(inputBgr.rows) * cfg.scale;
            std::uint64_t outputPixels = std::numeric_limits<std::uint64_t>::max();
            if (outputHeight != 0 &&
                outputWidth <= std::numeric_limits<std::uint64_t>::max() / outputHeight) {
                outputPixels = outputWidth * outputHeight;
            }
            res.error = "SR output pixel guard rejected " +
                        std::to_string(inputBgr.cols) + "x" +
                        std::to_string(inputBgr.rows) + " -> " +
                        std::to_string(outputWidth) + "x" +
                        std::to_string(outputHeight) + " (" +
                        std::to_string(outputPixels) + " pixels; limit=" +
                        std::to_string(cfg.maxOutputPixels) + ")";
            return res;
        }

        const double t0 = nowMs();
        const cv::Size sharpnessSize =
            sharpnessComparisonSize(inputBgr.cols, inputBgr.rows);
        const double sharpnessBefore =
            laplacianVarianceAtSize(inputBgr, sharpnessSize);
        const int tile = cfg.tileSize;
        const int overlap = cfg.overlap;

        // --- Tiled inference ------------------------------------------------
        // Split the input into overlapping tiles. Each tile is upscaled by
        // the model; outputs are blended with a feathered weight ramp so the
        // seams between tiles vanish.
        const double t1 = nowMs();
        // Accumulation canvas is sized from the model's actual first-tile
        // output. The observed scale must match cfg.scale before any blending.
        int scale = 0;
        cv::Mat accum;  // CV_8UC3 running weighted mean (lower memory than float RGB)
        cv::Mat weight; // CV_32FC1 sum of tile weights

        int tilesProcessed = 0;
        const int stride = std::max(1, tile - overlap);
        const int plannedTilesX = (inputBgr.cols + stride - 1) / stride;
        const int plannedTilesY = (inputBgr.rows + stride - 1) / stride;
        const long long plannedTiles =
            static_cast<long long>(plannedTilesX) * plannedTilesY;
        SR_LOGI("tiled SR input=%dx%d scale=%d tileSize=%d overlap=%d stride=%d "
                "plannedTiles=%lld preInferenceDownscale=false "
                "tensorInput=BGR_uint8->RGB_float_0_1",
                inputBgr.cols, inputBgr.rows, cfg.scale, tile, overlap, stride,
                plannedTiles);
        for (int y = 0; y < inputBgr.rows; y += stride) {
            for (int x = 0; x < inputBgr.cols; x += stride) {
                const int x2 = std::min(x + tile, inputBgr.cols);
                const int y2 = std::min(y + tile, inputBgr.rows);
                const int tw = x2 - x;
                const int th = y2 - y;
                if (tw <= 0 || th <= 0) continue;

                cv::Mat tileIn = inputBgr(cv::Rect(x, y, tw, th));
                const double tileStart = nowMs();
                cv::Mat tileOut = runTile(tileIn, tilesProcessed == 0);
                const double tileElapsedMs = nowMs() - tileStart;
                if (tileOut.empty()) {
                    res.error = error_.empty() ? "tile inference failed" : error_;
                    SR_LOGE("tile failed index=%d/%lld inputRect=%d,%d,%d,%d "
                            "elapsedMs=%.3f reason=%s",
                            tilesProcessed + 1, plannedTiles, x, y, tw, th,
                            tileElapsedMs, res.error.c_str());
                    return res;
                }
                SR_LOGI("tile completed index=%d/%lld inputRect=%d,%d,%d,%d "
                        "output=%dx%d inferenceMs=%.3f",
                        tilesProcessed + 1, plannedTiles, x, y, tw, th,
                        tileOut.cols, tileOut.rows, tileElapsedMs);
                if (tileOut.type() != CV_8UC3 || tileOut.cols <= 0 || tileOut.rows <= 0) {
                    res.error = "NCNN tile output must be a non-empty CV_8UC3 BGR image";
                    return res;
                }

                const int tow = tileOut.cols;
                const int toh = tileOut.rows;
                if (scale == 0) {
                    // Derive the actual model output factor and require it to
                    // match the selected model's configured scale.
                    scale = (tw > 0 && tow % tw == 0) ? tow / tw : 0;
                    if (scale < 1 || scale > 8 ||
                        !superResOutputScaleMatches(tw, th, tow, toh, scale)) {
                        res.error = "model output " + std::to_string(tow) + "x" +
                                    std::to_string(toh) + " is not an integer " +
                                    "upscale of the " + std::to_string(tw) + "x" +
                                    std::to_string(th) + " input tile";
                        return res;
                    }
                    if (scale != cfg.scale) {
                        res.error = "configured model scale " + std::to_string(cfg.scale) +
                                    " does not match actual output scale " +
                                    std::to_string(scale);
                        return res;
                    }
                    accum = cv::Mat::zeros(inputBgr.rows * scale,
                                           inputBgr.cols * scale, CV_8UC3);
                    weight = cv::Mat::zeros(inputBgr.rows * scale,
                                            inputBgr.cols * scale, CV_32FC1);
                } else if (!superResOutputScaleMatches(tw, th, tow, toh, scale)) {
                    res.error = "model output scale changed between tiles";
                    return res;
                }
                const int ox = x * scale;
                const int oy = y * scale;
                // Every output tile must fit the configured-scale canvas.
                // Silently skipping an edge tile would leave incomplete output.
                if (ox < 0 || oy < 0 || ox > accum.cols - tow ||
                    oy > accum.rows - toh) {
                    res.error = "tile output exceeds stitched canvas at input offset=" +
                                std::to_string(x) + "," + std::to_string(y) +
                                " tileOutput=" + std::to_string(tow) + "x" +
                                std::to_string(toh) + " canvas=" +
                                std::to_string(accum.cols) + "x" +
                                std::to_string(accum.rows);
                    return res;
                }

                // Feather weights for this tile's overlap region.
                // Only edges that actually abut a neighbouring tile are
                // feathered: feathering the canvas border would drive the
                // accumulated weight to 0 there.
                cv::Mat wmask = cv::Mat::ones(toh, tow, CV_32FC1);
                const float o = static_cast<float>(overlap) * scale;
                const bool hasLeft = overlap > 0 && x > 0;
                const bool hasTop = overlap > 0 && y > 0;
                const bool hasRight = overlap > 0 && x2 < inputBgr.cols;
                const bool hasBottom = overlap > 0 && y2 < inputBgr.rows;
                if (o > 0.0f) {
                    cv::Mat wy(toh, 1, CV_32FC1);
                    for (int r = 0; r < toh; ++r) {
                        const float rf = static_cast<float>(r);
                        const float rfHi = static_cast<float>(toh - 1 - r);
                        if (hasTop && rf < o) wy.at<float>(r, 0) = featherWeight(rf, o);
                        else if (hasBottom && rfHi < o) wy.at<float>(r, 0) = featherWeight(rfHi, o);
                        else wy.at<float>(r, 0) = 1.0f;
                    }
                    cv::Mat wx(1, tow, CV_32FC1);
                    for (int c = 0; c < tow; ++c) {
                        const float cf = static_cast<float>(c);
                        const float cfHi = static_cast<float>(tow - 1 - c);
                        if (hasLeft && cf < o) wx.at<float>(0, c) = featherWeight(cf, o);
                        else if (hasRight && cfHi < o) wx.at<float>(0, c) = featherWeight(cfHi, o);
                        else wx.at<float>(0, c) = 1.0f;
                    }
                    // Outer product: separable 2-D ramp, written through to wmask.
                    wmask = wy * wx;
                }

                cv::Mat imageRoi = accum(cv::Rect(ox, oy, tow, toh));
                cv::Mat weightRoi = weight(cv::Rect(ox, oy, tow, toh));
                for (int row = 0; row < toh; ++row) {
                    cv::Vec3b* dst = imageRoi.ptr<cv::Vec3b>(row);
                    const cv::Vec3b* src = tileOut.ptr<cv::Vec3b>(row);
                    float* accumulatedWeights = weightRoi.ptr<float>(row);
                    const float* newWeights = wmask.ptr<float>(row);
                    for (int col = 0; col < tow; ++col) {
                        const float previousWeight = accumulatedWeights[col];
                        const float incomingWeight = newWeights[col];
                        const float totalWeight = previousWeight + incomingWeight;
                        if (previousWeight <= 0.0f) {
                            dst[col] = src[col];
                        } else if (incomingWeight > 0.0f) {
                            const float previousRatio = previousWeight / totalWeight;
                            const float incomingRatio = incomingWeight / totalWeight;
                            for (int channel = 0; channel < 3; ++channel) {
                                dst[col][channel] = cv::saturate_cast<unsigned char>(
                                    dst[col][channel] * previousRatio +
                                    src[col][channel] * incomingRatio);
                            }
                        }
                        accumulatedWeights[col] = totalWeight;
                    }
                }
                ++tilesProcessed;
            }
        }
        res.tileMs = nowMs() - t1;

        if (scale == 0 || tilesProcessed == 0 || accum.empty()) {
            res.error = "no tile produced output";
            return res;
        }
        for (int rowIndex = 0; rowIndex < weight.rows; ++rowIndex) {
            const float* row = weight.ptr<float>(rowIndex);
            for (int column = 0; column < weight.cols; ++column) {
                if (!(row[column] > 0.0f) || !std::isfinite(row[column])) {
                    res.error = "tile blend left an uncovered/invalid output pixel at " +
                                std::to_string(column) + "," +
                                std::to_string(rowIndex);
                    return res;
                }
            }
        }
        weight.release();

        // DEBUG_SR is diagnostic-only: snapshot the stitched x4 output before
        // CLAHE/unsharp. A failed optional clone must never fail inference.
        if (cfg.DEBUG_SR) {
            const double debugStart = nowMs();
            try {
                res.rawOutput = accum.clone();
                SR_LOGI("debug raw snapshot captured size=%dx%d bytes=%zu",
                        res.rawOutput.cols, res.rawOutput.rows,
                        res.rawOutput.total() * res.rawOutput.elemSize());
            } catch (const std::exception& error) {
                res.rawOutput.release();
                SR_LOGW("debug raw snapshot skipped reason=%s", error.what());
            } catch (...) {
                res.rawOutput.release();
                SR_LOGW("debug raw snapshot skipped reason=unknown exception");
            }
            res.debugSnapshotMs = nowMs() - debugStart;
        }

        // --- Post-processing ------------------------------------------------
        const double t2 = nowMs();
        cv::Mat post = std::move(accum);
        if (cfg.claheClip > 0.0f) {
            post = applyClahe(post, cfg.claheClip, cfg.claheGrid);
        }
        if (cfg.sharpenAmount > 0.0f) {
            post = applyUnsharp(post, cfg.sharpenAmount);
        }
        res.postMs = nowMs() - t2;

        res.output = std::move(post);
        const double sharpnessAfter =
            laplacianVarianceAtSize(res.output, sharpnessSize);
        const double sharpnessRatio = sharpnessBefore > 0.0
            ? sharpnessAfter / sharpnessBefore : -1.0;
        SR_LOGI("sharpness comparison input=%dx%d output=%dx%d comparison=%dx%d "
                "laplacianVarianceBefore=%.4f laplacianVarianceAfter=%.4f "
                "afterBeforeRatio=%.4f comparisonOnlyResize=true inferenceInputUnscaled=true",
                inputBgr.cols, inputBgr.rows, res.output.cols, res.output.rows,
                sharpnessSize.width, sharpnessSize.height,
                sharpnessBefore, sharpnessAfter, sharpnessRatio);
        res.ok = true;
        res.totalMs = nowMs() - t0;
        res.tilesProcessed = tilesProcessed;
        res.backend = backend_;
        return res;
    }

    bool isInitialized() const override {
        std::lock_guard<std::mutex> lk(m_);
        return initialized_;
    }

    void shutdown() override {
        std::lock_guard<std::mutex> lk(m_);
        net_.clear();
        initialized_ = false;
    }

    std::string lastError() const override {
        std::lock_guard<std::mutex> lk(m_);
        return error_;
    }

private:
    // Run a single tile through the NCNN model.
    //
    // Layout notes (the classic source of garbled output):
    //   * ncnn::Mat(w,h,3) is PLANAR (CHW): R plane, then G, then B — not
    //     interleaved. Hand-writing HWC values into it scrambles the image.
    //   * from_pixels()/to_pixels() handle both layout and channel order, so
    //     we let ncnn do the conversion instead of indexing by hand.
    //   * from_pixels() emits 0..255 floats; super-resolution models almost
    //     always want 0..1, hence the scale below.
    // ncnn::Mat has no operator*= in this NCNN version; scale element-wise.
    static void scaleInPlace(ncnn::Mat& mat, float scale) {
        const int count = mat.w * mat.h;
        for (int q = 0; q < mat.c; ++q) {
            float* p = mat.channel(q);
            for (int i = 0; i < count; ++i) {
                p[i] *= scale;
            }
        }
    }

    cv::Mat runTile(const cv::Mat& tileIn, bool logTensorContract = false) {
        const int w = tileIn.cols;
        const int h = tileIn.rows;
        if (tileIn.type() != CV_8UC3 || w <= 0 || h <= 0) {
            error_ = "invalid inference tile (need CV_8UC3 BGR)";
            return cv::Mat();
        }

        // OpenCV tile ROIs can keep the full-image row stride. NCNN's
        // from_pixels overload below assumes packed rows, so pack non-contiguous
        // tiles before handing their address to NCNN instead of letting it walk
        // across neighboring source pixels with the wrong stride.
        cv::Mat packedTile;
        const uint8_t* pixelData = tileIn.data;
        if (!tileIn.isContinuous() ||
            tileIn.step != static_cast<size_t>(w) * tileIn.elemSize()) {
            packedTile = tileIn.clone();
            if (packedTile.empty() || !packedTile.isContinuous()) {
                error_ = "could not pack non-contiguous OpenCV tile rows";
                return cv::Mat();
            }
            pixelData = packedTile.data;
        }

        // BGR uint8 -> RGB float, 0..255, planar inside ncnn.
        ncnn::Mat in = ncnn::Mat::from_pixels(
            pixelData, ncnn::Mat::PIXEL_BGR2RGB, w, h);
        if (in.empty() || in.dims != 3 || in.w != w || in.h != h ||
            in.c != 3 || in.elempack != 1) {
            error_ = "NCNN input tensor must be planar RGB with shape WxHx3";
            return cv::Mat();
        }
        scaleInPlace(in, 1.0f / 255.0f);  // normalise from [0, 255] to [0, 1]
        if (logTensorContract) {
            double inputSum = 0.0;
            float inputMinimum = std::numeric_limits<float>::infinity();
            float inputMaximum = -std::numeric_limits<float>::infinity();
            const size_t inputElementsPerChannel =
                static_cast<size_t>(w) * static_cast<size_t>(h);
            for (int channelIndex = 0; channelIndex < in.c; ++channelIndex) {
                const float* channel = in.channel(channelIndex);
                for (size_t i = 0; i < inputElementsPerChannel; ++i) {
                    inputMinimum = std::min(inputMinimum, channel[i]);
                    inputMaximum = std::max(inputMaximum, channel[i]);
                    inputSum += channel[i];
                }
            }
            const double inputMean = inputSum /
                (static_cast<double>(inputElementsPerChannel) * in.c);
            SR_LOGI("tensor input stats blob=%s source=BGR_uint8 "
                    "shape=%dx%dx3 layout=planar_RGB "
                    "normalization=divide_by_255 min=%.6f max=%.6f mean=%.6f "
                    "packedRows=%d",
                    inputName_.c_str(), w, h, inputMinimum, inputMaximum,
                    inputMean, pixelData == tileIn.data ? 0 : 1);
        }

        ncnn::Extractor ex = net_.create_extractor();
        const int inputResult = ex.input(inputName_.c_str(), in);
        if (inputResult != 0) {
            error_ = "input failed for blob " + inputName_ +
                     " result=" + std::to_string(inputResult);
            return cv::Mat();
        }
        ncnn::Mat out;
        const int extractResult = ex.extract(outputName_.c_str(), out);
        if (extractResult != 0 || out.empty()) {
            error_ = "extract failed for blob " + outputName_ +
                     " result=" + std::to_string(extractResult);
            return cv::Mat();
        }
        if (out.dims != 3 || out.w <= 0 || out.h <= 0 || out.c != 3 ||
            out.elempack != 1) {
            error_ = "NCNN output blob " + outputName_ +
                     " must be planar RGB with exactly 3 channels; actual shape=" +
                     std::to_string(out.w) + "x" + std::to_string(out.h) + "x" +
                     std::to_string(out.c) + " dims=" + std::to_string(out.dims) +
                     " elempack=" + std::to_string(out.elempack);
            return cv::Mat();
        }
        if (static_cast<size_t>(out.w) >
            std::numeric_limits<size_t>::max() / static_cast<size_t>(out.h)) {
            error_ = "NCNN output tensor dimensions overflow";
            return cv::Mat();
        }
        const size_t elementsPerChannel =
            static_cast<size_t>(out.w) * static_cast<size_t>(out.h);
        float minimum = std::numeric_limits<float>::infinity();
        float maximum = -std::numeric_limits<float>::infinity();
        float peak = 0.0f;
        double outputSum = 0.0;
        for (int q = 0; q < out.c; ++q) {
            const float* channel = out.channel(q);
            if (!channel) {
                error_ = "NCNN output blob has a null channel buffer";
                return cv::Mat();
            }
            for (size_t i = 0; i < elementsPerChannel; ++i) {
                const float value = channel[i];
                if (!std::isfinite(value)) {
                    error_ = "NCNN output blob contains NaN or infinity";
                    return cv::Mat();
                }
                minimum = std::min(minimum, value);
                maximum = std::max(maximum, value);
                peak = std::max(peak, std::fabs(value));
                outputSum += value;
            }
        }
        const double outputMean = outputSum /
            (static_cast<double>(elementsPerChannel) * out.c);
        // The bundled Real-ESRGAN graph usually emits normalized [0,1]
        // floats; keep support for models producing direct [0,255] pixels.
        const bool scaleUnitOutputToByte = peak <= 2.0f;
        if (scaleUnitOutputToByte) scaleInPlace(out, 255.0f);
        std::uint64_t clampedBelowByte = 0;
        std::uint64_t clampedAboveByte = 0;
        for (int q = 0; q < out.c; ++q) {
            float* channel = out.channel(q);
            if (!channel) {
                error_ = "NCNN output blob has a null channel buffer during clamp";
                return cv::Mat();
            }
            for (size_t i = 0; i < elementsPerChannel; ++i) {
                if (channel[i] < 0.0f) {
                    channel[i] = 0.0f;
                    ++clampedBelowByte;
                } else if (channel[i] > 255.0f) {
                    channel[i] = 255.0f;
                    ++clampedAboveByte;
                }
            }
        }
        if (logTensorContract) {
            SR_LOGI("tensor output stats blob=%s shape=%dx%dx%d layout=planar_RGB "
                    "finite=true rawMin=%.6f rawMax=%.6f rawMean=%.6f normalization=%s "
                    "pixelConversion=RGB_to_BGR clampRange=0..255 clampedLow=%llu "
                    "clampedHigh=%llu",
                    outputName_.c_str(), out.w, out.h, out.c,
                    minimum, maximum, outputMean,
                    scaleUnitOutputToByte ? "multiply_by_255" : "direct_0_255",
                    static_cast<unsigned long long>(clampedBelowByte),
                    static_cast<unsigned long long>(clampedAboveByte));
        }

        // The tensor is explicitly clamped to byte range above; to_pixels()
        // handles planar->packed plus RGB->BGR conversion in one call.
        cv::Mat result(out.h, out.w, CV_8UC3);
        out.to_pixels(result.data, ncnn::Mat::PIXEL_RGB2BGR);
        return result;
    }

    mutable std::mutex m_;
    ncnn::Net net_;
    std::string inputName_;
    std::string outputName_;
    std::string backend_;
    SuperResConfig cfg_;
    bool initialized_ = false;
    std::string error_;
};

#endif  // ZOOMFORGE_HAVE_NCNN

// ---------------------------------------------------------------------------
// Stub engine (NCNN unavailable in this build)
// ---------------------------------------------------------------------------
class StubSuperResEngine : public SuperResEngine {
public:
    int32_t init(const std::string&, const std::string&, const std::string&,
                 const SuperResConfig&) override {
        error_ = "NCNN not available in this build";
        return -1;
    }
    SuperResResult process(const cv::Mat& input, const SuperResConfig&) override {
        SuperResResult res;
        res.error = "NCNN not available in this build";
        (void)input;
        return res;
    }
    bool isInitialized() const override { return false; }
    void shutdown() override {}
    std::string lastError() const override { return error_; }
private:
    std::string error_;
};

}  // namespace zoomforge

std::unique_ptr<zoomforge::SuperResEngine> zoomforge::createSuperResEngine() {
#if defined(ZOOMFORGE_HAVE_NCNN)
    return std::make_unique<zoomforge::NcnnSuperResEngine>();
#else
    return std::make_unique<zoomforge::StubSuperResEngine>();
#endif
}

namespace zoomforge {
namespace {

double benchmarkPsnr(const cv::Mat& reference, const cv::Mat& candidate) {
    if (reference.empty() || candidate.empty() ||
        reference.size() != candidate.size() ||
        reference.type() != CV_8UC3 || candidate.type() != CV_8UC3) {
        return -1.0;
    }
    const double squaredError = cv::norm(reference, candidate, cv::NORM_L2SQR);
    const double sampleCount = static_cast<double>(reference.total()) * 3.0;
    if (!(sampleCount > 0.0)) return -1.0;
    const double mse = squaredError / sampleCount;
    if (mse == 0.0) return std::numeric_limits<double>::infinity();
    return std::isfinite(mse) && mse > 0.0
        ? 10.0 * std::log10((255.0 * 255.0) / mse) : -1.0;
}

double benchmarkSsimLuma(const cv::Mat& reference, const cv::Mat& candidate) {
    if (reference.empty() || candidate.empty() ||
        reference.size() != candidate.size() ||
        reference.type() != CV_8UC3 || candidate.type() != CV_8UC3) {
        return -1.0;
    }
    cv::Mat referenceGray8;
    cv::Mat candidateGray8;
    cv::cvtColor(reference, referenceGray8, cv::COLOR_BGR2GRAY);
    cv::cvtColor(candidate, candidateGray8, cv::COLOR_BGR2GRAY);
    cv::Mat referenceGray;
    cv::Mat candidateGray;
    referenceGray8.convertTo(referenceGray, CV_32F);
    candidateGray8.convertTo(candidateGray, CV_32F);

    cv::Mat muReference;
    cv::Mat muCandidate;
    constexpr int kWindow = 11;
    constexpr double kSigma = 1.5;
    cv::GaussianBlur(referenceGray, muReference, cv::Size(kWindow, kWindow),
                     kSigma, kSigma, cv::BORDER_REFLECT);
    cv::GaussianBlur(candidateGray, muCandidate, cv::Size(kWindow, kWindow),
                     kSigma, kSigma, cv::BORDER_REFLECT);

    cv::Mat referenceSquared;
    cv::Mat candidateSquared;
    cv::Mat crossProduct;
    cv::multiply(referenceGray, referenceGray, referenceSquared);
    cv::multiply(candidateGray, candidateGray, candidateSquared);
    cv::multiply(referenceGray, candidateGray, crossProduct);
    cv::Mat sigmaReference;
    cv::Mat sigmaCandidate;
    cv::Mat sigmaCross;
    cv::GaussianBlur(referenceSquared, sigmaReference,
                     cv::Size(kWindow, kWindow), kSigma, kSigma,
                     cv::BORDER_REFLECT);
    cv::GaussianBlur(candidateSquared, sigmaCandidate,
                     cv::Size(kWindow, kWindow), kSigma, kSigma,
                     cv::BORDER_REFLECT);
    cv::GaussianBlur(crossProduct, sigmaCross,
                     cv::Size(kWindow, kWindow), kSigma, kSigma,
                     cv::BORDER_REFLECT);

    cv::Mat muReferenceSquared;
    cv::Mat muCandidateSquared;
    cv::Mat muProduct;
    cv::multiply(muReference, muReference, muReferenceSquared);
    cv::multiply(muCandidate, muCandidate, muCandidateSquared);
    cv::multiply(muReference, muCandidate, muProduct);
    sigmaReference -= muReferenceSquared;
    sigmaCandidate -= muCandidateSquared;
    sigmaCross -= muProduct;

    constexpr double kC1 = (0.01 * 255.0) * (0.01 * 255.0);
    constexpr double kC2 = (0.03 * 255.0) * (0.03 * 255.0);
    cv::Mat luminanceNumerator = 2.0 * muProduct + kC1;
    cv::Mat contrastNumerator = 2.0 * sigmaCross + kC2;
    cv::Mat luminanceDenominator = muReferenceSquared + muCandidateSquared + kC1;
    cv::Mat contrastDenominator = sigmaReference + sigmaCandidate + kC2;
    cv::Mat numerator;
    cv::Mat denominator;
    cv::multiply(luminanceNumerator, contrastNumerator, numerator);
    cv::multiply(luminanceDenominator, contrastDenominator, denominator);
    cv::Mat ssimMap;
    cv::divide(numerator, denominator, ssimMap);
    const double mean = cv::mean(ssimMap)[0];
    return std::isfinite(mean) ? mean : -1.0;
}

}  // namespace

SuperResRuntimeInfo getSuperResRuntimeInfo() {
    SuperResRuntimeInfo info;
    info.ncnnVersion = ZOOMFORGE_NCNN_VERSION;
#if defined(ZOOMFORGE_HAVE_NCNN) && defined(NCNN_VULKAN) && NCNN_VULKAN
    info.vulkanCompiled = true;
    info.vulkanDeviceCount = ncnn::get_gpu_count();
#endif
    return info;
}

SuperResBenchmarkBatchResult runSuperResBenchmarkBatch(
    const std::string& modelDir,
    const std::string& paramName,
    const std::string& binName,
    const std::vector<SuperResBenchmarkCase>& cases,
    const SuperResConfig& config) {
    SuperResBenchmarkBatchResult batch;
    batch.backend = config.useGpu ? "ncnn-vulkan" : "ncnn-cpu";
    if (modelDir.empty() || paramName.empty() || binName.empty()) {
        batch.error = "benchmark model directory/filenames are empty";
        return batch;
    }

    SuperResConfig benchmarkConfig = config;
    benchmarkConfig.DEBUG_SR = false;
    benchmarkConfig.claheClip = 0.0f;
    benchmarkConfig.sharpenAmount = 0.0f;
    auto engine = createSuperResEngine();
    if (!engine) {
        batch.error = "createSuperResEngine returned null";
        return batch;
    }

    const auto initStart = std::chrono::steady_clock::now();
    int32_t initResult = -1;
    try {
        initResult = engine->init(modelDir, paramName, binName, benchmarkConfig);
    } catch (const std::exception& error) {
        batch.error = std::string("benchmark engine initialization threw: ") + error.what();
    } catch (...) {
        batch.error = "benchmark engine initialization threw an unknown exception";
    }
    batch.initMs = std::chrono::duration<double, std::milli>(
        std::chrono::steady_clock::now() - initStart).count();
    if (initResult != 0) {
        if (batch.error.empty()) batch.error = engine->lastError();
        if (batch.error.empty()) batch.error = "benchmark engine initialization failed without details";
        SR_LOGE("MODEL_TEST init failed backend=%s model=%s initMs=%.3f reason=%s",
                batch.backend.c_str(), paramName.c_str(), batch.initMs,
                batch.error.c_str());
        return batch;
    }

    batch.initialized = true;
    batch.error.clear();
    SR_LOGI("MODEL_TEST init ok backend=%s model=%s scale=%d tileSize=%d overlap=%d "
            "initMs=%.3f postProcessing=off",
            batch.backend.c_str(), paramName.c_str(), benchmarkConfig.scale,
            benchmarkConfig.tileSize, benchmarkConfig.overlap, batch.initMs);

    batch.samples.reserve(cases.size());
    for (const SuperResBenchmarkCase& testCase : cases) {
        SuperResBenchmarkSample sample;
        sample.caseId = testCase.caseId;
        sample.variant = testCase.variant;
        sample.backend = batch.backend;
        try {
            cv::Mat input = cv::imread(testCase.inputPath, cv::IMREAD_COLOR);
            cv::Mat reference = cv::imread(testCase.referencePath, cv::IMREAD_COLOR);
            if (input.empty()) {
                sample.error = "could not decode synthetic input: " + testCase.inputPath;
            } else if (reference.empty()) {
                sample.error = "could not decode synthetic reference: " + testCase.referencePath;
            } else if (input.type() != CV_8UC3 || reference.type() != CV_8UC3) {
                sample.error = "benchmark input/reference must decode as CV_8UC3 BGR";
            } else {
                SuperResResult srResult = engine->process(input, benchmarkConfig);
                if (!srResult.ok || srResult.output.empty()) {
                    sample.error = srResult.error.empty()
                        ? "NCNN returned no benchmark output" : srResult.error;
                } else if (srResult.output.type() != CV_8UC3 ||
                           srResult.output.cols != reference.cols ||
                           srResult.output.rows != reference.rows) {
                    sample.error = "model output dimensions do not match synthetic reference " +
                        std::to_string(reference.cols) + "x" + std::to_string(reference.rows) +
                        " actual=" + std::to_string(srResult.output.cols) + "x" +
                        std::to_string(srResult.output.rows);
                } else {
                    cv::Mat bicubic;
                    cv::resize(input, bicubic, reference.size(), 0.0, 0.0,
                               cv::INTER_CUBIC);
                    if (bicubic.empty() || bicubic.size() != reference.size()) {
                        sample.error = "could not build bicubic benchmark baseline";
                    } else if (!cv::imwrite(testCase.modelOutputPath, srResult.output)) {
                        sample.error = "could not save model benchmark output: " +
                                       testCase.modelOutputPath;
                    } else if (!cv::imwrite(testCase.bicubicOutputPath, bicubic)) {
                        sample.error = "could not save bicubic benchmark output: " +
                                       testCase.bicubicOutputPath;
                    } else {
                        sample.outputWidth = srResult.output.cols;
                        sample.outputHeight = srResult.output.rows;
                        sample.tilesProcessed = srResult.tilesProcessed;
                        sample.totalMs = srResult.totalMs;
                        sample.tileMs = srResult.tileMs;
                        sample.msPerTile = srResult.tilesProcessed > 0
                            ? srResult.tileMs / srResult.tilesProcessed : -1.0;
                        sample.backend = srResult.backend.empty()
                            ? batch.backend : srResult.backend;
                        sample.psnrSrDb = benchmarkPsnr(reference, srResult.output);
                        sample.ssimSr = benchmarkSsimLuma(reference, srResult.output);
                        sample.psnrBicubicDb = benchmarkPsnr(reference, bicubic);
                        sample.ssimBicubic = benchmarkSsimLuma(reference, bicubic);
                        sample.deltaPsnrVsBicubicDb =
                            sample.psnrSrDb - sample.psnrBicubicDb;
                        sample.ok = true;
                    }
                }
            }
        } catch (const cv::Exception& error) {
            sample.error = std::string("OpenCV benchmark case failed: ") + error.what();
        } catch (const std::bad_alloc&) {
            sample.error = "out of memory during model benchmark case";
        } catch (const std::exception& error) {
            sample.error = std::string("model benchmark case threw: ") + error.what();
        } catch (...) {
            sample.error = "model benchmark case threw an unknown exception";
        }

        if (sample.ok) {
            SR_LOGI("MODEL_TEST result model=%s backend=%s case=%s variant=%s "
                    "PSNR_SR_dB=%.4f SSIM_SR_luma11=%.6f PSNR_bicubic_dB=%.4f "
                    "SSIM_bicubic_luma11=%.6f beatsBicubic_dB=%.4f "
                    "tileMs=%.3f tiles=%d msPerTile=%.3f",
                    paramName.c_str(), sample.backend.c_str(),
                    sample.caseId.c_str(), sample.variant.c_str(),
                    sample.psnrSrDb, sample.ssimSr, sample.psnrBicubicDb,
                    sample.ssimBicubic, sample.deltaPsnrVsBicubicDb,
                    sample.tileMs, sample.tilesProcessed, sample.msPerTile);
        } else {
            SR_LOGE("MODEL_TEST case failed model=%s backend=%s case=%s variant=%s reason=%s",
                    paramName.c_str(), batch.backend.c_str(),
                    sample.caseId.c_str(), sample.variant.c_str(),
                    sample.error.c_str());
        }
        batch.samples.push_back(std::move(sample));
    }
    engine->shutdown();
    return batch;
}
}  // namespace zoomforge
