#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "ColorScience.h"
#include "DemosaicMalvarNeon.h"
#include "LinearImage.h"
#include "WorkerPool.h"
#include "YCbCrDenoiser.h"

namespace fireraw::core {

struct RawProcessParams {
    int32_t width = 0;             // Effective (possibly cropped) RAW width, even
    int32_t height = 0;            // Effective (possibly cropped) RAW height, even
    int32_t cropX = 0;             // Even X offset into full sensor buffer
    int32_t cropY = 0;             // Even Y offset into full sensor buffer
    int32_t fullSensorWidth = 0;   // Full sensor active array width (0 => width)
    int32_t fullSensorHeight = 0;  // Full sensor active array height (0 => height)
    int32_t targetWidth = 0;       // Pre-rotation upscaled output width (0 => same as width)
    int32_t targetHeight = 0;      // Pre-rotation upscaled output height (0 => same as height)
    int32_t rowStrideBytes = 0;
    CfaPattern cfa = CfaPattern::RGGB;
    ColorProfile colorProfile = ColorProfile::NATURAL;
    float blackLevel[4] = {64.0f, 64.0f, 64.0f, 64.0f}; // Indexed by (y & 1)*2 + (x & 1)
    float whiteLevel = 1023.0f;
    float neutralColorPoint[3] = {0.0f, 0.0f, 0.0f};
    bool hasNeutralColorPoint = false;
    float colorCorrectionGains[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    bool hasColorCorrectionGains = false;

    // Dual-Illuminant Adobe DNG Calibration
    int32_t illuminant1 = 0;
    int32_t illuminant2 = 0;
    float forwardMatrix[9] = {0};      // ForwardMatrix1
    bool hasForwardMatrix = false;
    float forwardMatrix2[9] = {0};     // ForwardMatrix2
    bool hasForwardMatrix2 = false;
    float colorTransform[9] = {0};     // ColorTransform1
    bool hasColorTransform = false;
    float colorTransform2[9] = {0};    // ColorTransform2
    bool hasColorTransform2 = false;
    float calibrationTransform1[9] = {0};
    bool hasCalibrationTransform1 = false;
    float calibrationTransform2[9] = {0};
    bool hasCalibrationTransform2 = false;

    // Lens Shading Correction Map (Android Camera2 4-channel [R, Ge, Go, B] row-major grid)
    const float* lscMap = nullptr;
    int32_t lscCols = 0;
    int32_t lscRows = 0;

    int32_t iso = 100;
    bool isNightMode = false;
    float framesMergedEffective = 1.0f;
    int32_t postRawSensitivityBoost = 100; // 100 = 1.0x
    float appliedAutoEvBiasStops = 0.0f;   // e.g. -0.5 EV -> compensated by 2^(+0.5)
    int32_t rotationDegrees = 0;           // 0, 90, 180, 270 clockwise
    bool mirrorHorizontal = false;         // True for front camera selfie mirroring (in final upright coordinates)
    bool isFrontCamera = false;            // True for front-facing sensors (enables conservative front chroma & CCM damping)
    float lumaSharpenAmount = 0.52f;       // Surgical fine-radius (3x3, ~0.9px) Y-only USM with min/max overshoot clamp
    float chromaDenoiseOverride = -1.0f;   // < 0 uses adaptive ISO/mode strength
    float lumaDenoiseOverride = -1.0f;     // < 0 uses adaptive ISO/mode strength
    bool skipDenoiseAndSharpen = false;    // Used by 3-stage debug_01_single_raw.jpg
    bool enableBlackPointDehaze = false;   // Disabled by default so shadows/faces are never darkened
    int32_t workerThreads = 4;
};

struct LinearLumaStats {
    float min = 0.0f;
    float p005 = 0.0f;
    float p01 = 0.0f;
    float p50 = 0.0f;
    float p99 = 0.0f;
    float p995 = 0.0f;
    float max = 0.0f;
    float appliedBlackAnchor = 0.0f;
};

struct PostToneMapLumaStats {
    float p01 = 0.0f;
    float p50 = 0.0f;
    float p99 = 0.0f;
};

struct FinalJpegYStats {
    int32_t min = 0;
    int32_t p01 = 0;
    int32_t p05 = 0;
    int32_t p50 = 0;
    int32_t p95 = 0;
    int32_t p99 = 0;
    int32_t max = 0;
    float mean = 0.0f;
    float stdDev = 0.0f;
};

struct ProcessedPipelineStats {
    float chromaDenoiseStrength = 0.0f;
    float lumaDenoiseStrength = 0.0f;
    float lumaSigmaRange = 0.0f;
    float chromaSigmaRange = 0.0f;
    float effectiveSharpenAmount = 0.0f;
    float effectiveCoringThreshold = 0.0f;
    float estimatedCctKelvin = 5500.0f;
    float interpWeight1 = 1.0f;
    bool usedDualIlluminant = false;
    bool appliedLscMap = false;
    int32_t appliedColorProfileId = 0;
    float appliedContrast = 1.18f;
    float appliedClarity = 0.14f;
    float appliedVibrance = 1.10f;
    float appliedSaturation = 1.04f;
    float frontCcmDampFactor = 0.0f;
    float sharpnessFinal = 0.0f;
    Mat3 finalCamToLinSrgb{};
    float tDemosaicMs = 0.0f;          // Fused LSC+WB + Malvar 5x5 + CCM + Luminance ToneMap + sRGB LUT
    float tColorAgxMs = 0.0f;          // Kept for compatibility (0 when fused into tDemosaicMs)
    float tDenoiseMs = 0.0f;           // Fast half-res chroma + optional high-ISO luma denoise
    float tClarityMs = 0.0f;           // Fast 1/8-res luminance local microcontrast (clarity)
    float tUpscaleAndQuantMs = 0.0f;   // Optional Catmull-Rom zoom upscale + 3x3 Y-USM + Rotate/Mirror
    LinearLumaStats linearStats{};
    PostToneMapLumaStats postToneMapStats{};
    FinalJpegYStats finalJpegY{};
};

struct ProcessedArgbOutput {
    int32_t width = 0;
    int32_t height = 0;
    std::vector<uint32_t> argbPixels; // 0xAARRGGBB
    ProcessedPipelineStats stats{};
};

inline FinalJpegYStats computeFinalJpegYStatsU8_4x4(
    const std::vector<uint8_t>& srgbU8,
    int32_t width,
    int32_t height
) {
    FinalJpegYStats out{};
    if (width <= 0 || height <= 0 || srgbU8.size() < static_cast<size_t>(width) * height * 3) {
        return out;
    }

    std::array<uint32_t, 256> hist{};
    const int32_t step = (width >= 64 && height >= 64) ? 4 : 1;
    int32_t minY = 255;
    int32_t maxY = 0;
    uint64_t total = 0;

    double sumY = 0.0;
    double sumY2 = 0.0;

    for (int32_t y = 0; y < height; y += step) {
        const uint8_t* row = srgbU8.data() + static_cast<size_t>(y) * width * 3;
        for (int32_t x = 0; x < width; x += step) {
            const float r8 = static_cast<float>(row[x * 3 + 0]);
            const float g8 = static_cast<float>(row[x * 3 + 1]);
            const float b8 = static_cast<float>(row[x * 3 + 2]);
            const float yf = 0.2126f * r8 + 0.7152f * g8 + 0.0722f * b8;
            const int32_t y8 = std::clamp(static_cast<int32_t>(yf + 0.5f), 0, 255);
            minY = std::min(minY, y8);
            maxY = std::max(maxY, y8);
            hist[y8]++;
            sumY += static_cast<double>(yf);
            sumY2 += static_cast<double>(yf) * static_cast<double>(yf);
            total++;
        }
    }

    if (total == 0) return out;
    out.min = minY;
    out.max = maxY;
    const double meanY = sumY / static_cast<double>(total);
    out.mean = static_cast<float>(meanY);
    out.stdDev = static_cast<float>(std::sqrt(std::max(0.0, (sumY2 / static_cast<double>(total)) - meanY * meanY)));

    auto percentile = [&](double frac) -> int32_t {
        const uint64_t target = static_cast<uint64_t>(frac * static_cast<double>(total - 1));
        uint64_t acc = 0;
        for (int32_t i = 0; i < 256; ++i) {
            acc += hist[i];
            if (acc > target) return i;
        }
        return 255;
    };

    out.p01 = percentile(0.01);
    out.p05 = percentile(0.05);
    out.p50 = percentile(0.50);
    out.p95 = percentile(0.95);
    out.p99 = percentile(0.99);
    return out;
}

/**
 * Ultra-fast 1/8-Resolution Local Contrast (Clarity / Microcontrast) operating strictly on
 * display Luminance Y in [0..1] directly over compact uint8_t sRGB:
 *  1. Downsamples Y to lw = max(2, w / 8), lh = max(2, h / 8) (only 510x384 on 4080x3072!).
 *  2. Applies separable 7x7 Gaussian blur ([1,6,15,20,15,6,1]/64) on the 1/8 grid (wide radius).
 *  3. Bilinearly upsamples Y_low on the fly across 4 worker threads and applies:
 *       Y_new = clamp(Y + clarityStrength * (Y - Y_low) * 4 * Y * (1 - Y), 0, 1)
 *     and rescales RGB proportionally (scale = Y_new / max(Y, 1e-4)) so skin hues stay 100% pure!
 */
inline void applyFastLocalClarityU8(
    std::vector<uint8_t>& srgbU8,
    int32_t w,
    int32_t h,
    float clarityStrength,
    bool isMonochrome,
    int32_t workerThreads = 4
) {
    if (clarityStrength <= 1e-4f || w < 16 || h < 16) return;
    if (srgbU8.size() < static_cast<size_t>(w) * h * 3) return;

    const int32_t lw = std::max(2, w / 8);
    const int32_t lh = std::max(2, h / 8);
    std::vector<float> ySmall(static_cast<size_t>(lw) * lh, 0.0f);
    std::vector<float> yTmp(static_cast<size_t>(lw) * lh, 0.0f);

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    auto runParallel = [&](int32_t rows, int32_t stripSize, auto&& fn) {
        getGlobalWorkerPool().parallelForRows(rows, stripSize, threads, fn);
    };

    // 1. Fast 1/8 downsample of luminance Y using 4 evenly-spaced taps per 8x8 block (zero full-res Y plane!)
    constexpr float kInv255 = 1.0f / 255.0f;
    constexpr float kR = 0.2126f * kInv255;
    constexpr float kG = 0.7152f * kInv255;
    constexpr float kB = 0.0722f * kInv255;

    runParallel(lh, 16, [&](int32_t ly0, int32_t ly1) {
        for (int32_t ly = ly0; ly < ly1; ++ly) {
            const int32_t syA = std::min(h - 1, ly * 8 + 2);
            const int32_t syB = std::min(h - 1, ly * 8 + 6);
            const uint8_t* rowA = srgbU8.data() + static_cast<size_t>(syA) * w * 3;
            const uint8_t* rowB = srgbU8.data() + static_cast<size_t>(syB) * w * 3;
            float* dst = ySmall.data() + static_cast<size_t>(ly) * lw;
            for (int32_t lx = 0; lx < lw; ++lx) {
                const int32_t sxA = std::min(w - 1, lx * 8 + 2) * 3;
                const int32_t sxB = std::min(w - 1, lx * 8 + 6) * 3;
                const float y00 = kR * rowA[sxA] + kG * rowA[sxA + 1] + kB * rowA[sxA + 2];
                const float y01 = kR * rowA[sxB] + kG * rowA[sxB + 1] + kB * rowA[sxB + 2];
                const float y10 = kR * rowB[sxA] + kG * rowB[sxA + 1] + kB * rowB[sxA + 2];
                const float y11 = kR * rowB[sxB] + kG * rowB[sxB + 1] + kB * rowB[sxB + 2];
                dst[lx] = 0.25f * (y00 + y01 + y10 + y11);
            }
        }
    });

    // 2. Separable 7x7 Gaussian blur on 1/8 grid ([1, 6, 15, 20, 15, 6, 1] / 64)
    constexpr float kW0 = 20.0f / 64.0f;
    constexpr float kW1 = 15.0f / 64.0f;
    constexpr float kW2 = 6.0f / 64.0f;
    constexpr float kW3 = 1.0f / 64.0f;

    // Horizontal pass: ySmall -> yTmp
    for (int32_t ly = 0; ly < lh; ++ly) {
        const float* src = ySmall.data() + static_cast<size_t>(ly) * lw;
        float* dst = yTmp.data() + static_cast<size_t>(ly) * lw;
        for (int32_t lx = 0; lx < lw; ++lx) {
            const int32_t xm3 = std::max(0, lx - 3);
            const int32_t xm2 = std::max(0, lx - 2);
            const int32_t xm1 = std::max(0, lx - 1);
            const int32_t xp1 = std::min(lw - 1, lx + 1);
            const int32_t xp2 = std::min(lw - 1, lx + 2);
            const int32_t xp3 = std::min(lw - 1, lx + 3);
            dst[lx] = kW0 * src[lx]
                    + kW1 * (src[xm1] + src[xp1])
                    + kW2 * (src[xm2] + src[xp2])
                    + kW3 * (src[xm3] + src[xp3]);
        }
    }

    // Vertical pass: yTmp -> ySmall (now holds blurred Y_low)
    for (int32_t ly = 0; ly < lh; ++ly) {
        const float* rm3 = yTmp.data() + static_cast<size_t>(std::max(0, ly - 3)) * lw;
        const float* rm2 = yTmp.data() + static_cast<size_t>(std::max(0, ly - 2)) * lw;
        const float* rm1 = yTmp.data() + static_cast<size_t>(std::max(0, ly - 1)) * lw;
        const float* r0  = yTmp.data() + static_cast<size_t>(ly) * lw;
        const float* rp1 = yTmp.data() + static_cast<size_t>(std::min(lh - 1, ly + 1)) * lw;
        const float* rp2 = yTmp.data() + static_cast<size_t>(std::min(lh - 1, ly + 2)) * lw;
        const float* rp3 = yTmp.data() + static_cast<size_t>(std::min(lh - 1, ly + 3)) * lw;
        float* dst = ySmall.data() + static_cast<size_t>(ly) * lw;
        for (int32_t lx = 0; lx < lw; ++lx) {
            dst[lx] = kW0 * r0[lx]
                    + kW1 * (rm1[lx] + rp1[lx])
                    + kW2 * (rm2[lx] + rp2[lx])
                    + kW3 * (rm3[lx] + rp3[lx]);
        }
    }

    // 3. Precompute X bilinear lookup table (48 KB for 4080px, stays in L1 cache)
    std::vector<int32_t> x0Lut(static_cast<size_t>(w));
    std::vector<int32_t> x1Lut(static_cast<size_t>(w));
    std::vector<float> wxLut(static_cast<size_t>(w));
    const float scaleX = static_cast<float>(lw - 1) / static_cast<float>(std::max(w - 1, 1));
    const float scaleY = static_cast<float>(lh - 1) / static_cast<float>(std::max(h - 1, 1));
    for (int32_t x = 0; x < w; ++x) {
        const float u = static_cast<float>(x) * scaleX;
        const int32_t i0 = std::min(static_cast<int32_t>(u), lw - 1);
        x0Lut[x] = i0;
        x1Lut[x] = std::min(i0 + 1, lw - 1);
        wxLut[x] = u - static_cast<float>(i0);
    }

    // 4. Parallel full-res bilinear Y_low upsample + luminance-preserving clarity boost
    runParallel(h, 32, [&](int32_t y0, int32_t y1) {
        for (int32_t y = y0; y < y1; ++y) {
            const float v = static_cast<float>(y) * scaleY;
            const int32_t ly0 = std::min(static_cast<int32_t>(v), lh - 1);
            const int32_t ly1 = std::min(ly0 + 1, lh - 1);
            const float wy1 = v - static_cast<float>(ly0);
            const float wy0 = 1.0f - wy1;
            const float* lowRow0 = ySmall.data() + static_cast<size_t>(ly0) * lw;
            const float* lowRow1 = ySmall.data() + static_cast<size_t>(ly1) * lw;
            uint8_t* pxRow = srgbU8.data() + static_cast<size_t>(y) * w * 3;

            if (isMonochrome) {
                for (int32_t x = 0; x < w; ++x) {
                    const float yCur = static_cast<float>(pxRow[x * 3]) * kInv255;
                    const int32_t c0 = x0Lut[x];
                    const int32_t c1 = x1Lut[x];
                    const float wx1 = wxLut[x];
                    const float wx0 = 1.0f - wx1;
                    const float yLow = wy0 * (wx0 * lowRow0[c0] + wx1 * lowRow0[c1])
                                     + wy1 * (wx0 * lowRow1[c0] + wx1 * lowRow1[c1]);
                    const float midtoneMask = 4.0f * yCur * (1.0f - yCur);
                    const float yNew = std::clamp(yCur + clarityStrength * (yCur - yLow) * midtoneMask, 0.0f, 1.0f);
                    const uint8_t out8 = static_cast<uint8_t>(yNew * 255.0f + 0.5f);
                    pxRow[x * 3 + 0] = out8;
                    pxRow[x * 3 + 1] = out8;
                    pxRow[x * 3 + 2] = out8;
                }
            } else {
                for (int32_t x = 0; x < w; ++x) {
                    const float r = static_cast<float>(pxRow[x * 3 + 0]);
                    const float g = static_cast<float>(pxRow[x * 3 + 1]);
                    const float b = static_cast<float>(pxRow[x * 3 + 2]);
                    const float yCur = kR * r + kG * g + kB * b;
                    if (yCur <= 0.004f || yCur >= 0.996f) continue;

                    const int32_t c0 = x0Lut[x];
                    const int32_t c1 = x1Lut[x];
                    const float wx1 = wxLut[x];
                    const float wx0 = 1.0f - wx1;
                    const float yLow = wy0 * (wx0 * lowRow0[c0] + wx1 * lowRow0[c1])
                                     + wy1 * (wx0 * lowRow1[c0] + wx1 * lowRow1[c1]);

                    const float midtoneMask = 4.0f * yCur * (1.0f - yCur);
                    const float yNew = std::clamp(yCur + clarityStrength * (yCur - yLow) * midtoneMask, 0.0f, 1.0f);
                    // Preserve RGB chromatic ratios (scale = Y_new / Y_cur) with gentle cap near dark shadows
                    const float scale = std::clamp(yNew / std::max(yCur, 1e-4f), 0.72f, 1.38f);
                    pxRow[x * 3 + 0] = static_cast<uint8_t>(std::clamp(r * scale + 0.5f, 0.0f, 255.0f));
                    pxRow[x * 3 + 1] = static_cast<uint8_t>(std::clamp(g * scale + 0.5f, 0.0f, 255.0f));
                    pxRow[x * 3 + 2] = static_cast<uint8_t>(std::clamp(b * scale + 0.5f, 0.0f, 255.0f));
                }
            }
        }
    });
}

inline std::vector<float> linearizeRawBayerNormalized(
    const uint8_t* rawBytes,
    size_t rawByteCount,
    const RawProcessParams& params
) {
    const int32_t w = params.width;
    const int32_t h = params.height;
    const int32_t cx = std::max(0, params.cropX) & ~1;
    const int32_t cy = std::max(0, params.cropY) & ~1;
    std::vector<float> linearBayer(static_cast<size_t>(w) * h, 0.0f);
    if (!rawBytes || w <= 0 || h <= 0 || params.rowStrideBytes < (cx + w) * 2) {
        return linearBayer;
    }

    float bl[4];
    float invRange[4];
    for (int phase = 0; phase < 4; ++phase) {
        bl[phase] = params.blackLevel[phase];
        invRange[phase] = 1.0f / std::max(params.whiteLevel - bl[phase], 1.0f);
    }

    std::vector<uint16_t> rowU16(static_cast<size_t>(w));
    const size_t rowBytes = static_cast<size_t>(w) * sizeof(uint16_t);
    const size_t cropXBytes = static_cast<size_t>(cx) * sizeof(uint16_t);
    for (int32_t y = 0; y < h; ++y) {
        const size_t srcOffset = static_cast<size_t>(cy + y) * static_cast<size_t>(params.rowStrideBytes) + cropXBytes;
        if (srcOffset + rowBytes > rawByteCount) break;
        std::memcpy(rowU16.data(), rawBytes + srcOffset, rowBytes);

        float* dstRow = linearBayer.data() + static_cast<size_t>(y) * w;
        const int yPhase = (y & 1) << 1;
        for (int32_t x = 0; x < w; ++x) {
            const int phase = yPhase | (x & 1);
            dstRow[x] = std::max(0.0f, (static_cast<float>(rowU16[x]) - bl[phase]) * invRange[phase]);
        }
    }
    return linearBayer;
}

/**
 * Fused parallel Lens Shading Correction (bilinear 4-channel [R, Ge, Go, B] map) +
 * White Balance + PostRawSensitivityBoost + EV recovery in linear Bayer space.
 * Maps cropped zoom coordinates accurately into full-sensor LSC normalized UVs!
 */
inline bool applyLensShadingWbAndExposureInPlace(
    std::vector<float>& linearBayer,
    const RawProcessParams& params,
    const std::array<float, 3>& wbGains,
    int32_t workerThreads = 4
) {
    const float postRawGain = (params.postRawSensitivityBoost > 0)
        ? (static_cast<float>(params.postRawSensitivityBoost) / 100.0f)
        : 1.0f;
    const float evRecoveryGain = (params.appliedAutoEvBiasStops < -0.01f)
        ? std::pow(2.0f, -params.appliedAutoEvBiasStops)
        : 1.0f;
    const float totalExposureGain = postRawGain * evRecoveryGain;

    float chanGain[4];
    int lscChannelForPhase[4];
    for (int phase = 0; phase < 4; ++phase) {
        const int px = phase & 1;
        const int py = (phase >> 1) & 1;
        const int ch = cfaChannelAt(params.cfa, px, py);
        chanGain[phase] = wbGains[ch] * totalExposureGain;
        // Official Android Camera2 LensShadingMap channel order: [0]=R, [1]=G_even, [2]=G_odd, [3]=B
        // Strictly mapped via CFA layout (NEVER raw Bayer phase index!).
        lscChannelForPhase[phase] = lscChannelForCfaPixel(params.cfa, px, py);
    }

    const int32_t w = params.width;
    const int32_t h = params.height;
    const bool hasValidLsc = (params.lscMap != nullptr && params.lscCols >= 2 && params.lscRows >= 2);

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    auto runParallel = [&](int32_t totalRows, auto&& fn) {
        getGlobalWorkerPool().parallelForRows(totalRows, 32, threads, fn);
    };

    if (!hasValidLsc) {
        runParallel(h, [&](int32_t y0, int32_t y1) {
            for (int32_t y = y0; y < y1; ++y) {
                const int yPhase = (y & 1) << 1;
                const float gEven = chanGain[yPhase | 0];
                const float gOdd  = chanGain[yPhase | 1];
                float* row = linearBayer.data() + static_cast<size_t>(y) * w;
                int32_t x = 0;
                for (; x + 1 < w; x += 2) {
                    row[x]     *= gEven;
                    row[x + 1] *= gOdd;
                }
                if (x < w) row[x] *= gEven;
            }
        });
        return false;
    }

    const int32_t fullW = (params.fullSensorWidth > 0) ? params.fullSensorWidth : (params.cropX + w);
    const int32_t fullH = (params.fullSensorHeight > 0) ? params.fullSensorHeight : (params.cropY + h);
    const int32_t cols = params.lscCols;
    const int32_t rows = params.lscRows;
    const float invFullW = 1.0f / static_cast<float>(std::max(fullW - 1, 1));
    const float invFullH = 1.0f / static_cast<float>(std::max(fullH - 1, 1));
    const float maxColF = static_cast<float>(cols - 1);
    const float maxRowF = static_cast<float>(rows - 1);

    // Precompute X bilinear indices & weights once (only 48 KB for 4080px!)
    std::vector<int32_t> xC0(static_cast<size_t>(w));
    std::vector<int32_t> xC1(static_cast<size_t>(w));
    std::vector<float> xWx1(static_cast<size_t>(w));
    for (int32_t x = 0; x < w; ++x) {
        const float u = std::clamp(static_cast<float>(params.cropX + x) * invFullW, 0.0f, 1.0f) * maxColF;
        const int32_t c0 = std::min(static_cast<int32_t>(u), cols - 1);
        const int32_t c1 = std::min(c0 + 1, cols - 1);
        xC0[x] = c0;
        xC1[x] = c1;
        xWx1[x] = u - static_cast<float>(c0);
    }

    const float* lsc = params.lscMap;

    runParallel(h, [&](int32_t y0, int32_t y1) {
        for (int32_t y = y0; y < y1; ++y) {
            const float v = std::clamp(static_cast<float>(params.cropY + y) * invFullH, 0.0f, 1.0f) * maxRowF;
            const int32_t r0 = std::min(static_cast<int32_t>(v), rows - 1);
            const int32_t r1 = std::min(r0 + 1, rows - 1);
            const float wy1 = v - static_cast<float>(r0);
            const float wy0 = 1.0f - wy1;

            const float* lscRow0 = lsc + static_cast<size_t>(r0) * cols * 4;
            const float* lscRow1 = lsc + static_cast<size_t>(r1) * cols * 4;

            const int yPhase = (y & 1) << 1;
            const float gEven = chanGain[yPhase | 0];
            const float gOdd  = chanGain[yPhase | 1];
            const int chEven  = lscChannelForPhase[yPhase | 0];
            const int chOdd   = lscChannelForPhase[yPhase | 1];

            float* row = linearBayer.data() + static_cast<size_t>(y) * w;
            for (int32_t x = 0; x < w; ++x) {
                const int ch = (x & 1) ? chOdd : chEven;
                const float baseGain = (x & 1) ? gOdd : gEven;
                const int32_t c0 = xC0[x];
                const int32_t c1 = xC1[x];
                const float wx1 = xWx1[x];
                const float wx0 = 1.0f - wx1;

                const float g00 = lscRow0[c0 * 4 + ch];
                const float g01 = lscRow0[c1 * 4 + ch];
                const float g10 = lscRow1[c0 * 4 + ch];
                const float g11 = lscRow1[c1 * 4 + ch];
                const float interp = wy0 * (wx0 * g00 + wx1 * g01) + wy1 * (wx0 * g10 + wx1 * g11);
                const float safeLsc = std::isfinite(interp) ? std::clamp(interp, 0.5f, 6.0f) : 1.0f;

                row[x] *= (baseGain * safeLsc);
            }
        }
    });
    return true;
}

/**
 * Separable Bicubic Catmull-Rom Upscaler directly on compact uint8_t sRGB buffers (for zoomed crops).
 */
inline std::vector<uint8_t> upscaleSrgbU8CatmullRom(
    const std::vector<uint8_t>& srcU8,
    int32_t srcW,
    int32_t srcH,
    int32_t dstW,
    int32_t dstH,
    int32_t workerThreads = 4
) {
    if (dstW <= 0 || dstH <= 0 || (dstW == srcW && dstH == srcH)) {
        return srcU8;
    }

    auto catmullWeights = [](float t, float w[4]) noexcept {
        const float t2 = t * t;
        const float t3 = t2 * t;
        w[0] = -0.5f * t + t2 - 0.5f * t3;
        w[1] = 1.0f - 2.5f * t2 + 1.5f * t3;
        w[2] = 0.5f * t + 2.0f * t2 - 1.5f * t3;
        w[3] = -0.5f * t2 + 0.5f * t3;
    };

    struct Tap4 {
        int32_t idx[4];
        float w[4];
    };

    std::vector<Tap4> xTaps(static_cast<size_t>(dstW));
    const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
    for (int32_t x = 0; x < dstW; ++x) {
        const float sx = (static_cast<float>(x) + 0.5f) * scaleX - 0.5f;
        const int32_t ix = static_cast<int32_t>(std::floor(sx));
        const float fx = sx - static_cast<float>(ix);
        catmullWeights(fx, xTaps[x].w);
        for (int k = 0; k < 4; ++k) xTaps[x].idx[k] = std::clamp(ix + k - 1, 0, srcW - 1);
    }

    std::vector<Tap4> yTaps(static_cast<size_t>(dstH));
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);
    for (int32_t y = 0; y < dstH; ++y) {
        const float sy = (static_cast<float>(y) + 0.5f) * scaleY - 0.5f;
        const int32_t iy = static_cast<int32_t>(std::floor(sy));
        const float fy = sy - static_cast<float>(iy);
        catmullWeights(fy, yTaps[y].w);
        for (int k = 0; k < 4; ++k) yTaps[y].idx[k] = std::clamp(iy + k - 1, 0, srcH - 1);
    }

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    auto runParallel = [&](int32_t rows, auto&& fn) {
        getGlobalWorkerPool().parallelForRows(rows, 32, threads, fn);
    };

    // Pass 1: Horizontal srcW -> dstW
    std::vector<float> tmp(static_cast<size_t>(dstW) * srcH * 3);
    runParallel(srcH, [&](int32_t y0, int32_t y1) {
        for (int32_t y = y0; y < y1; ++y) {
            const uint8_t* srcRow = srcU8.data() + static_cast<size_t>(y) * srcW * 3;
            float* dstRow = tmp.data() + static_cast<size_t>(y) * dstW * 3;
            for (int32_t x = 0; x < dstW; ++x) {
                const auto& tap = xTaps[x];
                float r = 0.0f, g = 0.0f, b = 0.0f;
                for (int k = 0; k < 4; ++k) {
                    const uint8_t* p = srcRow + static_cast<size_t>(tap.idx[k]) * 3;
                    const float wk = tap.w[k];
                    r += static_cast<float>(p[0]) * wk;
                    g += static_cast<float>(p[1]) * wk;
                    b += static_cast<float>(p[2]) * wk;
                }
                dstRow[x * 3 + 0] = r;
                dstRow[x * 3 + 1] = g;
                dstRow[x * 3 + 2] = b;
            }
        }
    });

    // Pass 2: Vertical srcH -> dstH -> packed uint8_t
    std::vector<uint8_t> out(static_cast<size_t>(dstW) * dstH * 3);
    runParallel(dstH, [&](int32_t y0, int32_t y1) {
        for (int32_t y = y0; y < y1; ++y) {
            const auto& tap = yTaps[y];
            const float* r0 = tmp.data() + static_cast<size_t>(tap.idx[0]) * dstW * 3;
            const float* r1 = tmp.data() + static_cast<size_t>(tap.idx[1]) * dstW * 3;
            const float* r2 = tmp.data() + static_cast<size_t>(tap.idx[2]) * dstW * 3;
            const float* r3 = tmp.data() + static_cast<size_t>(tap.idx[3]) * dstW * 3;
            const float w0 = tap.w[0], w1 = tap.w[1], w2 = tap.w[2], w3 = tap.w[3];
            uint8_t* dstRow = out.data() + static_cast<size_t>(y) * dstW * 3;
            const size_t n = static_cast<size_t>(dstW) * 3;
            for (size_t i = 0; i < n; ++i) {
                dstRow[i] = static_cast<uint8_t>(std::clamp(r0[i] * w0 + r1[i] * w1 + r2[i] * w2 + r3[i] * w3 + 0.5f, 0.0f, 255.0f));
            }
        }
    });
    return out;
}

/**
 * Ultra-fast cache-friendly 3-row rolling-window surgical Luminance Unsharp Mask (radius ~1.0 px, 3x3)
 * fused directly with Rotation + Optional Horizontal Mirror + AndroidBitmap RGBA write!
 * ZERO full-frame float luma buffer allocation (only 3 rows = 48 KB per worker in L1 cache!).
 */
template <bool OutputAndroidBitmapRgba>
inline void applySurgicalUsmAndWritePixels(
    const std::vector<uint8_t>& srgbU8,
    int32_t w,
    int32_t h,
    int rot,
    bool mirrorHorizontal,
    float usmAmount,
    float coringThreshold,
    uint32_t* dstPixels,
    int32_t dstStridePixels,
    int32_t workerThreads = 4
) {
    if (!dstPixels || dstStridePixels <= 0 || w <= 0 || h <= 0) return;

    const bool swapDims = (rot == 90 || rot == 270);
    const int32_t outW = swapDims ? h : w;
    const bool applyUsm = (usmAmount > 1e-3f && w >= 3 && h >= 3);
    const float coring255 = coringThreshold * 255.0f;
    constexpr float kMaxDelta255 = 24.0f; // Halo-free cap (~9.4% of 255)

    auto writePixel = [&](int32_t x, int32_t y, uint32_t r8, uint32_t g8, uint32_t b8) noexcept {
        const uint32_t pixel = OutputAndroidBitmapRgba
            ? (0xFF000000u | (b8 << 16) | (g8 << 8) | r8)
            : (0xFF000000u | (r8 << 16) | (g8 << 8) | b8);

        int32_t dx = x;
        int32_t dy = y;
        if (rot == 90) {
            dx = h - 1 - y;
            dy = x;
        } else if (rot == 180) {
            dx = w - 1 - x;
            dy = h - 1 - y;
        } else if (rot == 270) {
            dx = y;
            dy = w - 1 - x;
        }
        if (mirrorHorizontal) {
            dx = outW - 1 - dx;
        }
        dstPixels[static_cast<size_t>(dy) * dstStridePixels + dx] = pixel;
    };

    auto computeRowLuma = [&](int32_t y, float* dstLuma) noexcept {
        const uint8_t* row = srgbU8.data() + static_cast<size_t>(std::clamp(y, 0, h - 1)) * w * 3;
        for (int32_t x = 0; x < w; ++x) {
            dstLuma[x] = 0.2126f * row[x * 3 + 0] + 0.7152f * row[x * 3 + 1] + 0.0722f * row[x * 3 + 2];
        }
    };

    auto runRange = [&](int32_t y0, int32_t y1) {
        if (!applyUsm) {
            for (int32_t y = y0; y < y1; ++y) {
                const uint8_t* row = srgbU8.data() + static_cast<size_t>(y) * w * 3;
                for (int32_t x = 0; x < w; ++x) {
                    writePixel(x, y, row[x * 3 + 0], row[x * 3 + 1], row[x * 3 + 2]);
                }
            }
            return;
        }

        // 3-row rolling L1-cache luma window (3 * w * 4 bytes <= 48 KB!)
        std::vector<float> buf0(static_cast<size_t>(w));
        std::vector<float> buf1(static_cast<size_t>(w));
        std::vector<float> buf2(static_cast<size_t>(w));
        float* rowPrev = buf0.data();
        float* rowCurr = buf1.data();
        float* rowNext = buf2.data();

        computeRowLuma(y0 - 1, rowPrev);
        computeRowLuma(y0, rowCurr);

        for (int32_t y = y0; y < y1; ++y) {
            computeRowLuma(y + 1, rowNext);
            const uint8_t* row = srgbU8.data() + static_cast<size_t>(y) * w * 3;

            // Left border pixel (no USM)
            writePixel(0, y, row[0], row[1], row[2]);

            for (int32_t x = 1; x < w - 1; ++x) {
                const float p00 = rowPrev[x - 1];
                const float p01 = rowPrev[x];
                const float p02 = rowPrev[x + 1];
                const float p10 = rowCurr[x - 1];
                const float yc  = rowCurr[x];
                const float p12 = rowCurr[x + 1];
                const float p20 = rowNext[x - 1];
                const float p21 = rowNext[x];
                const float p22 = rowNext[x + 1];

                // Fine-radius (~0.9 px) 3x3 Gaussian blur on luminance Y
                const float blur = (
                    p00 + 2.0f * p01 + p02 +
                    2.0f * p10 + 4.0f * yc + 2.0f * p12 +
                    p20 + 2.0f * p21 + p22
                ) * (1.0f / 16.0f);

                const float detail = yc - blur;
                const float absDetail = std::abs(detail);
                uint32_t r8 = row[x * 3 + 0];
                uint32_t g8 = row[x * 3 + 1];
                uint32_t b8 = row[x * 3 + 2];

                if (absDetail > coring255) {
                    const float cored = std::copysign(absDetail - coring255, detail);
                    // Gentle shadow protection (below ~12/255) so deep noise isn't amplified
                    const float t = std::clamp((yc - 12.0f) / 36.0f, 0.0f, 1.0f);
                    const float shadowMask = t * t * (3.0f - 2.0f * t);
                    // Highlight halo guard (taper above ~230/255)
                    const float hiMask = 1.0f - 0.65f * smoothstep01(225.0f, 252.0f, yc);

                    // True 3x3 neighborhood min/max overshoot clamping -> ZERO white/dark halos around text!
                    const float yMin = std::min(
                        std::min(std::min(p00, p01), std::min(p02, p10)),
                        std::min(std::min(yc, p12), std::min(std::min(p20, p21), p22))
                    );
                    const float yMax = std::max(
                        std::max(std::max(p00, p01), std::max(p02, p10)),
                        std::max(std::max(yc, p12), std::max(std::max(p20, p21), p22))
                    );
                    constexpr float kSoftOvershoot255 = 1.5f;
                    const float yTarget = yc + cored * usmAmount * shadowMask * hiMask;
                    const float yClamped = std::clamp(
                        yTarget,
                        std::max(0.0f, yMin - kSoftOvershoot255),
                        std::min(255.0f, yMax + kSoftOvershoot255)
                    );
                    const float deltaY = std::clamp(yClamped - yc, -kMaxDelta255, kMaxDelta255);
                    r8 = static_cast<uint32_t>(std::clamp(static_cast<float>(r8) + deltaY + 0.5f, 0.0f, 255.0f));
                    g8 = static_cast<uint32_t>(std::clamp(static_cast<float>(g8) + deltaY + 0.5f, 0.0f, 255.0f));
                    b8 = static_cast<uint32_t>(std::clamp(static_cast<float>(b8) + deltaY + 0.5f, 0.0f, 255.0f));
                }
                writePixel(x, y, r8, g8, b8);
            }

            // Right border pixel (no USM)
            const int32_t lastX = w - 1;
            writePixel(lastX, y, row[lastX * 3 + 0], row[lastX * 3 + 1], row[lastX * 3 + 2]);

            // Roll pointers for next row
            float* tmp = rowPrev;
            rowPrev = rowCurr;
            rowCurr = rowNext;
            rowNext = tmp;
        }
    };

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    getGlobalWorkerPool().parallelForRows(h, 32, threads, runRange);
}

/**
 * Fast center-50% Laplacian variance sharpness metric on the final output Bitmap (0..255 luma scale).
 */
template <bool OutputAndroidBitmapRgba>
inline float computeFinalPixelSharpnessLaplacian(
    const uint32_t* pixels,
    int32_t width,
    int32_t height,
    int32_t stridePixels
) noexcept {
    if (!pixels || width < 8 || height < 8 || stridePixels < width) return 0.0f;
    const int32_t xStart = std::max(1, width / 4);
    const int32_t xEnd = std::min(width - 1, (width * 3) / 4);
    const int32_t yStart = std::max(1, height / 4);
    const int32_t yEnd = std::min(height - 1, (height * 3) / 4);
    const int32_t step = (width >= 512 && height >= 512) ? 2 : 1;

    auto lumaAt = [&](int32_t x, int32_t y) noexcept -> float {
        const uint32_t p = pixels[static_cast<size_t>(y) * stridePixels + x];
        float r, g, b;
        if constexpr (OutputAndroidBitmapRgba) {
            r = static_cast<float>(p & 0xFFu);
            g = static_cast<float>((p >> 8) & 0xFFu);
            b = static_cast<float>((p >> 16) & 0xFFu);
        } else {
            r = static_cast<float>((p >> 16) & 0xFFu);
            g = static_cast<float>((p >> 8) & 0xFFu);
            b = static_cast<float>(p & 0xFFu);
        }
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    };

    double sumSq = 0.0;
    uint64_t count = 0;
    for (int32_t y = yStart; y < yEnd; y += step) {
        for (int32_t x = xStart; x < xEnd; x += step) {
            const float c = lumaAt(x, y);
            const float lap = 4.0f * c - lumaAt(x - 1, y) - lumaAt(x + 1, y) - lumaAt(x, y - 1) - lumaAt(x, y + 1);
            sumSq += static_cast<double>(lap) * static_cast<double>(lap);
            ++count;
        }
    }
    return (count > 0) ? static_cast<float>(sumSq / static_cast<double>(count)) : 0.0f;
}

/**
 * High-speed cache-resident Stage C development for MediaTek Helio G88:
 *  1. Fused parallel Bilinear Lens Shading Correction (LSC) + WB + Exposure on linear Bayer.
 *  2. Dual-Illuminant Adobe DNG iterative CCT solver -> WB Camera -> Linear sRGB matrix.
 *  3. Fused row-level L1-cache pipeline (4 workers):
 *       NEON 5x5 Malvar-He-Cutler -> CCM -> Luminance-Preserving ToneMap + Single sRGB LUT -> uint8_t sRGB
 *     (ZERO 150 MB full-frame float32 RGB buffers!)
 *  4. Fast half-res chroma denoiser (+ ISO > 300 edge-preserving luma denoiser only when needed).
 *  5. Optional Catmull-Rom zoom upscale + rolling-window 3x3 surgical Y-USM + Rotate + Optional Selfie Mirror.
 */
template <bool OutputAndroidBitmapRgba>
inline void developLinearBayerToPixels(
    std::vector<float>&& normalizedLinearBayer,
    const RawProcessParams& params,
    uint32_t* dstPixels,
    int32_t dstStridePixels,
    int32_t& outW,
    int32_t& outH,
    ProcessedPipelineStats& outStats,
    uint32_t* debugPreDenoisePixels = nullptr,
    int32_t debugPreDenoiseStridePixels = 0
) {
    using Clock = std::chrono::steady_clock;
    auto msSince = [](Clock::time_point t0) -> float {
        return std::chrono::duration<float, std::milli>(Clock::now() - t0).count();
    };

    const int32_t w = params.width;
    const int32_t h = params.height;
    const int32_t finalPreRotW = (params.targetWidth > 0) ? params.targetWidth : w;
    const int32_t finalPreRotH = (params.targetHeight > 0) ? params.targetHeight : h;
    const bool needsUpscale = (finalPreRotW != w || finalPreRotH != h);

    const int rot = ((params.rotationDegrees % 360) + 360) % 360;
    const bool swapDims = (rot == 90 || rot == 270);
    outW = swapDims ? finalPreRotH : finalPreRotW;
    outH = swapDims ? finalPreRotW : finalPreRotH;

    const int32_t threads = std::clamp(params.workerThreads, 1, 4);
    auto runParallel = [&](int32_t totalRows, auto&& fn) {
        getGlobalWorkerPool().parallelForRows(totalRows, 32, threads, fn);
    };

    // 1. White balance + Dual-Illuminant DNG Solver + Bilinear Lens Shading Correction
    const auto tDemosaicColorStart = Clock::now();
    const auto wbGains = computeWhiteBalanceGains(
        params.neutralColorPoint,
        params.hasNeutralColorPoint,
        params.colorCorrectionGains,
        params.hasColorCorrectionGains
    );

    DualIlluminantCalibrationInput dualIn{};
    dualIn.illuminant1 = params.illuminant1;
    dualIn.illuminant2 = params.illuminant2;
    dualIn.forwardMatrix1 = params.forwardMatrix;
    dualIn.hasForwardMatrix1 = params.hasForwardMatrix;
    dualIn.forwardMatrix2 = params.forwardMatrix2;
    dualIn.hasForwardMatrix2 = params.hasForwardMatrix2;
    dualIn.colorTransform1 = params.colorTransform;
    dualIn.hasColorTransform1 = params.hasColorTransform;
    dualIn.colorTransform2 = params.colorTransform2;
    dualIn.hasColorTransform2 = params.hasColorTransform2;
    dualIn.calibrationTransform1 = params.calibrationTransform1;
    dualIn.hasCalibrationTransform1 = params.hasCalibrationTransform1;
    dualIn.calibrationTransform2 = params.calibrationTransform2;
    dualIn.hasCalibrationTransform2 = params.hasCalibrationTransform2;
    dualIn.neutralColorPoint = params.neutralColorPoint;
    dualIn.hasNeutralColorPoint = params.hasNeutralColorPoint;

    const DualIlluminantResult dualRes = solveDualIlluminantCameraToLinearSrgb(dualIn, wbGains);
    Mat3 camToLinSrgb = dualRes.camToLinSrgb;
    dampenExtremeFrontCcmIfNeeded(camToLinSrgb, params.isFrontCamera, outStats.frontCcmDampFactor);
    outStats.estimatedCctKelvin = dualRes.estimatedCctKelvin;
    outStats.interpWeight1 = dualRes.interpWeight1;
    outStats.usedDualIlluminant = dualRes.usedDualIlluminant;
    outStats.finalCamToLinSrgb = camToLinSrgb;

    outStats.appliedLscMap = applyLensShadingWbAndExposureInPlace(normalizedLinearBayer, params, wbGains, threads);

    // 2. Fused L1-cache-resident row strip pipeline:
    //    ARM NEON 5x5 Malvar-He-Cutler -> 3x3 Dual-Illuminant CCM -> Soft Gamut Compression ->
    //    Luminance ToneMap + Single sRGB LUT -> uint8_t RGB
    std::vector<uint8_t> srgbU8(static_cast<size_t>(w) * h * 3);
    const float m00 = camToLinSrgb(0, 0), m01 = camToLinSrgb(0, 1), m02 = camToLinSrgb(0, 2);
    const float m10 = camToLinSrgb(1, 0), m11 = camToLinSrgb(1, 1), m12 = camToLinSrgb(1, 2);
    const float m20 = camToLinSrgb(2, 0), m21 = camToLinSrgb(2, 1), m22 = camToLinSrgb(2, 2);
    const ColorProfile profile = params.colorProfile;
    const bool isFrontCamera = params.isFrontCamera;
    const ColorProfileParams profileParams = getColorProfileParams(profile, isFrontCamera);
    outStats.appliedColorProfileId = static_cast<int32_t>(profile);
    outStats.appliedContrast = profileParams.contrast;
    outStats.appliedClarity = profileParams.clarity;
    outStats.appliedVibrance = profileParams.vibrance;
    outStats.appliedSaturation = profileParams.saturation;

    runParallel(h, [&](int32_t y0, int32_t y1) {
        std::vector<float> rowR(static_cast<size_t>(w));
        std::vector<float> rowG(static_cast<size_t>(w));
        std::vector<float> rowB(static_cast<size_t>(w));

        for (int32_t y = y0; y < y1; ++y) {
            demosaicMalvarRowToSoA(
                normalizedLinearBayer.data(),
                w,
                h,
                params.cfa,
                y,
                rowR.data(),
                rowG.data(),
                rowB.data()
            );

            uint8_t* dstRow = srgbU8.data() + static_cast<size_t>(y) * w * 3;
            for (int32_t x = 0; x < w; ++x) {
                const float cr = rowR[x];
                const float cg = rowG[x];
                const float cb = rowB[x];

                // Pass raw signed Linear sRGB (NO hard max(0, c) clipping here!) so
                // softGamutCompressLinearSrgb brings negative channels smoothly back >= 0
                // without twisting skin tones to yellow-orange or walls to electric blue.
                const float rawLr = m00 * cr + m01 * cg + m02 * cb;
                const float rawLg = m10 * cr + m11 * cg + m12 * cb;
                const float rawLb = m20 * cr + m21 * cg + m22 * cb;

                const auto srgb = applyLuminanceToneMapAndSrgbFast(rawLr, rawLg, rawLb, profile, isFrontCamera);
                dstRow[x * 3 + 0] = static_cast<uint8_t>(std::clamp(srgb[0] * 255.0f + 0.5f, 0.0f, 255.0f));
                dstRow[x * 3 + 1] = static_cast<uint8_t>(std::clamp(srgb[1] * 255.0f + 0.5f, 0.0f, 255.0f));
                dstRow[x * 3 + 2] = static_cast<uint8_t>(std::clamp(srgb[2] * 255.0f + 0.5f, 0.0f, 255.0f));
            }
        }
    });

    // Immediately free 50 MB linear Bayer buffer before denoising
    std::vector<float>().swap(normalizedLinearBayer);
    outStats.tDemosaicMs = msSince(tDemosaicColorStart);
    outStats.tColorAgxMs = 0.0f; // Fused into tDemosaicMs (tDemosaicColorMs = tDemosaicMs + tColorAgxMs)

    // Optional Stage 2 debug tap (merged RAW before denoiser & sharpening)
    if (debugPreDenoisePixels && debugPreDenoiseStridePixels > 0) {
        if (needsUpscale) {
            const auto dbgUp = upscaleSrgbU8CatmullRom(srgbU8, w, h, finalPreRotW, finalPreRotH, threads);
            applySurgicalUsmAndWritePixels<OutputAndroidBitmapRgba>(
                dbgUp, finalPreRotW, finalPreRotH, rot, params.mirrorHorizontal, 0.0f, 0.0f,
                debugPreDenoisePixels, debugPreDenoiseStridePixels, threads
            );
        } else {
            applySurgicalUsmAndWritePixels<OutputAndroidBitmapRgba>(
                srgbU8, w, h, rot, params.mirrorHorizontal, 0.0f, 0.0f,
                debugPreDenoisePixels, debugPreDenoiseStridePixels, threads
            );
        }
    }

    // 3. Fast Half-Res Chroma + ISO-gated (>300) Edge-Preserving Luma Denoiser directly on uint8_t sRGB
    //    (For MONOCHROME, chroma denoise is skipped to preserve bit-exact R == G == B)
    const auto tDenoiseStart = Clock::now();
    if (!params.skipDenoiseAndSharpen) {
        const auto adaptive = computeAdaptiveDenoiseStrengths(
            params.iso,
            params.isNightMode,
            params.framesMergedEffective
        );
        float chromaStr = (params.chromaDenoiseOverride >= 0.0f) ? params.chromaDenoiseOverride : adaptive.chromaStrength;
        const float lumaStr = (params.lumaDenoiseOverride >= 0.0f) ? params.lumaDenoiseOverride : adaptive.lumaStrength;
        if (profileParams.isMonochrome) {
            chromaStr = 0.0f;
        }
        outStats.chromaDenoiseStrength = chromaStr;
        outStats.lumaDenoiseStrength = lumaStr;

        if (chromaStr > 1e-4f || lumaStr > 1e-4f) {
            applyFastU8YCbCrDenoiser(
                srgbU8,
                w,
                h,
                chromaStr,
                lumaStr,
                threads,
                &outStats.lumaSigmaRange,
                &outStats.chromaSigmaRange
            );
            // Enforce strict R == G == B if monochrome ran high-ISO luma denoise
            if (profileParams.isMonochrome) {
                const size_t pxCount = static_cast<size_t>(w) * h;
                for (size_t i = 0; i < pxCount; ++i) {
                    const uint8_t g8 = srgbU8[i * 3 + 1];
                    srgbU8[i * 3 + 0] = g8;
                    srgbU8[i * 3 + 2] = g8;
                }
            }
        }
    }
    outStats.tDenoiseMs = msSince(tDenoiseStart);

    // 4. Fast 1/8-Res Local Contrast (Clarity / Microcontrast) on Luminance Y
    const auto tClarityStart = Clock::now();
    if (!params.skipDenoiseAndSharpen && profileParams.clarity > 1e-4f) {
        applyFastLocalClarityU8(
            srgbU8,
            w,
            h,
            profileParams.clarity,
            profileParams.isMonochrome,
            threads
        );
    }
    outStats.tClarityMs = msSince(tClarityStart);

    // 5. Optional Catmull-Rom Zoom Upscale + Surgical Fine-Radius (3x3) Y-USM + Rotate + Optional Selfie Mirror
    const auto tUpscaleQuantStart = Clock::now();
    int32_t curW = w;
    int32_t curH = h;
    if (needsUpscale) {
        srgbU8 = upscaleSrgbU8CatmullRom(srgbU8, w, h, finalPreRotW, finalPreRotH, threads);
        curW = finalPreRotW;
        curH = finalPreRotH;
        if (profileParams.isMonochrome) {
            const size_t pxCount = static_cast<size_t>(curW) * curH;
            for (size_t i = 0; i < pxCount; ++i) {
                const uint8_t g8 = srgbU8[i * 3 + 1];
                srgbU8[i * 3 + 0] = g8;
                srgbU8[i * 3 + 2] = g8;
            }
        }
    }

    float effSharpen = 0.0f;
    float effCoring = 0.0f;
    if (!params.skipDenoiseAndSharpen) {
        const float isoNorm = std::clamp((static_cast<float>(params.iso) - 200.0f) / 2800.0f, 0.0f, 1.0f);
        const float zoomSharpenBoost = needsUpscale ? 1.12f : 1.0f;
        const float sharpenScale = (params.isNightMode
            ? (0.62f * (1.0f - 0.25f * isoNorm))
            : (1.0f - 0.32f * isoNorm)) * zoomSharpenBoost;
        effSharpen = std::max(0.0f, params.lumaSharpenAmount * sharpenScale);
        // Low coring (~0.002 at low ISO) for crisp hair/eyebrows/beard/text without noise boost
        effCoring = 0.002f + 0.010f * isoNorm + (params.isNightMode ? 0.004f : 0.0f);
        outStats.effectiveSharpenAmount = effSharpen;
        outStats.effectiveCoringThreshold = effCoring;
    }

    outStats.finalJpegY = computeFinalJpegYStatsU8_4x4(srgbU8, curW, curH);
    outStats.postToneMapStats.p01 = static_cast<float>(outStats.finalJpegY.p01) / 255.0f;
    outStats.postToneMapStats.p50 = static_cast<float>(outStats.finalJpegY.p50) / 255.0f;
    outStats.postToneMapStats.p99 = static_cast<float>(outStats.finalJpegY.p99) / 255.0f;

    applySurgicalUsmAndWritePixels<OutputAndroidBitmapRgba>(
        srgbU8,
        curW,
        curH,
        rot,
        params.mirrorHorizontal,
        effSharpen,
        effCoring,
        dstPixels,
        dstStridePixels,
        threads
    );
    outStats.sharpnessFinal = computeFinalPixelSharpnessLaplacian<OutputAndroidBitmapRgba>(
        dstPixels,
        outW,
        outH,
        dstStridePixels
    );
    outStats.tUpscaleAndQuantMs = msSince(tUpscaleQuantStart);
}

inline ProcessedArgbOutput processSingleRawToArgb(
    const uint8_t* rawBytes,
    size_t rawByteCount,
    const RawProcessParams& params
) {
    ProcessedArgbOutput output{};
    if (!rawBytes || params.width < 4 || params.height < 4) return output;

    auto normalized = linearizeRawBayerNormalized(rawBytes, rawByteCount, params);
    const int32_t preW = (params.targetWidth > 0) ? params.targetWidth : params.width;
    const int32_t preH = (params.targetHeight > 0) ? params.targetHeight : params.height;
    const int rot = ((params.rotationDegrees % 360) + 360) % 360;
    const bool swapDims = (rot == 90 || rot == 270);
    const int32_t outW = swapDims ? preH : preW;
    const int32_t outH = swapDims ? preW : preH;
    output.argbPixels.resize(static_cast<size_t>(outW) * outH);

    developLinearBayerToPixels<false>(
        std::move(normalized),
        params,
        output.argbPixels.data(),
        outW,
        output.width,
        output.height,
        output.stats
    );
    return output;
}

}  // namespace fireraw::core
