#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "LinearImage.h"

namespace fireraw::core {

enum class ColorProfile : int32_t {
    NATURAL = 0,    // Default: calibrated photographic contrast, clarity, skin-protected vibrance
    VIVID = 1,      // Deeper punchy contrast, clarity, richer vibrance with moderate skin protection
    NEUTRAL = 2,    // Faithful flat-ish reference curve, minimal clarity, 1.00x saturation
    MONOCHROME = 3  // P&B: classic high-contrast monochrome (R == G == B bit-exact)
};

struct ColorProfileParams {
    float contrast = 1.18f;      // Photographic S-curve midtone slope on luminance Y
    float shadowAnchor = 0.012f; // Soft toe anchor below ~0.06 without crushing blacks
    float clarity = 0.14f;       // Local microcontrast strength (1/8-res luminance unsharp)
    float vibrance = 1.10f;      // Adaptive low-saturation boost (skin-protected)
    float saturation = 1.04f;    // Global chroma multiplier (0.00 for Monochrome)
    float skinProtect = 0.75f;   // 0..1 reduction of vibrance/sat boost on skin hues
    bool isMonochrome = false;
};

inline ColorProfile colorProfileFromInt(int32_t value) noexcept {
    switch (value) {
        case 1: return ColorProfile::VIVID;
        case 2: return ColorProfile::NEUTRAL;
        case 3: return ColorProfile::MONOCHROME;
        case 0:
        default: return ColorProfile::NATURAL;
    }
}

inline const char* colorProfileName(ColorProfile profile) noexcept {
    switch (profile) {
        case ColorProfile::NATURAL: return "NATURAL";
        case ColorProfile::VIVID: return "VIVID";
        case ColorProfile::NEUTRAL: return "NEUTRAL";
        case ColorProfile::MONOCHROME: return "MONOCHROME";
    }
    return "NATURAL";
}

inline ColorProfileParams getColorProfileParams(
    ColorProfile profile,
    bool isFrontCamera = false
) noexcept {
    switch (profile) {
        case ColorProfile::NEUTRAL:
            return {
                /*contrast=*/1.02f,
                /*shadowAnchor=*/0.000f,
                /*clarity=*/0.04f,
                /*vibrance=*/1.00f,
                /*saturation=*/isFrontCamera ? 0.98f : 1.00f,
                /*skinProtect=*/isFrontCamera ? 0.50f : 0.00f,
                /*isMonochrome=*/false
            };
        case ColorProfile::VIVID:
            if (isFrontCamera) {
                return {
                    /*contrast=*/1.22f,
                    /*shadowAnchor=*/0.014f,
                    /*clarity=*/0.16f,
                    /*vibrance=*/1.10f,
                    /*saturation=*/1.03f,
                    /*skinProtect=*/0.80f,
                    /*isMonochrome=*/false
                };
            }
            return {
                /*contrast=*/1.30f,
                /*shadowAnchor=*/0.018f,
                /*clarity=*/0.22f,
                /*vibrance=*/1.24f,
                /*saturation=*/1.12f,
                /*skinProtect=*/0.55f,
                /*isMonochrome=*/false
            };
        case ColorProfile::MONOCHROME:
            return {
                /*contrast=*/1.28f,
                /*shadowAnchor=*/0.020f,
                /*clarity=*/0.24f,
                /*vibrance=*/1.00f,
                /*saturation=*/0.00f,
                /*skinProtect=*/0.00f,
                /*isMonochrome=*/true
            };
        case ColorProfile::NATURAL:
        default:
            if (isFrontCamera) {
                // Conservative chroma & strong skin protection for front selfie sensors
                return {
                    /*contrast=*/1.12f,
                    /*shadowAnchor=*/0.008f,
                    /*clarity=*/0.10f,
                    /*vibrance=*/1.00f,
                    /*saturation=*/0.96f,
                    /*skinProtect=*/0.90f,
                    /*isMonochrome=*/false
                };
            }
            return {
                /*contrast=*/1.18f,
                /*shadowAnchor=*/0.012f,
                /*clarity=*/0.14f,
                /*vibrance=*/1.10f,
                /*saturation=*/1.04f,
                /*skinProtect=*/0.78f,
                /*isMonochrome=*/false
            };
    }
}

struct Mat3 {
    // Row-major 3x3 matrix: m[row * 3 + col]
    std::array<float, 9> m{
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };

    float& operator()(int r, int c) noexcept { return m[r * 3 + c]; }
    float operator()(int r, int c) const noexcept { return m[r * 3 + c]; }
};

inline Mat3 multiplyMat3(const Mat3& a, const Mat3& b) noexcept {
    Mat3 out{};
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            out(r, c) = a(r, 0) * b(0, c) + a(r, 1) * b(1, c) + a(r, 2) * b(2, c);
        }
    }
    return out;
}

inline std::array<float, 3> multiplyMat3Vec3(const Mat3& a, float x, float y, float z) noexcept {
    return {
        a(0, 0) * x + a(0, 1) * y + a(0, 2) * z,
        a(1, 0) * x + a(1, 1) * y + a(1, 2) * z,
        a(2, 0) * x + a(2, 1) * y + a(2, 2) * z
    };
}

inline Mat3 lerpMat3(const Mat3& a, const Mat3& b, float weightA) noexcept {
    const float wA = std::clamp(weightA, 0.0f, 1.0f);
    const float wB = 1.0f - wA;
    Mat3 out{};
    for (int i = 0; i < 9; ++i) {
        out.m[i] = wA * a.m[i] + wB * b.m[i];
    }
    return out;
}

inline Mat3 mat3FromArray(const float* arr9) noexcept {
    Mat3 out{};
    if (arr9) {
        for (int i = 0; i < 9; ++i) out.m[i] = arr9[i];
    }
    return out;
}

inline bool invertMat3(const Mat3& a, Mat3& invOut) noexcept {
    const double c00 = static_cast<double>(a(1, 1)) * a(2, 2) - static_cast<double>(a(1, 2)) * a(2, 1);
    const double c01 = -(static_cast<double>(a(1, 0)) * a(2, 2) - static_cast<double>(a(1, 2)) * a(2, 0));
    const double c02 = static_cast<double>(a(1, 0)) * a(2, 1) - static_cast<double>(a(1, 1)) * a(2, 0);

    const double det = static_cast<double>(a(0, 0)) * c00
                     + static_cast<double>(a(0, 1)) * c01
                     + static_cast<double>(a(0, 2)) * c02;
    if (std::abs(det) < 1e-10) {
        return false;
    }

    const double invDet = 1.0 / det;
    invOut(0, 0) = static_cast<float>(c00 * invDet);
    invOut(0, 1) = static_cast<float>((-(static_cast<double>(a(0, 1)) * a(2, 2) - static_cast<double>(a(0, 2)) * a(2, 1))) * invDet);
    invOut(0, 2) = static_cast<float>((static_cast<double>(a(0, 1)) * a(1, 2) - static_cast<double>(a(0, 2)) * a(1, 1)) * invDet);

    invOut(1, 0) = static_cast<float>(c01 * invDet);
    invOut(1, 1) = static_cast<float>((static_cast<double>(a(0, 0)) * a(2, 2) - static_cast<double>(a(0, 2)) * a(2, 0)) * invDet);
    invOut(1, 2) = static_cast<float>((-(static_cast<double>(a(0, 0)) * a(1, 2) - static_cast<double>(a(0, 2)) * a(1, 0))) * invDet);

    invOut(2, 0) = static_cast<float>(c02 * invDet);
    invOut(2, 1) = static_cast<float>((-(static_cast<double>(a(0, 0)) * a(2, 1) - static_cast<double>(a(0, 1)) * a(2, 0))) * invDet);
    invOut(2, 2) = static_cast<float>((static_cast<double>(a(0, 0)) * a(1, 1) - static_cast<double>(a(0, 1)) * a(1, 0)) * invDet);
    return true;
}

inline bool isMatrixNonZero(const float* mat9) noexcept {
    if (!mat9) return false;
    float absSum = 0.0f;
    for (int i = 0; i < 9; ++i) {
        if (!std::isfinite(mat9[i])) return false;
        absSum += std::abs(mat9[i]);
    }
    return absSum > 1e-4f;
}

/**
 * Exact Android Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT mapping:
 *   0 = RGGB: (0,0)=R, (1,0)=G, (0,1)=G, (1,1)=B
 *   1 = GRBG: (0,0)=G, (1,0)=R, (0,1)=B, (1,1)=G
 *   2 = GBRG: (0,0)=G, (1,0)=B, (0,1)=R, (1,1)=G
 *   3 = BGGR: (0,0)=B, (1,0)=G, (0,1)=G, (1,1)=R
 * Returns channel index: 0 = Red, 1 = Green, 2 = Blue.
 */
inline int cfaChannelAt(CfaPattern cfa, int x, int y) noexcept {
    const int phase = ((y & 1) << 1) | (x & 1);
    switch (cfa) {
        case CfaPattern::RGGB: {
            static constexpr int kMap[4] = {0, 1, 1, 2};
            return kMap[phase];
        }
        case CfaPattern::GRBG: {
            static constexpr int kMap[4] = {1, 0, 2, 1};
            return kMap[phase];
        }
        case CfaPattern::GBRG: {
            static constexpr int kMap[4] = {1, 2, 0, 1};
            return kMap[phase];
        }
        case CfaPattern::BGGR: {
            static constexpr int kMap[4] = {2, 1, 1, 0};
            return kMap[phase];
        }
    }
    return 1;
}

/**
 * Official Android Camera2 LensShadingMap channel index for any Bayer pixel (x, y) and CFA layout.
 * STATISTICS_LENS_SHADING_CORRECTION_MAP ALWAYS stores 4 gains in [0]=R, [1]=G_even, [2]=G_odd, [3]=B
 * order regardless of sensor CFA (RGGB, GRBG, GBRG, BGGR).
 */
inline int lscChannelForCfaPixel(CfaPattern cfa, int x, int y) noexcept {
    const int ch = cfaChannelAt(cfa, x, y);
    if (ch == 0) return 0;                 // R  -> lsc[0]
    if (ch == 2) return 3;                 // B  -> lsc[3]
    return ((y & 1) == 0) ? 1 : 2;         // Ge (even row) -> lsc[1], Go (odd row) -> lsc[2]
}

inline CfaPattern cfaFromInt(int32_t value) noexcept {
    switch (value) {
        case 0: return CfaPattern::RGGB;
        case 1: return CfaPattern::GRBG;
        case 2: return CfaPattern::GBRG;
        case 3: return CfaPattern::BGGR;
        default: return CfaPattern::RGGB;
    }
}

/**
 * Standard Adobe DNG / Android Camera2 SENSOR_REFERENCE_ILLUMINANT tag -> Correlated Color Temp (K).
 */
inline float dngIlluminantToCctKelvin(int32_t illuminantCode) noexcept {
    switch (illuminantCode) {
        case 1:  return 5500.0f; // Daylight
        case 2:  return 4200.0f; // Fluorescent
        case 3:  return 2856.0f; // Tungsten
        case 4:  return 5500.0f; // Flash
        case 9:  return 5500.0f; // Fine Weather
        case 10: return 6500.0f; // Cloudy Weather
        case 11: return 7500.0f; // Shade
        case 12: return 6500.0f; // Daylight Fluorescent (D 5700 - 7100K)
        case 13: return 5000.0f; // Day White Fluorescent (N 4600 - 5400K)
        case 14: return 4200.0f; // Cool White Fluorescent (W 3900 - 4500K)
        case 15: return 3450.0f; // White Fluorescent (WW 3200 - 3700K)
        case 17: return 2856.0f; // Standard Light A (Tungsten)
        case 18: return 4874.0f; // Standard Light B
        case 19: return 6774.0f; // Standard Light C
        case 20: return 5503.0f; // D55
        case 21: return 6504.0f; // D65
        case 22: return 7504.0f; // D75
        case 23: return 5003.0f; // D50
        case 24: return 3200.0f; // ISO Studio Tungsten
        default: return 0.0f;    // Unknown / unspecified
    }
}

/**
 * McCamy's cubic approximation: CIE 1931 xy chromaticity -> Correlated Color Temperature (K).
 * Accurate to < 2K across StandardA (2856K) .. D65 (6504K) .. D75 (7504K).
 */
inline float cieXyToCctKelvin(float x, float y) noexcept {
    const float denom = 0.1858f - y;
    if (std::abs(denom) < 1e-4f) return 5500.0f;
    const float n = (x - 0.3320f) / denom;
    const float cct = ((449.0f * n + 3525.0f) * n + 6823.3f) * n + 5520.33f;
    if (!std::isfinite(cct)) return 5500.0f;
    return std::clamp(cct, 2000.0f, 12000.0f);
}

inline float computeMiredWeight(float cctK, float t1K, float t2K) noexcept {
    if (t1K <= 100.0f || t2K <= 100.0f || std::abs(t1K - t2K) < 50.0f) {
        return 1.0f;
    }
    const float invT = 1.0f / std::clamp(cctK, 1500.0f, 20000.0f);
    const float inv1 = 1.0f / t1K;
    const float inv2 = 1.0f / t2K;
    return std::clamp((invT - inv2) / (inv1 - inv2), 0.0f, 1.0f);
}

// Bradford chromatic adaptation matrix: XYZ D50 -> XYZ D65
inline constexpr Mat3 kBradfordD50ToD65{{
     0.9555766f, -0.0230393f,  0.0631636f,
    -0.0282895f,  1.0099416f,  0.0210077f,
     0.0122982f, -0.0204830f,  1.3299098f
}};

// Standard XYZ D65 -> Linear sRGB (Rec.709 primaries)
inline constexpr Mat3 kXyzD65ToLinearSrgb{{
     3.2404542f, -1.5371385f, -0.4985314f,
    -0.9692660f,  1.8760108f,  0.0415560f,
     0.0556434f, -0.2040259f,  1.0572252f
}};

// Bradford cone response matrix M_BFD and its inverse
inline constexpr Mat3 kBradfordCone{{
     0.8951000f,  0.2664000f, -0.1614000f,
    -0.7502000f,  1.7135000f,  0.0367000f,
     0.0389000f, -0.0685000f,  1.0296000f
}};

inline constexpr Mat3 kBradfordConeInv{{
     0.9869929f, -0.1470543f,  0.1599627f,
     0.4323053f,  0.5183603f,  0.0492912f,
    -0.0085287f,  0.0400428f,  0.9684867f
}};

inline constexpr std::array<float, 3> kWhiteXyzD50 = {0.96422f, 1.00000f, 0.82521f};
inline constexpr std::array<float, 3> kWhiteXyzD65 = {0.95047f, 1.00000f, 1.08883f};

inline Mat3 buildBradfordAdaptation(
    const std::array<float, 3>& srcWhite,
    const std::array<float, 3>& dstWhite
) noexcept {
    const auto srcCone = multiplyMat3Vec3(kBradfordCone, srcWhite[0], srcWhite[1], srcWhite[2]);
    const auto dstCone = multiplyMat3Vec3(kBradfordCone, dstWhite[0], dstWhite[1], dstWhite[2]);

    Mat3 diag{};
    diag(0, 0) = (std::abs(srcCone[0]) > 1e-6f) ? (dstCone[0] / srcCone[0]) : 1.0f;
    diag(1, 1) = (std::abs(srcCone[1]) > 1e-6f) ? (dstCone[1] / srcCone[1]) : 1.0f;
    diag(2, 2) = (std::abs(srcCone[2]) > 1e-6f) ? (dstCone[2] / srcCone[2]) : 1.0f;

    return multiplyMat3(kBradfordConeInv, multiplyMat3(diag, kBradfordCone));
}

inline std::array<float, 3> computeWhiteBalanceGains(
    const float neutralColorPoint[3],
    bool hasNeutralPoint,
    const float colorCorrectionGains[4],
    bool hasColorCorrectionGains
) noexcept {
    if (hasNeutralPoint &&
        neutralColorPoint[0] > 1e-4f &&
        neutralColorPoint[1] > 1e-4f &&
        neutralColorPoint[2] > 1e-4f &&
        std::isfinite(neutralColorPoint[0]) &&
        std::isfinite(neutralColorPoint[1]) &&
        std::isfinite(neutralColorPoint[2])) {
        const float invR = 1.0f / neutralColorPoint[0];
        const float invG = 1.0f / neutralColorPoint[1];
        const float invB = 1.0f / neutralColorPoint[2];
        return {invR / invG, 1.0f, invB / invG};
    }

    if (hasColorCorrectionGains &&
        colorCorrectionGains[0] > 1e-4f &&
        colorCorrectionGains[3] > 1e-4f) {
        const float gAvg = 0.5f * (colorCorrectionGains[1] + colorCorrectionGains[2]);
        const float safeG = (gAvg > 1e-4f) ? gAvg : 1.0f;
        return {
            colorCorrectionGains[0] / safeG,
            1.0f,
            colorCorrectionGains[3] / safeG
        };
    }

    return {1.0f, 1.0f, 1.0f};
}

struct DualIlluminantCalibrationInput {
    int32_t illuminant1 = 0;
    int32_t illuminant2 = 0;
    const float* forwardMatrix1 = nullptr;
    bool hasForwardMatrix1 = false;
    const float* forwardMatrix2 = nullptr;
    bool hasForwardMatrix2 = false;
    const float* colorTransform1 = nullptr;
    bool hasColorTransform1 = false;
    const float* colorTransform2 = nullptr;
    bool hasColorTransform2 = false;
    const float* calibrationTransform1 = nullptr;
    bool hasCalibrationTransform1 = false;
    const float* calibrationTransform2 = nullptr;
    bool hasCalibrationTransform2 = false;
    const float* neutralColorPoint = nullptr;
    bool hasNeutralColorPoint = false;
};

struct DualIlluminantResult {
    Mat3 camToLinSrgb{};
    float estimatedCctKelvin = 5500.0f;
    float interpWeight1 = 1.0f; // 1.0 = 100% Illuminant 1, 0.0 = 100% Illuminant 2
    bool usedDualIlluminant = false;
    bool usedForwardMatrix = false;
};

inline void normalizeWhiteRowPreserving(Mat3& m) noexcept {
    const auto whiteOut = multiplyMat3Vec3(m, 1.0f, 1.0f, 1.0f);
    if (whiteOut[0] > 0.2f && whiteOut[1] > 0.2f && whiteOut[2] > 0.2f &&
        std::isfinite(whiteOut[0]) && std::isfinite(whiteOut[1]) && std::isfinite(whiteOut[2])) {
        for (int r = 0; r < 3; ++r) {
            const float rowScale = 1.0f / whiteOut[r];
            for (int c = 0; c < 3; ++c) {
                m(r, c) *= rowScale;
            }
        }
    }
}

/**
 * Hue-preserving soft gamut compression in Linear sRGB right after the 3x3 CCM multiply.
 * Prevents abrupt channel clipping (e.g. negative Blue in skin tones -> yellow-orange/ochre twist,
 * or negative Red in gray-blue backgrounds -> hyper-saturated electric blue) by smoothly pulling
 * out-of-gamut pixels along the constant-luminance, constant-hue vector toward neutral (Y, Y, Y).
 * Leaves strictly in-gamut pixels completely untouched.
 */
inline std::array<float, 3> softGamutCompressLinearSrgb(float r, float g, float b) noexcept {
    const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    if (y <= 1e-7f) {
        return {0.0f, 0.0f, 0.0f};
    }

    const float minC = std::min(r, std::min(g, b));
    // Soft margin only activates when a channel actually goes negative (out of sRGB gamut).
    // Pulls negative channels gently back to >= 0.012*Y so skin hues never slam into harsh B=0.
    if (minC < 0.0f) {
        const float targetFloor = 0.012f * y;
        const float denom = std::max(y - minC, 1e-6f);
        const float t = std::clamp((targetFloor - minC) / denom, 0.0f, 1.0f);
        r = r + t * (y - r);
        g = g + t * (y - g);
        b = b + t * (y - b);
    }

    return {
        std::max(0.0f, r),
        std::max(0.0f, g),
        std::max(0.0f, b)
    };
}

/**
 * Gently moderates aggressive front-camera CCMs whose off-diagonal terms cause excessive chroma
 * gain (common on MediaTek front sensors calibrated for a downstream ISP 3D skin LUT).
 * Strictly preserves row sums == 1.0 so neutral gray (1,1,1) always maps to (1,1,1).
 */
inline bool dampenExtremeFrontCcmIfNeeded(
    Mat3& camToLinSrgb,
    bool isFrontCamera,
    float& outDampAlpha
) noexcept {
    outDampAlpha = 0.0f;
    if (!isFrontCamera) return false;

    float maxRowL1 = 0.0f;
    float maxOffDiag = 0.0f;
    for (int r = 0; r < 3; ++r) {
        float rowL1 = 0.0f;
        for (int c = 0; c < 3; ++c) {
            const float a = std::abs(camToLinSrgb(r, c));
            rowL1 += a;
            if (r != c) {
                maxOffDiag = std::max(maxOffDiag, a);
            }
        }
        maxRowL1 = std::max(maxRowL1, rowL1);
    }

    // Standard sRGB camera matrices have row L1 ~1.6-2.1 and max off-diagonal ~0.35-0.60.
    // Aggressive front sensors often exceed L1 > 2.25 or |offDiag| > 0.65.
    if (maxRowL1 <= 2.25f && maxOffDiag <= 0.65f) {
        return false;
    }

    const float alphaL1 = (maxRowL1 > 2.25f) ? ((maxRowL1 - 2.25f) * 0.22f) : 0.0f;
    const float alphaOff = (maxOffDiag > 0.65f) ? ((maxOffDiag - 0.65f) * 0.35f) : 0.0f;
    const float alpha = std::clamp(std::max(alphaL1, alphaOff), 0.10f, 0.30f);

    camToLinSrgb = lerpMat3(Mat3{}, camToLinSrgb, alpha);
    normalizeWhiteRowPreserving(camToLinSrgb);
    outDampAlpha = alpha;
    return true;
}

/**
 * Full Adobe DNG Dual-Illuminant Calibration Solver:
 *  1. Solves scene Correlated Color Temperature (CCT) iteratively (5 iterations) from
 *     CaptureResult.SENSOR_NEUTRAL_COLOR_POINT using CalibrationTransform1/2 & ColorTransform1/2.
 *  2. Computes mired (1/T) interpolation weight g in [0, 1] between Illuminant 1 and Illuminant 2.
 *  3. Interpolates ForwardMatrix1/2 (preferred, DNG 1.2+ spec) or ColorTransform1/2 (fallback)
 *     in mired space, applying CalibrationTransform if non-identity and Bradford D50->D65
 *     adaptation into Linear sRGB with exact white-point preservation (1,1,1) -> (1,1,1).
 */
inline DualIlluminantResult solveDualIlluminantCameraToLinearSrgb(
    const DualIlluminantCalibrationInput& in,
    const std::array<float, 3>& wbGains
) noexcept {
    DualIlluminantResult res{};

    const bool fm1Ok = in.hasForwardMatrix1 && isMatrixNonZero(in.forwardMatrix1);
    const bool fm2Ok = in.hasForwardMatrix2 && isMatrixNonZero(in.forwardMatrix2);
    const bool ct1Ok = in.hasColorTransform1 && isMatrixNonZero(in.colorTransform1);
    const bool ct2Ok = in.hasColorTransform2 && isMatrixNonZero(in.colorTransform2);
    const bool cal1Ok = in.hasCalibrationTransform1 && isMatrixNonZero(in.calibrationTransform1);
    const bool cal2Ok = in.hasCalibrationTransform2 && isMatrixNonZero(in.calibrationTransform2);

    const float t1 = dngIlluminantToCctKelvin(in.illuminant1);
    const float t2 = dngIlluminantToCctKelvin(in.illuminant2);
    const bool hasTwoTemps = (t1 > 100.0f && t2 > 100.0f && std::abs(t1 - t2) >= 50.0f);
    const bool hasDualMatrices = hasTwoTemps && ((fm1Ok && fm2Ok) || (ct1Ok && ct2Ok));

    const Mat3 ct1 = ct1Ok ? mat3FromArray(in.colorTransform1) : Mat3{};
    const Mat3 ct2 = ct2Ok ? mat3FromArray(in.colorTransform2) : ct1;
    const Mat3 cal1 = cal1Ok ? mat3FromArray(in.calibrationTransform1) : Mat3{};
    const Mat3 cal2 = cal2Ok ? mat3FromArray(in.calibrationTransform2) : cal1;

    // Scene neutral in raw camera space (fall back to inverse wbGains when neutralColorPoint absent)
    std::array<float, 3> rawNeutral = {
        1.0f / std::max(wbGains[0], 1e-4f),
        1.0f / std::max(wbGains[1], 1e-4f),
        1.0f / std::max(wbGains[2], 1e-4f)
    };
    if (in.hasNeutralColorPoint && in.neutralColorPoint &&
        in.neutralColorPoint[0] > 1e-4f && in.neutralColorPoint[1] > 1e-4f && in.neutralColorPoint[2] > 1e-4f &&
        std::isfinite(in.neutralColorPoint[0]) && std::isfinite(in.neutralColorPoint[1]) && std::isfinite(in.neutralColorPoint[2])) {
        rawNeutral = {in.neutralColorPoint[0], in.neutralColorPoint[1], in.neutralColorPoint[2]};
    }

    float cct = 5000.0f;
    float weight1 = 1.0f;

    // Iterative DNG CCT solver (5 iterations converges to < 1K)
    if (ct1Ok) {
        if (hasTwoTemps && ct2Ok) {
            for (int iter = 0; iter < 5; ++iter) {
                weight1 = computeMiredWeight(cct, t1, t2);
                const Mat3 ctInterp = lerpMat3(ct1, ct2, weight1);
                const Mat3 calInterp = lerpMat3(cal1, cal2, weight1);
                const Mat3 xyzToCam = multiplyMat3(calInterp, ctInterp);
                Mat3 camToXyz{};
                if (!invertMat3(xyzToCam, camToXyz)) break;

                const auto xyz = multiplyMat3Vec3(camToXyz, rawNeutral[0], rawNeutral[1], rawNeutral[2]);
                const float sum = xyz[0] + xyz[1] + xyz[2];
                if (sum <= 1e-5f || !std::isfinite(sum)) break;
                const float nextCct = cieXyToCctKelvin(xyz[0] / sum, xyz[1] / sum);
                if (std::abs(nextCct - cct) < 0.5f) {
                    cct = nextCct;
                    break;
                }
                cct = nextCct;
            }
            weight1 = computeMiredWeight(cct, t1, t2);
        } else {
            const Mat3 xyzToCam = multiplyMat3(cal1, ct1);
            Mat3 camToXyz{};
            if (invertMat3(xyzToCam, camToXyz)) {
                const auto xyz = multiplyMat3Vec3(camToXyz, rawNeutral[0], rawNeutral[1], rawNeutral[2]);
                const float sum = xyz[0] + xyz[1] + xyz[2];
                if (sum > 1e-5f && std::isfinite(sum)) {
                    cct = cieXyToCctKelvin(xyz[0] / sum, xyz[1] / sum);
                }
            }
            weight1 = hasTwoTemps ? computeMiredWeight(cct, t1, t2) : 1.0f;
        }
    } else if (hasTwoTemps) {
        // Rough heuristic CCT from R/B white-balance ratio when ColorTransform is missing
        const float rbRatio = wbGains[0] / std::max(wbGains[2], 1e-4f);
        cct = std::clamp(5000.0f * (rbRatio / 1.15f), 2600.0f, 7500.0f);
        weight1 = computeMiredWeight(cct, t1, t2);
    } else if (t1 > 100.0f) {
        cct = t1;
        weight1 = 1.0f;
    }

    res.estimatedCctKelvin = cct;
    res.interpWeight1 = weight1;
    res.usedDualIlluminant = hasDualMatrices;

    const Mat3 calInterp = (cal1Ok || cal2Ok) ? lerpMat3(cal1, cal2, weight1) : Mat3{};

    // Path A: ForwardMatrix (preferred Adobe DNG path, maps WB Camera Reference -> XYZ D50)
    if (fm1Ok || fm2Ok) {
        Mat3 fm{};
        if (fm1Ok && fm2Ok && hasTwoTemps) {
            fm = lerpMat3(mat3FromArray(in.forwardMatrix1), mat3FromArray(in.forwardMatrix2), weight1);
        } else if (fm1Ok) {
            fm = mat3FromArray(in.forwardMatrix1);
        } else {
            fm = mat3FromArray(in.forwardMatrix2);
        }

        // If CalibrationTransform is non-identity, undo it in camera space while keeping WB neutral at (1,1,1):
        // CamRef = inv(Cal) * inv(diag(wb)) * CamWB, re-scaled by diag(1 / (inv(Cal) * rawNeutral))
        Mat3 refFromWbCam{};
        Mat3 calInv{};
        if ((cal1Ok || cal2Ok) && invertMat3(calInterp, calInv)) {
            Mat3 invWbDiag{};
            invWbDiag(0, 0) = 1.0f / std::max(wbGains[0], 1e-4f);
            invWbDiag(1, 1) = 1.0f / std::max(wbGains[1], 1e-4f);
            invWbDiag(2, 2) = 1.0f / std::max(wbGains[2], 1e-4f);
            const Mat3 rawFromWb = multiplyMat3(calInv, invWbDiag);
            const auto refWhite = multiplyMat3Vec3(rawFromWb, 1.0f, 1.0f, 1.0f);
            if (refWhite[0] > 1e-4f && refWhite[1] > 1e-4f && refWhite[2] > 1e-4f) {
                Mat3 renorm{};
                renorm(0, 0) = 1.0f / refWhite[0];
                renorm(1, 1) = 1.0f / refWhite[1];
                renorm(2, 2) = 1.0f / refWhite[2];
                refFromWbCam = multiplyMat3(renorm, rawFromWb);
            }
        }

        const Mat3 fmFull = multiplyMat3(fm, refFromWbCam);
        const Mat3 camToXyzD65 = multiplyMat3(kBradfordD50ToD65, fmFull);
        Mat3 camToSrgb = multiplyMat3(kXyzD65ToLinearSrgb, camToXyzD65);
        normalizeWhiteRowPreserving(camToSrgb);
        res.camToLinSrgb = camToSrgb;
        res.usedForwardMatrix = true;
        return res;
    }

    // Path B: Dual ColorTransform fallback (XYZ -> Camera, inverted & Bradford-adapted to D65)
    if (ct1Ok || ct2Ok) {
        const Mat3 ctInterp = (ct1Ok && ct2Ok && hasTwoTemps) ? lerpMat3(ct1, ct2, weight1) : (ct1Ok ? ct1 : ct2);
        const Mat3 xyzToCam = multiplyMat3(calInterp, ctInterp);
        Mat3 camToSceneXyz{};
        if (invertMat3(xyzToCam, camToSceneXyz)) {
            Mat3 invWbDiag{};
            invWbDiag(0, 0) = 1.0f / std::max(wbGains[0], 1e-4f);
            invWbDiag(1, 1) = 1.0f / std::max(wbGains[1], 1e-4f);
            invWbDiag(2, 2) = 1.0f / std::max(wbGains[2], 1e-4f);

            const Mat3 wbCamToSceneXyz = multiplyMat3(camToSceneXyz, invWbDiag);
            auto sceneWhite = multiplyMat3Vec3(wbCamToSceneXyz, 1.0f, 1.0f, 1.0f);
            if (sceneWhite[1] > 1e-4f) {
                const float normY = 1.0f / sceneWhite[1];
                sceneWhite[0] *= normY;
                sceneWhite[1] = 1.0f;
                sceneWhite[2] *= normY;
                const Mat3 adaptToD65 = buildBradfordAdaptation(sceneWhite, kWhiteXyzD65);
                Mat3 camToXyzD65 = multiplyMat3(adaptToD65, wbCamToSceneXyz);
                for (float& v : camToXyzD65.m) v *= normY;
                Mat3 camToSrgb = multiplyMat3(kXyzD65ToLinearSrgb, camToXyzD65);
                normalizeWhiteRowPreserving(camToSrgb);
                res.camToLinSrgb = camToSrgb;
                return res;
            }
        }
    }

    res.camToLinSrgb = Mat3{};
    return res;
}

/**
 * Legacy single-illuminant convenience wrapper (delegates to dual-illuminant solver).
 */
inline Mat3 buildWbCameraToLinearSrgbMatrix(
    const float* forwardMatrix9,
    bool hasForwardMatrix,
    const float* colorTransform9,
    bool hasColorTransform,
    const std::array<float, 3>& wbGains
) noexcept {
    DualIlluminantCalibrationInput in{};
    in.forwardMatrix1 = forwardMatrix9;
    in.hasForwardMatrix1 = hasForwardMatrix;
    in.colorTransform1 = colorTransform9;
    in.hasColorTransform1 = hasColorTransform;
    return solveDualIlluminantCameraToLinearSrgb(in, wbGains).camToLinSrgb;
}

/**
 * Exact IEC 61966-2-1 Linear sRGB -> Display sRGB OETF.
 */
inline float linearToSrgb(float c) noexcept {
    c = std::clamp(c, 0.0f, 1.0f);
    if (c <= 0.0031308f) {
        return 12.92f * c;
    }
    return 1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f;
}

/**
 * Exact IEC 61966-2-1 Display sRGB -> Linear sRGB EOTF.
 */
inline float srgbToLinear(float s) noexcept {
    s = std::clamp(s, 0.0f, 1.0f);
    if (s <= 0.04045f) {
        return s / 12.92f;
    }
    return std::pow((s + 0.055f) / 1.055f, 2.4f);
}

inline float smoothstep01(float edge0, float edge1, float x) noexcept {
    const float t = std::clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

/**
 * Ultra-fast 4096-entry 1D LUT for IEC 61966-2-1 Linear sRGB -> Display sRGB OETF
 * with exact linear near-black toe and linear interpolation.
 */
struct SrgbOetfLut {
    static constexpr int32_t kSize = 4096;
    std::array<float, kSize + 1> table{};

    SrgbOetfLut() noexcept {
        for (int32_t i = 0; i <= kSize; ++i) {
            const float x = static_cast<float>(i) / static_cast<float>(kSize);
            table[i] = linearToSrgb(x);
        }
    }

    inline float eval(float c) const noexcept {
        if (c <= 0.0f) return 0.0f;
        if (c <= 0.0031308f) return 12.92f * c;
        if (c >= 1.0f) return 1.0f;
        const float scaled = c * static_cast<float>(kSize);
        const int32_t idx = static_cast<int32_t>(scaled);
        const float frac = scaled - static_cast<float>(idx);
        return table[idx] + frac * (table[idx + 1] - table[idx]);
    }
};

inline const SrgbOetfLut& getSrgbOetfLut() noexcept {
    static const SrgbOetfLut kLut;
    return kLut;
}

inline float linearToSrgbFast(float c) noexcept {
    return getSrgbOetfLut().eval(c);
}

/**
 * Luminance-Preserving Photographic Tone Curve + Display S-Curve LUT (4 profiles x 4096 entries):
 *  - Operates strictly on linear luminance Y = 0.2126*R + 0.7152*G + 0.0722*B so RGB ratios
 *    (skin hue, neutral grays, blue skies) are 100% preserved with ZERO orange/red channel twist!
 *  - Pipeline baked into the 4096-entry LUT (zero exp/pow/tanh per pixel at runtime):
 *      1. Gentle linear midtone lift + C2 tanh highlight compression shoulder (protects HDR > 1.0).
 *      2. Convert Y to display sRGB [0..1].
 *      3. Apply profile-specific soft shadow anchor below ~0.06 (no crushed blacks, no milky fog).
 *      4. Apply normalized photographic sigmoid S-curve on display Y with exact midtone slope = contrast.
 *      5. Convert mapped display Y back to linear Y_out so linear RGB can be scaled proportionally
 *         before the SINGLE sRGB OETF LUT pass!
 */
struct LuminanceToneLuts {
    static constexpr int32_t kNumProfiles = 4;
    static constexpr int32_t kSize = 4096;
    static constexpr float kMaxY = 4.0f;
    static constexpr float kInvMaxY = 1.0f / kMaxY;
    std::array<std::array<float, kSize + 1>, kNumProfiles> curveLut{};

    static float solveSigmoidSteepnessForSlope(float targetContrast, float pivot) noexcept {
        if (targetContrast <= 1.005f) return 0.1f;
        float lo = 0.1f;
        float hi = 10.0f;
        for (int iter = 0; iter < 16; ++iter) {
            const float mid = 0.5f * (lo + hi);
            const float s0 = 1.0f / (1.0f + std::exp(mid * pivot));
            const float s1 = 1.0f / (1.0f + std::exp(-mid * (1.0f - pivot)));
            const float slopeAtPivot = (0.25f * mid) / std::max(s1 - s0, 1e-5f);
            if (slopeAtPivot < targetContrast) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return 0.5f * (lo + hi);
    }

    LuminanceToneLuts() noexcept {
        constexpr float kPivot = 0.46f;
        constexpr float kKnee = 0.70f;
        constexpr float kHeadroom = 1.0f - kKnee;
        constexpr float kBaseMidLift = 0.18f;
        constexpr float kBaseToe = 0.030f;

        for (int p = 0; p < kNumProfiles; ++p) {
            const ColorProfile prof = colorProfileFromInt(p);
            const ColorProfileParams cp = getColorProfileParams(prof);
            const float a = solveSigmoidSteepnessForSlope(cp.contrast, kPivot);
            const float s0 = 1.0f / (1.0f + std::exp(a * kPivot));
            const float s1 = 1.0f / (1.0f + std::exp(-a * (1.0f - kPivot)));
            const float invRange = 1.0f / std::max(s1 - s0, 1e-5f);

            for (int32_t i = 0; i <= kSize; ++i) {
                // Sqrt-spaced domain for ultra-high precision in shadows & midtones [0 .. 0.3]
                const float u = static_cast<float>(i) / static_cast<float>(kSize);
                const float y = u * u * kMaxY;

                // 1. Subtle linear midtone lift (keeps faces bright like native camera, 0 stays 0)
                const float shadowBase = y / (y + kBaseToe);
                const float midFalloff = 1.0f - y / (y + 0.35f);
                const float yLifted = y * (1.0f + kBaseMidLift * shadowBase * midFalloff);

                // 2. Smooth C2 highlight shoulder above knee
                float yShoulder = yLifted;
                if (yLifted > kKnee) {
                    yShoulder = kKnee + kHeadroom * std::tanh((yLifted - kKnee) / kHeadroom);
                }
                yShoulder = std::clamp(yShoulder, 0.0f, 1.0f);

                // 3. Display-space luminance soft shadow anchor below ~0.06 (strictly monotonic, 0 -> 0)
                const float yDisp = linearToSrgb(yShoulder);
                const float toeFade = smoothstep01(0.0f, 0.045f, yDisp) * (1.0f - smoothstep01(0.045f, 0.24f, yDisp));
                const float yAnchored = std::clamp(yDisp - cp.shadowAnchor * toeFade, 0.0f, 1.0f);

                // 4. Photographic normalized sigmoid S-curve on display luminance Y
                const float sig = 1.0f / (1.0f + std::exp(-a * (yAnchored - kPivot)));
                const float yDispOut = std::clamp((sig - s0) * invRange, 0.0f, 1.0f);

                // 5. Store equivalent linear Y_out so RGB is scaled in linear space before single sRGB OETF
                curveLut[p][i] = srgbToLinear(yDispOut);
            }
            curveLut[p][0] = 0.0f;
            curveLut[p][kSize] = 1.0f;
        }
    }

    inline float eval(int profileIdx, float y) const noexcept {
        if (y <= 0.0f) return 0.0f;
        if (y >= kMaxY) return 1.0f;
        const int safeIdx = std::clamp(profileIdx, 0, kNumProfiles - 1);
        const float u = std::sqrt(y * kInvMaxY);
        const float scaled = u * static_cast<float>(kSize);
        const int32_t idx = std::min(static_cast<int32_t>(scaled), kSize - 1);
        const float frac = scaled - static_cast<float>(idx);
        const auto& tbl = curveLut[safeIdx];
        return tbl[idx] + frac * (tbl[idx + 1] - tbl[idx]);
    }
};

inline const LuminanceToneLuts& getLuminanceToneLuts() noexcept {
    static const LuminanceToneLuts kLuts;
    return kLuts;
}

/**
 * Computes a smooth [0..1] skin-tone protection mask in display sRGB space.
 * Targets warm peach / beige / brown skin hues (R > G > B, hue in ~8..46 deg, moderate sat)
 * so vibrance/saturation boosts enrich skies/foliage/clothing without turning faces orange/red.
 */
inline float computeSkinToneProtectionMask(float sr, float sg, float sb, float sy, float sat) noexcept {
    if (sr <= sg || sg <= sb) return 0.0f;
    const float span = sr - sb;
    if (span < 0.03f) return 0.0f;
    // Hue fraction within red->yellow sector [0=pure red, 1=pure yellow]: skin lives in ~0.16..0.72
    const float h = (sg - sb) / span;
    const float hueMask = smoothstep01(0.12f, 0.24f, h) * (1.0f - smoothstep01(0.62f, 0.80f, h));
    const float satMask = smoothstep01(0.08f, 0.18f, sat) * (1.0f - smoothstep01(0.55f, 0.78f, sat));
    const float lumaMask = smoothstep01(0.14f, 0.28f, sy) * (1.0f - smoothstep01(0.82f, 0.95f, sy));
    return hueMask * satMask * lumaMask;
}

/**
 * Scene-referred Linear sRGB -> Display-referred sRGB [0..1]:
 *  1. Luminance-preserving highlight shoulder + photographic display S-curve:
 *     Y -> Y_out, RGB_out = RGB * (Y_out / max(Y, 1e-6)) (ZERO per-channel orange skin shift!).
 *  2. Smooth highlight desaturation strictly for Y > 0.85 (plus gamut safety if any channel > 1.0).
 *  3. SINGLE IEC 61966-2-1 sRGB OETF via 4096-entry LUT (ZERO double gamma!).
 *  4. Profile-driven chroma shaping:
 *     - MONOCHROME (P&B): bit-exact R == G == B == Y_srgb (Cb = 0, Cr = 0).
 *     - NEUTRAL / NATURAL / VIVID: skin-tone-protected vibrance + calibrated saturation.
 */
inline std::array<float, 3> applyLuminanceToneMapAndSrgbFast(
    float r,
    float g,
    float b,
    ColorProfile profile = ColorProfile::NATURAL,
    bool isFrontCamera = false
) noexcept {
    const auto safeRgb = softGamutCompressLinearSrgb(r, g, b);
    r = safeRgb[0];
    g = safeRgb[1];
    b = safeRgb[2];

    const int pIdx = static_cast<int>(profile);
    const ColorProfileParams cp = getColorProfileParams(profile, isFrontCamera);
    const auto& toneLuts = getLuminanceToneLuts();
    const auto& srgbLut = getSrgbOetfLut();

    const float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
    if (y <= 1e-7f) {
        return {0.0f, 0.0f, 0.0f};
    }

    const float yOut = toneLuts.eval(pIdx, y);

    // P&B Monochrome fast path: pure luminance with photographic S-curve (R == G == B bit-exact)
    if (cp.isMonochrome || cp.saturation <= 1e-4f) {
        const float monoSrgb = srgbLut.eval(yOut);
        return {monoSrgb, monoSrgb, monoSrgb};
    }

    const float scale = yOut / y;
    float lr = r * scale;
    float lg = g * scale;
    float lb = b * scale;

    // Smooth highlight desaturation ONLY for very bright highlights (Y > 0.85) + gamut rolloff if maxC > 1.0
    const float maxC = std::max(lr, std::max(lg, lb));
    if (y > 0.85f || maxC > 1.0f) {
        const float hiDesat = (y > 0.85f) ? (0.60f * smoothstep01(0.85f, 2.0f, y)) : 0.0f;
        float gamutDesat = 0.0f;
        if (maxC > 1.0f && maxC > yOut + 1e-5f) {
            gamutDesat = std::clamp((maxC - 1.0f) / (maxC - yOut), 0.0f, 1.0f);
        }
        const float desat = std::max(hiDesat, gamutDesat);
        if (desat > 0.0f) {
            lr = lr + (yOut - lr) * desat;
            lg = lg + (yOut - lg) * desat;
            lb = lb + (yOut - lb) * desat;
        }
    }

    // SINGLE IEC 61966-2-1 sRGB OETF (strictly once in the entire pipeline)
    float sr = srgbLut.eval(lr);
    float sg = srgbLut.eval(lg);
    float sb = srgbLut.eval(lb);

    // Profile-driven Vibrance + Saturation with explicit skin-tone protection
    if (cp.vibrance > 1.001f || cp.saturation > 1.001f || cp.saturation < 0.999f) {
        const float sy = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb;
        const float sMax = std::max(sr, std::max(sg, sb));
        const float sMin = std::min(sr, std::min(sg, sb));
        const float sat = (sMax > 1e-4f) ? ((sMax - sMin) / sMax) : 0.0f;

        const float skinMask = (cp.skinProtect > 1e-3f)
            ? computeSkinToneProtectionMask(sr, sg, sb, sy, sat)
            : 0.0f;

        const float shadowProtect = smoothstep01(0.02f, 0.09f, sy);
        const float highlightProtect = 1.0f - 0.65f * smoothstep01(0.84f, 0.99f, sy);
        const float envMask = shadowProtect * highlightProtect;

        // Vibrance boosts muted colors more than already-saturated colors, attenuated on skin tones
        const float vibGain = 1.0f + (cp.vibrance - 1.0f) * (1.0f - 0.70f * sat) * (1.0f - cp.skinProtect * skinMask) * envMask;
        // Saturation gently shapes overall chroma, half-attenuated on skin tones
        const float satGain = 1.0f + (cp.saturation - 1.0f) * (1.0f - 0.55f * cp.skinProtect * skinMask) * envMask;
        float boost = vibGain * satGain;

        const float dr = sr - sy;
        const float dg = sg - sy;
        const float db = sb - sy;
        const float maxPosDelta = std::max(dr, std::max(dg, db));
        if (maxPosDelta > 1e-4f && sy < 0.985f && boost > 1.0f) {
            boost = std::min(boost, std::max(1.0f, (0.994f - sy) / maxPosDelta));
        }
        const float minNegDelta = std::min(dr, std::min(dg, db));
        if (minNegDelta < -1e-4f && sy > 0.02f && boost > 1.0f) {
            boost = std::min(boost, std::max(1.0f, (sy - 0.008f) / (-minNegDelta)));
        }

        sr = std::clamp(sy + dr * boost, 0.0f, 1.0f);
        sg = std::clamp(sy + dg * boost, 0.0f, 1.0f);
        sb = std::clamp(sy + db * boost, 0.0f, 1.0f);
    }

    return {sr, sg, sb};
}

/**
 * Compatibility alias (all callers now receive luminance-preserving tone mapping).
 */
inline std::array<float, 3> applyAgxAndSrgbFast(
    float r,
    float g,
    float b,
    ColorProfile profile = ColorProfile::NATURAL
) noexcept {
    return applyLuminanceToneMapAndSrgbFast(r, g, b, profile);
}

inline std::array<float, 3> applyAgxToneMapLinear(
    float r,
    float g,
    float b,
    ColorProfile profile = ColorProfile::NATURAL
) noexcept {
    const auto srgb = applyLuminanceToneMapAndSrgbFast(r, g, b, profile);
    return {
        srgbToLinear(srgb[0]),
        srgbToLinear(srgb[1]),
        srgbToLinear(srgb[2])
    };
}

}  // namespace fireraw::core
