// ZoomForge Cam — multi-frame burst alignment + weighted merge (Phase 2).
//
// Algorithm:
//   1. Convert each YUV_420_888 frame to BGR.
//   2. Compute sharpness (Laplacian variance) per frame; pick sharpest as ref.
//   3. Estimate a 2D Euclidean transform from each frame to the reference using
//      Enhanced Correlation Coefficient (cv::findTransformECC).
//   4. Reject implausible alignments and ignore frames too blurry to help.
//   5. Merge valid pixels using sharpness/ECC weights, normalised per pixel.
//   6. Fall back to the sharpest frame if fewer than two frames align.
//
// All functions are pure C++ (no JNI or Android dependencies), so they can be
// unit-tested on the host when OpenCV is installed.

#pragma once

#include <cstdint>
#include <opencv2/core.hpp>
#include <string>
#include <vector>

namespace zoomforge {

struct AlignConfig {
    int referenceFrameIndex = -1;    // input index selected by the Y-plane burst scorer; -1 = native sharpness selection
    int maxIterations = 60;
    double terminationEpsilon = 1e-7;
    double minSharpnessRatio = 0.20;   // reject frames < 20% as sharp as best
    double maxTranslationFrac = 0.30;  // reject if |t| > 30% of image diagonal
    double minDet = 0.5;               // reject if determinant is outside [0.5, 2.0]
    double maxDet = 2.0;
};

struct AlignResult {
    bool ok = false;
    cv::Mat transform;          // 2x3 CV_64F, Euclidean
    double eccScore = 0.0;      // final correlation (higher = better)
    double sharpness = 0.0;     // Laplacian variance
    std::string error;
};

struct StageTimings {
    double yuvToBgrMs = 0.0;
    double sharpnessMs = 0.0;
    double alignMs = 0.0;
    double mergeMs = 0.0;
    double totalMs = 0.0;
};

struct MergeResult {
    cv::Mat merged;             // CV_8UC3 BGR, aligned to reference space
    int framesInput = 0;
    int framesAligned = 0;
    int referenceFrameIndex = -1; // index in the supplied BGR vector
    int fallbackReason = 0;     // 0 = merged, 1 = single best, 2 = empty
    StageTimings timings;
    std::string error;
};

// Compute sharpness = Laplacian variance (higher = sharper).
double computeSharpness(const cv::Mat& gray);

// Estimate Euclidean transform from src -> ref using ECC.
// src/ref: CV_8UC1 grayscale, same size.
AlignResult estimateTransform(const cv::Mat& src, const cv::Mat& ref,
                              const AlignConfig& cfg);

// Warp src into ref's coordinate space using the estimated transform.
// Output size = refSize. Border filled with BORDER_REFLECT to avoid black bars
// (valid-region mask is computed separately for the merge).
cv::Mat warpToRef(const cv::Mat& src, const cv::Mat& T, const cv::Size& refSize);

// Compute a per-pixel valid mask: 255 where the source maps into the output,
// 0 in the border region that the warp cannot fill.
cv::Mat computeValidMask(const cv::Size& srcSize, const cv::Mat& T,
                         const cv::Size& refSize);

// Convert a YUV_420_888 frame to BGR (CV_8UC3). Supports planar and
// interleaved chroma planes by honoring each plane's row and pixel strides.
cv::Mat yuv420ToBgr(const uint8_t* y, const uint8_t* u, const uint8_t* v,
                    int width, int height,
                    int yStride, int yPixelStride,
                    int uStride, int uPixelStride,
                    int vStride, int vPixelStride);

// Main entry: align a burst of BGR frames and produce a merged image.
MergeResult alignAndMerge(const std::vector<cv::Mat>& framesBgr,
                          const AlignConfig& cfg);

}  // namespace zoomforge
