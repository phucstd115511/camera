// Host-side unit tests for the align/merge pipeline.
// Pure C++ + OpenCV, no Android. Build the align_merge_test target in CMake.

#include "align_merge.h"

#include <opencv2/imgproc.hpp>

#include <cmath>
#include <cstdio>
#include <iterator>
#include <string>
#include <vector>

#define CHECK(cond, msg) do { \
    if (!(cond)) { std::fprintf(stderr, "FAIL: %s\n", msg); return 1; } \
} while (0)

static int test_empty() {
    const std::vector<cv::Mat> frames;
    const auto result = zoomforge::alignAndMerge(frames, {});
    CHECK(result.fallbackReason == 2, "empty -> fallback 2");
    CHECK(result.framesInput == 0, "empty framesInput");
    return 0;
}

static int test_single() {
    const cv::Mat frame(64, 64, CV_8UC3, cv::Scalar(100, 120, 140));
    const auto result = zoomforge::alignAndMerge({frame}, {});
    CHECK(result.fallbackReason == 1, "single -> fallback 1");
    CHECK(result.framesAligned == 1, "single aligned=1");
    CHECK(!result.merged.empty(), "single merged non-empty");
    CHECK(result.merged.size() == cv::Size(64, 64), "single size preserved");
    return 0;
}

static int test_two_identical() {
    cv::Mat frame(96, 96, CV_8UC3, cv::Scalar(80, 90, 100));
    cv::rectangle(frame, cv::Rect(20, 20, 40, 40), cv::Scalar(255, 255, 255), -1);
    const auto result = zoomforge::alignAndMerge({frame, frame.clone()}, {});
    CHECK(result.framesInput == 2, "two input");
    CHECK(result.framesAligned >= 1, "two aligned>=1");
    CHECK(!result.merged.empty(), "two merged non-empty");
    CHECK(result.merged.size() == cv::Size(96, 96), "two size preserved");
    return 0;
}

static int test_two_shifted() {
    cv::Mat first(128, 128, CV_8UC3, cv::Scalar(50, 60, 70));
    cv::rectangle(first, cv::Rect(30, 30, 40, 40), cv::Scalar(255, 255, 255), -1);
    const cv::Mat transform = (cv::Mat_<double>(2, 3) << 1, 0, 3, 0, 1, 2);
    cv::Mat second;
    cv::warpAffine(first, second, transform, first.size(), cv::INTER_LINEAR,
                   cv::BORDER_REFLECT);
    const auto result = zoomforge::alignAndMerge({first, second}, {});
    CHECK(result.framesInput == 2, "shifted input");
    CHECK(result.framesAligned >= 1, "shifted aligned>=1");
    CHECK(!result.merged.empty(), "shifted merged non-empty");
    return 0;
}

static int test_requested_reference_index() {
    cv::Mat requestedReference(64, 64, CV_8UC3, cv::Scalar(100, 100, 100));
    cv::rectangle(requestedReference, cv::Rect(8, 8, 48, 48),
                  cv::Scalar(255, 255, 255), 2);
    cv::Mat sharperFrame(64, 64, CV_8UC3, cv::Scalar(100, 100, 100));
    for (int y = 0; y < 64; y += 4) {
        for (int x = 0; x < 64; x += 4) {
            const int value = ((x / 4 + y / 4) & 1) == 0 ? 255 : 0;
            cv::rectangle(sharperFrame, cv::Rect(x, y, 4, 4),
                          cv::Scalar(value, value, value), -1);
        }
    }
    cv::Mat requestedGray;
    cv::Mat sharperGray;
    cv::cvtColor(requestedReference, requestedGray, cv::COLOR_BGR2GRAY);
    cv::cvtColor(sharperFrame, sharperGray, cv::COLOR_BGR2GRAY);
    CHECK(zoomforge::computeSharpness(sharperGray) >
              zoomforge::computeSharpness(requestedGray),
          "fixture has a sharper non-requested frame");

    zoomforge::AlignConfig config;
    config.referenceFrameIndex = 1;
    const auto result = zoomforge::alignAndMerge(
        {cv::Mat(), requestedReference, sharperFrame}, config);
    CHECK(result.referenceFrameIndex == 1,
          "caller-selected input index remains reference when invalid frames are skipped");
    CHECK(!result.merged.empty(), "requested-reference merge remains non-empty");
    return 0;
}

static int test_sharpness_positive() {
    cv::Mat image(64, 64, CV_8UC1, cv::Scalar(128));
    cv::rectangle(image, cv::Rect(16, 16, 32, 32), cv::Scalar(255), -1);
    CHECK(zoomforge::computeSharpness(image) > 0.0,
          "sharpness positive for textured image");
    return 0;
}

static int test_planar_yuv420() {
    const int width = 64;
    const int height = 64;
    std::vector<uint8_t> y(static_cast<size_t>(width) * height, 100);
    std::vector<uint8_t> u(static_cast<size_t>(width / 2) * (height / 2), 128);
    std::vector<uint8_t> v(static_cast<size_t>(width / 2) * (height / 2), 128);
    const cv::Mat bgr = zoomforge::yuv420ToBgr(
        y.data(), u.data(), v.data(), width, height,
        width, 1, width / 2, 1, width / 2, 1);
    CHECK(!bgr.empty(), "planar yuv->bgr non-empty");
    CHECK(bgr.size() == cv::Size(width, height), "planar yuv->bgr size");
    CHECK(bgr.type() == CV_8UC3, "planar yuv->bgr type CV_8UC3");
    return 0;
}

static int test_interleaved_yuv420() {
    const int width = 64;
    const int height = 64;
    std::vector<uint8_t> y(static_cast<size_t>(width) * height, 100);
    std::vector<uint8_t> uv(static_cast<size_t>(width) * (height / 2), 128);
    const cv::Mat bgr = zoomforge::yuv420ToBgr(
        y.data(), uv.data(), uv.data() + 1, width, height,
        width, 1, width, 2, width, 2);
    CHECK(!bgr.empty(), "interleaved yuv->bgr non-empty");
    CHECK(bgr.size() == cv::Size(width, height), "interleaved yuv->bgr size");
    CHECK(bgr.type() == CV_8UC3, "interleaved yuv->bgr type CV_8UC3");
    return 0;
}

static double computePsnrBgr(const cv::Mat& a, const cv::Mat& b) {
    const double sqErr = cv::norm(a, b, cv::NORM_L2SQR);
    const double n = static_cast<double>(a.total()) * 3.0;
    const double mse = sqErr / n;
    if (mse <= 0.0) return 99.0;
    return 10.0 * std::log10((255.0 * 255.0) / mse);
}

static cv::Mat buildTexturedScene(int width, int height) {
    cv::Mat scene(height, width, CV_8UC3);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const double gx = std::sin(x * 0.22) * 45.0 + std::cos(y * 0.17) * 45.0;
            const double diag = std::sin((x + y) * 0.15) * 30.0;
            const uint8_t b = cv::saturate_cast<uint8_t>(110.0 + gx + diag * 0.5);
            const uint8_t g = cv::saturate_cast<uint8_t>(120.0 + gx * 0.7 - diag);
            const uint8_t r = cv::saturate_cast<uint8_t>(125.0 - gx * 0.5 + diag);
            scene.at<cv::Vec3b>(y, x) = cv::Vec3b(b, g, r);
        }
    }
    cv::rectangle(scene, cv::Rect(width / 5, height / 5, width / 4, height / 4),
                  cv::Scalar(220, 180, 70), 2);
    cv::circle(scene, cv::Point(width * 2 / 3, height * 2 / 3), width / 7,
               cv::Scalar(60, 210, 230), 2);
    return scene;
}

static int test_synthetic_subpixel_noise_psnr_gain() {
    const cv::Mat clean = buildTexturedScene(160, 160);
    const double shifts[5][2] = {
        {0.0, 0.0},
        {0.35, -0.25},
        {-0.30, 0.40},
        {0.20, 0.30},
        {-0.40, -0.20},
    };
    cv::RNG rng(20261212ULL);
    std::vector<cv::Mat> frames;
    frames.reserve(5);
    for (int i = 0; i < 5; ++i) {
        const cv::Mat warp = (cv::Mat_<double>(2, 3) <<
            1.0, 0.0, shifts[i][0],
            0.0, 1.0, shifts[i][1]);
        cv::Mat shifted;
        cv::warpAffine(clean, shifted, warp, clean.size(),
                       cv::INTER_LINEAR, cv::BORDER_REFLECT);
        cv::Mat noisy16;
        shifted.convertTo(noisy16, CV_16SC3);
        cv::Mat noise(clean.size(), CV_16SC3);
        rng.fill(noise, cv::RNG::NORMAL, cv::Scalar::all(0), cv::Scalar::all(10.0));
        noisy16 += noise;
        cv::Mat noisy8;
        noisy16.convertTo(noisy8, CV_8UC3);
        frames.push_back(noisy8);
    }

    zoomforge::AlignConfig cfg;
    cfg.referenceFrameIndex = 0;
    const auto result = zoomforge::alignAndMerge(frames, cfg);
    CHECK(result.fallbackReason == 0, "synthetic burst merged (fallbackReason==0)");
    CHECK(result.framesAligned >= 3, "synthetic burst aligned >= 3 frames");
    CHECK(!result.merged.empty(), "synthetic burst output non-empty");

    const cv::Rect roi(16, 16, 128, 128);
    const double psnrSingle = computePsnrBgr(clean(roi), frames[0](roi));
    const double psnrMerged = computePsnrBgr(clean(roi), result.merged(roi));
    const double deltaDb = psnrMerged - psnrSingle;
    std::printf("  [SYNTHETIC] PSNR_single=%.3f dB PSNR_merged=%.3f dB delta=%+.3f dB\n",
                psnrSingle, psnrMerged, deltaDb);
    CHECK(psnrMerged > psnrSingle + 1.0,
          "synthetic merged PSNR exceeds single noisy frame by > 1.0 dB");
    return 0;
}

static int test_moving_object_no_ghost() {
    cv::Mat background = buildTexturedScene(160, 160);
    cv::Mat f0 = background.clone();
    cv::Mat f1 = background.clone();
    cv::Mat f2 = background.clone();
    // Moving bright square at different positions per frame.
    cv::rectangle(f0, cv::Rect(20, 20, 28, 28), cv::Scalar(245, 245, 245), -1);
    cv::rectangle(f1, cv::Rect(96, 96, 28, 28), cv::Scalar(245, 245, 245), -1);
    cv::rectangle(f2, cv::Rect(108, 40, 28, 28), cv::Scalar(245, 245, 245), -1);

    zoomforge::AlignConfig cfg;
    cfg.referenceFrameIndex = 0;
    const auto result = zoomforge::alignAndMerge({f0, f1, f2}, cfg);
    CHECK(result.fallbackReason == 0, "moving object static scene merged");
    CHECK(result.framesAligned >= 2, "moving object aligned >= 2 frames");

    const cv::Rect refObjCore(24, 24, 20, 20);
    const cv::Rect f1ObjCore(100, 100, 20, 20);
    const double refObjDiff = cv::mean(cv::abs(result.merged(refObjCore) - f0(refObjCore)))[0];
    const double ghostDiff = cv::mean(cv::abs(result.merged(f1ObjCore) - f0(f1ObjCore)))[0];
    std::printf("  [SYNTHETIC] refObjDiff=%.2f ghostDiffAtMovedPos=%.2f\n",
                refObjDiff, ghostDiff);
    CHECK(refObjDiff < 15.0, "reference object preserved without fade");
    CHECK(ghostDiff < 15.0, "moved object position does not ghost onto reference background");
    return 0;
}

static int test_large_shift_and_insufficient_features_error() {
    // (1) Unrecoverable/too-large shift
    cv::Mat base = buildTexturedScene(128, 128);
    cv::Mat shifted(128, 128, CV_8UC3, cv::Scalar(20, 20, 20));
    base(cv::Rect(0, 0, 56, 56)).copyTo(shifted(cv::Rect(72, 72, 56, 56)));
    zoomforge::AlignConfig cfg;
    cfg.referenceFrameIndex = 0;
    const auto largeShiftRes = zoomforge::alignAndMerge({base, shifted}, cfg);
    CHECK(largeShiftRes.fallbackReason == 1, "large shift falls back to reference frame");
    CHECK(!largeShiftRes.error.empty(), "large shift returns non-empty error");
    CHECK(largeShiftRes.error.find("ALIGN_") != std::string::npos,
          "large shift returns ALIGN_* error code");

    // (2) Featureless flat frames
    cv::Mat flat0(64, 64, CV_8UC3, cv::Scalar(120, 120, 120));
    cv::Mat flat1(64, 64, CV_8UC3, cv::Scalar(121, 121, 121));
    const auto flatRes = zoomforge::alignAndMerge({flat0, flat1}, cfg);
    CHECK(flatRes.fallbackReason == 1, "featureless burst falls back to reference frame");
    CHECK(flatRes.error.find("ALIGN_INSUFFICIENT_FEATURES") != std::string::npos,
          "featureless burst returns ALIGN_INSUFFICIENT_FEATURES");
    return 0;
}

static int test_frame_size_mismatch_error() {
    cv::Mat f0(64, 64, CV_8UC3, cv::Scalar(80, 90, 100));
    cv::Mat f1(32, 32, CV_8UC3, cv::Scalar(80, 90, 100));
    const auto result = zoomforge::alignAndMerge({f0, f1}, {});
    CHECK(result.fallbackReason == 2, "frame size mismatch returns fallbackReason==2");
    CHECK(result.merged.empty(), "frame size mismatch produces empty merged Mat");
    CHECK(result.error.find("FRAME_SIZE_MISMATCH") != std::string::npos,
          "frame size mismatch returns FRAME_SIZE_MISMATCH error code");
    return 0;
}

int main() {
    int failures = 0;
    const struct TestCase { const char* name; int (*run)(); } tests[] = {
        {"empty", test_empty},
        {"single", test_single},
        {"two_identical", test_two_identical},
        {"two_shifted", test_two_shifted},
        {"requested_reference_index", test_requested_reference_index},
        {"sharpness_positive", test_sharpness_positive},
        {"planar_yuv420", test_planar_yuv420},
        {"interleaved_yuv420", test_interleaved_yuv420},
        {"synthetic_subpixel_noise_psnr_gain", test_synthetic_subpixel_noise_psnr_gain},
        {"moving_object_no_ghost", test_moving_object_no_ghost},
        {"large_shift_and_insufficient_features_error", test_large_shift_and_insufficient_features_error},
        {"frame_size_mismatch_error", test_frame_size_mismatch_error},
    };
    for (const TestCase& test : tests) {
        if (test.run() == 0) {
            std::printf("PASS  %s\n", test.name);
        } else {
            std::printf("FAIL  %s\n", test.name);
            ++failures;
        }
    }
    std::printf("\n%zu/%zu tests passed\n",
                std::size(tests) - static_cast<size_t>(failures), std::size(tests));
    return failures == 0 ? 0 : 1;
}
