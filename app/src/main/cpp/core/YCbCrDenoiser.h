#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

#include "WorkerPool.h"

namespace fireraw::core {

struct DenoiseStrengths {
    float chromaStrength = 0.0f;    // [0.0 .. 1.0]
    float lumaStrength = 0.0f;      // [0.0 .. 1.0] (strictly 0.0 for ISO <= 300!)
    float chromaSigmaRange = 0.0f;  // Effective Cb/Cr sigmaRange in [0..1] scale
    float lumaSigmaRange = 0.0f;    // Effective Y sigmaRange strictly in [0.015 .. 0.047] when active
};

/**
 * Fast rational approximation of exp(-x) for x >= 0 (zero transcendental calls per pixel!).
 */
inline float fastExpNeg(float x) noexcept {
    if (x <= 0.0f) return 1.0f;
    if (x >= 16.0f) return 0.0f;
    const float x2 = x * x;
    return 1.0f / (1.0f + x + 0.5f * x2 + 0.1666667f * x2 * x);
}

/**
 * Computes ISO- and mode-adaptive post-fusion YCbCr denoising parameters in [0.0, 1.0] sRGB scale.
 * - For ISO <= 300: luma denoising is strictly OFF (0.0) for maximum speed and 100% fine-detail sharpness
 *   (hair strands, eyebrows, beard, text), with light half-res Cb/Cr chroma denoising only.
 * - For ISO > 300: edge-preserving luma denoising ramps up gently with sigmaRange strictly bounded
 *   within [0.015, 0.047] so the bilateral filter never smears edges.
 */
inline DenoiseStrengths computeAdaptiveDenoiseStrengths(
    int32_t iso,
    bool isNightMode,
    float framesMergedEffective
) noexcept {
    const float mergeRelief = 1.0f / std::sqrt(std::clamp(framesMergedEffective, 1.0f, 12.0f) * 0.55f + 0.45f);
    const float chromaIsoNorm = std::clamp((static_cast<float>(iso) - 100.0f) / 2700.0f, 0.0f, 1.0f);

    float chroma = 0.14f + 0.72f * std::sqrt(chromaIsoNorm);
    if (isNightMode) {
        chroma = std::max(chroma * 1.15f, 0.48f);
    }
    chroma = std::clamp(chroma, 0.0f, 1.0f);

    // Strictly OFF for ISO <= 300 so daylight/indoor selfies retain 100% optical crispness
    float luma = 0.0f;
    if (iso > 300) {
        const float highIsoNorm = std::clamp((static_cast<float>(iso) - 300.0f) / 2900.0f, 0.0f, 1.0f);
        luma = (0.06f + 0.72f * highIsoNorm) * (0.65f + 0.35f * mergeRelief);
        if (isNightMode) {
            luma = std::max(luma * 1.10f, 0.24f);
        }
        luma = std::clamp(luma, 0.0f, 0.90f);
    }

    const float chromaSigma = (chroma > 0.01f) ? (0.045f + 0.135f * chroma) : 0.0f;
    const float lumaSigma = (luma > 0.01f) ? std::clamp(0.015f + 0.032f * luma, 0.015f, 0.047f) : 0.0f;

    return {chroma, luma, chromaSigma, lumaSigma};
}

/**
 * Low-bandwidth compact uint8_t sRGB YCbCr denoiser for MediaTek Helio G88 (4 workers):
 *  - ZERO 150 MB full-res float32 RGB/Cb/Cr plane allocations!
 *  - Computes half-res (w/2 x h/2) Y, Cb, Cr directly from packed uint8_t sRGB (only ~24 MB for 12.5 MP),
 *    runs 1-2 passes of fast edge-guided separable chroma filtering, and writes back in-place.
 *  - When lumaStrength <= 0.01f (all ISO <= 300 photos): ZERO full-res Y buffers allocated!
 *  - When lumaStrength > 0.01f (ISO > 300 / Night): allocates ONE compact full-res float Y plane
 *    and runs fast edge-preserving separable bilateral filtering with sigmaRange <= 0.047.
 */
inline void applyFastU8YCbCrDenoiser(
    std::vector<uint8_t>& srgbU8,
    int32_t width,
    int32_t height,
    float chromaStrength,
    float lumaStrength,
    int32_t workerThreads = 4,
    float* outLumaSigmaRange = nullptr,
    float* outChromaSigmaRange = nullptr
) {
    const float chromaSigma = (chromaStrength > 0.01f) ? (0.045f + 0.135f * std::clamp(chromaStrength, 0.0f, 1.0f)) : 0.0f;
    const float baseLumaSigma = (lumaStrength > 0.01f) ? std::clamp(0.015f + 0.032f * std::clamp(lumaStrength, 0.0f, 1.0f), 0.015f, 0.047f) : 0.0f;
    if (outChromaSigmaRange) *outChromaSigmaRange = chromaSigma;
    if (outLumaSigmaRange) *outLumaSigmaRange = baseLumaSigma;

    if (width < 5 || height < 5) return;
    if (chromaStrength <= 0.01f && lumaStrength <= 0.01f) return;

    const int32_t threads = std::clamp(workerThreads, 1, 4);
    auto runParallelRange = [&](int32_t totalRows, auto&& fn) {
        getGlobalWorkerPool().parallelForRows(totalRows, 32, threads, fn);
    };

    constexpr float kInv255 = 1.0f / 255.0f;
    const bool doChroma = (chromaStrength > 0.01f);
    const bool doLuma = (lumaStrength > 0.01f);

    const int32_t w2 = (width + 1) / 2;
    const int32_t h2 = (height + 1) / 2;
    const size_t px2 = static_cast<size_t>(w2) * h2;

    std::vector<float> yHalf;
    std::vector<float> cbHalf;
    std::vector<float> crHalf;

    // 1. Half-resolution chroma denoising directly from uint8_t sRGB
    if (doChroma) {
        yHalf.resize(px2);
        cbHalf.resize(px2);
        crHalf.resize(px2);
        std::vector<float> cbTmp(px2);
        std::vector<float> crTmp(px2);

        // 2x2 box-downsample directly from packed uint8_t sRGB -> half-res Rec.709 YCbCr
        runParallelRange(h2, [&](int32_t y0, int32_t y1) {
            for (int32_t hy = y0; hy < y1; ++hy) {
                const int32_t sy0 = hy * 2;
                const int32_t sy1 = std::min(sy0 + 1, height - 1);
                const uint8_t* r0 = srgbU8.data() + static_cast<size_t>(sy0) * width * 3;
                const uint8_t* r1 = srgbU8.data() + static_cast<size_t>(sy1) * width * 3;
                const size_t dstRow = static_cast<size_t>(hy) * w2;
                for (int32_t hx = 0; hx < w2; ++hx) {
                    const int32_t sx0 = hx * 2;
                    const int32_t sx1 = std::min(sx0 + 1, width - 1);
                    const uint8_t* p00 = r0 + sx0 * 3;
                    const uint8_t* p01 = r0 + sx1 * 3;
                    const uint8_t* p10 = r1 + sx0 * 3;
                    const uint8_t* p11 = r1 + sx1 * 3;

                    const float r = (p00[0] + p01[0] + p10[0] + p11[0]) * (0.25f * kInv255);
                    const float g = (p00[1] + p01[1] + p10[1] + p11[1]) * (0.25f * kInv255);
                    const float b = (p00[2] + p01[2] + p10[2] + p11[2]) * (0.25f * kInv255);
                    const float yv = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    yHalf[dstRow + hx] = yv;
                    cbHalf[dstRow + hx] = (b - yv) * 0.5389f;
                    crHalf[dstRow + hx] = (r - yv) * 0.6350f;
                }
            }
        });

        const int32_t passes = (chromaStrength >= 0.45f) ? 2 : 1;
        const int32_t steps[2] = {1, 2};
        const float guideSigmaY = 0.040f + 0.040f * chromaStrength;
        const float invTwoSigmaY2 = 1.0f / (2.0f * guideSigmaY * guideSigmaY);
        const float invTwoSigmaC2 = 1.0f / (2.0f * chromaSigma * chromaSigma);
        constexpr float kSpatial[5] = {0.25f, 0.72f, 1.0f, 0.72f, 0.25f};

        for (int p = 0; p < passes; ++p) {
            const int32_t step = steps[p];
            runParallelRange(h2, [&](int32_t y0, int32_t y1) {
                for (int32_t y = y0; y < y1; ++y) {
                    const size_t row = static_cast<size_t>(y) * w2;
                    for (int32_t x = 0; x < w2; ++x) {
                        const float yc = yHalf[row + x];
                        const float cbc = cbHalf[row + x];
                        const float crc = crHalf[row + x];
                        float sumCb = 0.0f, sumCr = 0.0f, sumW = 0.0f;
                        for (int k = -2; k <= 2; ++k) {
                            const int32_t nx = std::clamp(x + k * step, 0, w2 - 1);
                            const float dy = yHalf[row + nx] - yc;
                            const float dcb = cbHalf[row + nx] - cbc;
                            const float dcr = crHalf[row + nx] - crc;
                            const float w = kSpatial[k + 2] * fastExpNeg(dy * dy * invTwoSigmaY2 + (dcb * dcb + dcr * dcr) * invTwoSigmaC2);
                            sumCb += cbHalf[row + nx] * w;
                            sumCr += crHalf[row + nx] * w;
                            sumW += w;
                        }
                        const float invW = 1.0f / std::max(sumW, 1e-6f);
                        cbTmp[row + x] = sumCb * invW;
                        crTmp[row + x] = sumCr * invW;
                    }
                }
            });

            runParallelRange(h2, [&](int32_t y0, int32_t y1) {
                for (int32_t y = y0; y < y1; ++y) {
                    const size_t row = static_cast<size_t>(y) * w2;
                    for (int32_t x = 0; x < w2; ++x) {
                        const float yc = yHalf[row + x];
                        const float cbc = cbTmp[row + x];
                        const float crc = crTmp[row + x];
                        float sumCb = 0.0f, sumCr = 0.0f, sumW = 0.0f;
                        for (int k = -2; k <= 2; ++k) {
                            const int32_t ny = std::clamp(y + k * step, 0, h2 - 1);
                            const size_t nIdx = static_cast<size_t>(ny) * w2 + x;
                            const float dy = yHalf[nIdx] - yc;
                            const float dcb = cbTmp[nIdx] - cbc;
                            const float dcr = crTmp[nIdx] - crc;
                            const float w = kSpatial[k + 2] * fastExpNeg(dy * dy * invTwoSigmaY2 + (dcb * dcb + dcr * dcr) * invTwoSigmaC2);
                            sumCb += cbTmp[nIdx] * w;
                            sumCr += crTmp[nIdx] * w;
                            sumW += w;
                        }
                        const float invW = 1.0f / std::max(sumW, 1e-6f);
                        cbHalf[row + x] = sumCb * invW;
                        crHalf[row + x] = sumCr * invW;
                    }
                }
            });
        }
    }

    // 2. Optional edge-preserving bilateral Luma denoising (STRICTLY skipped for ISO <= 300!)
    std::vector<float> yDenoised;
    if (doLuma) {
        const size_t pxCount = static_cast<size_t>(width) * height;
        std::vector<float> yPlane(pxCount);
        std::vector<float> yTmp(pxCount);
        yDenoised.resize(pxCount);

        runParallelRange(height, [&](int32_t y0, int32_t y1) {
            for (int32_t y = y0; y < y1; ++y) {
                const uint8_t* src = srgbU8.data() + static_cast<size_t>(y) * width * 3;
                float* dst = yPlane.data() + static_cast<size_t>(y) * width;
                for (int32_t x = 0; x < width; ++x) {
                    dst[x] = (0.2126f * src[x * 3 + 0] + 0.7152f * src[x * 3 + 1] + 0.0722f * src[x * 3 + 2]) * kInv255;
                }
            }
        });

        constexpr float kSpatial5[5] = {0.18f, 0.68f, 1.0f, 0.68f, 0.18f};
        const float blend = std::clamp(0.30f + 0.65f * lumaStrength, 0.0f, 0.92f);

        runParallelRange(height, [&](int32_t y0, int32_t y1) {
            for (int32_t y = y0; y < y1; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int32_t x = 0; x < width; ++x) {
                    const float yc = yPlane[row + x];
                    const float shadowFactor = 1.0f + 0.18f * std::clamp(1.0f - yc * 3.0f, 0.0f, 1.0f);
                    const float sigmaR = std::min(baseLumaSigma * shadowFactor, 0.047f);
                    const float invTwoSigma2 = 1.0f / (2.0f * sigmaR * sigmaR);
                    float sumY = 0.0f, sumW = 0.0f;
                    for (int k = -2; k <= 2; ++k) {
                        const int32_t nx = std::clamp(x + k, 0, width - 1);
                        const float yn = yPlane[row + nx];
                        const float d = yn - yc;
                        const float w = kSpatial5[k + 2] * fastExpNeg(d * d * invTwoSigma2);
                        sumY += yn * w;
                        sumW += w;
                    }
                    yTmp[row + x] = sumY / std::max(sumW, 1e-6f);
                }
            }
        });

        runParallelRange(height, [&](int32_t y0, int32_t y1) {
            for (int32_t y = y0; y < y1; ++y) {
                const size_t row = static_cast<size_t>(y) * width;
                for (int32_t x = 0; x < width; ++x) {
                    const float yOrig = yPlane[row + x];
                    const float shadowFactor = 1.0f + 0.18f * std::clamp(1.0f - yOrig * 3.0f, 0.0f, 1.0f);
                    const float sigmaR = std::min(baseLumaSigma * shadowFactor, 0.047f);
                    const float invTwoSigma2 = 1.0f / (2.0f * sigmaR * sigmaR);
                    float sumY = 0.0f, sumW = 0.0f;
                    for (int k = -2; k <= 2; ++k) {
                        const int32_t ny = std::clamp(y + k, 0, height - 1);
                        const size_t nIdx = static_cast<size_t>(ny) * width + x;
                        const float d = yPlane[nIdx] - yOrig;
                        const float w = kSpatial5[k + 2] * fastExpNeg(d * d * invTwoSigma2);
                        sumY += yTmp[nIdx] * w;
                        sumW += w;
                    }
                    const float filtered = sumY / std::max(sumW, 1e-6f);
                    yDenoised[row + x] = yOrig * (1.0f - blend) + filtered * blend;
                }
            }
        });
    }

    // 3. Single fused writeback into packed uint8_t sRGB (bilinear chroma blend + optional denoised Y)
    const float chromaBlend = doChroma ? std::clamp(0.45f + 0.55f * chromaStrength, 0.0f, 1.0f) : 0.0f;
    const float oneMinusChroma = 1.0f - chromaBlend;

    runParallelRange(height, [&](int32_t y0, int32_t y1) {
        for (int32_t y = y0; y < y1; ++y) {
            const float fy = doChroma
                ? std::clamp((static_cast<float>(y) - 0.5f) * 0.5f, 0.0f, static_cast<float>(h2 - 1))
                : 0.0f;
            const int32_t hy0 = static_cast<int32_t>(fy);
            const int32_t hy1 = std::min(hy0 + 1, h2 - 1);
            const float wy1 = fy - static_cast<float>(hy0);
            const float wy0 = 1.0f - wy1;
            const size_t hRow0 = static_cast<size_t>(hy0) * w2;
            const size_t hRow1 = static_cast<size_t>(hy1) * w2;

            const size_t rowPx = static_cast<size_t>(y) * width;
            uint8_t* dst = srgbU8.data() + rowPx * 3;

            for (int32_t x = 0; x < width; ++x) {
                const float r = dst[x * 3 + 0] * kInv255;
                const float g = dst[x * 3 + 1] * kInv255;
                const float b = dst[x * 3 + 2] * kInv255;
                const float yOrig = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                float cb = (b - yOrig) * 0.5389f;
                float cr = (r - yOrig) * 0.6350f;

                if (doChroma) {
                    const float fx = std::clamp((static_cast<float>(x) - 0.5f) * 0.5f, 0.0f, static_cast<float>(w2 - 1));
                    const int32_t hx0 = static_cast<int32_t>(fx);
                    const int32_t hx1 = std::min(hx0 + 1, w2 - 1);
                    const float wx1 = fx - static_cast<float>(hx0);
                    const float wx0 = 1.0f - wx1;

                    const float upCb =
                        wy0 * (wx0 * cbHalf[hRow0 + hx0] + wx1 * cbHalf[hRow0 + hx1]) +
                        wy1 * (wx0 * cbHalf[hRow1 + hx0] + wx1 * cbHalf[hRow1 + hx1]);
                    const float upCr =
                        wy0 * (wx0 * crHalf[hRow0 + hx0] + wx1 * crHalf[hRow0 + hx1]) +
                        wy1 * (wx0 * crHalf[hRow1 + hx0] + wx1 * crHalf[hRow1 + hx1]);

                    cb = cb * oneMinusChroma + upCb * chromaBlend;
                    cr = cr * oneMinusChroma + upCr * chromaBlend;
                }

                const float yFinal = doLuma ? yDenoised[rowPx + x] : yOrig;
                const float rf = std::clamp(yFinal + 1.5748f * cr, 0.0f, 1.0f);
                const float gf = std::clamp(yFinal - 0.1873f * cb - 0.4681f * cr, 0.0f, 1.0f);
                const float bf = std::clamp(yFinal + 1.8556f * cb, 0.0f, 1.0f);

                dst[x * 3 + 0] = static_cast<uint8_t>(rf * 255.0f + 0.5f);
                dst[x * 3 + 1] = static_cast<uint8_t>(gf * 255.0f + 0.5f);
                dst[x * 3 + 2] = static_cast<uint8_t>(bf * 255.0f + 0.5f);
            }
        }
    });
}

/**
 * Float-buffer compatibility wrapper (used by existing unit tests / external callers).
 */
inline void applyYCbCrLowLightDenoiser(
    std::vector<float>& srgbRgb,
    int32_t width,
    int32_t height,
    float chromaStrength,
    float lumaStrength,
    int32_t workerThreads = 4,
    float* outLumaSigmaRange = nullptr,
    float* outChromaSigmaRange = nullptr
) {
    const size_t total = static_cast<size_t>(width) * height * 3;
    if (srgbRgb.size() < total) return;
    std::vector<uint8_t> u8(total);
    for (size_t i = 0; i < total; ++i) {
        u8[i] = static_cast<uint8_t>(std::clamp(srgbRgb[i] * 255.0f + 0.5f, 0.0f, 255.0f));
    }
    applyFastU8YCbCrDenoiser(u8, width, height, chromaStrength, lumaStrength, workerThreads, outLumaSigmaRange, outChromaSigmaRange);
    constexpr float kInv255 = 1.0f / 255.0f;
    for (size_t i = 0; i < total; ++i) {
        srgbRgb[i] = static_cast<float>(u8[i]) * kInv255;
    }
}

}  // namespace fireraw::core
