// ZoomForge Cam — multi-frame burst alignment + weighted merge (Phase 2).
//
// See align_merge.h for the algorithm description. This translation unit has
// no JNI or Android dependencies and can be tested on the host with OpenCV.

#include "align_merge.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/video/tracking.hpp>   // findTransformECC, MOTION_EUCLIDEAN

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iterator>
#include <string>
#include <utility>
#include <vector>

namespace {

using Clock = std::chrono::steady_clock;

double nowMs() {
    return std::chrono::duration<double, std::milli>(Clock::now().time_since_epoch()).count();
}

// --- YUV -> BGR ------------------------------------------------------------
cv::Mat yuv420ToBgr(const uint8_t* y, const uint8_t* u, const uint8_t* v,
                    int width, int height,
                    int yStride, int yPixelStride,
                    int uStride, int uPixelStride,
                    int vStride, int vPixelStride) {
    if (!y || !u || !v || width <= 0 || height <= 0 ||
        (width & 1) != 0 || (height & 1) != 0 ||
        yStride <= 0 || yPixelStride <= 0 ||
        uStride <= 0 || uPixelStride <= 0 ||
        vStride <= 0 || vPixelStride <= 0) {
        return cv::Mat();
    }

    const int chromaWidth = width / 2;
    const int chromaHeight = height / 2;
    const int yRowBytes = (width - 1) * yPixelStride + 1;
    const int uRowBytes = (chromaWidth - 1) * uPixelStride + 1;
    const int vRowBytes = (chromaWidth - 1) * vPixelStride + 1;
    if (yStride < yRowBytes || uStride < uRowBytes || vStride < vRowBytes) {
        return cv::Mat();
    }

    cv::Mat yPlane;
    if (yPixelStride == 1) {
        // OpenCV can read a padded Y plane directly.
        yPlane = cv::Mat(height, width, CV_8UC1,
                         const_cast<uint8_t*>(y), static_cast<size_t>(yStride));
    } else {
        // The Android Y plane normally has pixelStride=1, but normalize it if
        // a device supplies a different layout.
        yPlane.create(height, width, CV_8UC1);
        for (int row = 0; row < height; ++row) {
            const uint8_t* src = y + static_cast<size_t>(row) * yStride;
            uint8_t* dst = yPlane.ptr<uint8_t>(row);
            for (int col = 0; col < width; ++col) {
                dst[col] = src[static_cast<size_t>(col) * yPixelStride];
            }
        }
    }

    // cvtColorTwoPlane expects a half-resolution, two-channel UV plane. Build
    // NV12 order (U then V), honoring independent Android plane strides.
    cv::Mat uvPlane(chromaHeight, chromaWidth, CV_8UC2);
    for (int row = 0; row < chromaHeight; ++row) {
        const uint8_t* uRow = u + static_cast<size_t>(row) * uStride;
        const uint8_t* vRow = v + static_cast<size_t>(row) * vStride;
        uint8_t* dst = uvPlane.ptr<uint8_t>(row);
        for (int col = 0; col < chromaWidth; ++col) {
            dst[2 * col] = uRow[static_cast<size_t>(col) * uPixelStride];
            dst[2 * col + 1] = vRow[static_cast<size_t>(col) * vPixelStride];
        }
    }

    cv::Mat bgr;
    cv::cvtColorTwoPlane(yPlane, uvPlane, bgr, cv::COLOR_YUV2BGR_NV12);
    return bgr;
}

// --- Sharpness -------------------------------------------------------------
double computeSharpness(const cv::Mat& gray) {
    if (gray.empty() || gray.type() != CV_8UC1) return 0.0;
    cv::Mat lap;
    cv::Laplacian(gray, lap, CV_64F);
    cv::Scalar mean, stddev;
    cv::meanStdDev(lap, mean, stddev);
    return stddev[0] * stddev[0];
}

// --- ECC transform ---------------------------------------------------------
zoomforge::AlignResult estimateTransform(const cv::Mat& src, const cv::Mat& ref,
                                         const zoomforge::AlignConfig& cfg) {
    zoomforge::AlignResult result;
    if (src.empty() || ref.empty() || src.size() != ref.size() ||
        src.type() != CV_8UC1 || ref.type() != CV_8UC1) {
        result.error = "empty, invalid, or size-mismatched grayscale images";
        return result;
    }

    cv::Mat warp = cv::Mat::eye(2, 3, CV_32F);
    const cv::TermCriteria criteria(cv::TermCriteria::COUNT | cv::TermCriteria::EPS,
                                    cfg.maxIterations, cfg.terminationEpsilon);
    cv::Scalar grayMean, grayStddev;
    cv::meanStdDev(ref, grayMean, grayStddev);
    if (grayStddev[0] < 1e-3) {
        result.error = "ALIGN_INSUFFICIENT_FEATURES: reference frame has insufficient texture";
        return result;
    }
    cv::Mat srcMean, srcStddev;
    cv::meanStdDev(src, srcMean, srcStddev);
    if (srcStddev.at<double>(0) < 1e-3) {
        result.error = "ALIGN_INSUFFICIENT_FEATURES: source frame has insufficient texture";
        return result;
    }
    double score = 0.0;
    bool eccOk = false;
    try {
        // OpenCV's findTransformECC requires a single-channel CV_32F warp matrix.
        // Using the reference as template makes WARP_INVERSE_MAP place src in ref space.
        score = cv::findTransformECC(ref, src, warp, cv::MOTION_EUCLIDEAN, criteria);
        eccOk = true;
    } catch (const cv::Exception&) {
        eccOk = false;
    }

    if (!eccOk) {
        // Retry with a coarse translation seed from phase correlation and an
        // inlier mask so a moving foreground object does not derail ECC on the
        // static background.
        try {
            cv::Mat ref32, src32, hann;
            ref.convertTo(ref32, CV_32FC1);
            src.convertTo(src32, CV_32FC1);
            cv::createHanningWindow(hann, ref.size(), CV_32FC1);
            double response = 0.0;
            const cv::Point2d shift = cv::phaseCorrelate(ref32, src32, hann, &response);
            if (!std::isfinite(shift.x) || !std::isfinite(shift.y) || response < 0.05) {
                result.error = "ALIGN_INSUFFICIENT_FEATURES: low phase-correlation response";
                return result;
            }
            const double imageDiagonal = std::hypot(static_cast<double>(src.cols),
                                                    static_cast<double>(src.rows));
            if (std::hypot(shift.x, shift.y) > cfg.maxTranslationFrac * imageDiagonal) {
                result.error = "ALIGN_TRANSLATION_TOO_LARGE: coarse translation exceeded maxTranslationFrac";
                return result;
            }
            warp = (cv::Mat_<float>(2, 3) <<
                1.0f, 0.0f, static_cast<float>(shift.x),
                0.0f, 1.0f, static_cast<float>(shift.y));

            cv::Mat coarseSrc;
            cv::warpAffine(src, coarseSrc, warp, ref.size(),
                           cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REFLECT);
            cv::Mat diff;
            cv::absdiff(ref, coarseSrc, diff);
            cv::Mat inlierMask = diff <= 40;
            // Require at least 25% of pixels to agree on the background model.
            if (cv::countNonZero(inlierMask) < static_cast<int>(ref.total() / 4)) {
                result.error = "ALIGN_INSUFFICIENT_FEATURES: insufficient background overlap";
                return result;
            }
            score = cv::findTransformECC(ref, src, warp, cv::MOTION_EUCLIDEAN, criteria, inlierMask);
            eccOk = true;
        } catch (const cv::Exception& error) {
            result.error = std::string("ALIGN_INSUFFICIENT_FEATURES: ECC failed: ") + error.what();
            return result;
        }
    }
    if (!std::isfinite(score) || score < 0.0 || cv::countNonZero(warp) == 0) {
        result.error = "ALIGN_INSUFFICIENT_FEATURES: ECC returned an invalid transform";
        return result;
    }

    cv::Mat warp64;
    warp.convertTo(warp64, CV_64F);

    // Reject degenerate transforms: translation too large or determinant out
    // of the expected range for a near-rigid handheld burst.
    const double tx = warp64.at<double>(0, 2);
    const double ty = warp64.at<double>(1, 2);
    const double a = warp64.at<double>(0, 0);
    const double b = warp64.at<double>(0, 1);
    const double c = warp64.at<double>(1, 0);
    const double d = warp64.at<double>(1, 1);
    const double determinant = a * d - b * c;
    const double imageDiagonal = std::hypot(static_cast<double>(src.cols),
                                            static_cast<double>(src.rows));
    if (std::hypot(tx, ty) > cfg.maxTranslationFrac * imageDiagonal) {
        result.error = "ALIGN_TRANSLATION_TOO_LARGE: translation exceeded maxTranslationFrac";
        return result;
    }
    if (!std::isfinite(determinant) || determinant < cfg.minDet ||
        determinant > cfg.maxDet) {
        result.error = "ALIGN_INSUFFICIENT_FEATURES: degenerate determinant " +
                       std::to_string(determinant);
        return result;
    }

    result.ok = true;
    result.transform = warp64;
    result.eccScore = score;
    return result;
}

// --- Warp + valid mask ------------------------------------------------------
cv::Mat warpToRef(const cv::Mat& src, const cv::Mat& transform,
                  const cv::Size& refSize) {
    cv::Mat out;
    cv::warpAffine(src, out, transform, refSize,
                   cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REFLECT);
    return out;
}

cv::Mat computeValidMask(const cv::Size& srcSize, const cv::Mat& transform,
                         const cv::Size& refSize) {
    // Warp a solid white rectangle; only source pixels mapped inside the
    // output bounds contribute to the weighted merge.
    cv::Mat srcMask(srcSize.height, srcSize.width, CV_8UC1, cv::Scalar(255));
    cv::Mat warped;
    cv::warpAffine(srcMask, warped, transform, refSize,
                   cv::INTER_NEAREST | cv::WARP_INVERSE_MAP,
                   cv::BORDER_CONSTANT, cv::Scalar(0));
    return warped;
}

}  // namespace

namespace zoomforge {

// --- Public API ------------------------------------------------------------

double computeSharpness(const cv::Mat& gray) {
    return ::computeSharpness(gray);
}

AlignResult estimateTransform(const cv::Mat& src, const cv::Mat& ref,
                              const AlignConfig& cfg) {
    return ::estimateTransform(src, ref, cfg);
}

cv::Mat warpToRef(const cv::Mat& src, const cv::Mat& transform,
                  const cv::Size& refSize) {
    return ::warpToRef(src, transform, refSize);
}

cv::Mat computeValidMask(const cv::Size& srcSize, const cv::Mat& transform,
                         const cv::Size& refSize) {
    return ::computeValidMask(srcSize, transform, refSize);
}

cv::Mat yuv420ToBgr(const uint8_t* y, const uint8_t* u, const uint8_t* v,
                    int width, int height,
                    int yStride, int yPixelStride,
                    int uStride, int uPixelStride,
                    int vStride, int vPixelStride) {
    return ::yuv420ToBgr(y, u, v, width, height,
                         yStride, yPixelStride,
                         uStride, uPixelStride,
                         vStride, vPixelStride);
}

MergeResult alignAndMerge(const std::vector<cv::Mat>& framesBgr,
                          const AlignConfig& cfg) {
    MergeResult result;
    result.framesInput = static_cast<int>(framesBgr.size());
    if (framesBgr.empty()) {
        result.fallbackReason = 2;
        result.error = "empty burst";
        return result;
    }

    // Empty placeholders are ignored (see requested_reference_index test), while
    // non-empty frames with mismatched pixel format or dimensions fail with
    // explicit error codes instead of silently dropping frames.
    cv::Size frameSize;
    std::vector<cv::Mat> validFrames;
    std::vector<int> validInputIndices;
    validFrames.reserve(framesBgr.size());
    validInputIndices.reserve(framesBgr.size());
    for (size_t inputIndex = 0; inputIndex < framesBgr.size(); ++inputIndex) {
        const cv::Mat& frame = framesBgr[inputIndex];
        if (frame.empty()) continue;
        if (frame.type() != CV_8UC3) {
            result.fallbackReason = 2;
            result.error = "INVALID_FRAME_FORMAT: expected CV_8UC3 BGR";
            return result;
        }
        if (frameSize.empty()) frameSize = frame.size();
        if (frame.size() != frameSize) {
            result.fallbackReason = 2;
            result.error = "FRAME_SIZE_MISMATCH: expected " +
                           std::to_string(frameSize.width) + "x" +
                           std::to_string(frameSize.height) + " got " +
                           std::to_string(frame.cols) + "x" +
                           std::to_string(frame.rows);
            return result;
        }
        validFrames.push_back(frame);
        validInputIndices.push_back(static_cast<int>(inputIndex));
    }
    if (validFrames.empty()) {
        result.fallbackReason = 2;
        result.error = "no valid BGR frames";
        return result;
    }
    if (validFrames.size() == 1) {
        result.merged = validFrames.front().clone();
        result.framesAligned = 1;
        result.referenceFrameIndex = validInputIndices.front();
        result.fallbackReason = 1;
        return result;
    }

    const double totalStart = nowMs();

    // --- Step 1: grayscale + sharpness per frame ---------------------------
    std::vector<cv::Mat> grays;
    std::vector<double> sharpness;
    grays.reserve(validFrames.size());
    sharpness.reserve(validFrames.size());
    const double sharpnessStart = nowMs();
    for (const cv::Mat& frame : validFrames) {
        cv::Mat gray;
        cv::cvtColor(frame, gray, cv::COLOR_BGR2GRAY);
        grays.push_back(gray);
        sharpness.push_back(computeSharpness(gray));
    }
    result.timings.sharpnessMs = nowMs() - sharpnessStart;

    // --- Step 2: pick the sharpest frame as reference ----------------------
    int bestIndex = static_cast<int>(std::distance(
        sharpness.begin(), std::max_element(sharpness.begin(), sharpness.end())));
    if (cfg.referenceFrameIndex >= 0) {
        const auto requested = std::find(
            validInputIndices.begin(), validInputIndices.end(), cfg.referenceFrameIndex);
        if (requested != validInputIndices.end()) {
            bestIndex = static_cast<int>(std::distance(validInputIndices.begin(), requested));
        }
    }
    result.referenceFrameIndex = validInputIndices[bestIndex];
    const double bestSharpness = sharpness[bestIndex];
    if (bestSharpness <= 0.0) {
        result.merged = validFrames[bestIndex].clone();
        result.framesAligned = 1;
        result.fallbackReason = 1;
        result.error = "ALIGN_INSUFFICIENT_FEATURES: frames have zero measurable sharpness";
        result.timings.totalMs = nowMs() - totalStart;
        return result;
    }

    const cv::Size refSize = validFrames[bestIndex].size();
    const cv::Mat& refGray = grays[bestIndex];

    // --- Step 3: align each usable frame to the reference -----------------
    struct Candidate {
        cv::Mat warped;
        cv::Mat valid;
        double weight = 0.0;
        double sharpness = 0.0;
        double eccScore = 0.0;
        bool isReference = false;
    };
    std::vector<Candidate> candidates;
    candidates.reserve(validFrames.size());
    std::string lastAlignError;
    bool sawTranslationTooLarge = false;
    const double alignStart = nowMs();
    for (size_t i = 0; i < validFrames.size(); ++i) {
        if (static_cast<int>(i) == bestIndex) {
            Candidate candidate;
            candidate.warped = validFrames[i].clone();
            candidate.valid = cv::Mat(refSize, CV_8UC1, cv::Scalar(255));
            candidate.sharpness = sharpness[i];
            candidate.eccScore = 1.0;
            candidate.isReference = true;
            candidates.push_back(std::move(candidate));
            continue;
        }
        if (sharpness[i] < cfg.minSharpnessRatio * bestSharpness) {
            lastAlignError = "ALIGN_INSUFFICIENT_FEATURES: candidate frame sharpness below threshold";
            continue;
        }

        const AlignResult alignment = estimateTransform(grays[i], refGray, cfg);
        if (!alignment.ok) {
            lastAlignError = alignment.error;
            if (alignment.error.find("ALIGN_TRANSLATION_TOO_LARGE") != std::string::npos) {
                sawTranslationTooLarge = true;
            }
            continue;
        }

        Candidate candidate;
        candidate.warped = warpToRef(validFrames[i], alignment.transform, refSize);
        candidate.valid = computeValidMask(validFrames[i].size(),
                                           alignment.transform, refSize);
        candidate.sharpness = sharpness[i];
        candidate.eccScore = alignment.eccScore;
        candidates.push_back(std::move(candidate));
    }
    result.timings.alignMs = nowMs() - alignStart;

    // If every other frame failed alignment, return a useful single frame and
    // mark that fallback explicitly with the native failure code.
    if (candidates.size() < 2) {
        result.merged = validFrames[bestIndex].clone();
        result.framesAligned = 1;
        result.fallbackReason = 1;
        if (sawTranslationTooLarge) {
            result.error = lastAlignError.empty()
                ? "ALIGN_TRANSLATION_TOO_LARGE: translation exceeded limit"
                : lastAlignError;
        } else {
            result.error = lastAlignError.empty()
                ? "ALIGN_INSUFFICIENT_FEATURES: fewer than 2 frames could be aligned"
                : lastAlignError;
        }
        result.timings.totalMs = nowMs() - totalStart;
        return result;
    }

    // --- Step 4: per-pixel sharpness/ECC weighted merge with ghost guard ---
    const double mergeStart = nowMs();
    double weightSum = 0.0;
    for (Candidate& candidate : candidates) {
        candidate.weight = candidate.sharpness * (0.5 + 0.5 * candidate.eccScore);
        weightSum += candidate.weight;
    }
    if (!std::isfinite(weightSum) || weightSum <= 0.0) {
        result.merged = validFrames[bestIndex].clone();
        result.framesAligned = 1;
        result.fallbackReason = 1;
        result.error = "ALIGN_INSUFFICIENT_FEATURES: candidate weights summed to zero";
        result.timings.mergeMs = nowMs() - mergeStart;
        result.timings.totalMs = nowMs() - totalStart;
        return result;
    }
    for (Candidate& candidate : candidates) candidate.weight /= weightSum;

    cv::Mat ref64;
    validFrames[bestIndex].convertTo(ref64, CV_64FC3);
    cv::Mat accum = cv::Mat::zeros(refSize, CV_64FC3);
    cv::Mat accumulatedWeight = cv::Mat::zeros(refSize, CV_64FC1);
    for (const Candidate& candidate : candidates) {
        cv::Mat frame64;
        candidate.warped.convertTo(frame64, CV_64FC3);
        cv::Mat valid64;
        candidate.valid.convertTo(valid64, CV_64FC1, 1.0 / 255.0);

        if (!candidate.isReference) {
            // Suppress moving-object ghosting by down-weighting regions where a
            // warped frame diverges persistently from the reference frame.
            // A 5x5 local mean preserves zero-mean sensor noise averaging while
            // rejecting coherent moving objects.
            cv::Mat absDiff;
            cv::absdiff(candidate.warped, validFrames[bestIndex], absDiff);
            std::vector<cv::Mat> ch(3);
            cv::split(absDiff, ch);
            cv::Mat maxDiff = cv::max(ch[0], cv::max(ch[1], ch[2]));
            cv::Mat diff64;
            maxDiff.convertTo(diff64, CV_64FC1);
            cv::Mat localDiff;
            cv::boxFilter(diff64, localDiff, CV_64FC1, cv::Size(5, 5),
                          cv::Point(-1, -1), true, cv::BORDER_REPLICATE);
            constexpr double kNoiseDiffLow = 28.0;
            constexpr double kGhostDiffHigh = 48.0;
            cv::Mat consistency = (kGhostDiffHigh - localDiff) / (kGhostDiffHigh - kNoiseDiffLow);
            cv::min(consistency, 1.0, consistency);
            cv::max(consistency, 0.0, consistency);
            valid64 = valid64.mul(consistency);
        }

        cv::Mat validChannels[] = {valid64, valid64, valid64};
        cv::Mat valid3;
        cv::merge(validChannels, 3, valid3);
        accum += candidate.weight * frame64.mul(valid3);
        accumulatedWeight += candidate.weight * valid64;
    }

    // Normalize by the accumulated valid weight at every pixel. Reflected warp
    // borders and ghost-rejected pixels fall back cleanly to the reference.
    cv::Mat safeWeight;
    cv::max(accumulatedWeight, 1e-12, safeWeight);
    cv::Mat denominatorChannels[] = {safeWeight, safeWeight, safeWeight};
    cv::Mat denominator3;
    cv::merge(denominatorChannels, 3, denominator3);
    cv::Mat merged64;
    cv::divide(accum, denominator3, merged64);
    const cv::Mat holes = accumulatedWeight <= 1e-12;
    ref64.copyTo(merged64, holes);
    merged64.convertTo(result.merged, CV_8UC3);

    result.framesAligned = static_cast<int>(candidates.size());
    result.fallbackReason = 0;
    result.timings.mergeMs = nowMs() - mergeStart;
    result.timings.totalMs = nowMs() - totalStart;
    return result;
}

}  // namespace zoomforge
