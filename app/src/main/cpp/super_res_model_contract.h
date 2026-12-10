// Dependency-free validation helpers for the bundled super-resolution model.
#pragma once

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

}  // namespace zoomforge
