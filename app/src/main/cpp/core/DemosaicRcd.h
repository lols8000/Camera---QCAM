#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

#include "ColorScience.h"
#include "LinearImage.h"
#include "WorkerPool.h"

namespace fireraw::core {

/**
 * CFA-aware Ratio-Corrected / Hamilton-Adams Directional Demosaicing operating strictly in
 * float32 linear space for ALL 4 Bayer CFA layouts (RGGB=0, GRBG=1, GBRG=2, BGGR=3).
 * Zero hardcoded RGGB assumptions.
 */
inline void demosaicLinearRcd(
    const float* bayer,
    int32_t width,
    int32_t height,
    CfaPattern cfa,
    LinearImage& outRgb,
    int32_t numThreads = 4
) {
    outRgb.width = width;
    outRgb.height = height;
    outRgb.channels = 3;
    outRgb.pixels.assign(static_cast<size_t>(width) * height * 3, 0.0f);

    if (!bayer || width < 4 || height < 4) return;

    auto at = [&](int x, int y) -> float {
        const int cx = std::clamp(x, 0, width - 1);
        const int cy = std::clamp(y, 0, height - 1);
        return bayer[static_cast<size_t>(cy) * width + cx];
    };

    const int threads = std::clamp(numThreads, 1, 4);

    auto runParallelRows = [&](auto&& fn) {
        getGlobalWorkerPool().parallelForRows(height, 32, threads, fn);
    };

    // Pass 1: Copy known sensor values & compute directional Green plane at every R/B site
    std::vector<float> greenPlane(static_cast<size_t>(width) * height, 0.0f);

    runParallelRows([&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < width; ++x) {
                const int ch = cfaChannelAt(cfa, x, y);
                const size_t idx = static_cast<size_t>(y) * width + x;
                const float c = bayer[idx];
                outRgb.pixels[idx * 3 + ch] = c;

                if (ch == 1) {
                    greenPlane[idx] = c;
                } else {
                    const float gL = at(x - 1, y);
                    const float gR = at(x + 1, y);
                    const float gU = at(x, y - 1);
                    const float gD = at(x, y + 1);

                    const float cL2 = at(x - 2, y);
                    const float cR2 = at(x + 2, y);
                    const float cU2 = at(x, y - 2);
                    const float cD2 = at(x, y + 2);

                    // Hamilton-Adams / RCD directional gradients with second-order chroma curvature
                    const float gradH = std::abs(gL - gR) + std::abs(2.0f * c - cL2 - cR2);
                    const float gradV = std::abs(gU - gD) + std::abs(2.0f * c - cU2 - cD2);

                    const float gH = 0.5f * (gL + gR) + 0.25f * (2.0f * c - cL2 - cR2);
                    const float gV = 0.5f * (gU + gD) + 0.25f * (2.0f * c - cU2 - cD2);

                    // Smooth inverse-gradient directional blending (eliminates zipper & diagonal moire)
                    const float wH = 1.0f / (gradH * gradH + 1e-6f);
                    const float wV = 1.0f / (gradV * gradV + 1e-6f);
                    const float gInterp = (wH * gH + wV * gV) / (wH + wV);

                    greenPlane[idx] = std::max(gInterp, 0.0f);
                    outRgb.pixels[idx * 3 + 1] = greenPlane[idx];
                }
            }
        }
    });

    auto gAt = [&](int x, int y) -> float {
        const int cx = std::clamp(x, 0, width - 1);
        const int cy = std::clamp(y, 0, height - 1);
        return greenPlane[static_cast<size_t>(cy) * width + cx];
    };

    // Pass 2: Interpolate missing Red and Blue channels via color-difference (C - G)
    // using exact CFA neighbor lookup so all 4 Bayer arrangements work identically.
    runParallelRows([&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < width; ++x) {
                const int ch = cfaChannelAt(cfa, x, y);
                const size_t idx = static_cast<size_t>(y) * width + x;
                const float gCenter = greenPlane[idx];

                if (ch == 1) {
                    // Green site: horizontal neighbors share one chroma channel (R or B),
                    // vertical neighbors share the other chroma channel.
                    const int horizCh = cfaChannelAt(cfa, x + 1, y); // 0 (R) or 2 (B)
                    const int vertCh = 2 - horizCh;                  // opposite chroma

                    const float diffH = 0.5f * ((at(x - 1, y) - gAt(x - 1, y)) +
                                                (at(x + 1, y) - gAt(x + 1, y)));
                    const float diffV = 0.5f * ((at(x, y - 1) - gAt(x, y - 1)) +
                                                (at(x, y + 1) - gAt(x, y + 1)));

                    outRgb.pixels[idx * 3 + horizCh] = std::max(gCenter + diffH, 0.0f);
                    outRgb.pixels[idx * 3 + vertCh] = std::max(gCenter + diffV, 0.0f);
                } else {
                    // Red site needs Blue from 4 diagonals; Blue site needs Red from 4 diagonals
                    const int otherCh = 2 - ch;

                    const float dTL = at(x - 1, y - 1) - gAt(x - 1, y - 1);
                    const float dTR = at(x + 1, y - 1) - gAt(x + 1, y - 1);
                    const float dBL = at(x - 1, y + 1) - gAt(x - 1, y + 1);
                    const float dBR = at(x + 1, y + 1) - gAt(x + 1, y + 1);

                    // Directional diagonal weighting for sharper diagonals
                    const float gradP = std::abs(dTL - dBR) + std::abs(gAt(x - 1, y - 1) - gAt(x + 1, y + 1));
                    const float gradN = std::abs(dTR - dBL) + std::abs(gAt(x + 1, y - 1) - gAt(x - 1, y + 1));

                    const float wP = 1.0f / (gradP * gradP + 1e-6f);
                    const float wN = 1.0f / (gradN * gradN + 1e-6f);
                    const float diagDiff = (wP * 0.5f * (dTL + dBR) + wN * 0.5f * (dTR + dBL)) / (wP + wN);

                    outRgb.pixels[idx * 3 + otherCh] = std::max(gCenter + diagDiff, 0.0f);
                }
            }
        }
    });
}

}  // namespace fireraw::core
