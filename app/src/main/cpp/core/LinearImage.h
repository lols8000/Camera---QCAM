#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace fireraw::core {

enum class CfaPattern : int32_t {
    RGGB = 0,
    GRBG = 1,
    GBRG = 2,
    BGGR = 3
};

struct RawFrameMetadata {
    int32_t width = 0;
    int32_t height = 0;
    int32_t rowStrideBytes = 0;
    float blackLevel[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    float whiteLevel = 1023.0f;
    CfaPattern cfaPattern = CfaPattern::RGGB;
    float awbGains[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    int32_t iso = 100;
    int64_t exposureTimeNs = 0;
};

/**
 * Scene-referred linear float32 image buffer used for demosaicing,
 * color matrix calibration, and AgX tone mapping.
 */
struct LinearImage {
    int32_t width = 0;
    int32_t height = 0;
    int32_t channels = 3;
    std::vector<float> pixels;

    LinearImage() = default;
    LinearImage(int32_t w, int32_t h, int32_t ch = 3)
        : width(w), height(h), channels(ch), pixels(static_cast<size_t>(w) * h * ch, 0.0f) {}

    [[nodiscard]] size_t memoryBytes() const noexcept {
        return pixels.size() * sizeof(float);
    }

    [[nodiscard]] bool empty() const noexcept {
        return width <= 0 || height <= 0 || pixels.empty();
    }
};

/**
 * Computes a fast green-channel Laplacian variance + diagonal Sobel gradient sharpness metric
 * on a 16-bit RAW_SENSOR buffer across the center 50% ROI, strictly respecting the camera's
 * Bayer CFA layout (RGGB, GRBG, GBRG, BGGR) so motion-blurred frames are cleanly identified
 * and discarded (< 75% of sharpest reference).
 */
inline double computeRawCenterSharpness(
    const uint16_t* rawData,
    int32_t width,
    int32_t height,
    int32_t stridePixels,
    CfaPattern cfa = CfaPattern::RGGB
) {
    if (!rawData || width < 16 || height < 16 || stridePixels < width) {
        return 0.0;
    }

    // In RGGB (0) and BGGR (3), Green sits at (even+1, even) and (even, even+1).
    // In GRBG (1) and GBRG (2), Green sits at (even, even) and (even+1, even+1).
    const int32_t greenXOffRow0 = (cfa == CfaPattern::RGGB || cfa == CfaPattern::BGGR) ? 1 : 0;

    // Center 50% ROI aligned to even Bayer quads
    const int32_t xStart = ((width * 25) / 100) & ~1;
    const int32_t xEnd = ((width * 75) / 100) & ~1;
    const int32_t yStart = ((height * 25) / 100) & ~1;
    const int32_t yEnd = ((height * 75) / 100) & ~1;

    double sumEnergy = 0.0;
    uint64_t count = 0;

    for (int32_t y = std::max(2, yStart); y < std::min(height - 3, yEnd); y += 4) {
        const uint16_t* rowM2 = rawData + static_cast<size_t>(y - 2) * stridePixels;
        const uint16_t* rowM1 = rawData + static_cast<size_t>(y - 1) * stridePixels;
        const uint16_t* row0 = rawData + static_cast<size_t>(y) * stridePixels;
        const uint16_t* rowP1 = rawData + static_cast<size_t>(y + 1) * stridePixels;
        const uint16_t* rowP2 = rawData + static_cast<size_t>(y + 2) * stridePixels;

        for (int32_t x = std::max(2, xStart); x < std::min(width - 3, xEnd); x += 4) {
            const int32_t gx = x + greenXOffRow0;
            // 1. Same-phase green Laplacian (stride 2)
            const double gc = static_cast<double>(row0[gx]);
            const double lap = 4.0 * gc
                - static_cast<double>(row0[gx - 2])
                - static_cast<double>(row0[gx + 2])
                - static_cast<double>(rowM2[gx])
                - static_cast<double>(rowP2[gx]);

            // 2. Nearest-neighbor diagonal green Sobel gradient (all 4 diagonal neighbors are Green!)
            const double gTL = static_cast<double>(rowM1[gx - 1]);
            const double gTR = static_cast<double>(rowM1[gx + 1]);
            const double gBL = static_cast<double>(rowP1[gx - 1]);
            const double gBR = static_cast<double>(rowP1[gx + 1]);
            const double d1 = gBR - gTL;
            const double d2 = gBL - gTR;
            const double sobelSq = d1 * d1 + d2 * d2;

            sumEnergy += 0.35 * (lap * lap) + 0.65 * sobelSq;
            ++count;
        }
    }

    return count > 0 ? (sumEnergy / static_cast<double>(count)) : 0.0;
}

/**
 * Computes center Laplacian sharpness on an 8-bit luminance plane (YUV_420_888 Y channel).
 */
inline double computeLumaCenterSharpness(
    const uint8_t* yPlane,
    int32_t width,
    int32_t height,
    int32_t rowStride
) {
    if (!yPlane || width < 16 || height < 16 || rowStride < width) {
        return 0.0;
    }

    const int32_t xStart = (width * 25) / 100;
    const int32_t xEnd = (width * 75) / 100;
    const int32_t yStart = (height * 25) / 100;
    const int32_t yEnd = (height * 75) / 100;

    double sumSq = 0.0;
    uint64_t count = 0;

    for (int32_t y = std::max(1, yStart); y < std::min(height - 1, yEnd); y += 2) {
        const uint8_t* rowPrev = yPlane + static_cast<size_t>(y - 1) * rowStride;
        const uint8_t* rowCurr = yPlane + static_cast<size_t>(y) * rowStride;
        const uint8_t* rowNext = yPlane + static_cast<size_t>(y + 1) * rowStride;

        for (int32_t x = std::max(1, xStart); x < std::min(width - 1, xEnd); x += 2) {
            const double lap = 4.0 * static_cast<double>(rowCurr[x])
                - static_cast<double>(rowCurr[x - 1])
                - static_cast<double>(rowCurr[x + 1])
                - static_cast<double>(rowPrev[x])
                - static_cast<double>(rowNext[x]);
            sumSq += lap * lap;
            ++count;
        }
    }

    return count > 0 ? (sumSq / static_cast<double>(count)) : 0.0;
}

}  // namespace fireraw::core
