// Host-side unit tests for the align/merge pipeline.
// Pure C++ + OpenCV, no Android. Build the align_merge_test target in CMake.

#include "align_merge.h"

#include <opencv2/imgproc.hpp>

#include <cstdio>
#include <iterator>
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
