// ZoomForge Cam — native post-capture pipeline implementation.
//
// Burst submission copies the required YUV plane bytes into native-owned
// storage. Phase 2 aligns/merges those frames; Phase 3 optionally applies
// tiled NCNN super-resolution when a model/backend is configured.

#include "burst_pipeline.h"
#include "super_res_model_contract.h"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <exception>
#include <fstream>
#include <iomanip>
#include <iterator>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>
#include <sys/stat.h>

#if defined(__ANDROID__)
#include <android/log.h>
#define ZF_LOG(...) __android_log_print(ANDROID_LOG_INFO, "ZoomForge/Native", __VA_ARGS__)
#define SR_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MAGICCAM_SR", __VA_ARGS__)
#define SR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MAGICCAM_SR", __VA_ARGS__)
#else
#include <cstdio>
#define ZF_LOG(...) std::fprintf(stderr, __VA_ARGS__)
#define SR_LOGI(...) do { std::fprintf(stderr, "MAGICCAM_SR I: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define SR_LOGW(...) do { std::fprintf(stderr, "MAGICCAM_SR W: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define SR_LOGE(...) do { std::fprintf(stderr, "MAGICCAM_SR E: "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

bool requiredPlaneBytes(int rows, int columns, int rowStride, int pixelStride,
                        size_t& requiredBytes) {
    if (rows <= 0 || columns <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return false;
    }
    const size_t maxSize = std::numeric_limits<size_t>::max();
    const size_t columnOffset = static_cast<size_t>(columns - 1);
    const size_t pixelSize = static_cast<size_t>(pixelStride);
    if (columnOffset > (maxSize - 1) / pixelSize) return false;
    const size_t bytesInLastRow = columnOffset * pixelSize + 1;
    const size_t stride = static_cast<size_t>(rowStride);
    if (stride < bytesInLastRow) return false;

    const size_t precedingRows = static_cast<size_t>(rows - 1);
    if (precedingRows > (maxSize - bytesInLastRow) / stride) return false;
    requiredBytes = precedingRows * stride + bytesInLastRow;
    return true;
}

long long fileSizeOrMinusOne(const std::string& path) {
    struct stat info {};
    if (stat(path.c_str(), &info) != 0 || info.st_size < 0) return -1;
    return static_cast<long long>(info.st_size);
}

struct CellSharpnessSample {
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
    double srVariance = -1.0;
    double bicubicVariance = -1.0;
    double ratio = -1.0;
};

struct SrDebugStats {
    bool cropped = false;
    cv::Rect crop;
    size_t cellCount = 0;
    double minRatio = -1.0;
    double medianRatio = -1.0;
    double p90Ratio = -1.0;
    double belowThresholdPercent = -1.0;
    std::vector<CellSharpnessSample> cellRatios;
    double flatRegionNoiseMad = -1.0;
    size_t flatRegionCellCount = 0;
    size_t flatRegionPixelCount = 0;
    size_t flatRegionSampleCount = 0;
    double flatRegionStdDevThreshold = 5.0;
    double edgeHaloProxyMeanAbsLuma = -1.0;
    double edgeHaloProxyMedianAbsLuma = -1.0;
    double edgeHaloProxyP95AbsLuma = -1.0;
    double edgeHaloOvershootMeanLuma = -1.0;
    double edgeHaloOvershootMedianLuma = -1.0;
    double edgeHaloOvershootP95Luma = -1.0;
    double edgeHaloOvershootMaxLuma = -1.0;
    int edgeHaloBandRadiusPx = 8;
    int edgeHaloEndpointOffsetPx = 12;
    size_t edgeHaloProfileCount = 0;
    size_t edgeCount = 0;
    size_t edgeBandPixelCount = 0;
    size_t edgeBandSampleCount = 0;
    double boundaryVariance = -1.0;
    double insideTileVariance = -1.0;
    double boundaryToInsideRatio = -1.0;
    double boundaryDeltaPercent = -1.0;
    size_t boundaryPixels = 0;
    size_t insidePixels = 0;
    bool cellRatiosCsvSaved = false;
};

bool safeWriteDebugPng(const std::string& path, const cv::Mat& image,
                       const char* name) noexcept {
    try {
        if (image.empty()) {
            SR_LOGW("DEBUG_SR artifact skipped name=%s reason=empty image", name);
            return false;
        }
        if (!cv::imwrite(path, image)) {
            SR_LOGW("DEBUG_SR artifact write failed name=%s path=%s reason=imwrite returned false",
                    name, path.c_str());
            return false;
        }
        SR_LOGI("DEBUG_SR artifact saved name=%s dimensions=%dx%d bytes=%lld",
                name, image.cols, image.rows, fileSizeOrMinusOne(path));
        return true;
    } catch (const cv::Exception& error) {
        SR_LOGW("DEBUG_SR artifact write failed name=%s reason=%s", name, error.what());
    } catch (const std::exception& error) {
        SR_LOGW("DEBUG_SR artifact write failed name=%s reason=%s", name, error.what());
    } catch (...) {
        SR_LOGW("DEBUG_SR artifact write failed name=%s reason=unknown exception", name);
    }
    return false;
}

cv::Rect debugCropRect(const cv::Mat& image, bool& cropped) {
    constexpr std::uint64_t kMaxDebugPixels = 60'000'000ULL;
    constexpr int kDebugCropEdge = 2048;
    cropped = image.total() > kMaxDebugPixels;
    if (!cropped) return cv::Rect(0, 0, image.cols, image.rows);
    const int width = std::min(kDebugCropEdge, image.cols);
    const int height = std::min(kDebugCropEdge, image.rows);
    return cv::Rect((image.cols - width) / 2, (image.rows - height) / 2,
                    width, height);
}

bool makeDebugBicubic(const cv::Mat& input, const cv::Mat& raw,
                      const cv::Rect& rawCrop, bool cropped, int scale,
                      cv::Mat& bicubic) {
    if (input.empty() || raw.empty() || scale <= 0) return false;
    if (!cropped) {
        cv::resize(input, bicubic, raw.size(), 0.0, 0.0, cv::INTER_CUBIC);
        return !bicubic.empty() && bicubic.size() == raw.size();
    }

    // Generate only the matching center crop for very large outputs rather
    // than allocating a full >60 MP bicubic reference image.
    const int sourceX0 = std::max(0, rawCrop.x / scale - 2);
    const int sourceY0 = std::max(0, rawCrop.y / scale - 2);
    const int sourceX1 = std::min(
        input.cols, (rawCrop.x + rawCrop.width + scale - 1) / scale + 2);
    const int sourceY1 = std::min(
        input.rows, (rawCrop.y + rawCrop.height + scale - 1) / scale + 2);
    if (sourceX1 <= sourceX0 || sourceY1 <= sourceY0) return false;

    const cv::Rect inputCrop(sourceX0, sourceY0,
                             sourceX1 - sourceX0, sourceY1 - sourceY0);
    cv::Mat upscaledPatch;
    cv::resize(input(inputCrop), upscaledPatch,
               cv::Size(inputCrop.width * scale, inputCrop.height * scale),
               0.0, 0.0, cv::INTER_CUBIC);
    const cv::Rect localCrop(rawCrop.x - sourceX0 * scale,
                             rawCrop.y - sourceY0 * scale,
                             rawCrop.width, rawCrop.height);
    if (localCrop.x < 0 || localCrop.y < 0 ||
        localCrop.x > upscaledPatch.cols - localCrop.width ||
        localCrop.y > upscaledPatch.rows - localCrop.height) {
        return false;
    }
    bicubic = upscaledPatch(localCrop).clone();
    return !bicubic.empty() && bicubic.size() == rawCrop.size();
}

double laplacianVarianceInRect(const cv::Mat& laplacian, const cv::Rect& rect) {
    if (rect.width < 3 || rect.height < 3) return -1.0;
    cv::Scalar mean;
    cv::Scalar deviation;
    cv::meanStdDev(laplacian(rect), mean, deviation);
    const double variance = deviation[0] * deviation[0];
    return std::isfinite(variance) ? variance : -1.0;
}

struct CellSharpnessStats {
    size_t count = 0;
    double minRatio = -1.0;
    double medianRatio = -1.0;
    double p90Ratio = -1.0;
    double belowThresholdPercent = -1.0;
    std::vector<CellSharpnessSample> cellRatios;
};

CellSharpnessStats analyzeCellSharpness(const cv::Mat& raw,
                                        const cv::Mat& bicubic) {
    CellSharpnessStats result;
    if (raw.empty() || bicubic.empty() || raw.size() != bicubic.size() ||
        raw.type() != CV_8UC3 || bicubic.type() != CV_8UC3) return result;

    cv::Mat rawYCrCb;
    cv::Mat bicubicYCrCb;
    cv::Mat rawY;
    cv::Mat bicubicY;
    cv::Mat rawLaplacian;
    cv::Mat bicubicLaplacian;
    cv::cvtColor(raw, rawYCrCb, cv::COLOR_BGR2YCrCb);
    cv::cvtColor(bicubic, bicubicYCrCb, cv::COLOR_BGR2YCrCb);
    cv::extractChannel(rawYCrCb, rawY, 0);
    cv::extractChannel(bicubicYCrCb, bicubicY, 0);
    cv::Laplacian(rawY, rawLaplacian, CV_16S, 3);
    cv::Laplacian(bicubicY, bicubicLaplacian, CV_16S, 3);

    constexpr int kCellSize = 64;
    constexpr double kVarianceEpsilon = 1e-6;
    std::vector<double> ratios;
    ratios.reserve(static_cast<size_t>((raw.cols + kCellSize - 1) / kCellSize) *
                   static_cast<size_t>((raw.rows + kCellSize - 1) / kCellSize));
    size_t belowThreshold = 0;
    for (int y = 0; y < raw.rows; y += kCellSize) {
        for (int x = 0; x < raw.cols; x += kCellSize) {
            const cv::Rect cell(x, y, std::min(kCellSize, raw.cols - x),
                                std::min(kCellSize, raw.rows - y));
            if (cell.width < 3 || cell.height < 3) continue;
            const double rawVariance = laplacianVarianceInRect(rawLaplacian, cell);
            const double bicubicVariance = laplacianVarianceInRect(bicubicLaplacian, cell);
            if (rawVariance < 0.0 || bicubicVariance < 0.0) continue;
            const double ratio = bicubicVariance > kVarianceEpsilon
                ? rawVariance / bicubicVariance
                : (rawVariance > kVarianceEpsilon ? 1'000'000.0 : 1.0);
            if (!std::isfinite(ratio)) continue;
            ratios.push_back(ratio);
            result.cellRatios.push_back(CellSharpnessSample{
                x, y, cell.width, cell.height, rawVariance, bicubicVariance, ratio
            });
            if (ratio < 1.2) ++belowThreshold;
        }
    }
    if (ratios.empty()) return result;
    std::sort(ratios.begin(), ratios.end());
    const auto quantile = [&ratios](double fraction) {
        const size_t index = static_cast<size_t>(std::ceil(
            fraction * static_cast<double>(ratios.size() - 1)));
        return ratios[std::min(index, ratios.size() - 1)];
    };
    result.count = ratios.size();
    result.minRatio = ratios.front();
    result.medianRatio = quantile(0.50);
    result.p90Ratio = quantile(0.90);
    result.belowThresholdPercent =
        100.0 * static_cast<double>(belowThreshold) / ratios.size();
    return result;
}

template <typename Value>
double medianOfValues(std::vector<Value>& values) {
    if (values.empty()) return -1.0;
    const size_t middle = values.size() / 2;
    auto middleIt = values.begin() + static_cast<std::ptrdiff_t>(middle);
    std::nth_element(values.begin(), middleIt, values.end());
    const double upper = static_cast<double>(*middleIt);
    if ((values.size() & 1U) != 0U) return upper;
    const double lower = static_cast<double>(
        *std::max_element(values.begin(), middleIt));
    return (lower + upper) * 0.5;
}

struct FlatRegionNoiseStats {
    double mad = -1.0;
    size_t flatCellCount = 0;
    size_t flatPixelCount = 0;
    size_t sampleCount = 0;
};

FlatRegionNoiseStats analyzeFlatRegionNoiseMad(const cv::Mat& raw,
                                                const cv::Mat& bicubic) {
    FlatRegionNoiseStats result;
    if (raw.empty() || bicubic.empty() || raw.size() != bicubic.size() ||
        raw.type() != CV_8UC3 || bicubic.type() != CV_8UC3) return result;

    cv::Mat rawYCrCb;
    cv::Mat bicubicYCrCb;
    cv::Mat rawY;
    cv::Mat bicubicY;
    cv::cvtColor(raw, rawYCrCb, cv::COLOR_BGR2YCrCb);
    cv::cvtColor(bicubic, bicubicYCrCb, cv::COLOR_BGR2YCrCb);
    cv::extractChannel(rawYCrCb, rawY, 0);
    cv::extractChannel(bicubicYCrCb, bicubicY, 0);
    cv::Mat localMedian;
    cv::medianBlur(rawY, localMedian, 3);

    constexpr int kCellSize = 64;
    constexpr double kFlatStdDevThreshold = 5.0;
    constexpr size_t kMaximumSamples = 262'144;
    std::vector<cv::Rect> flatCells;
    for (int y = 0; y < bicubicY.rows; y += kCellSize) {
        for (int x = 0; x < bicubicY.cols; x += kCellSize) {
            const cv::Rect cell(x, y, std::min(kCellSize, bicubicY.cols - x),
                                std::min(kCellSize, bicubicY.rows - y));
            if (cell.width < 8 || cell.height < 8) continue;
            cv::Scalar mean;
            cv::Scalar deviation;
            cv::meanStdDev(bicubicY(cell), mean, deviation);
            if (std::isfinite(deviation[0]) &&
                deviation[0] <= kFlatStdDevThreshold) {
                flatCells.push_back(cell);
                result.flatPixelCount += static_cast<size_t>(cell.area());
            }
        }
    }
    result.flatCellCount = flatCells.size();
    if (flatCells.empty() || result.flatPixelCount == 0) return result;

    const size_t sampleStride = std::max<size_t>(
        1, (result.flatPixelCount + kMaximumSamples - 1) / kMaximumSamples);
    std::vector<std::int16_t> residuals;
    residuals.reserve(std::min(result.flatPixelCount, kMaximumSamples));
    size_t eligiblePixel = 0;
    for (const cv::Rect& cell : flatCells) {
        for (int y = cell.y; y < cell.y + cell.height; ++y) {
            const std::uint8_t* rawRow = rawY.ptr<std::uint8_t>(y);
            const std::uint8_t* medianRow = localMedian.ptr<std::uint8_t>(y);
            for (int x = cell.x; x < cell.x + cell.width; ++x, ++eligiblePixel) {
                if (eligiblePixel % sampleStride != 0) continue;
                residuals.push_back(static_cast<std::int16_t>(rawRow[x]) -
                                    static_cast<std::int16_t>(medianRow[x]));
            }
        }
    }
    result.sampleCount = residuals.size();
    if (residuals.empty()) return result;

    const double residualMedian = medianOfValues(residuals);
    std::vector<std::uint16_t> absoluteDeviations;
    absoluteDeviations.reserve(residuals.size());
    for (const std::int16_t residual : residuals) {
        absoluteDeviations.push_back(static_cast<std::uint16_t>(std::lround(
            std::abs(static_cast<double>(residual) - residualMedian))));
    }
    result.mad = medianOfValues(absoluteDeviations);
    return result;
}

struct EdgeHaloStats {
    double meanAbsLuma = -1.0;
    double medianAbsLuma = -1.0;
    double p95AbsLuma = -1.0;
    double meanOvershootLuma = -1.0;
    double medianOvershootLuma = -1.0;
    double p95OvershootLuma = -1.0;
    double maxOvershootLuma = -1.0;
    size_t edgeCount = 0;
    size_t edgeBandPixelCount = 0;
    size_t sampleCount = 0;
    size_t edgeProfileCount = 0;
};

EdgeHaloStats analyzeEdgeHalo(const cv::Mat& raw,
                              const cv::Mat& bicubic) {
    EdgeHaloStats result;
    if (raw.empty() || bicubic.empty() || raw.size() != bicubic.size() ||
        raw.type() != CV_8UC3 || bicubic.type() != CV_8UC3) return result;

    cv::Mat rawYCrCb;
    cv::Mat bicubicYCrCb;
    cv::Mat rawY;
    cv::Mat bicubicY;
    cv::cvtColor(raw, rawYCrCb, cv::COLOR_BGR2YCrCb);
    cv::cvtColor(bicubic, bicubicYCrCb, cv::COLOR_BGR2YCrCb);
    cv::extractChannel(rawYCrCb, rawY, 0);
    cv::extractChannel(bicubicYCrCb, bicubicY, 0);

    cv::Mat edges;
    cv::Canny(bicubicY, edges, 50.0, 150.0, 3);
    result.edgeCount = static_cast<size_t>(cv::countNonZero(edges));
    cv::Mat edgeBand;
    constexpr int kBandRadiusPx = 8;
    const cv::Mat bandKernel = cv::getStructuringElement(
        cv::MORPH_ELLIPSE,
        cv::Size(kBandRadiusPx * 2 + 1, kBandRadiusPx * 2 + 1));
    cv::dilate(edges, edgeBand, bandKernel);
    cv::Mat difference;
    cv::absdiff(rawY, bicubicY, difference);

    constexpr size_t kMaximumSamples = 262'144;
    size_t edgePixelCount = 0;
    for (int y = 0; y < edgeBand.rows; ++y) {
        const std::uint8_t* maskRow = edgeBand.ptr<std::uint8_t>(y);
        for (int x = 0; x < edgeBand.cols; ++x) {
            if (maskRow[x] != 0) ++edgePixelCount;
        }
    }
    result.edgeBandPixelCount = edgePixelCount;
    if (edgePixelCount > 0) {
        const size_t sampleStride = std::max<size_t>(
            1, (edgePixelCount + kMaximumSamples - 1) / kMaximumSamples);
        std::vector<std::uint8_t> differences;
        differences.reserve(std::min(edgePixelCount, kMaximumSamples));
        size_t edgePixelIndex = 0;
        std::uint64_t sum = 0;
        for (int y = 0; y < edgeBand.rows; ++y) {
            const std::uint8_t* maskRow = edgeBand.ptr<std::uint8_t>(y);
            const std::uint8_t* differenceRow = difference.ptr<std::uint8_t>(y);
            for (int x = 0; x < edgeBand.cols; ++x) {
                if (maskRow[x] == 0) continue;
                if (edgePixelIndex++ % sampleStride != 0) continue;
                differences.push_back(differenceRow[x]);
                sum += differenceRow[x];
            }
        }
        result.sampleCount = differences.size();
        if (!differences.empty()) {
            result.meanAbsLuma = static_cast<double>(sum) /
                static_cast<double>(differences.size());
            result.medianAbsLuma = medianOfValues(differences);
            const size_t p95Index = static_cast<size_t>(std::ceil(
                0.95 * static_cast<double>(differences.size() - 1)));
            auto p95 = differences.begin() + static_cast<std::ptrdiff_t>(p95Index);
            std::nth_element(differences.begin(), p95, differences.end());
            result.p95AbsLuma = static_cast<double>(*p95);
        }
    }

    // A halo overshoot is the SR luma excursion beyond the two bicubic endpoint
    // levels along the local edge normal. This is an edge-artifact proxy rather
    // than a ground-truth image-quality score; sample density is capped.
    const auto sampleBilinear = [](const cv::Mat& gray, float x, float y,
                                   double& value) -> bool {
        if (x < 0.0f || y < 0.0f ||
            x > static_cast<float>(gray.cols - 1) ||
            y > static_cast<float>(gray.rows - 1)) return false;
        const int x0 = static_cast<int>(std::floor(x));
        const int y0 = static_cast<int>(std::floor(y));
        const int x1 = std::min(x0 + 1, gray.cols - 1);
        const int y1 = std::min(y0 + 1, gray.rows - 1);
        const float fractionX = x - static_cast<float>(x0);
        const float fractionY = y - static_cast<float>(y0);
        const std::uint8_t* row0 = gray.ptr<std::uint8_t>(y0);
        const std::uint8_t* row1 = gray.ptr<std::uint8_t>(y1);
        const float top = row0[x0] * (1.0f - fractionX) + row0[x1] * fractionX;
        const float bottom = row1[x0] * (1.0f - fractionX) + row1[x1] * fractionX;
        value = top * (1.0f - fractionY) + bottom * fractionY;
        return std::isfinite(value);
    };
    constexpr float kProfileEndpointOffsetPx = 12.0f;
    constexpr int kProfileBandRadiusPx = 8;
    const size_t profileStride = std::max<size_t>(
        1, (result.edgeCount + kMaximumSamples - 1) / kMaximumSamples);
    std::vector<double> overshoots;
    overshoots.reserve(std::min(result.edgeCount, kMaximumSamples));
    size_t edgeIndex = 0;
    for (int y = 0; y < edges.rows; ++y) {
        const std::uint8_t* edgeRow = edges.ptr<std::uint8_t>(y);
        for (int x = 0; x < edges.cols; ++x) {
            if (edgeRow[x] == 0) continue;
            if (edgeIndex++ % profileStride != 0) continue;
            if (x <= 0 || x >= bicubicY.cols - 1 ||
                y <= 0 || y >= bicubicY.rows - 1) continue;
            const std::uint8_t* rowAbove = bicubicY.ptr<std::uint8_t>(y - 1);
            const std::uint8_t* rowCenter = bicubicY.ptr<std::uint8_t>(y);
            const std::uint8_t* rowBelow = bicubicY.ptr<std::uint8_t>(y + 1);
            const float gx = 0.5f * (
                static_cast<float>(rowCenter[x + 1]) - static_cast<float>(rowCenter[x - 1]));
            const float gy = 0.5f * (
                static_cast<float>(rowBelow[x]) - static_cast<float>(rowAbove[x]));
            const float magnitude = std::sqrt(gx * gx + gy * gy);
            if (!std::isfinite(magnitude) || magnitude < 1e-3f) continue;
            const float normalX = gx / magnitude;
            const float normalY = gy / magnitude;
            double endpointA = 0.0;
            double endpointB = 0.0;
            if (!sampleBilinear(bicubicY,
                                x - normalX * kProfileEndpointOffsetPx,
                                y - normalY * kProfileEndpointOffsetPx,
                                endpointA) ||
                !sampleBilinear(bicubicY,
                                x + normalX * kProfileEndpointOffsetPx,
                                y + normalY * kProfileEndpointOffsetPx,
                                endpointB)) continue;
            const double lowEndpoint = std::min(endpointA, endpointB);
            const double highEndpoint = std::max(endpointA, endpointB);
            double maximumOvershoot = 0.0;
            for (int offset = -kProfileBandRadiusPx;
                 offset <= kProfileBandRadiusPx; ++offset) {
                const float sampleX = x + normalX * static_cast<float>(offset);
                const float sampleY = y + normalY * static_cast<float>(offset);
                double srLuma = 0.0;
                if (!sampleBilinear(rawY, sampleX, sampleY, srLuma)) continue;
                maximumOvershoot = std::max(
                    maximumOvershoot,
                    std::max(srLuma - highEndpoint, lowEndpoint - srLuma));
            }
            overshoots.push_back(std::max(0.0, maximumOvershoot));
        }
    }
    result.edgeProfileCount = overshoots.size();
    if (!overshoots.empty()) {
        double sum = 0.0;
        for (const double overshoot : overshoots) sum += overshoot;
        result.meanOvershootLuma = sum / static_cast<double>(overshoots.size());
        result.maxOvershootLuma = *std::max_element(overshoots.begin(), overshoots.end());
        result.medianOvershootLuma = medianOfValues(overshoots);
        const size_t p95Index = static_cast<size_t>(std::ceil(
            0.95 * static_cast<double>(overshoots.size() - 1)));
        auto p95 = overshoots.begin() + static_cast<std::ptrdiff_t>(p95Index);
        std::nth_element(overshoots.begin(), p95, overshoots.end());
        result.p95OvershootLuma = *p95;
    }
    return result;
}

struct TileBoundaryStats {
    double boundaryVariance = -1.0;
    double insideTileVariance = -1.0;
    double ratio = -1.0;
    double deltaPercent = -1.0;
    size_t boundaryPixels = 0;
    size_t insidePixels = 0;
};

TileBoundaryStats analyzeTileBoundaries(const cv::Mat& raw,
                                        const cv::Rect& crop,
                                        int fullWidth, int fullHeight,
                                        int tileSize, int overlap, int scale) {
    TileBoundaryStats result;
    if (raw.empty() || raw.type() != CV_8UC3 || tileSize <= overlap || scale <= 0) {
        return result;
    }
    const int stride = (tileSize - overlap) * scale;
    const int band = std::max(1, overlap * scale / 2);
    if (stride <= 0) return result;

    cv::Mat yCrCb;
    cv::Mat yChannel;
    cv::Mat laplacian;
    cv::cvtColor(raw, yCrCb, cv::COLOR_BGR2YCrCb);
    cv::extractChannel(yCrCb, yChannel, 0);
    cv::Laplacian(yChannel, laplacian, CV_16S, 3);
    double boundarySum = 0.0;
    double boundarySquares = 0.0;
    double insideSum = 0.0;
    double insideSquares = 0.0;
    for (int y = 0; y < laplacian.rows; ++y) {
        const int globalY = crop.y + y;
        const auto* row = laplacian.ptr<std::int16_t>(y);
        int nearestYLine = ((globalY + stride / 2) / stride) * stride;
        const bool nearYBoundary = nearestYLine > 0 && nearestYLine < fullHeight &&
            std::abs(globalY - nearestYLine) <= band;
        for (int x = 0; x < laplacian.cols; ++x) {
            const int globalX = crop.x + x;
            const int nearestXLine = ((globalX + stride / 2) / stride) * stride;
            const bool nearXBoundary = nearestXLine > 0 && nearestXLine < fullWidth &&
                std::abs(globalX - nearestXLine) <= band;
            const double value = row[x];
            if (nearXBoundary || nearYBoundary) {
                boundarySum += value;
                boundarySquares += value * value;
                ++result.boundaryPixels;
            } else {
                insideSum += value;
                insideSquares += value * value;
                ++result.insidePixels;
            }
        }
    }
    const auto variance = [](double sum, double squares, size_t count) {
        if (count == 0) return -1.0;
        const double n = static_cast<double>(count);
        const double mean = sum / n;
        const double value = std::max(0.0, squares / n - mean * mean);
        return std::isfinite(value) ? value : -1.0;
    };
    result.boundaryVariance = variance(boundarySum, boundarySquares,
                                       result.boundaryPixels);
    result.insideTileVariance = variance(insideSum, insideSquares,
                                         result.insidePixels);
    if (result.boundaryVariance >= 0.0 && result.insideTileVariance >= 0.0) {
        result.ratio = result.boundaryVariance /
            std::max(result.insideTileVariance, 1e-6);
        result.deltaPercent = result.insideTileVariance > 1e-6
            ? (result.boundaryVariance - result.insideTileVariance) /
                result.insideTileVariance * 100.0
            : 0.0;
    }
    return result;
}

SrDebugStats writeDebugInputArtifacts(const std::string& directory,
                                      const cv::Mat& inputRoi,
                                      const cv::Mat& rawOutput,
                                      float zoomRatio,
                                      const zoomforge::SuperResConfig& config) noexcept {
    SrDebugStats stats;
    if (directory.empty()) {
        SR_LOGW("DEBUG_SR artifacts skipped reason=debug directory unavailable");
        return stats;
    }
    try {
        safeWriteDebugPng(directory + "/input_sr.png", inputRoi, "input_sr.png");
        if (!inputRoi.empty()) {
            cv::Mat tileGrid = inputRoi.clone();
            const int stride = std::max(1, config.tileSize - config.overlap);
            for (int y = 0; y < inputRoi.rows; y += stride) {
                for (int x = 0; x < inputRoi.cols; x += stride) {
                    const cv::Rect tile(x, y,
                        std::min(config.tileSize, inputRoi.cols - x),
                        std::min(config.tileSize, inputRoi.rows - y));
                    cv::rectangle(tileGrid, tile, cv::Scalar(0, 255, 0), 1,
                                  cv::LINE_AA);
                }
            }
            safeWriteDebugPng(directory + "/tile_grid.png", tileGrid,
                              "tile_grid.png");
        }
        if (rawOutput.empty()) {
            SR_LOGW("DEBUG_SR raw artifacts unavailable reason=raw snapshot failed");
            return stats;
        }

        stats.crop = debugCropRect(rawOutput, stats.cropped);
        const cv::Mat rawForDebug = rawOutput(stats.crop);
        safeWriteDebugPng(directory + "/sr_raw.png", rawForDebug, "sr_raw.png");
        if (stats.cropped) {
            SR_LOGI("DEBUG_SR raw output exceeds 60 MP; saving center crop x=%d y=%d w=%d h=%d",
                    stats.crop.x, stats.crop.y, stats.crop.width, stats.crop.height);
        }

        try {
            cv::Mat bicubic;
            if (!makeDebugBicubic(inputRoi, rawOutput, stats.crop,
                                  stats.cropped, config.scale, bicubic)) {
                SR_LOGW("DEBUG_SR bicubic reference skipped reason=resize/crop failed");
                return stats;
            }
            safeWriteDebugPng(directory + "/bicubic_same.png", bicubic,
                              "bicubic_same.png");
            const CellSharpnessStats cellStats =
                analyzeCellSharpness(rawForDebug, bicubic);
            stats.cellCount = cellStats.count;
            stats.minRatio = cellStats.minRatio;
            stats.medianRatio = cellStats.medianRatio;
            stats.p90Ratio = cellStats.p90Ratio;
            stats.belowThresholdPercent = cellStats.belowThresholdPercent;
            stats.cellRatios = cellStats.cellRatios;
            std::ofstream cellCsv(directory + "/sharpness_cells.csv",
                                  std::ios::out | std::ios::binary | std::ios::trunc);
            if (cellCsv) {
                cellCsv << "x,y,width,height,srLaplacianVariance,bicubicLaplacianVariance,srOverBicubicRatio\n";
                cellCsv << std::fixed << std::setprecision(6);
            }
            for (const CellSharpnessSample& cell : stats.cellRatios) {
                if (cellCsv) {
                    cellCsv << cell.x << ',' << cell.y << ',' << cell.width << ','
                            << cell.height << ',' << cell.srVariance << ','
                            << cell.bicubicVariance << ',' << cell.ratio << '\n';
                }
                SR_LOGI("MODEL_TEST real_capture_cell zoomRatio=%.3f "
                        "nativeSRResolution=%dx%d cellXY=%d,%d cellSize=%dx%d "
                        "srLaplacianVariance=%.6f bicubicLaplacianVariance=%.6f "
                        "srOverBicubicSharpnessRatio=%.6f",
                        zoomRatio, rawForDebug.cols, rawForDebug.rows,
                        cell.x + stats.crop.x, cell.y + stats.crop.y,
                        cell.width, cell.height, cell.srVariance,
                        cell.bicubicVariance, cell.ratio);
            }
            if (cellCsv) {
                cellCsv.flush();
                stats.cellRatiosCsvSaved = static_cast<bool>(cellCsv);
            }
            if (stats.cellRatiosCsvSaved) {
                SR_LOGI("MODEL_TEST real_capture_cell_ratios_saved zoomRatio=%.3f "
                        "nativeSRResolution=%dx%d cells=%zu path=%s/sharpness_cells.csv",
                        zoomRatio, rawForDebug.cols, rawForDebug.rows,
                        stats.cellRatios.size(), directory.c_str());
            } else {
                SR_LOGW("MODEL_TEST real_capture_cell_ratios_unavailable zoomRatio=%.3f "
                        "reason=could not write sharpness_cells.csv",
                        zoomRatio);
            }
            const FlatRegionNoiseStats flatNoise =
                analyzeFlatRegionNoiseMad(rawForDebug, bicubic);
            stats.flatRegionNoiseMad = flatNoise.mad;
            stats.flatRegionCellCount = flatNoise.flatCellCount;
            stats.flatRegionPixelCount = flatNoise.flatPixelCount;
            stats.flatRegionSampleCount = flatNoise.sampleCount;
            SR_LOGI("MODEL_TEST real_capture flat_region_noise zoomRatio=%.3f "
                    "nativeSRResolution=%dx%d medianAbsoluteDeviationLuma=%.4f "
                    "flatCells=%zu flatPixels=%zu samples=%zu "
                    "bicubicCellStdDevThreshold=%.2f",
                    zoomRatio, rawForDebug.cols, rawForDebug.rows,
                    stats.flatRegionNoiseMad, stats.flatRegionCellCount,
                    stats.flatRegionPixelCount, stats.flatRegionSampleCount,
                    stats.flatRegionStdDevThreshold);
            const EdgeHaloStats edgeHalo = analyzeEdgeHalo(rawForDebug, bicubic);
            stats.edgeHaloProxyMeanAbsLuma = edgeHalo.meanAbsLuma;
            stats.edgeHaloProxyMedianAbsLuma = edgeHalo.medianAbsLuma;
            stats.edgeHaloProxyP95AbsLuma = edgeHalo.p95AbsLuma;
            stats.edgeHaloOvershootMeanLuma = edgeHalo.meanOvershootLuma;
            stats.edgeHaloOvershootMedianLuma = edgeHalo.medianOvershootLuma;
            stats.edgeHaloOvershootP95Luma = edgeHalo.p95OvershootLuma;
            stats.edgeHaloOvershootMaxLuma = edgeHalo.maxOvershootLuma;
            stats.edgeHaloProfileCount = edgeHalo.edgeProfileCount;
            stats.edgeCount = edgeHalo.edgeCount;
            stats.edgeBandPixelCount = edgeHalo.edgeBandPixelCount;
            stats.edgeBandSampleCount = edgeHalo.sampleCount;
            SR_LOGI("MODEL_TEST real_capture edge_halo zoomRatio=%.3f "
                    "nativeSRResolution=%dx%d haloOvershootLumaMean=%.4f "
                    "haloOvershootLumaMedian=%.4f haloOvershootLumaP95=%.4f "
                    "haloOvershootLumaMax=%.4f validEdgeProfiles=%zu "
                    "edgeBandAbsDifferenceLumaP95=%.4f cannyEdges=%zu "
                    "edgeBandRadiusPx=%d endpointOffsetPx=%d edgeBandPixels=%zu edgeBandSamples=%zu "
                    "method=per-edge maximum SR overshoot beyond bicubic endpoint levels (endpoints +/-12px; profile +/-8px)",
                    zoomRatio, rawForDebug.cols, rawForDebug.rows,
                    stats.edgeHaloOvershootMeanLuma,
                    stats.edgeHaloOvershootMedianLuma,
                    stats.edgeHaloOvershootP95Luma,
                    stats.edgeHaloOvershootMaxLuma,
                    stats.edgeHaloProfileCount,
                    stats.edgeHaloProxyP95AbsLuma,
                    stats.edgeCount, stats.edgeHaloBandRadiusPx,
                    stats.edgeHaloEndpointOffsetPx,
                    stats.edgeBandPixelCount, stats.edgeBandSampleCount);
            const TileBoundaryStats boundaryStats = analyzeTileBoundaries(
                rawForDebug, stats.crop, rawOutput.cols, rawOutput.rows,
                config.tileSize, config.overlap, config.scale);
            stats.boundaryVariance = boundaryStats.boundaryVariance;
            stats.insideTileVariance = boundaryStats.insideTileVariance;
            stats.boundaryToInsideRatio = boundaryStats.ratio;
            stats.boundaryDeltaPercent = boundaryStats.deltaPercent;
            stats.boundaryPixels = boundaryStats.boundaryPixels;
            stats.insidePixels = boundaryStats.insidePixels;
            SR_LOGI("DEBUG_SR 64x64 sharpness ratio raw/bicubic min=%.4f median=%.4f "
                    "p90=%.4f cellsBelow1_2Percent=%.2f cellCount=%zu",
                    stats.minRatio, stats.medianRatio, stats.p90Ratio,
                    stats.belowThresholdPercent, stats.cellCount);
            SR_LOGI("DEBUG_SR tile-boundary sharpness laplacianVariance boundary=%.4f "
                    "insideTile=%.4f ratio=%.4f deltaPercent=%.2f "
                    "boundaryPixels=%zu insidePixels=%zu cropOrigin=%d,%d",
                    stats.boundaryVariance, stats.insideTileVariance,
                    stats.boundaryToInsideRatio, stats.boundaryDeltaPercent,
                    stats.boundaryPixels, stats.insidePixels,
                    stats.crop.x, stats.crop.y);
        } catch (const cv::Exception& error) {
            SR_LOGW("DEBUG_SR comparison analysis failed reason=%s", error.what());
        } catch (const std::exception& error) {
            SR_LOGW("DEBUG_SR comparison analysis failed reason=%s", error.what());
        } catch (...) {
            SR_LOGW("DEBUG_SR comparison analysis failed reason=unknown exception");
        }
    } catch (const cv::Exception& error) {
        SR_LOGW("DEBUG_SR intermediate artifacts failed reason=%s", error.what());
    } catch (const std::exception& error) {
        SR_LOGW("DEBUG_SR intermediate artifacts failed reason=%s", error.what());
    } catch (...) {
        SR_LOGW("DEBUG_SR intermediate artifacts failed reason=unknown exception");
    }
    return stats;
}

std::uint64_t saturatingMultiply(std::uint64_t lhs, std::uint64_t rhs) {
    if (rhs != 0 && lhs > std::numeric_limits<std::uint64_t>::max() / rhs) {
        return std::numeric_limits<std::uint64_t>::max();
    }
    return lhs * rhs;
}

std::uint64_t saturatingAdd(std::uint64_t lhs, std::uint64_t rhs) {
    if (lhs > std::numeric_limits<std::uint64_t>::max() - rhs) {
        return std::numeric_limits<std::uint64_t>::max();
    }
    return lhs + rhs;
}

std::uint64_t estimateDebugWorkingBytes(const cv::Mat& decodedCapture,
                                       const cv::Mat& inputRoi,
                                       const cv::Mat& rawOutput,
                                       int tileSize, int scale,
                                       bool debugEnabled) {
    const std::uint64_t captureBytes = saturatingMultiply(
        static_cast<std::uint64_t>(decodedCapture.total()),
        static_cast<std::uint64_t>(decodedCapture.elemSize()));
    const std::uint64_t rawPixels = static_cast<std::uint64_t>(rawOutput.total());
    std::uint64_t estimate = saturatingAdd(
        captureBytes, saturatingMultiply(rawPixels, 7)); // stitched BGR + float weights
    estimate = saturatingAdd(estimate, saturatingMultiply(rawPixels, 3)); // post-processed output
    if (debugEnabled) {
        estimate = saturatingAdd(estimate, saturatingMultiply(rawPixels, 3)); // raw snapshot
        const std::uint64_t debugPixels = std::min<std::uint64_t>(
            rawPixels, 60'000'000ULL);
        estimate = saturatingAdd(estimate, saturatingMultiply(debugPixels, 3)); // bicubic reference
        const std::uint64_t inputPixels = static_cast<std::uint64_t>(inputRoi.total());
        estimate = saturatingAdd(estimate, saturatingMultiply(inputPixels, 3)); // async input snapshot
        estimate = saturatingAdd(estimate, saturatingMultiply(inputPixels, 3)); // tile-grid copy
    }
    const std::uint64_t inputTilePixels = std::min<std::uint64_t>(
        static_cast<std::uint64_t>(std::max(0, tileSize)),
        static_cast<std::uint64_t>(std::max(0, inputRoi.cols))) *
        std::min<std::uint64_t>(
            static_cast<std::uint64_t>(std::max(0, tileSize)),
            static_cast<std::uint64_t>(std::max(0, inputRoi.rows)));
    const std::uint64_t tileOutputPixels = saturatingMultiply(
        inputTilePixels, saturatingMultiply(static_cast<std::uint64_t>(std::max(0, scale)),
                                            static_cast<std::uint64_t>(std::max(0, scale))));
    estimate = saturatingAdd(estimate, saturatingMultiply(tileOutputPixels, 3));
    return estimate;
}

void writeDebugMetricsJson(const std::string& directory,
                           int captureWidth, int captureHeight,
                           long long captureFileBytes,
                           const cv::Rect& roi,
                           const cv::Mat& rawOutput,
                           const cv::Mat& finalOutput,
                           int scale, int tileSize, int overlap,
                           float zoomRatio, int tilesProcessed,
                           std::uint64_t estimatedMemoryBytes,
                           double decodeMs, double inferenceMs,
                           double debugSnapshotMs, double debugInputSnapshotMs,
                           double tileMs, double postMs, double compositeMs,
                           double encodeMs, double debugArtifactsMs,
                           double totalMs, const SrDebugStats& stats) noexcept {
    try {
        std::ofstream metrics(directory + "/metrics.json",
                              std::ios::out | std::ios::binary | std::ios::trunc);
        if (!metrics) {
            SR_LOGW("DEBUG_SR metrics write failed reason=could not open metrics.json");
            return;
        }
        const char* cropNote = rawOutput.empty()
            ? "raw snapshot unavailable"
            : (stats.cropped ? "center crop saved because sr_raw exceeded 60 MP"
                             : "full sr_raw and bicubic outputs saved");
        metrics << std::fixed << std::setprecision(3)
                << "{\n"
                << "  \"inputCapture\": {\"width\": " << captureWidth
                << ", \"height\": " << captureHeight
                << ", \"fileBytes\": " << captureFileBytes << "},\n"
                << "  \"inputSr\": {\"width\": " << roi.width
                << ", \"height\": " << roi.height << "},\n"
                << "  \"roi\": {\"x\": " << roi.x
                << ", \"y\": " << roi.y
                << ", \"width\": " << roi.width
                << ", \"height\": " << roi.height << "},\n"
                << "  \"srRaw\": {\"width\": " << rawOutput.cols
                << ", \"height\": " << rawOutput.rows
                << ", \"debugCenterCrop\": " << (stats.cropped ? "true" : "false")
                << ", \"cropX\": " << stats.crop.x
                << ", \"cropY\": " << stats.crop.y
                << ", \"savedWidth\": " << stats.crop.width
                << ", \"savedHeight\": " << stats.crop.height
                << ", \"cropNote\": \"" << cropNote << "\"},\n"
                << "  \"bicubicSame\": {\"width\": " << stats.crop.width
                << ", \"height\": " << stats.crop.height
                << ", \"cropNote\": \"" << cropNote << "\"},\n"
                << "  \"output\": {\"width\": " << finalOutput.cols
                << ", \"height\": " << finalOutput.rows << "},\n"
                << "  \"scale\": " << scale << ",\n"
                << "  \"tileSize\": " << tileSize << ",\n"
                << "  \"overlap\": " << overlap << ",\n"
                << "  \"zoomRatio\": " << zoomRatio << ",\n"
                << "  \"tilesProcessed\": " << tilesProcessed << ",\n"
                << "  \"estimatedWorkingBytes\": " << estimatedMemoryBytes << ",\n"
                << "  \"sharpnessRatio64x64\": {\"min\": " << stats.minRatio
                << ", \"median\": " << stats.medianRatio
                << ", \"p90\": " << stats.p90Ratio
                << ", \"below1_2Percent\": " << stats.belowThresholdPercent
                << ", \"cellCount\": " << stats.cellCount
                << ", \"nativeSRResolutionNoResizeBack\": true"
                << ", \"cellRatiosCsv\": \"sharpness_cells.csv\""
                << ", \"cellRatiosCsvSaved\": " << (stats.cellRatiosCsvSaved ? "true" : "false") << "},\n"
                << "  \"flatRegionNoiseMAD\": {\"lumaMAD\": "
                << stats.flatRegionNoiseMad << ", \"flatCellStdDevThreshold\": "
                << stats.flatRegionStdDevThreshold << ", \"flatCellCount\": "
                << stats.flatRegionCellCount << ", \"flatPixelCount\": "
                << stats.flatRegionPixelCount << ", \"sampleCount\": "
                << stats.flatRegionSampleCount
                << ", \"method\": \"MAD of SR luma minus 3x3 median in 64x64 cells with bicubic luma stddev at or below threshold\"},\n"
                << "  \"edgeHaloProxy\": {\"meanAbsSrMinusBicubicLuma\": "
                << stats.edgeHaloProxyMeanAbsLuma << ", \"medianAbsSrMinusBicubicLuma\": "
                << stats.edgeHaloProxyMedianAbsLuma << ", \"p95AbsSrMinusBicubicLuma\": "
                << stats.edgeHaloProxyP95AbsLuma << ", \"cannyEdgeCount\": "
                << stats.edgeCount << ", \"bandRadiusPx\": "
                << stats.edgeHaloBandRadiusPx << ", \"bandPixelCount\": "
                << stats.edgeBandPixelCount << ", \"sampleCount\": "
                << stats.edgeBandSampleCount
                << ", \"haloOvershootMeanLuma\": " << stats.edgeHaloOvershootMeanLuma
                << ", \"haloOvershootMedianLuma\": " << stats.edgeHaloOvershootMedianLuma
                << ", \"haloOvershootP95Luma\": " << stats.edgeHaloOvershootP95Luma
                << ", \"haloOvershootMaxLuma\": " << stats.edgeHaloOvershootMaxLuma
                << ", \"validEdgeProfiles\": " << stats.edgeHaloProfileCount
                << ", \"endpointOffsetPx\": " << stats.edgeHaloEndpointOffsetPx
                << ", \"method\": \"per-edge maximum SR luma overshoot beyond bicubic endpoint levels 12px from a Canny edge, sampled within +/-8px; these per-edge values are summarized above. Edge-band absolute difference is a separate deviation proxy\"},\n"
                << "  \"tileBoundarySharpness\": {\"boundaryVariance\": "
                << stats.boundaryVariance << ", \"insideTileVariance\": "
                << stats.insideTileVariance << ", \"ratio\": "
                << stats.boundaryToInsideRatio << ", \"deltaPercent\": "
                << stats.boundaryDeltaPercent << ", \"boundaryPixels\": "
                << stats.boundaryPixels << ", \"insidePixels\": "
                << stats.insidePixels << "},\n"
                << "  \"timingsMs\": {\"decode\": " << decodeMs
                << ", \"inference\": " << inferenceMs
                << ", \"debugSnapshot\": " << debugSnapshotMs
                << ", \"debugInputSnapshot\": " << debugInputSnapshotMs
                << ", \"tile\": " << tileMs
                << ", \"post\": " << postMs
                << ", \"composite\": " << compositeMs
                << ", \"jpegEncode\": " << encodeMs
                << ", \"debugArtifactsAsync\": " << debugArtifactsMs
                << ", \"total\": " << totalMs << "}\n"
                << "}\n";
        metrics.flush();
        if (!metrics) {
            SR_LOGW("DEBUG_SR metrics write failed reason=stream error");
            return;
        }
        SR_LOGI("DEBUG_SR metrics saved path=%s", (directory + "/metrics.json").c_str());
    } catch (const std::exception& error) {
        SR_LOGW("DEBUG_SR metrics write failed reason=%s", error.what());
    } catch (...) {
        SR_LOGW("DEBUG_SR metrics write failed reason=unknown exception");
    }
}

bool scheduleDebugArtifactsAsync(
    const std::string& directoryPath,
    cv::Mat inputRoi,
    cv::Mat rawOutput,
    const cv::Mat& finalOutputReference,
    int captureWidth, int captureHeight,
    long long captureFileBytes,
    cv::Rect roi,
    int scale, int tileSize, int overlap,
    float zoomRatio, int tilesProcessed,
    std::uint64_t estimatedMemoryBytes,
    double decodeMs, double inferenceMs,
    double debugSnapshotMs, double debugInputSnapshotMs,
    double tileMs, double postMs, double compositeMs,
    double encodeMs, double totalMs) noexcept {
    try {
        std::string directory(directoryPath);
        cv::Mat finalOutput(finalOutputReference);
        std::thread worker(
            [directory = std::move(directory),
             inputRoi = std::move(inputRoi),
             rawOutput = std::move(rawOutput),
             finalOutput = std::move(finalOutput),
             captureWidth, captureHeight, captureFileBytes, roi,
             scale, tileSize, overlap, zoomRatio, tilesProcessed,
             estimatedMemoryBytes, decodeMs, inferenceMs,
             debugSnapshotMs, debugInputSnapshotMs, tileMs, postMs, compositeMs,
             encodeMs, totalMs]() mutable {
                const auto debugStart = std::chrono::steady_clock::now();
                SrDebugStats stats;
                try {
                    zoomforge::SuperResConfig config;
                    config.scale = scale;
                    config.tileSize = tileSize;
                    config.overlap = overlap;
                    stats = writeDebugInputArtifacts(
                        directory, inputRoi, rawOutput, zoomRatio, config);
                    safeWriteDebugPng(directory + "/final.png", finalOutput,
                                      "final.png");
                } catch (const cv::Exception& error) {
                    SR_LOGW("DEBUG_SR asynchronous artifact write failed without affecting capture: %s",
                            error.what());
                } catch (const std::exception& error) {
                    SR_LOGW("DEBUG_SR asynchronous artifact write failed without affecting capture: %s",
                            error.what());
                } catch (...) {
                    SR_LOGW("DEBUG_SR asynchronous artifact write failed without affecting capture: unknown exception");
                }
                const double debugArtifactsMs = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - debugStart).count();
                writeDebugMetricsJson(
                    directory, captureWidth, captureHeight, captureFileBytes,
                    roi, rawOutput, finalOutput, scale, tileSize, overlap,
                    zoomRatio, tilesProcessed, estimatedMemoryBytes,
                    decodeMs, inferenceMs, debugSnapshotMs,
                    debugInputSnapshotMs, tileMs, postMs, compositeMs,
                    encodeMs, debugArtifactsMs, totalMs, stats);
                SR_LOGI("DEBUG_SR asynchronous artifacts completed directory=%s durationMs=%.3f",
                        directory.c_str(), debugArtifactsMs);
            });
        try {
            worker.detach();
        } catch (const std::exception& error) {
            SR_LOGW("DEBUG_SR worker detach failed; joining diagnostics worker reason=%s",
                    error.what());
            if (worker.joinable()) {
                try { worker.join(); } catch (...) {}
            }
            return false;
        }
        SR_LOGI("DEBUG_SR asynchronous artifact save scheduled path=%s",
                directoryPath.c_str());
        return true;
    } catch (const std::exception& error) {
        SR_LOGW("DEBUG_SR asynchronous artifact save could not be scheduled: %s",
                error.what());
    } catch (...) {
        SR_LOGW("DEBUG_SR asynchronous artifact save could not be scheduled: unknown exception");
    }
    return false;
}

bool shouldRetrySuperResOnCpu(const std::string& error) {
    const auto contains = [&error](const char* needle) {
        const size_t needleLength = std::char_traits<char>::length(needle);
        return std::search(error.begin(), error.end(), needle, needle + needleLength,
            [](unsigned char lhs, unsigned char rhs) {
                return std::tolower(lhs) == std::tolower(rhs);
            }) != error.end();
    };
    // CPU retry cannot fix model/configuration errors and can worsen memory
    // pressure. Match memory diagnostics case-insensitively across OpenCV and
    // NCNN error formats before deciding to retry.
    return !contains("pixel guard") &&
           !contains("output scale") &&
           !contains("model output") &&
           !contains("configured model scale") &&
           !contains("invalid super-resolution") &&
           !contains("invalid input") &&
           !contains("out of memory") &&
           !contains("insufficient memory") &&
           !contains("failed to allocate") &&
           !contains("allocation failed") &&
           !contains("bad_alloc") &&
           !contains("bad alloc");
}

double laplacianVariance(const cv::Mat& bgr) {
    try {
        if (bgr.empty() || bgr.type() != CV_8UC3) return -1.0;
        cv::Mat gray;
        cv::cvtColor(bgr, gray, cv::COLOR_BGR2GRAY);
        cv::Mat laplacian;
        cv::Laplacian(gray, laplacian, CV_64F, 3);
        cv::Scalar mean;
        cv::Scalar deviation;
        cv::meanStdDev(laplacian, mean, deviation);
        const double variance = deviation[0] * deviation[0];
        return std::isfinite(variance) ? variance : -1.0;
    } catch (...) {
        return -1.0;
    }
}

}  // namespace

namespace zoomforge {

class RealBurstPipeline : public BurstPipeline {
public:
    RealBurstPipeline() = default;

    ~RealBurstPipeline() override {
        shutdownSuperRes();
        std::lock_guard<std::mutex> lock(mutex_);
        images_.clear();
        jobs_.clear();
    }

    int32_t submitBurst(int32_t width, int32_t height,
                        const std::vector<BurstFrameRef>& frames,
                        int32_t referenceFrameIndex) override {
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            setError("YUV 4:2:0 dimensions must be positive and even");
            return -1;
        }
        if (frames.empty()) {
            setError("empty burst");
            return -1;
        }
        if (referenceFrameIndex < -1 ||
            referenceFrameIndex >= static_cast<int32_t>(frames.size())) {
            setError("reference frame index is outside the submitted burst");
            return -1;
        }

        const int chromaWidth = width / 2;
        const int chromaHeight = height / 2;
        std::unique_ptr<StoredJob> job;
        const auto nativePlaneCopyStart = std::chrono::steady_clock::now();
        std::uint64_t copiedPlaneBytes = 0;

        try {
            job = std::make_unique<StoredJob>();
            job->width = width;
            job->height = height;
            job->referenceFrameIndex = referenceFrameIndex;
            job->frames.reserve(frames.size());
            for (const BurstFrameRef& frame : frames) {
                size_t yRequired = 0;
                size_t uRequired = 0;
                size_t vRequired = 0;
                if (frame.width != width || frame.height != height) {
                    setError("FRAME_SIZE_MISMATCH: frame dimensions do not match burst dimensions");
                    return -1;
                }
                if (!frame.yPlane || !frame.uPlane || !frame.vPlane ||
                    !requiredPlaneBytes(height, width, frame.yStride,
                                        frame.yPixelStride, yRequired) ||
                    !requiredPlaneBytes(chromaHeight, chromaWidth, frame.uStride,
                                        frame.uPixelStride, uRequired) ||
                    !requiredPlaneBytes(chromaHeight, chromaWidth, frame.vStride,
                                        frame.vPixelStride, vRequired) ||
                    frame.yBytes < yRequired || frame.uBytes < uRequired ||
                    frame.vBytes < vRequired) {
                    setError("invalid or truncated YUV plane");
                    return -1;
                }

                StoredFrame stored;
                stored.yStride = frame.yStride;
                stored.yPixelStride = frame.yPixelStride;
                stored.uStride = frame.uStride;
                stored.uPixelStride = frame.uPixelStride;
                stored.vStride = frame.vStride;
                stored.vPixelStride = frame.vPixelStride;
                stored.width = frame.width;
                stored.height = frame.height;
                stored.timestampNs = frame.timestampNs;
                stored.exposureTimeNs = frame.exposureTimeNs;
                stored.sensitivityIso = frame.sensitivityIso;
                stored.frameDurationNs = frame.frameDurationNs;
                stored.sharpnessScore = frame.sharpnessScore;
                stored.y.assign(frame.yPlane, frame.yPlane + yRequired);
                stored.u.assign(frame.uPlane, frame.uPlane + uRequired);
                stored.v.assign(frame.vPlane, frame.vPlane + vRequired);
                copiedPlaneBytes += static_cast<std::uint64_t>(yRequired) +
                                    static_cast<std::uint64_t>(uRequired) +
                                    static_cast<std::uint64_t>(vRequired);
                job->frames.push_back(std::move(stored));
            }
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying burst planes");
            return -1;
        } catch (const std::exception& error) {
            setError(std::string("burst frame copy failed: ") + error.what());
            return -1;
        } catch (...) {
            setError("burst frame copy failed with an unknown exception");
            return -1;
        }

        const double nativePlaneCopyMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - nativePlaneCopyStart).count();
        const int32_t jobId = nextJobId_.fetch_add(1, std::memory_order_relaxed);
        job->jobId = jobId;
        SR_LOGI("burst stored jobId=%d dimensions=%dx%d frames=%zu referenceIndex=%d "
                "nativePlaneCopyMs=%.3f nativeYuvBytes=%llu",
                jobId, width, height, frames.size(), referenceFrameIndex,
                nativePlaneCopyMs, static_cast<unsigned long long>(copiedPlaneBytes));
        for (size_t index = 0; index < frames.size(); ++index) {
            const BurstFrameRef& frame = frames[index];
            SR_LOGI("burst frame metadata index=%zu timestampNs=%lld dimensions=%dx%d "
                    "exposureNs=%lld iso=%d frameDurationNs=%lld sharpness=%.3f "
                    "strides=Y:%d/%d,U:%d/%d,V:%d/%d",
                    index, static_cast<long long>(frame.timestampNs), frame.width, frame.height,
                    static_cast<long long>(frame.exposureTimeNs), frame.sensitivityIso,
                    static_cast<long long>(frame.frameDurationNs), frame.sharpnessScore,
                    frame.yStride, frame.yPixelStride, frame.uStride, frame.uPixelStride,
                    frame.vStride, frame.vPixelStride);
        }
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        } catch (const std::bad_alloc&) {
            setError("out of memory while registering burst job");
            return -1;
        } catch (const std::exception& error) {
            setError(std::string("could not register burst job: ") + error.what());
            return -1;
        }

        ZF_LOG("submitBurst: jobId=%d frames=%d %dx%d (+%lld ms)",
               jobId, static_cast<int>(frames.size()), width, height,
               static_cast<long long>(elapsedMs()));
        return jobId;
    }

    NativeImageHandle bitmapToHandle(const uint8_t* rgbaPixels,
                                     int32_t width,
                                     int32_t height,
                                     int32_t stride) override {
        if (!rgbaPixels || width <= 0 || height <= 0 || stride <= 0 ||
            static_cast<int64_t>(stride) < static_cast<int64_t>(width) * 4) {
            setError("invalid bitmap params");
            return 0;
        }
        try {
            cv::Mat rgba(height, width, CV_8UC4,
                         const_cast<uint8_t*>(rgbaPixels), static_cast<size_t>(stride));
            cv::Mat bgr;
            cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
            auto buffer = std::make_shared<std::vector<uint8_t>>(
                bgr.data, bgr.data + bgr.total() * bgr.elemSize());
            const NativeImageHandle handle =
                nextHandle_.fetch_add(1, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lock(mutex_);
            images_[handle] = std::move(buffer);
            return handle;
        } catch (const cv::Exception& error) {
            setError(std::string("bitmap conversion failed: ") + error.what());
            return 0;
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying bitmap");
            return 0;
        }
    }

    void freeImage(NativeImageHandle handle) override {
        std::lock_guard<std::mutex> lock(mutex_);
        images_.erase(handle);
    }

    int32_t alignAndMerge(int32_t jobId, AlignMergeResult& outResult) override {
        outResult = AlignMergeResult{};
        outResult.jobId = jobId;
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            auto it = jobs_.find(jobId);
            if (it == jobs_.end()) {
                setError("job not found: " + std::to_string(jobId));
                outResult.fallbackReason = 2;
                outResult.error = "job not found: " + std::to_string(jobId);
                return -1;
            }
            job = std::move(it->second);
            jobs_.erase(it);
        }

        outResult.framesInput = static_cast<int32_t>(job->frames.size());
        const auto conversionStart = std::chrono::steady_clock::now();
        std::vector<cv::Mat> framesBgr;
        std::vector<int> convertedFrameIndices;
        try {
            framesBgr.reserve(job->frames.size());
            convertedFrameIndices.reserve(job->frames.size());
            for (size_t frameIndex = 0; frameIndex < job->frames.size(); ++frameIndex) {
                const StoredFrame& frame = job->frames[frameIndex];
                try {
                    cv::Mat bgr = yuv420ToBgr(
                        frame.y.data(), frame.u.data(), frame.v.data(),
                        frame.width, frame.height,
                        frame.yStride, frame.yPixelStride,
                        frame.uStride, frame.uPixelStride,
                        frame.vStride, frame.vPixelStride);
                    if (!bgr.empty()) {
                        framesBgr.push_back(std::move(bgr));
                        convertedFrameIndices.push_back(static_cast<int>(frameIndex));
                    }
                } catch (const cv::Exception& error) {
                    SR_LOGW("YUV conversion skipped frame=%zu: %s", frameIndex, error.what());
                }
            }
        } catch (const std::bad_alloc&) {
            outResult.fallbackReason = 2;
            outResult.error = "out of memory while converting burst frames";
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        } catch (const std::exception& error) {
            outResult.fallbackReason = 2;
            outResult.error = std::string("burst frame conversion failed: ") + error.what();
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        }
        const double conversionMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - conversionStart).count();
        SR_LOGI("burst stage jobId=%d stage=yuv-to-bgr frames=%zu dimensions=%dx%d elapsedMs=%.3f",
                jobId, framesBgr.size(), job->width, job->height, conversionMs);

        if (framesBgr.empty()) {
            outResult.error = "all frames failed YUV->BGR";
            outResult.fallbackReason = 2;
            setError(outResult.error);
            return -1;
        }

        AlignConfig alignConfig;
        if (job->referenceFrameIndex >= 0) {
            const auto reference = std::find(
                convertedFrameIndices.begin(), convertedFrameIndices.end(),
                job->referenceFrameIndex);
            if (reference != convertedFrameIndices.end()) {
                alignConfig.referenceFrameIndex = static_cast<int>(
                    std::distance(convertedFrameIndices.begin(), reference));
            } else {
                SR_LOGW("requested reference frame=%d was not converted; native sharpness selection will be used",
                        job->referenceFrameIndex);
            }
        }

        MergeResult merge;
        try {
            merge = zoomforge::alignAndMerge(framesBgr, alignConfig);
        } catch (const cv::Exception& error) {
            outResult.error = std::string("align/merge OpenCV exception: ") + error.what();
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        } catch (const std::bad_alloc&) {
            outResult.error = "out of memory during burst alignment/merge";
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        } catch (const std::exception& error) {
            outResult.error = std::string("align/merge exception: ") + error.what();
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        } catch (...) {
            outResult.error = "align/merge failed with an unknown exception";
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        }
        if (merge.merged.empty() || merge.merged.type() != CV_8UC3 ||
            merge.merged.cols <= 0 || merge.merged.rows <= 0) {
            outResult.error = merge.error.empty()
                ? "alignment produced no valid CV_8UC3 image" : merge.error;
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        }

        outResult.framesAligned = merge.framesAligned;
        outResult.fallbackReason = merge.fallbackReason;
        outResult.totalMs = conversionMs + merge.timings.totalMs;
        outResult.error = merge.error;
        SR_LOGI("burst stages jobId=%d referenceIndex=%d framesInput=%d framesAligned=%d "
                "conversionMs=%.3f sharpnessMs=%.3f alignMs=%.3f mergeMs=%.3f "
                "nativeTotalMs=%.3f",
                jobId, merge.referenceFrameIndex, merge.framesInput, merge.framesAligned,
                conversionMs, merge.timings.sharpnessMs, merge.timings.alignMs,
                merge.timings.mergeMs, outResult.totalMs);
        const size_t mergedFrames = job->frames.size();
        job->merged = merge.merged;
        job->frames.clear();
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        } catch (const std::bad_alloc&) {
            outResult.error = "out of memory while registering merged image for export";
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed before result registration reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        } catch (const std::exception& error) {
            outResult.error = std::string("could not register merged image: ") + error.what();
            outResult.fallbackReason = 2;
            setError(outResult.error);
            ZF_LOG("alignAndMerge: jobId=%d failed before result registration reason=%s",
                   jobId, outResult.error.c_str());
            return -1;
        }
        SR_LOGI("merged bitmap ready job=%d %dx%d",
                jobId, merge.merged.cols, merge.merged.rows);
        ZF_LOG("alignAndMerge: jobId=%d stored merged=%dx%d framesAligned=%d "
               "releasedFrames=%zu mergeMs=%.3f",
               jobId, merge.merged.cols, merge.merged.rows,
               outResult.framesAligned, mergedFrames, outResult.totalMs);
        setError("");
        return 0;
    }

    int32_t getMergedBitmapDimensions(int32_t jobId,
                                      int32_t& outWidth,
                                      int32_t& outHeight) override {
        std::lock_guard<std::mutex> lock(mutex_);
        const auto it = jobs_.find(jobId);
        if (it == jobs_.end() || it->second->merged.empty()) {
            setError("no merged bitmap for job " + std::to_string(jobId));
            return -1;
        }
        const cv::Mat& merged = it->second->merged;
        if (merged.type() != CV_8UC3 || merged.cols <= 0 || merged.rows <= 0) {
            setError("merged bitmap has invalid dimensions or pixel format");
            return -1;
        }
        outWidth = merged.cols;
        outHeight = merged.rows;
        return 0;
    }

    int32_t copyMergedBitmapRgba(int32_t jobId,
                                 uint8_t* destination,
                                 size_t destinationCapacity,
                                 size_t destinationStride,
                                 int32_t expectedWidth,
                                 int32_t expectedHeight) override {
        const size_t maxSize = std::numeric_limits<size_t>::max();
        if (!destination || expectedWidth <= 0 || expectedHeight <= 0 ||
            static_cast<size_t>(expectedWidth) > maxSize / 4) {
            setError("invalid destination for merged bitmap export");
            return -1;
        }
        const size_t rowBytes = static_cast<size_t>(expectedWidth) * 4;
        if (destinationStride < rowBytes || destinationStride == 0 ||
            static_cast<size_t>(expectedHeight) > destinationCapacity / destinationStride) {
            setError("merged bitmap destination stride/capacity is too small");
            return -1;
        }

        cv::Mat merged;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                setError("no merged bitmap for job " + std::to_string(jobId));
                return -1;
            }
            merged = it->second->merged;
        }
        if (merged.type() != CV_8UC3 || merged.cols != expectedWidth ||
            merged.rows != expectedHeight) {
            setError("merged bitmap dimensions changed during export");
            return -1;
        }

        try {
            for (int32_t y = 0; y < expectedHeight; ++y) {
                const cv::Vec3b* sourceRow = merged.ptr<cv::Vec3b>(y);
                uint8_t* destinationRow = destination +
                    static_cast<size_t>(y) * destinationStride;
                for (int32_t x = 0; x < expectedWidth; ++x) {
                    const cv::Vec3b& bgr = sourceRow[x];
                    const size_t offset = static_cast<size_t>(x) * 4;
                    destinationRow[offset] = bgr[2];
                    destinationRow[offset + 1] = bgr[1];
                    destinationRow[offset + 2] = bgr[0];
                    destinationRow[offset + 3] = 255;
                }
            }
            return 0;
        } catch (const cv::Exception& error) {
            setError(std::string("bitmap pixel copy failed: ") + error.what());
            return -1;
        } catch (const std::bad_alloc&) {
            setError("out of memory while copying bitmap pixels");
            return -1;
        } catch (const std::exception& error) {
            setError(std::string("bitmap pixel copy exception: ") + error.what());
            return -1;
        }
    }

    int32_t exportMergedImageFile(int32_t jobId,
                                  const std::string& outputPath,
                                  int32_t jpegQuality,
                                  int32_t rotationDegrees,
                                  bool mirrorHorizontally,
                                  MergedImageFileResult& outResult) override {
        outResult = MergedImageFileResult{};
        const auto totalStart = std::chrono::steady_clock::now();
        std::string temporaryOutputPath;
        const auto fail = [this, &outResult, &temporaryOutputPath, &totalStart](
                              const std::string& reason) -> int32_t {
            outResult.ok = false;
            outResult.error = reason.empty() ? "merged image export failed" : reason;
            outResult.totalMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - totalStart).count();
            if (!temporaryOutputPath.empty()) std::remove(temporaryOutputPath.c_str());
            setError(outResult.error);
            ZF_LOG("exportMergedImageFile failed reason=%s", outResult.error.c_str());
            return -1;
        };

        if (jobId < 0 || outputPath.empty() || jpegQuality < 1 || jpegQuality > 100) {
            return fail("invalid merged-image export job/path/JPEG quality");
        }
        const int rotation = ((rotationDegrees % 360) + 360) % 360;
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) {
            return fail("merged-image export rotation must be 0, 90, 180, or 270 degrees");
        }

        cv::Mat merged;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto it = jobs_.find(jobId);
            if (it == jobs_.end() || !it->second || it->second->merged.empty()) {
                return fail("no merged bitmap for job " + std::to_string(jobId));
            }
            merged = it->second->merged;
        }
        if (merged.type() != CV_8UC3 || merged.cols <= 0 || merged.rows <= 0) {
            return fail("merged image has invalid dimensions or pixel format");
        }

        try {
            cv::Mat oriented;
            switch (rotation) {
                case 90:
                    cv::rotate(merged, oriented, cv::ROTATE_90_CLOCKWISE);
                    break;
                case 180:
                    cv::rotate(merged, oriented, cv::ROTATE_180);
                    break;
                case 270:
                    cv::rotate(merged, oriented, cv::ROTATE_90_COUNTERCLOCKWISE);
                    break;
                default:
                    oriented = merged;
                    break;
            }
            if (mirrorHorizontally) {
                cv::Mat mirrored;
                cv::flip(oriented, mirrored, 1);
                oriented = std::move(mirrored);
            }
            if (oriented.empty() || oriented.type() != CV_8UC3) {
                return fail("could not orient merged image for JPEG export");
            }

            temporaryOutputPath = outputPath + ".tmp.jpg";
            std::remove(temporaryOutputPath.c_str());
            const std::vector<int> jpegOptions = {
                cv::IMWRITE_JPEG_QUALITY, jpegQuality
            };
            const auto encodeStart = std::chrono::steady_clock::now();
            if (!cv::imwrite(temporaryOutputPath, oriented, jpegOptions)) {
                return fail("OpenCV could not encode merged JPEG");
            }
            const long long temporaryBytes = fileSizeOrMinusOne(temporaryOutputPath);
            if (temporaryBytes <= 0) {
                return fail("merged JPEG encoder produced an empty output file");
            }
            if (std::rename(temporaryOutputPath.c_str(), outputPath.c_str()) != 0) {
                return fail("could not atomically publish merged JPEG");
            }
            temporaryOutputPath.clear();
            const long long outputBytes = fileSizeOrMinusOne(outputPath);
            if (outputBytes <= 0) {
                std::remove(outputPath.c_str());
                return fail("published merged JPEG is missing or empty");
            }

            outResult.ok = true;
            outResult.width = oriented.cols;
            outResult.height = oriented.rows;
            outResult.bytes = static_cast<std::int64_t>(outputBytes);
            outResult.totalMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - totalStart).count();
            outResult.error.clear();
            setError("");
            ZF_LOG("exportMergedImageFile: jobId=%d output=%dx%d rotation=%d mirrored=%d "
                   "jpegQuality=%d encodeMs=%.3f totalMs=%.3f bytes=%lld path=%s",
                   jobId, outResult.width, outResult.height, rotation,
                   mirrorHorizontally ? 1 : 0, jpegQuality,
                   std::chrono::duration<double, std::milli>(
                       std::chrono::steady_clock::now() - encodeStart).count(),
                   outResult.totalMs, static_cast<long long>(outResult.bytes),
                   outputPath.c_str());
            return 0;
        } catch (const cv::Exception& error) {
            return fail(std::string("OpenCV merged-image export failed: ") + error.what());
        } catch (const std::bad_alloc&) {
            return fail("out of memory while exporting merged image");
        } catch (const std::exception& error) {
            return fail(std::string("merged-image export exception: ") + error.what());
        } catch (...) {
            return fail("merged-image export failed with an unknown exception");
        }
    }

    int32_t initSuperRes(const std::string& modelDir,
                         const std::string& paramName,
                         const std::string& binName,
                         const SuperResConfig& cfg) override {
        std::lock_guard<std::mutex> lock(srMutex_);
        const std::string paramPath = modelDir + "/" + paramName;
        const std::string binPath = modelDir + "/" + binName;
        SR_LOGI("init requested modelDir=%s param=%s bytes=%lld bin=%s bytes=%lld "
                "input=%s output=%s scale=%d tile=%d overlap=%d threads=%d "
                "useGpu=%d maxOutputPixels=%llu",
                modelDir.c_str(), paramPath.c_str(), fileSizeOrMinusOne(paramPath),
                binPath.c_str(), fileSizeOrMinusOne(binPath),
                cfg.inputBlobName.c_str(), cfg.outputBlobName.c_str(), cfg.scale,
                cfg.tileSize, cfg.overlap, cfg.numThreads, cfg.useGpu ? 1 : 0,
                static_cast<unsigned long long>(cfg.maxOutputPixels));
        if (!srEngine_) srEngine_ = createSuperResEngine();
        if (!srEngine_) {
            setError("createSuperResEngine() returned null");
            SR_LOGE("init failed: createSuperResEngine() returned null");
            return -1;
        }

        try {
            const int32_t result = srEngine_->init(modelDir, paramName, binName, cfg);
            if (result != 0) {
                const std::string reason = srEngine_->lastError();
                setError("SR init failed: " + reason);
                SR_LOGE("init failed model=%s reason=%s", paramName.c_str(), reason.c_str());
                return -1;
            }
            srConfig_ = cfg;
            srModelDir_ = modelDir;
            srParamName_ = paramName;
            srBinName_ = binName;
            setError("");
            SR_LOGI("init ready model=%s backend=%s scale=%d tile=%d overlap=%d "
                    "maxOutputPixels=%llu",
                    paramName.c_str(), cfg.useGpu ? "vulkan-requested" : "cpu",
                    cfg.scale, cfg.tileSize, cfg.overlap,
                    static_cast<unsigned long long>(cfg.maxOutputPixels));
            return 0;
        } catch (const std::exception& error) {
            const std::string reason = std::string("SR init exception: ") + error.what();
            setError(reason);
            SR_LOGE("init exception model=%s reason=%s", paramName.c_str(), reason.c_str());
            return -1;
        }
    }

    int32_t runSuperResolution(int32_t jobId,
                               SuperResResult& outResult) override {
        std::unique_ptr<StoredJob> job;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            const auto it = jobs_.find(jobId);
            if (it == jobs_.end() || it->second->merged.empty()) {
                const std::string reason = "no merged image for job " + std::to_string(jobId);
                setError(reason);
                outResult.error = reason;
                SR_LOGE("fallback job=%d reason=%s", jobId, reason.c_str());
                return -1;
            }
            job = std::move(it->second);
            jobs_.erase(it);
        }

        SuperResResult result;
        bool initialized = false;
        {
            // Serialize with init/shutdown; the NCNN net and its allocators
            // must not be destroyed while inference is running.
            std::lock_guard<std::mutex> lock(srMutex_);
            initialized = srEngine_ && srEngine_->isInitialized();
            if (initialized) {
                SR_LOGI("inference start job=%d input=%dx%d model=%s backend=%s "
                        "scale=%d tile=%d overlap=%d maxOutputPixels=%llu",
                        jobId, job->merged.cols, job->merged.rows,
                        srParamName_.c_str(),
                        srConfig_.useGpu ? "vulkan-requested" : "cpu",
                        srConfig_.scale, srConfig_.tileSize, srConfig_.overlap,
                        static_cast<unsigned long long>(srConfig_.maxOutputPixels));
                try {
                    result = srEngine_->process(job->merged, srConfig_);
                } catch (const std::bad_alloc&) {
                    result.error = "out of memory during SR inference";
                } catch (const std::exception& error) {
                    result.error = std::string("SR inference exception: ") + error.what();
                }

                if (!result.ok && srConfig_.useGpu &&
                    shouldRetrySuperResOnCpu(result.error)) {
                    const std::string gpuError = result.error.empty()
                        ? "Vulkan inference failed without details" : result.error;
                    SR_LOGW("Vulkan inference failed for job=%d: %s; retrying on CPU",
                            jobId, gpuError.c_str());
                    const SuperResConfig cpuConfig = [&]() {
                        SuperResConfig copy = srConfig_;
                        copy.useGpu = false;
                        return copy;
                    }();
                    try {
                        srEngine_->shutdown();
                        const int32_t cpuInit = srEngine_->init(
                            srModelDir_, srParamName_, srBinName_, cpuConfig);
                        if (cpuInit != 0) {
                            result.error = "Vulkan inference failed: " + gpuError +
                                "; CPU initialization failed: " + srEngine_->lastError();
                        } else {
                            srConfig_ = cpuConfig;
                            SuperResResult cpuResult = srEngine_->process(
                                job->merged, srConfig_);
                            if (cpuResult.ok) {
                                result = std::move(cpuResult);
                                SR_LOGW("CPU retry succeeded for job=%d tiles=%d "
                                        "totalMs=%.2f",
                                        jobId, result.tilesProcessed, result.totalMs);
                            } else {
                                const std::string cpuError = cpuResult.error.empty()
                                    ? "CPU inference failed without details" : cpuResult.error;
                                result.error = "Vulkan inference failed: " + gpuError +
                                    "; CPU retry failed: " + cpuError;
                                result.backend = "ncnn-cpu";
                            }
                        }
                    } catch (const std::bad_alloc&) {
                        result.error = "Vulkan inference failed: " + gpuError +
                            "; out of memory during CPU retry";
                        result.backend = "ncnn-cpu";
                    } catch (const std::exception& error) {
                        result.error = "Vulkan inference failed: " + gpuError +
                            "; CPU retry exception: " + error.what();
                        result.backend = "ncnn-cpu";
                    }
                }
            }
        }

        if (!initialized) {
            outResult.error = "super-resolution engine not initialised";
            outResult.backend = "none";
            setError(outResult.error);
            SR_LOGE("fallback job=%d input=%dx%d reason=%s; keeping merged image",
                    jobId, job->merged.cols, job->merged.rows, outResult.error.c_str());
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }
        if (!result.ok) {
            outResult = std::move(result);
            if (outResult.error.empty()) outResult.error = "super-resolution failed";
            setError(outResult.error);
            SR_LOGE("fallback job=%d input=%dx%d reason=%s; keeping merged image",
                    jobId, job->merged.cols, job->merged.rows, outResult.error.c_str());
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
            return -1;
        }

        job->merged = result.output;
        SR_LOGI("inference succeeded job=%d backend=%s input=%dx%d output=%dx%d "
                "tiles=%d totalMs=%.2f tileMs=%.2f postMs=%.2f",
                jobId, result.backend.c_str(),
                job->width, job->height, job->merged.cols, job->merged.rows,
                result.tilesProcessed, result.totalMs, result.tileMs, result.postMs);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_[jobId] = std::move(job);
        }
        setError("");
        outResult = std::move(result);
        return 0;
    }

    int32_t runSuperResolutionFile(
        const std::string& inputPath,
        const std::string& outputPath,
        std::uint64_t maxOutputPixels,
        bool debugSr,
        const std::string& debugDirectory,
        float zoomRatio,
        ImageFileSuperResResult& outResult) override {
        outResult = ImageFileSuperResResult{};
        const auto totalStart = std::chrono::steady_clock::now();
        const bool debugEnabled = debugSr && !debugDirectory.empty();
        if (debugSr && debugDirectory.empty()) {
            SR_LOGW("DEBUG_SR disabled for this capture reason=debug directory unavailable");
        }
        double decodeMs = 0.0;
        double compositeMs = 0.0;
        double debugSnapshotMs = 0.0;
        double debugInputSnapshotMs = 0.0;
        std::uint64_t estimatedMemoryBytes = 0;
        const long long captureFileBytes = fileSizeOrMinusOne(inputPath);
        std::string temporaryOutputPath;
        const auto fail = [this, &outResult, &temporaryOutputPath](
                              const std::string& reason) -> int32_t {
            outResult.ok = false;
            outResult.error = reason.empty() ? "ImageCapture SR failed" : reason;
            if (!temporaryOutputPath.empty()) std::remove(temporaryOutputPath.c_str());
            setError(outResult.error);
            SR_LOGE("capture-file SR failed reason=%s", outResult.error.c_str());
            return -1;
        };

        if (inputPath.empty() || outputPath.empty() || inputPath == outputPath) {
            return fail("invalid ImageCapture SR input/output path");
        }
        if (maxOutputPixels == 0) {
            return fail("ImageCapture SR output-pixel budget is zero");
        }

        try {
            // OpenCV applies EXIF orientation by default; the output JPEG is
            // written with normalized pixels and no huge Android Bitmap.
            const auto decodeStart = std::chrono::steady_clock::now();
            cv::Mat image = cv::imread(inputPath, cv::IMREAD_COLOR);
            decodeMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - decodeStart).count();
            if (image.empty() || image.type() != CV_8UC3 ||
                image.cols <= 0 || image.rows <= 0) {
                return fail("could not decode full-resolution ImageCapture JPEG");
            }
            outResult.inputWidth = image.cols;
            outResult.inputHeight = image.rows;
            outResult.fileOutputWidth = image.cols;
            outResult.fileOutputHeight = image.rows;

            SuperResConfig baseConfig;
            {
                std::lock_guard<std::mutex> lock(srMutex_);
                if (!srEngine_ || !srEngine_->isInitialized()) {
                    return fail("super-resolution engine not initialised");
                }
                baseConfig = srConfig_;
            }
            baseConfig.DEBUG_SR = debugEnabled;
            const std::uint64_t outputBudget = std::min(
                maxOutputPixels, baseConfig.maxOutputPixels);
            SuperResRoi roi;
            if (!superResCenteredRoiWithinOutputLimit(
                    image.cols, image.rows, baseConfig.scale, outputBudget, roi)) {
                return fail("could not compute a safe ImageCapture SR ROI");
            }
            const cv::Rect roiRect(roi.x, roi.y, roi.width, roi.height);
            if (roiRect.x < 0 || roiRect.y < 0 ||
                roiRect.x > image.cols - roiRect.width ||
                roiRect.y > image.rows - roiRect.height) {
                return fail("computed ImageCapture SR ROI is outside the decoded image");
            }
            outResult.roiX = roi.x;
            outResult.roiY = roi.y;
            outResult.roiWidth = roi.width;
            outResult.roiHeight = roi.height;

            SR_LOGI("pipeline input source=ImageCapture dimensions=%dx%d captureFileBytes=%lld "
                    "zoomRatio=%.3f decodedOrientationApplied=true inferenceROI=%d,%d,%d,%d "
                    "scale=%d tileSize=%d overlap=%d outputBudget=%llu "
                    "preInferenceDownscale=false DEBUG_SR=%s debugDirectory=%s",
                    image.cols, image.rows, captureFileBytes, zoomRatio,
                    roi.x, roi.y, roi.width, roi.height,
                    baseConfig.scale, baseConfig.tileSize, baseConfig.overlap,
                    static_cast<unsigned long long>(outputBudget),
                    debugEnabled ? "true" : "false",
                    debugEnabled ? debugDirectory.c_str() : "disabled");

            cv::Mat sourceRoi = image(roiRect);
            cv::Mat debugInputSnapshot;
            if (debugEnabled) {
                const auto inputSnapshotStart = std::chrono::steady_clock::now();
                try {
                    // Preserve the original ROI before compositing mutates the
                    // full-resolution image. PNG encoding/analysis is deferred
                    // to the background diagnostics worker after capture save.
                    debugInputSnapshot = sourceRoi.clone();
                    if (debugInputSnapshot.empty()) {
                        SR_LOGW("DEBUG_SR input snapshot unavailable reason=clone returned empty");
                    }
                } catch (const cv::Exception& error) {
                    SR_LOGW("DEBUG_SR input snapshot unavailable reason=%s", error.what());
                } catch (const std::exception& error) {
                    SR_LOGW("DEBUG_SR input snapshot unavailable reason=%s", error.what());
                } catch (...) {
                    SR_LOGW("DEBUG_SR input snapshot unavailable reason=unknown exception");
                }
                debugInputSnapshotMs = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - inputSnapshotStart).count();
            }
            const double sharpnessBefore = laplacianVariance(sourceRoi);
            SuperResResult srResult;
            {
                // Serialize inference with init/shutdown. The file decode and
                // ROI math happen outside this lock; the engine remains alive
                // until both Vulkan and CPU retry paths finish.
                std::lock_guard<std::mutex> lock(srMutex_);
                if (!srEngine_ || !srEngine_->isInitialized()) {
                    return fail("super-resolution engine shut down before capture inference");
                }
                SuperResConfig processConfig = srConfig_;
                processConfig.maxOutputPixels = std::min(
                    outputBudget, processConfig.maxOutputPixels);
                processConfig.DEBUG_SR = debugEnabled;
                try {
                    srResult = srEngine_->process(sourceRoi, processConfig);
                } catch (const std::bad_alloc&) {
                    srResult.error = "out of memory during capture ROI inference";
                } catch (const std::exception& error) {
                    srResult.error = std::string("capture ROI inference exception: ") + error.what();
                }

                if (!srResult.ok && processConfig.useGpu &&
                    shouldRetrySuperResOnCpu(srResult.error)) {
                    const std::string gpuError = srResult.error.empty()
                        ? "Vulkan capture ROI inference failed without details"
                        : srResult.error;
                    SR_LOGW("Vulkan capture ROI inference failed: %s; retrying on CPU",
                            gpuError.c_str());
                    SuperResConfig cpuInitConfig = srConfig_;
                    cpuInitConfig.useGpu = false;
                    cpuInitConfig.DEBUG_SR = debugEnabled;
                    try {
                        srEngine_->shutdown();
                        const int32_t cpuInit = srEngine_->init(
                            srModelDir_, srParamName_, srBinName_, cpuInitConfig);
                        if (cpuInit != 0) {
                            srResult.error = "Vulkan inference failed: " + gpuError +
                                "; CPU initialization failed: " + srEngine_->lastError();
                        } else {
                            srConfig_ = cpuInitConfig;
                            SuperResConfig cpuProcessConfig = cpuInitConfig;
                            cpuProcessConfig.maxOutputPixels = std::min(
                                outputBudget, cpuProcessConfig.maxOutputPixels);
                            cpuProcessConfig.DEBUG_SR = debugEnabled;
                            SuperResResult cpuResult = srEngine_->process(
                                sourceRoi, cpuProcessConfig);
                            if (cpuResult.ok) {
                                srResult = std::move(cpuResult);
                            } else {
                                const std::string cpuError = cpuResult.error.empty()
                                    ? "CPU capture ROI inference failed without details"
                                    : cpuResult.error;
                                srResult.error = "Vulkan inference failed: " + gpuError +
                                    "; CPU retry failed: " + cpuError;
                                srResult.backend = "ncnn-cpu";
                            }
                        }
                    } catch (const std::bad_alloc&) {
                        srResult.error = "Vulkan inference failed: " + gpuError +
                            "; out of memory during CPU capture retry";
                        srResult.backend = "ncnn-cpu";
                    } catch (const std::exception& error) {
                        srResult.error = "Vulkan inference failed: " + gpuError +
                            "; CPU capture retry exception: " + error.what();
                        srResult.backend = "ncnn-cpu";
                    }
                }
            }
            debugSnapshotMs = srResult.debugSnapshotMs;
            if (!srResult.ok || srResult.output.empty()) {
                const std::string reason = srResult.error.empty()
                    ? "NCNN returned no capture ROI output" : srResult.error;
                return fail(reason);
            }
            if (srResult.output.type() != CV_8UC3 ||
                srResult.output.cols != static_cast<int64_t>(roi.width) * baseConfig.scale ||
                srResult.output.rows != static_cast<int64_t>(roi.height) * baseConfig.scale) {
                return fail("NCNN capture ROI output dimensions do not match the x4 model contract");
            }
            outResult.modelOutputWidth = srResult.output.cols;
            outResult.modelOutputHeight = srResult.output.rows;
            outResult.tilesProcessed = srResult.tilesProcessed;
            outResult.tileMs = srResult.tileMs;
            outResult.backend = srResult.backend;

            if (debugEnabled) {
                estimatedMemoryBytes = estimateDebugWorkingBytes(
                    image, sourceRoi, srResult.rawOutput,
                    baseConfig.tileSize, baseConfig.scale, true);
            }

            // Strategy: full-resolution ImageCapture + centered, x4 SR ROI.
            // The model input remains native-resolution (never downscaled).
            // Downsample only the enhanced ROI to its original location to
            // composite a full-FOV, source-resolution JPEG without allocating
            // the prohibited 12,288x16,384 (201 MP) full-frame output.
            const auto compositeStart = std::chrono::steady_clock::now();
            cv::Mat enhancedAtSourceSize;
            cv::resize(srResult.output, enhancedAtSourceSize,
                       cv::Size(roi.width, roi.height), 0.0, 0.0,
                       cv::INTER_AREA);
            if (enhancedAtSourceSize.empty() ||
                enhancedAtSourceSize.size() != sourceRoi.size() ||
                enhancedAtSourceSize.type() != CV_8UC3) {
                return fail("could not resample enhanced ROI for full-frame composition");
            }
            const int featherWidth = std::max(
                1, std::min(48, std::min(roi.width, roi.height) / 4));
            for (int y = 0; y < roi.height; ++y) {
                cv::Vec3b* destination = sourceRoi.ptr<cv::Vec3b>(y);
                const cv::Vec3b* enhanced = enhancedAtSourceSize.ptr<cv::Vec3b>(y);
                for (int x = 0; x < roi.width; ++x) {
                    const int edgeDistance = std::min(
                        std::min(x, roi.width - 1 - x),
                        std::min(y, roi.height - 1 - y));
                    float alpha = 0.80f;
                    if (edgeDistance < featherWidth) {
                        const float t = static_cast<float>(edgeDistance) /
                            static_cast<float>(featherWidth);
                        const float smooth = t * t * (3.0f - 2.0f * t);
                        alpha *= smooth;
                    }
                    const cv::Vec3b original = destination[x];
                    for (int channel = 0; channel < 3; ++channel) {
                        destination[x][channel] = cv::saturate_cast<uint8_t>(
                            original[channel] * (1.0f - alpha) +
                            enhanced[x][channel] * alpha);
                    }
                }
            }
            const double sharpnessAfter = laplacianVariance(sourceRoi);
            const double sharpnessRatio = sharpnessBefore > 0.0
                ? sharpnessAfter / sharpnessBefore : -1.0;
            SR_LOGI("sharpness composite ROI=%dx%d comparison=%dx%d "
                    "laplacianVarianceBefore=%.4f laplacianVarianceAfter=%.4f "
                    "afterBeforeRatio=%.4f",
                    roi.width, roi.height, roi.width, roi.height,
                    sharpnessBefore, sharpnessAfter, sharpnessRatio);
            compositeMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - compositeStart).count();

            const auto encodeStart = std::chrono::steady_clock::now();
            temporaryOutputPath = outputPath + ".tmp.jpg";
            std::remove(temporaryOutputPath.c_str());
            const std::vector<int> jpegOptions = {
                cv::IMWRITE_JPEG_QUALITY, 95
            };
            if (!cv::imwrite(temporaryOutputPath, image, jpegOptions)) {
                return fail("OpenCV could not encode the enhanced capture JPEG");
            }
            if (std::rename(temporaryOutputPath.c_str(), outputPath.c_str()) != 0) {
                return fail("could not publish the enhanced capture JPEG");
            }
            temporaryOutputPath.clear();
            outResult.encodeMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - encodeStart).count();
            outResult.totalMs = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - totalStart).count();
            outResult.ok = true;
            outResult.error.clear();
            setError("");
            SR_LOGI("capture-file SR stage timings decodeMs=%.3f inferenceMs=%.3f "
                    "debugSnapshotMs=%.3f debugInputSnapshotMs=%.3f "
                    "tileMs=%.3f postMs=%.3f compositeMs=%.3f "
                    "jpegEncodeMs=%.3f debugArtifacts=%s totalMs=%.3f "
                    "estimatedWorkingBytes=%llu",
                    decodeMs, srResult.totalMs, debugSnapshotMs,
                    debugInputSnapshotMs, srResult.tileMs,
                    srResult.postMs, compositeMs, outResult.encodeMs,
                    debugEnabled ? "scheduled-async" : "disabled",
                    outResult.totalMs,
                    static_cast<unsigned long long>(estimatedMemoryBytes));
            if (debugEnabled) {
                const bool scheduled = scheduleDebugArtifactsAsync(
                    debugDirectory, std::move(debugInputSnapshot),
                    std::move(srResult.rawOutput), image,
                    outResult.inputWidth, outResult.inputHeight,
                    captureFileBytes, roiRect,
                    baseConfig.scale, baseConfig.tileSize, baseConfig.overlap,
                    zoomRatio, outResult.tilesProcessed, estimatedMemoryBytes,
                    decodeMs, srResult.totalMs, debugSnapshotMs,
                    debugInputSnapshotMs, srResult.tileMs,
                    srResult.postMs, compositeMs, outResult.encodeMs,
                    outResult.totalMs);
                if (!scheduled) {
                    SR_LOGW("DEBUG_SR artifacts were not scheduled; capture output is unaffected");
                }
            }
            SR_LOGI("capture-file SR completed source=ImageCapture input=%dx%d "
                    "roi=%d,%d,%d,%d scale=%d modelOutput=%dx%d fileOutput=%dx%d "
                    "strategy=center-ROI-composited-to-full-frame tiles=%d "
                    "backend=%s tileMs=%.3f encodeMs=%.3f totalMs=%.3f "
                    "bytes=%lld path=%s",
                    outResult.inputWidth, outResult.inputHeight,
                    outResult.roiX, outResult.roiY,
                    outResult.roiWidth, outResult.roiHeight,
                    baseConfig.scale, outResult.modelOutputWidth,
                    outResult.modelOutputHeight, outResult.fileOutputWidth,
                    outResult.fileOutputHeight, outResult.tilesProcessed,
                    outResult.backend.c_str(), outResult.tileMs,
                    outResult.encodeMs, outResult.totalMs,
                    fileSizeOrMinusOne(outputPath), outputPath.c_str());
            return 0;
        } catch (const cv::Exception& error) {
            return fail(std::string("OpenCV capture-file pipeline failed: ") + error.what());
        } catch (const std::bad_alloc&) {
            return fail("out of memory during capture-file super-resolution");
        } catch (const std::exception& error) {
            return fail(std::string("capture-file super-resolution failed: ") + error.what());
        } catch (...) {
            return fail("capture-file super-resolution failed with an unknown exception");
        }
    }

    void shutdownSuperRes() override {
        std::lock_guard<std::mutex> lock(srMutex_);
        if (srEngine_) {
            srEngine_->shutdown();
            srEngine_.reset();
        }
        srConfig_ = SuperResConfig{};
        srModelDir_.clear();
        srParamName_.clear();
        srBinName_.clear();
        SR_LOGI("super-resolution engine shut down");
    }

    void releaseJob(int32_t jobId) override {
        std::lock_guard<std::mutex> lock(mutex_);
        jobs_.erase(jobId);
    }

    std::string lastError() const override {
        return BurstPipeline::lastError();
    }

private:
    struct StoredFrame {
        int32_t yStride = 0;
        int32_t yPixelStride = 1;
        int32_t uStride = 0;
        int32_t uPixelStride = 1;
        int32_t vStride = 0;
        int32_t vPixelStride = 1;
        int64_t timestampNs = 0;
        int32_t width = 0;
        int32_t height = 0;
        int64_t exposureTimeNs = 0;
        int32_t sensitivityIso = 0;
        int64_t frameDurationNs = 0;
        double sharpnessScore = 0.0;
        std::vector<uint8_t> y;
        std::vector<uint8_t> u;
        std::vector<uint8_t> v;
    };

    struct StoredJob {
        int32_t jobId = -1;
        int32_t width = 0;
        int32_t height = 0;
        int32_t referenceFrameIndex = -1;
        std::vector<StoredFrame> frames;
        cv::Mat merged;            // CV_8UC3 BGR, replaced by SR output on success
    };

    int64_t elapsedMs() const {
        using SteadyClock = std::chrono::steady_clock;
        static const auto start = SteadyClock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(
            SteadyClock::now() - start).count();
    }

    mutable std::mutex mutex_;
    mutable std::mutex srMutex_;
    std::unordered_map<int32_t, std::unique_ptr<StoredJob>> jobs_;
    std::unordered_map<NativeImageHandle,
                       std::shared_ptr<std::vector<uint8_t>>> images_;
    std::atomic<int32_t> nextJobId_{0};
    std::atomic<NativeImageHandle> nextHandle_{1};
    std::unique_ptr<SuperResEngine> srEngine_;
    SuperResConfig srConfig_;
    std::string srModelDir_;
    std::string srParamName_;
    std::string srBinName_;
};

std::unique_ptr<BurstPipeline> createPipeline() {
    return std::make_unique<RealBurstPipeline>();
}

}  // namespace zoomforge
