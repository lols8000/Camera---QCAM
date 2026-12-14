#pragma once

#include <algorithm>
#include <cstdint>
#include <vector>

#include "ColorScience.h"
#include "LinearImage.h"
#include "WorkerPool.h"

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define FIRERAW_HAS_NEON 1
#else
#define FIRERAW_HAS_NEON 0
#endif

namespace fireraw::core {

/**
 * Single-pass 5x5 Malvar-He-Cutler (IEEE ICASSP 2004) CFA-aware Linear Demosaicing
 * with ARM NEON 8-pixel-wide horizontal SIMD vectorization (`vld2q_f32` deinterleaved loads).
 *
 * Designed for L1/L2 cache-resident row/strip streaming on MediaTek Helio G88:
 *  - ZERO intermediate full-frame greenPlane allocation (saves 50 MB RAM & 100 MB DRAM traffic)
 *  - ZERO divisions and ZERO per-pixel branches in the interior loop
 *  - Supports all 4 Android Camera2 CFA arrangements: RGGB (0), GRBG (1), GBRG (2), BGGR (3).
 */
namespace detail {

inline float sampleClamped(const float* bayer, int32_t w, int32_t h, int32_t x, int32_t y) noexcept {
    x = std::clamp(x, 0, w - 1);
    y = std::clamp(y, 0, h - 1);
    return bayer[static_cast<size_t>(y) * w + x];
}

/**
 * Exact scalar 5x5 Malvar-He-Cutler demosaic for a single pixel (handles borders & tail pixels).
 */
inline void malvarPixelScalar(
    const float* bayer,
    int32_t w,
    int32_t h,
    CfaPattern cfa,
    int32_t x,
    int32_t y,
    float& outR,
    float& outG,
    float& outB
) noexcept {
    auto at = [&](int32_t sx, int32_t sy) noexcept -> float {
        return sampleClamped(bayer, w, h, sx, sy);
    };

    const float c  = at(x, y);
    const float n  = at(x, y - 1);
    const float s  = at(x, y + 1);
    const float e  = at(x + 1, y);
    const float wl = at(x - 1, y);

    const float nn = at(x, y - 2);
    const float ss = at(x, y + 2);
    const float ee = at(x + 2, y);
    const float ww = at(x - 2, y);

    const float nw = at(x - 1, y - 1);
    const float ne = at(x + 1, y - 1);
    const float sw = at(x - 1, y + 1);
    const float se = at(x + 1, y + 1);

    const int ch = cfaChannelAt(cfa, x, y);
    constexpr float kInv8 = 0.125f;

    if (ch == 0) {
        // Red pixel: R = C, G at R, B at R
        outR = c;
        outG = std::max(0.0f, (4.0f * c + 2.0f * (n + s + e + wl) - (nn + ss + ee + ww)) * kInv8);
        outB = std::max(0.0f, (6.0f * c + 2.0f * (nw + ne + sw + se) - 1.5f * (nn + ss + ee + ww)) * kInv8);
    } else if (ch == 2) {
        // Blue pixel: B = C, G at B, R at B
        outB = c;
        outG = std::max(0.0f, (4.0f * c + 2.0f * (n + s + e + wl) - (nn + ss + ee + ww)) * kInv8);
        outR = std::max(0.0f, (6.0f * c + 2.0f * (nw + ne + sw + se) - 1.5f * (nn + ss + ee + ww)) * kInv8);
    } else {
        // Green pixel: check whether horizontal neighbors are Red (R-row) or Blue (B-row)
        outG = c;
        const bool redHorizontal = (cfaChannelAt(cfa, x ^ 1, y) == 0);
        const float horiz = std::max(
            0.0f,
            (5.0f * c + 4.0f * (wl + e) - (nw + ne + sw + se + ww + ee) + 0.5f * (nn + ss)) * kInv8
        );
        const float vert = std::max(
            0.0f,
            (5.0f * c + 4.0f * (n + s) - (nw + ne + sw + se + nn + ss) + 0.5f * (ww + ee)) * kInv8
        );
        if (redHorizontal) {
            outR = horiz;
            outB = vert;
        } else {
            outR = vert;
            outB = horiz;
        }
    }
}

#if FIRERAW_HAS_NEON
/**
 * ARM NEON 8-pixel-wide interior Malvar-He-Cutler row kernel (4 even + 4 odd pixels per step).
 * Template parameters encode the exact row CFA layout at compile time -> ZERO branches!
 *  - EvenCh: channel at even x (0=R, 1=G, 2=B)
 *  - OddCh:  channel at odd  x (0=R, 1=G, 2=B)
 */
template <int EvenCh, int OddCh>
inline void malvarInteriorRowNeon(
    const float* rM2,
    const float* rM1,
    const float* r0,
    const float* rP1,
    const float* rP2,
    int32_t xStart, // even, >= 2
    int32_t xEnd,   // <= w - 2
    float* outR,
    float* outG,
    float* outB
) noexcept {
    const float32x4_t vZero = vdupq_n_f32(0.0f);
    const float32x4_t vInv8 = vdupq_n_f32(0.125f);
    const float32x4_t vHalf = vdupq_n_f32(0.5f);
    const float32x4_t v1p5  = vdupq_n_f32(1.5f);
    const float32x4_t v2    = vdupq_n_f32(2.0f);
    const float32x4_t v4    = vdupq_n_f32(4.0f);
    const float32x4_t v5    = vdupq_n_f32(5.0f);
    const float32x4_t v6    = vdupq_n_f32(6.0f);

    int32_t x = xStart;
    for (; x + 8 <= xEnd; x += 8) {
        // Deinterleaved loads: .val[0] = even pixels (x, x+2, x+4, x+6), .val[1] = odd pixels (x+1, x+3, x+5, x+7)
        const float32x4x2_t c0  = vld2q_f32(r0  + x);
        const float32x4x2_t cL2 = vld2q_f32(r0  + x - 2);
        const float32x4x2_t cR2 = vld2q_f32(r0  + x + 2);
        const float32x4x2_t cL1 = vld2q_f32(r0  + x - 1);
        const float32x4x2_t cR1 = vld2q_f32(r0  + x + 1);

        const float32x4x2_t u1  = vld2q_f32(rM1 + x);
        const float32x4x2_t u1L = vld2q_f32(rM1 + x - 1);
        const float32x4x2_t u1R = vld2q_f32(rM1 + x + 1);

        const float32x4x2_t d1  = vld2q_f32(rP1 + x);
        const float32x4x2_t d1L = vld2q_f32(rP1 + x - 1);
        const float32x4x2_t d1R = vld2q_f32(rP1 + x + 1);

        const float32x4x2_t u2  = vld2q_f32(rM2 + x);
        const float32x4x2_t d2  = vld2q_f32(rP2 + x);

        auto solveRB = [&](int idx, float32x4_t& gOut, float32x4_t& oppOut) noexcept {
            const float32x4_t c    = c0.val[idx];
            const float32x4_t hv   = vaddq_f32(vaddq_f32(u1.val[idx], d1.val[idx]),
                                               vaddq_f32(cL1.val[idx], cR1.val[idx]));
            const float32x4_t hv2  = vaddq_f32(vaddq_f32(u2.val[idx], d2.val[idx]),
                                               vaddq_f32(cL2.val[idx], cR2.val[idx]));
            const float32x4_t diag = vaddq_f32(vaddq_f32(u1L.val[idx], u1R.val[idx]),
                                               vaddq_f32(d1L.val[idx], d1R.val[idx]));

            // G = (4*C + 2*(N+S+W+E) - (NN+SS+WW+EE)) * 0.125
            const float32x4_t gNum = vsubq_f32(vfmaq_f32(vmulq_f32(v4, c), v2, hv), hv2);
            gOut = vmaxq_f32(vZero, vmulq_f32(gNum, vInv8));

            // Opp = (6*C + 2*(NW+NE+SW+SE) - 1.5*(NN+SS+WW+EE)) * 0.125
            const float32x4_t oNum = vfmsq_f32(vfmaq_f32(vmulq_f32(v6, c), v2, diag), v1p5, hv2);
            oppOut = vmaxq_f32(vZero, vmulq_f32(oNum, vInv8));
        };

        auto solveGreen = [&](int idx, float32x4_t& horizOut, float32x4_t& vertOut) noexcept {
            const float32x4_t c    = c0.val[idx];
            const float32x4_t we   = vaddq_f32(cL1.val[idx], cR1.val[idx]);
            const float32x4_t ns   = vaddq_f32(u1.val[idx], d1.val[idx]);
            const float32x4_t wwee = vaddq_f32(cL2.val[idx], cR2.val[idx]);
            const float32x4_t nnss = vaddq_f32(u2.val[idx], d2.val[idx]);
            const float32x4_t diag = vaddq_f32(vaddq_f32(u1L.val[idx], u1R.val[idx]),
                                               vaddq_f32(d1L.val[idx], d1R.val[idx]));

            const float32x4_t c5 = vmulq_f32(v5, c);
            const float32x4_t hNum = vfmaq_f32(vsubq_f32(vfmaq_f32(c5, v4, we), vaddq_f32(diag, wwee)), vHalf, nnss);
            const float32x4_t vNum = vfmaq_f32(vsubq_f32(vfmaq_f32(c5, v4, ns), vaddq_f32(diag, nnss)), vHalf, wwee);
            horizOut = vmaxq_f32(vZero, vmulq_f32(hNum, vInv8));
            vertOut  = vmaxq_f32(vZero, vmulq_f32(vNum, vInv8));
        };

        float32x4x2_t resR, resG, resB;

        // Even pixels (idx = 0)
        if constexpr (EvenCh == 0) {
            resR.val[0] = c0.val[0];
            solveRB(0, resG.val[0], resB.val[0]);
        } else if constexpr (EvenCh == 2) {
            resB.val[0] = c0.val[0];
            solveRB(0, resG.val[0], resR.val[0]);
        } else {
            resG.val[0] = c0.val[0];
            float32x4_t hVal, vVal;
            solveGreen(0, hVal, vVal);
            if constexpr (OddCh == 0) {
                resR.val[0] = hVal;
                resB.val[0] = vVal;
            } else {
                resR.val[0] = vVal;
                resB.val[0] = hVal;
            }
        }

        // Odd pixels (idx = 1)
        if constexpr (OddCh == 0) {
            resR.val[1] = c0.val[1];
            solveRB(1, resG.val[1], resB.val[1]);
        } else if constexpr (OddCh == 2) {
            resB.val[1] = c0.val[1];
            solveRB(1, resG.val[1], resR.val[1]);
        } else {
            resG.val[1] = c0.val[1];
            float32x4_t hVal, vVal;
            solveGreen(1, hVal, vVal);
            if constexpr (EvenCh == 0) {
                resR.val[1] = hVal;
                resB.val[1] = vVal;
            } else {
                resR.val[1] = vVal;
                resB.val[1] = hVal;
            }
        }

        vst2q_f32(outR + x, resR);
        vst2q_f32(outG + x, resG);
        vst2q_f32(outB + x, resB);
    }
}
#endif

/**
 * Branch-free scalar interior 2-pixel-pair Malvar row kernel (fast auto-vectorizable fallback for x86_64 & tail).
 */
template <int EvenCh, int OddCh>
inline void malvarInteriorRowScalar(
    const float* rM2,
    const float* rM1,
    const float* r0,
    const float* rP1,
    const float* rP2,
    int32_t xStart,
    int32_t xEnd,
    float* outR,
    float* outG,
    float* outB
) noexcept {
    constexpr float kInv8 = 0.125f;

    auto evalPixel = [&](int32_t x, int ch, bool redHoriz) noexcept {
        const float c  = r0[x];
        const float n  = rM1[x];
        const float s  = rP1[x];
        const float wl = r0[x - 1];
        const float e  = r0[x + 1];
        const float nn = rM2[x];
        const float ss = rP2[x];
        const float ww = r0[x - 2];
        const float ee = r0[x + 2];
        const float nw = rM1[x - 1];
        const float ne = rM1[x + 1];
        const float sw = rP1[x - 1];
        const float se = rP1[x + 1];

        if (ch == 0) {
            outR[x] = c;
            outG[x] = std::max(0.0f, (4.0f * c + 2.0f * (n + s + e + wl) - (nn + ss + ee + ww)) * kInv8);
            outB[x] = std::max(0.0f, (6.0f * c + 2.0f * (nw + ne + sw + se) - 1.5f * (nn + ss + ee + ww)) * kInv8);
        } else if (ch == 2) {
            outB[x] = c;
            outG[x] = std::max(0.0f, (4.0f * c + 2.0f * (n + s + e + wl) - (nn + ss + ee + ww)) * kInv8);
            outR[x] = std::max(0.0f, (6.0f * c + 2.0f * (nw + ne + sw + se) - 1.5f * (nn + ss + ee + ww)) * kInv8);
        } else {
            outG[x] = c;
            const float diag = nw + ne + sw + se;
            const float hVal = std::max(0.0f, (5.0f * c + 4.0f * (wl + e) - (diag + ww + ee) + 0.5f * (nn + ss)) * kInv8);
            const float vVal = std::max(0.0f, (5.0f * c + 4.0f * (n + s) - (diag + nn + ss) + 0.5f * (ww + ee)) * kInv8);
            outR[x] = redHoriz ? hVal : vVal;
            outB[x] = redHoriz ? vVal : hVal;
        }
    };

    int32_t x = xStart;
    for (; x + 1 < xEnd; x += 2) {
        evalPixel(x, EvenCh, OddCh == 0);
        evalPixel(x + 1, OddCh, EvenCh == 0);
    }
    if (x < xEnd) {
        evalPixel(x, EvenCh, OddCh == 0);
    }
}

template <int EvenCh, int OddCh>
inline void dispatchInteriorRow(
    const float* rM2,
    const float* rM1,
    const float* r0,
    const float* rP1,
    const float* rP2,
    int32_t w,
    float* outR,
    float* outG,
    float* outB
) noexcept {
    const int32_t xStart = 2;
    const int32_t xEnd = w - 2;
    int32_t tailStart = xStart;
#if FIRERAW_HAS_NEON
    if (xEnd - xStart >= 8) {
        const int32_t neonEnd = xStart + ((xEnd - xStart) & ~7);
        malvarInteriorRowNeon<EvenCh, OddCh>(rM2, rM1, r0, rP1, rP2, xStart, neonEnd, outR, outG, outB);
        tailStart = neonEnd;
    }
#endif
    if (tailStart < xEnd) {
        malvarInteriorRowScalar<EvenCh, OddCh>(rM2, rM1, r0, rP1, rP2, tailStart, xEnd, outR, outG, outB);
    }
}

}  // namespace detail

/**
 * Demosaics ONE complete row `y` of linear Bayer data into L1-cache-resident SoA buffers
 * `outR[w], outG[w], outB[w]` using ARM NEON 5x5 Malvar-He-Cutler.
 */
inline void demosaicMalvarRowToSoA(
    const float* linearBayer,
    int32_t width,
    int32_t height,
    CfaPattern cfa,
    int32_t y,
    float* outR,
    float* outG,
    float* outB
) noexcept {
    if (y < 2 || y >= height - 2 || width < 6) {
        for (int32_t x = 0; x < width; ++x) {
            detail::malvarPixelScalar(linearBayer, width, height, cfa, x, y, outR[x], outG[x], outB[x]);
        }
        return;
    }

    // Left 2 border pixels
    detail::malvarPixelScalar(linearBayer, width, height, cfa, 0, y, outR[0], outG[0], outB[0]);
    detail::malvarPixelScalar(linearBayer, width, height, cfa, 1, y, outR[1], outG[1], outB[1]);

    const float* rM2 = linearBayer + static_cast<size_t>(y - 2) * width;
    const float* rM1 = linearBayer + static_cast<size_t>(y - 1) * width;
    const float* r0  = linearBayer + static_cast<size_t>(y)     * width;
    const float* rP1 = linearBayer + static_cast<size_t>(y + 1) * width;
    const float* rP2 = linearBayer + static_cast<size_t>(y + 2) * width;

    const int evenCh = cfaChannelAt(cfa, 0, y);
    const int oddCh  = cfaChannelAt(cfa, 1, y);

    if (evenCh == 0 && oddCh == 1) {
        detail::dispatchInteriorRow<0, 1>(rM2, rM1, r0, rP1, rP2, width, outR, outG, outB);
    } else if (evenCh == 1 && oddCh == 0) {
        detail::dispatchInteriorRow<1, 0>(rM2, rM1, r0, rP1, rP2, width, outR, outG, outB);
    } else if (evenCh == 1 && oddCh == 2) {
        detail::dispatchInteriorRow<1, 2>(rM2, rM1, r0, rP1, rP2, width, outR, outG, outB);
    } else {
        detail::dispatchInteriorRow<2, 1>(rM2, rM1, r0, rP1, rP2, width, outR, outG, outB);
    }

    // Right 2 border pixels
    detail::malvarPixelScalar(linearBayer, width, height, cfa, width - 2, y, outR[width - 2], outG[width - 2], outB[width - 2]);
    detail::malvarPixelScalar(linearBayer, width, height, cfa, width - 1, y, outR[width - 1], outG[width - 1], outB[width - 1]);
}

/**
 * Convenience full-frame Malvar-He-Cutler wrapper (useful for tests or standalone callers).
 */
inline void demosaicLinearMalvarNeon(
    const float* linearBayer,
    int32_t width,
    int32_t height,
    CfaPattern cfa,
    LinearImage& outRgb,
    int32_t workerThreads = 4
) {
    outRgb.width = width;
    outRgb.height = height;
    outRgb.pixels.resize(static_cast<size_t>(width) * height * 3);
    if (width < 4 || height < 4) return;

    auto runRange = [&](int32_t y0, int32_t y1) {
        std::vector<float> rowR(static_cast<size_t>(width));
        std::vector<float> rowG(static_cast<size_t>(width));
        std::vector<float> rowB(static_cast<size_t>(width));
        for (int32_t y = y0; y < y1; ++y) {
            demosaicMalvarRowToSoA(linearBayer, width, height, cfa, y, rowR.data(), rowG.data(), rowB.data());
            float* dst = outRgb.pixels.data() + static_cast<size_t>(y) * width * 3;
            for (int32_t x = 0; x < width; ++x) {
                dst[x * 3 + 0] = rowR[x];
                dst[x * 3 + 1] = rowG[x];
                dst[x * 3 + 2] = rowB[x];
            }
        }
    };

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    getGlobalWorkerPool().parallelForRows(height, 32, threads, runRange);
}

}  // namespace fireraw::core
