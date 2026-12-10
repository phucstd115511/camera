// ZoomForge Cam — NCNN-based super-resolution engine (Phase 3).
//
// Build requirements:
//   * NCNN Android SDK (https://github.com/Tencent/ncnn) linked via CMake.
//   * Vulkan SDK / ANativeWindow GPU path optional; CPU fallback always works.
//
// This TU is #ifdef-guarded so the host build (no NCNN) still compiles —
// the factory returns nullptr and callers degrade gracefully.

#include "ai_super_res.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#ifndef ZOOMFORGE_MAX_TILE_SIZE
#define ZOOMFORGE_MAX_TILE_SIZE 512
#endif

#if defined(ZOOMFORGE_HAVE_NCNN)
#include <ncnn/net.h>
#include <ncnn/mat.h>
#include <ncnn/option.h>
#endif

namespace {

using Clock = std::chrono::steady_clock;

double nowMs() {
    static const auto t0 = Clock::now();
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now() - t0).count();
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

// Light CLAHE on the L channel of a BGR image.
cv::Mat applyClahe(const cv::Mat& bgr, float clip, int grid) {
    if (bgr.empty()) return bgr;
    cv::Mat lab;
    cv::cvtColor(bgr, lab, cv::COLOR_BGR2Lab);
    std::vector<cv::Mat> channels;
    cv::split(lab, channels);
    cv::Ptr<cv::CLAHE> clahe = cv::createCLAHE();
    clahe->setClipLimit(clip);
    clahe->setTilesGridSize(cv::Size(grid, grid));
    clahe->apply(channels[0], channels[0]);
    cv::merge(channels, lab);
    cv::Mat out;
    cv::cvtColor(lab, out, cv::COLOR_Lab2BGR);
    return out;
}

// Unsharp mask: out = img + amount * (img - blurred).
cv::Mat applyUnsharp(const cv::Mat& bgr, float amount) {
    if (bgr.empty() || amount <= 0.0f) return bgr;
    cv::Mat blur;
    cv::GaussianBlur(bgr, blur, cv::Size(0, 0), 1.0);
    cv::Mat out;
    bgr.convertTo(out, CV_32FC3);
    cv::Mat blur32;
    blur.convertTo(blur32, CV_32FC3);
    out = out + amount * (out - blur32);
    out.convertTo(out, CV_8UC3);
    return out;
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
        if (paramName.empty() || binName.empty()) {
            error_ = "empty model file names";
            return -1;
        }
        net_.clear();

        ncnn::Option opt;
        opt.num_threads = cfg.numThreads;
        opt.use_vulkan_compute = cfg.useGpu;
        opt.use_fp16_arithmetic = true;
        opt.use_fp16_storage = true;
        opt.use_packing_layout = true;
        opt.use_spirv_compile = true;
        opt.linux_multithread = true;
        net_.set_option(opt);

        // NCNN expects the model directory plus param/bin filenames. The
        // Kotlin camera engine copies the bundled assets into app cache and
        // passes this directory and the matching filenames through JNI.
        const std::string paramPath = modelDir + "/" + paramName;
        const std::string binPath = modelDir + "/" + binName;
        if (net_.load(paramPath.c_str(), binPath.c_str()) != 0) {
            error_ = "NCNN load failed: " + paramPath;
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

        cfg_ = cfg;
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
        if (cfg.scale <= 0 || cfg.scale > 8 ||
            cfg.tileSize <= 0 || cfg.tileSize > ZOOMFORGE_MAX_TILE_SIZE ||
            cfg.overlap < 0 || cfg.overlap >= cfg.tileSize || cfg.numThreads <= 0 ||
            (cfg.claheClip > 0.0f && cfg.claheGrid <= 0)) {
            res.error = "invalid super-resolution scale/tile/post-processing config";
            return res;
        }

        const double t0 = nowMs();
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
        cv::Mat accum;
        cv::Mat weight;

        int tilesProcessed = 0;
        const int stride = std::max(1, tile - overlap);
        for (int y = 0; y < inputBgr.rows; y += stride) {
            for (int x = 0; x < inputBgr.cols; x += stride) {
                const int x2 = std::min(x + tile, inputBgr.cols);
                const int y2 = std::min(y + tile, inputBgr.rows);
                const int tw = x2 - x;
                const int th = y2 - y;
                if (tw <= 0 || th <= 0) continue;

                cv::Mat tileIn = inputBgr(cv::Rect(x, y, tw, th));
                cv::Mat tileOut = runTile(tileIn);
                if (tileOut.empty()) {
                    res.error = "tile inference failed";
                    return res;
                }

                const int tow = tileOut.cols;
                const int toh = tileOut.rows;
                if (scale == 0) {
                    // Derive the actual model output factor and require it to
                    // match the selected model's configured scale.
                    scale = tow / tw;
                    if (scale < 1 || scale > 8 || tow != tw * scale || toh != th * scale) {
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
                                           inputBgr.cols * scale, CV_32FC3);
                    weight = cv::Mat::zeros(inputBgr.rows * scale,
                                            inputBgr.cols * scale, CV_32FC1);
                } else if (tow != tw * scale || toh != th * scale) {
                    res.error = "model output scale changed between tiles";
                    return res;
                }
                const int ox = x * scale;
                const int oy = y * scale;
                // Clamp: the last tile may overshoot if the model pads.
                if (ox + tow > accum.cols || oy + toh > accum.rows) {
                    continue;
                }

                // Feather weights for this tile's overlap region.
                // Only edges that actually abut a neighbouring tile are
                // feathered: feathering the canvas border would drive the
                // accumulated weight to 0 there and blow up the divide.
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

                cv::Mat weightChannels[] = {wmask, wmask, wmask};
                cv::Mat wmask3;
                cv::merge(weightChannels, 3, wmask3);

                cv::Mat f32;
                tileOut.convertTo(f32, CV_32FC3);
                cv::Mat roi = accum(cv::Rect(ox, oy, tow, toh));
                cv::Mat wroi = weight(cv::Rect(ox, oy, tow, toh));
                roi += f32.mul(wmask3);
                wroi += wmask;
                ++tilesProcessed;
            }
        }
        res.tileMs = nowMs() - t1;

        if (scale == 0 || tilesProcessed == 0 || accum.empty()) {
            res.error = "no tile produced output";
            return res;
        }

        // Normalise by accumulated weight. Pixels no tile covered would
        // otherwise divide to black; clamp the divisor instead.
        cv::Mat safeWeight;
        cv::max(weight, 1e-6f, safeWeight);
        cv::Mat weightChannels[] = {safeWeight, safeWeight, safeWeight};
        cv::Mat safeWeight3;
        cv::merge(weightChannels, 3, safeWeight3);
        cv::divide(accum, safeWeight3, accum);
        accum.convertTo(accum, CV_8UC3);

        // --- Post-processing ------------------------------------------------
        const double t2 = nowMs();
        cv::Mat post = accum;
        if (cfg.claheClip > 0.0f) {
            post = applyClahe(post, cfg.claheClip, cfg.claheGrid);
        }
        if (cfg.sharpenAmount > 0.0f) {
            post = applyUnsharp(post, cfg.sharpenAmount);
        }
        res.postMs = nowMs() - t2;

        res.output = post;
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
    cv::Mat runTile(const cv::Mat& tileIn) {
        const int w = tileIn.cols;
        const int h = tileIn.rows;
        if (tileIn.type() != CV_8UC3 || w <= 0 || h <= 0) return cv::Mat();

        // BGR uint8 -> RGB float, 0..255, planar inside ncnn.
        ncnn::Mat in = ncnn::Mat::from_pixels(
            tileIn.data, ncnn::Mat::PIXEL_BGR2RGB, w, h);
        if (in.empty()) return cv::Mat();
        in *= 1.0f / 255.0f;  // normalise to [0, 1]

        ncnn::Extractor ex = net_.create_extractor();
        ex.input(inputName_.c_str(), in);
        ncnn::Mat out;
        if (ex.extract(outputName_.c_str(), out) != 0 || out.empty()) {
            error_ = "extract failed for layer " + outputName_;
            return cv::Mat();
        }
        // Models disagree on output range: some emit [0,1], some [0,255].
        // Peek at the maximum magnitude and scale up only when clearly 0..1.
        float peak = 0.0f;
        for (int q = 0; q < out.c; ++q) {
            const float* p = out.channel(q);
            for (int i = 0; i < out.w * out.h; ++i) {
                const float a = std::fabs(p[i]);
                if (a > peak) peak = a;
            }
        }
        if (peak <= 2.0f) out *= 255.0f;

        // to_pixels() clamps to 0..255 and handles planar->packed plus the
        // RGB->BGR swap in one call.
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