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

    std::puts("PASS: super-resolution model scale and output-pixel contract");
    return 0;
}
