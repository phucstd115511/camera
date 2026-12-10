// Host-side tests for the dependency-free SR scale and output-memory guards.
#include "super_res_model_contract.h"

#include <cstdio>
#include <limits>

#define CHECK(condition, message) do { \
    if (!(condition)) { std::fprintf(stderr, "FAIL: %s\n", message); return 1; } \
} while (0)

int main() {
    CHECK(zoomforge::superResOutputScaleMatches(256, 192, 1024, 768, 4),
          "exact x4 output accepted");
    CHECK(!zoomforge::superResOutputScaleMatches(256, 192, 512, 384, 4),
          "x2 output rejected for x4 config");
    CHECK(!zoomforge::superResOutputScaleMatches(256, 192, 1000, 768, 4),
          "non-integer/aspect-mismatched output rejected");
    CHECK(!zoomforge::superResOutputScaleMatches(256, 192, 1024, 1024, 4),
          "wrong output height rejected");
    CHECK(!zoomforge::superResOutputScaleMatches(0, 192, 0, 768, 4),
          "zero dimensions rejected");
    CHECK(!zoomforge::superResOutputScaleMatches(256, 192, 1024, 768, 0),
          "zero scale rejected");

    constexpr std::uint64_t kFullHdX4Pixels = 7'680ULL * 4'320ULL;
    CHECK(zoomforge::superResOutputPixelsWithinLimit(
              1920, 1080, 4, 36'000'000ULL),
          "1080p x4 output remains within configured cap");
    CHECK(!zoomforge::superResOutputPixelsWithinLimit(
              2560, 1440, 4, 36'000'000ULL),
          "oversized 1440p x4 output is rejected");
    CHECK(!zoomforge::superResOutputPixelsWithinLimit(
              1920, 1080, 4, kFullHdX4Pixels - 1),
          "output one pixel over limit is rejected");
    CHECK(!zoomforge::superResOutputPixelsWithinLimit(
              0, 1080, 4, 36'000'000ULL),
          "invalid input dimensions are rejected by memory guard");
    CHECK(!zoomforge::superResOutputPixelsWithinLimit(
              std::numeric_limits<int>::max(), 1080, 4,
              std::numeric_limits<std::uint64_t>::max()),
          "scaled dimensions beyond OpenCV int range are rejected");
    CHECK(!zoomforge::superResOutputPixelsWithinLimit(
              1920, 1080, 4, 0),
          "zero pixel budget is rejected");

    zoomforge::SuperResRoi fullRoi;
    CHECK(zoomforge::superResCenteredRoiWithinOutputLimit(
              640, 480, 4, 6'000'000ULL, fullRoi),
          "small capture fits without cropping");
    CHECK(fullRoi.x == 0 && fullRoi.y == 0 &&
              fullRoi.width == 640 && fullRoi.height == 480,
          "small capture keeps the full ImageCapture frame");

    zoomforge::SuperResRoi boundedRoi;
    constexpr std::uint64_t kCaptureOutputBudget = 6'000'000ULL;
    CHECK(zoomforge::superResCenteredRoiWithinOutputLimit(
              3072, 4096, 4, kCaptureOutputBudget, boundedRoi),
          "large full-resolution capture yields a bounded center ROI");
    CHECK(boundedRoi.x > 0 && boundedRoi.y > 0 &&
              boundedRoi.width < 3072 && boundedRoi.height < 4096,
          "oversized capture is cropped, never downscaled");
    CHECK(boundedRoi.x == (3072 - boundedRoi.width) / 2 &&
              boundedRoi.y == (4096 - boundedRoi.height) / 2,
          "ROI is centered");
    CHECK(boundedRoi.width == 530 && boundedRoi.height == 707,
          "3072x4096 x4 capture uses the expected approximately 530x707 crop");
    CHECK(zoomforge::superResOutputPixelsWithinLimit(
              boundedRoi.width, boundedRoi.height, 4, kCaptureOutputBudget),
          "cropped full-resolution ROI stays inside the x4 output budget");
    CHECK(static_cast<std::uint64_t>(boundedRoi.width) * boundedRoi.height * 16ULL <=
              kCaptureOutputBudget,
          "ROI pixel budget is mathematically bounded");

    zoomforge::SuperResRoi invalidRoi;
    CHECK(!zoomforge::superResCenteredRoiWithinOutputLimit(
              3072, 4096, 4, 0, invalidRoi),
          "zero ROI output budget is rejected");
    CHECK(invalidRoi.width == 0 && invalidRoi.height == 0,
          "invalid ROI request returns an empty rectangle");

    zoomforge::SuperResRoi extremeRoi;
    constexpr int kMaxInt = std::numeric_limits<int>::max();
    CHECK(zoomforge::superResCenteredRoiWithinOutputLimit(
              kMaxInt, kMaxInt, 4, kCaptureOutputBudget, extremeRoi),
          "large integer input dimensions still produce a bounded ROI");
    CHECK(extremeRoi.x >= 0 && extremeRoi.y >= 0 &&
              extremeRoi.x <= kMaxInt - extremeRoi.width &&
              extremeRoi.y <= kMaxInt - extremeRoi.height,
          "extreme ROI bounds remain inside signed integer limits");
    CHECK(zoomforge::superResOutputPixelsWithinLimit(
              extremeRoi.width, extremeRoi.height, 4, kCaptureOutputBudget),
          "extreme ROI remains inside the scaled output-pixel budget");

    std::puts("PASS: super-resolution model scale, output-pixel, and capture-ROI contract");
    return 0;
}
