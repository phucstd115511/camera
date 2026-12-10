// Dependency-free validation helpers for the bundled super-resolution model.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>

namespace zoomforge {

inline bool superResOutputScaleMatches(int inputWidth, int inputHeight,
                                       int outputWidth, int outputHeight,
                                       int expectedScale) {
    if (inputWidth <= 0 || inputHeight <= 0 || outputWidth <= 0 ||
        outputHeight <= 0 || expectedScale <= 0) {
        return false;
    }
    const std::int64_t expectedWidth =
        static_cast<std::int64_t>(inputWidth) * expectedScale;
    const std::int64_t expectedHeight =
        static_cast<std::int64_t>(inputHeight) * expectedScale;
    return expectedWidth == outputWidth && expectedHeight == outputHeight;
}

inline bool superResOutputPixelsWithinLimit(int inputWidth, int inputHeight,
                                            int scale,
                                            std::uint64_t maxOutputPixels) {
    if (inputWidth <= 0 || inputHeight <= 0 || scale <= 0 ||
        maxOutputPixels == 0) {
        return false;
    }

    const std::uint64_t maxDimension =
        static_cast<std::uint64_t>(std::numeric_limits<int>::max());
    const std::uint64_t width = static_cast<std::uint64_t>(inputWidth);
    const std::uint64_t height = static_cast<std::uint64_t>(inputHeight);
    const std::uint64_t factor = static_cast<std::uint64_t>(scale);
    if (width > maxDimension / factor || height > maxDimension / factor) {
        return false;
    }

    const std::uint64_t outputWidth = width * factor;
    const std::uint64_t outputHeight = height * factor;
    if (outputHeight != 0 && outputWidth > maxOutputPixels / outputHeight) {
        return false;
    }
    return outputWidth * outputHeight <= maxOutputPixels;
}

struct SuperResRoi {
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
};

// Choose a centered, aspect-preserving input crop when processing the full
// ImageCapture frame at the configured scale would exceed the output budget.
// This never downsamples the SR input; it only bounds the region sent to the
// model so full-resolution x4 output cannot allocate an enormous canvas.
inline bool superResCenteredRoiWithinOutputLimit(
    int inputWidth, int inputHeight, int scale,
    std::uint64_t maxOutputPixels, SuperResRoi& roi) {
    roi = SuperResRoi{};
    if (inputWidth <= 0 || inputHeight <= 0 || scale <= 0 ||
        maxOutputPixels == 0) {
        return false;
    }
    if (superResOutputPixelsWithinLimit(
            inputWidth, inputHeight, scale, maxOutputPixels)) {
        roi.width = inputWidth;
        roi.height = inputHeight;
        return true;
    }

    const std::uint64_t scaleFactor = static_cast<std::uint64_t>(scale);
    if (scaleFactor > std::numeric_limits<std::uint64_t>::max() / scaleFactor) {
        return false;
    }
    const std::uint64_t maxDimension =
        static_cast<std::uint64_t>(std::numeric_limits<int>::max());
    const std::uint64_t maxRoiWidth = maxDimension / scaleFactor;
    const std::uint64_t maxRoiHeight = maxDimension / scaleFactor;
    const std::uint64_t pixelBudget =
        maxOutputPixels / (scaleFactor * scaleFactor);
    const std::uint64_t dimensionBudget = maxRoiWidth * maxRoiHeight;
    const std::uint64_t sourcePixelLimit =
        std::min(pixelBudget, dimensionBudget);
    if (sourcePixelLimit == 0 || maxRoiWidth == 0 || maxRoiHeight == 0) return false;

    const int boundedInputWidth = static_cast<int>(std::min(
        static_cast<std::uint64_t>(inputWidth), maxRoiWidth));
    const int boundedInputHeight = static_cast<int>(std::min(
        static_cast<std::uint64_t>(inputHeight), maxRoiHeight));
    const double aspect = static_cast<double>(inputWidth) / inputHeight;
    const double idealHeight = std::sqrt(
        static_cast<double>(sourcePixelLimit) / aspect);
    const double idealWidth = idealHeight * aspect;
    const double boundedIdealWidth = std::min(
        static_cast<double>(boundedInputWidth), std::floor(idealWidth));
    int roiWidth = std::max(1, static_cast<int>(boundedIdealWidth));
    const std::uint64_t heightForBudget =
        sourcePixelLimit / static_cast<std::uint64_t>(roiWidth);
    int roiHeight = static_cast<int>(std::min(
        static_cast<std::uint64_t>(boundedInputHeight), heightForBudget));
    roiHeight = std::max(1, roiHeight);

    while (static_cast<std::uint64_t>(roiWidth) *
               static_cast<std::uint64_t>(roiHeight) > sourcePixelLimit) {
        if (roiWidth >= roiHeight && roiWidth > 1) --roiWidth;
        else if (roiHeight > 1) --roiHeight;
        else return false;
    }
    roi.x = (inputWidth - roiWidth) / 2;
    roi.y = (inputHeight - roiHeight) / 2;
    roi.width = roiWidth;
    roi.height = roiHeight;
    return true;
}

}  // namespace zoomforge
