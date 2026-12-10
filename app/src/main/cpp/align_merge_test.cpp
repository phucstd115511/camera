// Host-side unit tests for the align/merge pipeline.
// Pure C++ + OpenCV, no Android. Build with:
//   g++ -std=c++17 -I<opencv>/include align_merge_test.cpp -o am_test \
//       -lopencv_core -lopencv_imgproc -lopencv_calib3d -lopencv_imgcodecs -lopencv_photo -lpthread
//
// These tests run on the host to prove the algorithm before wiring into JNI.

#include "align_merge.h"

#include <cassert>
#include <cstdio>
#include <cmath>
#include <vector>

#define CHECK(cond, msg) do { \
    if (!(cond)) { std::fprintf(stderr, "FAIL: %s\n", msg); return 1; } \
} while (0)

static int test_empty() {
    std::vector<cv::Mat> f;
    auto r = zoomforge::alignAndMerge(f, {});
    CHECK(r.fallbackReason == 2, "empty -> fallback 2");
    CHECK(r.framesInput == 0, "empty framesInput");
    return 0;
}

static int test_single() {
    cv::Mat f(64, 64, CV_8UC3, cv::Scalar(100, 120, 140));
    std::vector<cv::Mat> v = {f};
    auto r = zoomforge::alignAndMerge(v, {});
    CHECK(r.fallbackReason == 1, "single -> fallback 1");
    CHECK(r.framesAligned == 1, "single aligned=1");
    CHECK(!r.merged.empty(), "single merged non-empty");
    CHECK(r.merged.size() == cv::Size(64, 64), "single size preserved");
    return 0;
}

static int test_two_identical() {
    cv::Mat f(96, 96, CV_8UC3, cv::Scalar(80, 90, 100));
    // Draw a bright rectangle so sharpness is nonzero.
    cv::rectangle(f, cv::Rect(20, 20, 40, 40), cv::Scalar(255, 255, 255), -1);
    std::vector<cv::Mat> v = {f, f.clone()};
    auto r = zoomforge::alignAndMerge(v, {});
    CHECK(r.framesInput == 2, "two input");
    CHECK(r.framesAligned >= 1, "two aligned>=1");
    CHECK(!r.merged.empty(), "two merged non-empty");
    CHECK(r.merged.size() == cv::Size(96, 96), "two size preserved");
    return 0;
}

static int test_two_shifted() {
    cv::Mat a(128, 128, CV_8UC3, cv::Scalar(50, 60, 70));
    cv::rectangle(a, cv::Rect(30, 30, 40, 40), cv::Scalar(255, 255, 255), -1);
    // Shift b by (3, 2) pixels using warpAffine.
    cv::Mat T = (cv::Mat_<double>(2, 3) << 1, 0, 3, 0, 1, 2);
    cv::Mat b;
    cv::warpAffine(a, b, T, a.size(), cv::INTER_LINEAR, cv::BORDER_REFLECT);
    std::vector<cv::Mat> v = {a, b};
    auto r = zoomforge::alignAndMerge(v, {});
    CHECK(r.framesInput == 2, "shifted input");
    CHECK(r.framesAligned >= 1, "shifted aligned>=1");
    CHECK(!r.merged.empty(), "shifted merged non-empty");
    return 0;
}

static int test_sharpness_positive() {
    cv::Mat img(64, 64, CV_8UC1, cv::Scalar(128));
    cv::rectangle(img, cv::Rect(16, 16, 32, 32), cv::Scalar(255), -1);
    const double s = zoomforge::computeSharpness(img);
    CHECK(s > 0.0, "sharpness positive for textured image");
    return 0;
}

static int test_yuv420ToBgr() {
    const int w = 64, h = 64;
    std::vector<uint8_t> y(w * h, 100);
    std::vector<uint8_t> uv((w / 2) * h, 150);
    cv::Mat bgr = zoomforge::yuv420ToBgr(y.data(), uv.data(), uv.data(),
                                         w, h, w, w);
    CHECK(!bgr.empty(), "yuv->bgr non-empty");
    CHECK(bgr.size() == cv::Size(w, h), "yuv->bgr size");
    CHECK(bgr.type() == CV_8UC3, "yuv->bgr type CV_8UC3");
    return 0;
}

int main() {
    int failures = 0;
    struct { const char* name; int (*fn)(); } tests[] = {
        {"empty", test_empty},
        {"single", test_single},
        {"two_identical", test_two_identical},
        {"two_shifted", test_two_shifted},
        {"sharpness_positive", test_sharpness_positive},
        {"yuv420ToBgr", test_yuv420ToBgr},
    };
    for (const auto& t : tests) {
        const int rc = t.fn();
        if (rc == 0) {
            std::printf("PASS  %s\n", t.name);
        } else {
            std::printf("FAIL  %s\n", t.name);
            ++failures;
        }
    }
    std::printf("\n%d/%zu tests passed\n", static_cast<int>(tests.size()) - failures, tests.size());
    return failures == 0 ? 0 : 1;
}