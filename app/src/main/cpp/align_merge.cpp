// ZoomForge Cam — multi-frame burst alignment + weighted merge (Phase 2).
//
// See align_merge.h for the algorithm description. This TU is pure C++
// (no JNI, no Android deps) so it can be unit-tested on the host.

#include "align_merge.h"

#include <opencv2/imgproc.hpp>
#include <opencv2/calib3d.hpp>
#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/photo.hpp>
#include <opencv2/video/tracking.hpp>   // findTransformECC, MOTION_EUCLIDEAN

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>
#include <string>
#include <vector>

namespace {

using Clock = std::chrono::steady_clock;

double nowMs() {
    static const auto t0 = Clock::now();
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now() - t0).count();
}

// --- YUV -> BGR ------------------------------------------------------------
// YUV_420_888 is semi-planar: Y at yStride, interleaved UV at uvStride.
// We build a 2-channel (Y, UV) cv::Mat and use cvtColor with COLOR_YCrCb2BGR,
// which matches Android's YUV_420_888 layout (U,V interleaved, V first).
cv::Mat yuv420ToBgr(const uint8_t* y, const uint8_t* u, const uint8_t* v,
                    int width, int height, int yStride, int uvStride) {
    if (!y || !u || !v || width <= 0 || height <= 0) return cv::Mat();
    cv::Mat yPlane(height, width, CV_8UC1, const_cast<uint8_t*>(y), yStride);
    // Interleave U and V into a half-resolution UV plane.
    const int halfW = width / 2;
    const int halfH = height / 2;
    cv::Mat uvPlane(halfH, halfW, CV_8UC2);
    for (int r = 0; r < halfH; ++r) {
        const uint8_t* up = u + static_cast<size_t>(r) * uvStride;
        const uint8_t* vp = v + static_cast<size_t>(r) * uvStride;
        uint8_t* dst = uvPlane.ptr<uint8_t>(r);
        for (int c = 0; c < halfW; ++c) {
            dst[2 * c] = vp[c];   // Cr
            dst[2 * c + 1] = up[c]; // Cb
        }
    }
    cv::Mat yuv;
    cv::merge(std::vector<cv::Mat>{yPlane, uvPlane}, yuv); // CV_8UC2
    cv::Mat bgr;
    cvtColor(yuv, bgr, cv::COLOR_YCrCb2BGR);
    return bgr;
}

// --- Sharpness -------------------------------------------------------------
double computeSharpness(const cv::Mat& gray) {
    if (gray.empty()) return 0.0;
    cv::Mat lap;
    cv::Laplacian(gray, lap, CV_64F);
    cv::Scalar m, s;
    cv::meanStdDev(lap, m, s);
    return s[0] * s[0];  // variance of Laplacian
}

// --- ECC transform ---------------------------------------------------------
zoomforge::AlignResult estimateTransform(const cv::Mat& src, const cv::Mat& ref,
                              const zoomforge::AlignConfig& cfg) {
    zoomforge::AlignResult res;
    if (src.empty() || ref.empty() || src.size() != ref.size()) {
        res.error = "empty or size-mismatched images";
        return res;
    }
    cv::Mat warp = cv::Mat::eye(2, 3, CV_64F);
    const int flags = cv::MOTION_EUCLIDEAN;
    const cv::TermCriteria tc(cv::TermCriteria::COUNT | cv::TermCriteria::EPS,
                              cfg.maxIterations, cfg.terminationEpsilon);
    const double score = cv::findTransformECC(src, ref, warp, flags, tc);
    if (score < 0.0 || !cv::countNonZero(warp)) {
        res.error = "ECC failed (score=" + std::to_string(score) + ")";
        return res;
    }
    // Reject degenerate transforms: translation too large or determinant out of range.
    const double tx = warp.at<double>(0, 2);
    const double ty = warp.at<double>(1, 2);
    const double a = warp.at<double>(0, 0);
    const double b = warp.at<double>(0, 1);
    const double c = warp.at<double>(1, 0);
    const double d = warp.at<double>(1, 1);
    const double det = a * d - b * c;
    const double imgDiag = std::sqrt(src.cols * 1.0 * src.cols +
                                     src.rows * 1.0 * src.rows);
    if (std::sqrt(tx * tx + ty * ty) > cfg.maxTranslationFrac * imgDiag) {
        res.error = "translation too large";
        return res;
    }
    if (det < cfg.minDet || det > cfg.maxDet) {
        res.error = "degenerate determinant " + std::to_string(det);
        return res;
    }
    res.ok = true;
    res.transform = warp;
    res.eccScore = score;
    return res;
}

// --- Warp + valid mask ------------------------------------------------------
cv::Mat warpToRef(const cv::Mat& src, const cv::Mat& T, const cv::Size& refSize) {
    cv::Mat out;
    cv::warpAffine(src, out, T, refSize, cv::INTER_LINEAR, cv::BORDER_REFLECT);
    return out;
}

cv::Mat computeValidMask(const cv::Size& srcSize, const cv::Mat& T,
                         const cv::Size& refSize) {
    // Warp a solid white rectangle of the source size; where it lands is valid.
    cv::Mat srcMask(srcSize.height, srcSize.width, CV_8UC1, cv::Scalar(255));
    cv::Mat warped;
    cv::warpAffine(srcMask, warped, T, refSize, cv::INTER_NEAREST,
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

cv::Mat warpToRef(const cv::Mat& src, const cv::Mat& T, const cv::Size& refSize) {
    return ::warpToRef(src, T, refSize);
}

cv::Mat computeValidMask(const cv::Size& srcSize, const cv::Mat& T,
                         const cv::Size& refSize) {
    return ::computeValidMask(srcSize, T, refSize);
}

cv::Mat yuv420ToBgr(const uint8_t* y, const uint8_t* u, const uint8_t* v,
                    int width, int height, int yStride, int uvStride) {
    return ::yuv420ToBgr(y, u, v, width, height, yStride, uvStride);
}

MergeResult alignAndMerge(const std::vector<cv::Mat>& framesBgr,
                          const AlignConfig& cfg) {
    MergeResult res;
    res.framesInput = static_cast<int>(framesBgr.size());
    if (framesBgr.empty()) {
        res.fallbackReason = 2;
        res.error = "empty burst";
        return res;
    }
    if (framesBgr.size() == 1) {
        res.merged = framesBgr[0].clone();
        res.framesAligned = 1;
        res.fallbackReason = 1;
        return res;
    }

    const double t0 = nowMs();

    // --- Step 1: grayscale + sharpness per frame ---------------------------
    std::vector<cv::Mat> grays;
    std::vector<double> sharp;
    grays.reserve(framesBgr.size());
    sharp.reserve(framesBgr.size());
    const double t1 = nowMs();
    for (const auto& f : framesBgr) {
        cv::Mat g;
        cvtColor(f, g, cv::COLOR_BGR2GRAY);
        grays.push_back(g);
        sharp.push_back(computeSharpness(g));
    }
    res.timings.yuvToBgrMs = nowMs() - t1;

    // --- Step 2: pick sharpest frame as reference --------------------------
    int bestIdx = 0;
    for (size_t i = 1; i < sharp.size(); ++i) {
        if (sharp[i] > sharp[bestIdx]) bestIdx = static_cast<int>(i);
    }
    const double bestSharp = sharp[bestIdx];
    if (bestSharp <= 0.0) {
        res.fallbackReason = 1;
        res.merged = framesBgr[bestIdx].clone();
        res.framesAligned = 1;
        res.timings.totalMs = nowMs() - t0;
        return res;
    }

    const cv::Size refSize = framesBgr[bestIdx].size();
    cv::Mat refGray = grays[bestIdx];

    // --- Step 3: align each other frame to the reference -------------------
    struct Candidate {
        int idx = -1;
        cv::Mat warped;
        cv::Mat valid;
        double weight = 0.0;
        double sharpness = 0.0;
        double eccScore = 0.0;
    };
    std::vector<Candidate> candidates;
    candidates.reserve(framesBgr.size());
    const double t2 = nowMs();
    for (size_t i = 0; i < framesBgr.size(); ++i) {
        if (static_cast<int>(i) == bestIdx) {
            Candidate c;
            c.idx = static_cast<int>(i);
            c.warped = framesBgr[i].clone();
            c.valid = cv::Mat::ones(refSize, CV_8UC1);
            c.weight = 1.0;
            c.sharpness = sharp[i];
            c.eccScore = 1.0;
            candidates.push_back(c);
            continue;
        }
        if (sharp[i] < cfg.minSharpnessRatio * bestSharp) {
            continue;  // too blurry to help
        }
        const AlignResult ar = estimateTransform(grays[i], refGray, cfg);
        if (!ar.ok) continue;
        Candidate c;
        c.idx = static_cast<int>(i);
        c.warped = warpToRef(framesBgr[i], ar.transform, refSize);
        c.valid = computeValidMask(framesBgr[i].size(), ar.transform, refSize);
        c.sharpness = sharp[i];
        c.eccScore = ar.eccScore;
        candidates.push_back(c);
    }
    res.timings.alignMs = nowMs() - t2;

    // --- Step 4: weighted-average merge ------------------------------------
    const double t3 = nowMs();
    if (candidates.empty()) {
        res.fallbackReason = 1;
        res.merged = framesBgr[bestIdx].clone();
        res.framesAligned = 1;
        res.timings.mergeMs = nowMs() - t3;
        res.timings.totalMs = nowMs() - t0;
        return res;
    }

    // Normalise weights: sharpness * ECC confidence.
    double wSum = 0.0;
    for (auto& c : candidates) {
        c.weight = c.sharpness * (0.5 + 0.5 * c.eccScore);
        wSum += c.weight;
    }
    if (wSum <= 0.0) {
        res.fallbackReason = 1;
        res.merged = framesBgr[bestIdx].clone();
        res.framesAligned = 1;
        res.timings.mergeMs = nowMs() - t3;
        res.timings.totalMs = nowMs() - t0;
        return res;
    }
    for (auto& c : candidates) c.weight /= wSum;

    // Accumulate weighted sums + validity count.
    cv::Mat accum = cv::Mat::zeros(refSize, CV_64FC3);
    cv::Mat validCount = cv::Mat::zeros(refSize, CV_32SC1);
    for (const auto& c : candidates) {
        cv::Mat f64;
        c.warped.convertTo(f64, CV_64FC3);
        accum += c.weight * f64;
        validCount += c.valid;
    }
    // Avoid division by zero: where no frame is valid, use the reference.
    cv::Mat mask = validCount > 0;
    cv::Mat merged;
    accum.convertTo(merged, CV_8UC3);
    // Fill holes with the reference frame.
    if (cv::countNonZero(mask) < static_cast<size_t>(refSize.area())) {
        cv::Mat ref64;
        framesBgr[bestIdx].convertTo(ref64, CV_64FC3);
        cv::Mat hole = (mask == 0);
        ref64.copyTo(accum, hole);
        accum.convertTo(merged, CV_8UC3);
    }
    res.merged = merged;
    res.framesAligned = static_cast<int>(candidates.size());
    res.fallbackReason = 0;
    res.timings.mergeMs = nowMs() - t3;
    res.timings.totalMs = nowMs() - t0;
    return res;
}

}  // namespace zoomforge