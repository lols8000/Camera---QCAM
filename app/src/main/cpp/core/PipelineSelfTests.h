#pragma once

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <random>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "BurstMergeEngine.h"
#include "ColorScience.h"
#include "DemosaicRcd.h"
#include "RawProcessor.h"
#include "WorkerPool.h"
#include "YCbCrDenoiser.h"

namespace fireraw::core::tests {

struct SelfTestResult {
    bool passed = false;
    std::string report;
};

/**
 * Comprehensive C++20 unit test suite covering:
 *  1. All 4 Bayer CFA patterns (RGGB, GRBG, GBRG, BGGR) with neutral gray + pure red + rowStride padding.
 *  2. ColorTransform1 inverse + PostRawSensitivityBoost=200 + 90-degree rotation.
 *  3. High-ISO Multi-Frame Fusion SNR improvement (10 shifted noisy frames -> significant noise std-dev reduction).
 *  4. YCbCr Low-Light Denoiser (ISO <= 400 luma bypass, sigmaRange in [0.015, 0.050], half-res chroma + sharp edge preservation).
 *  5. Shifted Sharp Vertical & Horizontal Edge Alignment (6 frames shifted by +4, -2, +6 px -> razor sharp edge, ZERO double-edge/blur!).
 *  6. 2.0x Bayer-phase-pure RAW zoom crop on GBRG (Redmi 12 Main) and BGGR (Redmi 12 Front) + Catmull-Rom upscale -> zero color inversion!
 *  7. AgX Punchy/Vivid/Neutral 1D LUT + 4096-entry sRGB LUT -> anchored black 0.0, balanced mid-gray 0.18, vivid color progression!
 */
/**
 * Dedicated tonal calibration unit test validating:
 *  1. Linear (0.0, 0.0, 0.0) -> final 8-bit <= 2
 *  2. Linear (0.01, 0.01, 0.01) -> final 8-bit in [15, 40] (immediately catches double-gamma!)
 *  3. Linear (0.18, 0.18, 0.18) -> final 8-bit in [105, 135]
 *  4. Linear (1.0, 1.0, 1.0) -> final 8-bit >= 242 (immediately catches AgX white compression!)
 *  5. Linear strong red (0.6, 0.05, 0.05) -> strong R, low G/B (no milky/dusty rose!)
 *  6. Full-range Rec.709 YCbCr denoiser identity (0 -> 0, 255 -> 255) + soft black-point dehaze.
 */
inline bool testToneCurveNoMilkyBlacks(std::ostringstream& log) {
    auto toByte = [](float v) -> int {
        return static_cast<int>(std::clamp(v * 255.0f + 0.5f, 0.0f, 255.0f));
    };

    bool toneOk = true;
    const ColorProfile profiles[4] = {
        ColorProfile::NATURAL,
        ColorProfile::VIVID,
        ColorProfile::NEUTRAL,
        ColorProfile::MONOCHROME
    };
    const char* profNames[4] = {"NATURAL", "VIVID", "NEUTRAL", "MONOCHROME"};

    for (int p = 0; p < 4; ++p) {
        const ColorProfile prof = profiles[p];
        const auto out000 = applyAgxAndSrgbFast(0.0f, 0.0f, 0.0f, prof);
        const auto out001 = applyAgxAndSrgbFast(0.01f, 0.01f, 0.01f, prof);
        const auto out018 = applyAgxAndSrgbFast(0.18f, 0.18f, 0.18f, prof);
        const auto out100 = applyAgxAndSrgbFast(1.0f, 1.0f, 1.0f, prof);
        const auto outRed = applyAgxAndSrgbFast(0.60f, 0.05f, 0.05f, prof);

        const int b000 = toByte(out000[1]);
        const int b001 = toByte(out001[1]);
        const int b018 = toByte(out018[1]);
        const int b100 = toByte(out100[1]);
        const int rR = toByte(outRed[0]);
        const int rG = toByte(outRed[1]);
        const int rB = toByte(outRed[2]);

        const bool check0 = (b000 <= 2);
        const bool check1 = (b001 >= 15 && b001 <= 40);
        const bool check2 = (b018 >= 105 && b018 <= 135);
        const bool check3 = (b100 >= 242);
        const bool check4 = (prof == ColorProfile::MONOCHROME)
            ? (rR == rG && rG == rB && rG >= 100 && rG <= 155)
            : ((rR >= 198) && (rG <= 70) && (rB <= 70) && ((rR - rG) >= 135));

        const bool profPass = check0 && check1 && check2 && check3 && check4;
        log << "[testToneCurveNoMilkyBlacks-" << profNames[p] << "] "
            << "0.0=" << b000 << " 0.01=" << b001 << " 0.18=" << b018 << " 1.0=" << b100
            << " Red=(" << rR << "," << rG << "," << rB << ") "
            << (profPass ? "PASS\n" : "FAIL\n");
        if (!profPass) toneOk = false;
    }

    // Verify Full-Range Rec.709 YCbCr denoiser preserves exact black (0.0) and pure white (1.0)
    std::vector<float> fullRangePatch(16 * 16 * 3, 0.0f);
    for (int y = 0; y < 16; ++y) {
        for (int x = 0; x < 16; ++x) {
            const float v = (x < 8) ? 0.0f : 1.0f;
            const size_t idx = (static_cast<size_t>(y) * 16 + x) * 3;
            fullRangePatch[idx + 0] = v;
            fullRangePatch[idx + 1] = v;
            fullRangePatch[idx + 2] = v;
        }
    }
    applyYCbCrLowLightDenoiser(fullRangePatch, 16, 16, /*chroma=*/0.8f, /*luma=*/0.6f, /*workers=*/1);
    const int ycbcrBlack = toByte(fullRangePatch[(8 * 16 + 2) * 3]);
    const int ycbcrWhite = toByte(fullRangePatch[(8 * 16 + 13) * 3]);
    const bool ycbcrFullRangeOk = (ycbcrBlack <= 1) && (ycbcrWhite >= 254);

    // Verify natural shadow & white dynamic range without artificial face-darkening dehaze
    constexpr int32_t HW = 64, HH = 64;
    std::vector<float> sceneBayer(static_cast<size_t>(HW) * HH, 0.0f);
    for (int y = 0; y < HH; ++y) {
        for (int x = 0; x < HW; ++x) {
            const float val = (x < HW / 4) ? 0.006f : ((x < HW * 3 / 4) ? 0.18f : 0.92f);
            sceneBayer[static_cast<size_t>(y) * HW + x] = val;
        }
    }
    RawProcessParams sceneParams{};
    sceneParams.width = HW;
    sceneParams.height = HH;
    sceneParams.cfa = CfaPattern::GBRG;
    sceneParams.colorProfile = ColorProfile::NATURAL;
    sceneParams.iso = 100;
    sceneParams.lumaSharpenAmount = 0.0f;
    sceneParams.chromaDenoiseOverride = 0.0f;
    sceneParams.lumaDenoiseOverride = 0.0f;
    sceneParams.workerThreads = 1;
    std::vector<uint32_t> sceneOut(static_cast<size_t>(HW) * HH, 0);
    int32_t hOutW = 0, hOutH = 0;
    ProcessedPipelineStats sceneStats{};
    developLinearBayerToPixels<false>(std::move(sceneBayer), sceneParams, sceneOut.data(), HW, hOutW, hOutH, sceneStats);
    const bool rangeOk = (sceneStats.finalJpegY.p01 <= 26) &&
                         (sceneStats.finalJpegY.p50 >= 115 && sceneStats.finalJpegY.p50 <= 140) &&
                         (sceneStats.finalJpegY.p99 >= 235);

    log << "[YCbCrFullRange+DynRange] ycbcrBlack=" << ycbcrBlack << " ycbcrWhite=" << ycbcrWhite
        << " finalY(p01/p50/p99)=" << sceneStats.finalJpegY.p01 << "/"
        << sceneStats.finalJpegY.p50 << "/" << sceneStats.finalJpegY.p99 << " "
        << ((ycbcrFullRangeOk && rangeOk) ? "PASS\n" : "FAIL\n");

    return toneOk && ycbcrFullRangeOk && rangeOk;
}

/**
 * End-to-end Color Profile & Photographic Contrast unit test:
 * Processes the EXACT SAME synthetic multi-tone RAW buffer (shadows, lower-midtones,
 * mid-gray, highlights, local-clarity texture blocks, color patch, and skin-tone patch)
 * across all 4 profiles (NEUTRAL, NATURAL, VIVID, MONOCHROME) and asserts:
 *  1. stdDev(Y) and (p95 - p05) in NATURAL and VIVID are strictly > NEUTRAL.
 *  2. MONOCHROME (P&B) has bit-exact R == G == B on every pixel (maxDiff == 0).
 *  3. NATURAL keeps linear skin tone (0.35, 0.20, 0.14) natural peach (no orange/red shift).
 *  4. 1/8-res Clarity measurably boosts midtone local contrast cleanly and quickly.
 */
inline bool testColorProfilesAndContrast(std::ostringstream& log) {
    constexpr int32_t W = 128;
    constexpr int32_t H = 96;
    constexpr int32_t kRowStrideBytes = W * 2 + 16;
    constexpr float kBlack[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    constexpr float kWhite = 1023.0f;
    constexpr float kNeutralPoint[3] = {0.52f, 1.00f, 0.64f};

    Mat3 d50ToSrgb = multiplyMat3(kXyzD65ToLinearSrgb, kBradfordD50ToD65);
    Mat3 canonicalForwardMatrix{};
    if (!invertMat3(d50ToSrgb, canonicalForwardMatrix)) {
        log << "[testColorProfilesAndContrast] FAIL: matrix inversion\n";
        return false;
    }

    // Build ONE shared synthetic RAW buffer (GBRG, Redmi 12 main sensor CFA)
    // Layout:
    //  - Top half (y < 48): 4 vertical tonal bands (0.015 shadow, 0.08 dark-mid, 0.22 mid, 0.78 highlight)
    //  - Bottom-left (y >= 48, x < 64): skin patch (0.35, 0.20, 0.14)
    //  - Bottom-right (y >= 48, x >= 64): 8x8 local-contrast texture blocks (0.12 vs 0.42) + warm/cool accents
    std::vector<uint8_t> rawBuf(static_cast<size_t>(H) * kRowStrideBytes, 0);
    for (int32_t y = 0; y < H; ++y) {
        auto* rowU16 = reinterpret_cast<uint16_t*>(rawBuf.data() + static_cast<size_t>(y) * kRowStrideBytes);
        for (int32_t x = 0; x < W; ++x) {
            float rgb[3] = {0.18f, 0.18f, 0.18f};
            if (y < H / 2) {
                if (x < W / 4) {
                    rgb[0] = rgb[1] = rgb[2] = 0.015f;
                } else if (x < W / 2) {
                    rgb[0] = rgb[1] = rgb[2] = 0.080f;
                } else if (x < (W * 3) / 4) {
                    rgb[0] = rgb[1] = rgb[2] = 0.220f;
                } else {
                    rgb[0] = rgb[1] = rgb[2] = 0.780f;
                }
            } else if (x < W / 2) {
                // Calibrated skin-tone patch (linear sRGB 0.35, 0.20, 0.14)
                rgb[0] = 0.35f;
                rgb[1] = 0.20f;
                rgb[2] = 0.14f;
            } else {
                const bool brightTile = (((x >> 3) + (y >> 3)) & 1) != 0;
                if (brightTile) {
                    rgb[0] = 0.44f; rgb[1] = 0.32f; rgb[2] = 0.18f;
                } else {
                    rgb[0] = 0.09f; rgb[1] = 0.14f; rgb[2] = 0.22f;
                }
            }

            const int ch = cfaChannelAt(CfaPattern::GBRG, x, y);
            const float sensorLin = rgb[ch] * kNeutralPoint[ch];
            const int phase = ((y & 1) << 1) | (x & 1);
            const float dn = kBlack[phase] + sensorLin * (kWhite - kBlack[phase]);
            rowU16[x] = static_cast<uint16_t>(std::clamp(dn + 0.5f, 0.0f, kWhite));
        }
    }

    auto runProfile = [&](ColorProfile profile) {
        RawProcessParams p{};
        p.width = W;
        p.height = H;
        p.rowStrideBytes = kRowStrideBytes;
        p.cfa = CfaPattern::GBRG;
        p.colorProfile = profile;
        for (int i = 0; i < 4; ++i) p.blackLevel[i] = kBlack[i];
        p.whiteLevel = kWhite;
        for (int i = 0; i < 3; ++i) p.neutralColorPoint[i] = kNeutralPoint[i];
        p.hasNeutralColorPoint = true;
        for (int i = 0; i < 9; ++i) p.forwardMatrix[i] = canonicalForwardMatrix.m[i];
        p.hasForwardMatrix = true;
        p.iso = 100;
        p.postRawSensitivityBoost = 100;
        p.rotationDegrees = 0;
        p.lumaSharpenAmount = 0.0f;
        p.chromaDenoiseOverride = 0.0f;
        p.lumaDenoiseOverride = 0.0f;
        p.workerThreads = 1;
        return processSingleRawToArgb(rawBuf.data(), rawBuf.size(), p);
    };

    const auto outNeu = runProfile(ColorProfile::NEUTRAL);
    const auto outNat = runProfile(ColorProfile::NATURAL);
    const auto outViv = runProfile(ColorProfile::VIVID);
    const auto outMon = runProfile(ColorProfile::MONOCHROME);

    const auto& stNeu = outNeu.stats.finalJpegY;
    const auto& stNat = outNat.stats.finalJpegY;
    const auto& stViv = outViv.stats.finalJpegY;
    const auto& stMon = outMon.stats.finalJpegY;

    const bool profileIdsOk =
        (outNeu.stats.appliedColorProfileId == static_cast<int32_t>(ColorProfile::NEUTRAL)) &&
        (outNat.stats.appliedColorProfileId == static_cast<int32_t>(ColorProfile::NATURAL)) &&
        (outViv.stats.appliedColorProfileId == static_cast<int32_t>(ColorProfile::VIVID)) &&
        (outMon.stats.appliedColorProfileId == static_cast<int32_t>(ColorProfile::MONOCHROME));

    const int spreadNeu = stNeu.p95 - stNeu.p05;
    const int spreadNat = stNat.p95 - stNat.p05;
    const int spreadViv = stViv.p95 - stViv.p05;
    const int spreadMon = stMon.p95 - stMon.p05;

    // 1. Contrast spread & stdDev(Y) strictly higher in NATURAL, VIVID, and MONOCHROME vs NEUTRAL
    const bool contrastNatOk = (stNat.stdDev > stNeu.stdDev + 1.5f) && (spreadNat > spreadNeu + 4);
    const bool contrastVivOk = (stViv.stdDev > stNat.stdDev + 1.0f) && (spreadViv >= spreadNat);
    const bool contrastMonOk = (stMon.stdDev > stNeu.stdDev + 2.0f) && (spreadMon > spreadNeu + 6);

    // 2. MONOCHROME bit-exact R == G == B on EVERY SINGLE PIXEL
    int maxMonoChannelDiff = 0;
    for (uint32_t px : outMon.argbPixels) {
        const int r = static_cast<int>((px >> 16) & 0xFF);
        const int g = static_cast<int>((px >> 8) & 0xFF);
        const int b = static_cast<int>(px & 0xFF);
        maxMonoChannelDiff = std::max(maxMonoChannelDiff, std::max(std::abs(r - g), std::abs(g - b)));
    }
    const bool monoExactOk = (maxMonoChannelDiff == 0);

    // 3. NATURAL skin-tone patch (center of bottom-left quadrant) stays natural peach without orange/red shift
    const uint32_t skinPx = outNat.argbPixels[(H * 3 / 4) * outNat.width + (W / 4)];
    const int sR = static_cast<int>((skinPx >> 16) & 0xFF);
    const int sG = static_cast<int>((skinPx >> 8) & 0xFF);
    const int sB = static_cast<int>(skinPx & 0xFF);
    const float skinRg = static_cast<float>(sR) / static_cast<float>(std::max(sG, 1));
    const bool skinNaturalOk = (skinRg >= 1.15f && skinRg <= 1.38f) && (sG > sB + 8) && (sR < 215) && (sG >= 120);

    // 4. Profiles actually produce distinct outputs (profile parameter is NOT dropped or ignored)
    const uint32_t texPxNeu = outNeu.argbPixels[(H * 3 / 4) * outNeu.width + (W * 3 / 4)];
    const uint32_t texPxViv = outViv.argbPixels[(H * 3 / 4) * outViv.width + (W * 3 / 4)];
    const bool profilesDistinctOk = (texPxNeu != texPxViv);

    const bool passed = profileIdsOk && contrastNatOk && contrastVivOk && contrastMonOk &&
                        monoExactOk && skinNaturalOk && profilesDistinctOk;

    log << "[testColorProfilesAndContrast] "
        << "NEU(std=" << stNeu.stdDev << ",spread=" << spreadNeu << ") "
        << "NAT(std=" << stNat.stdDev << ",spread=" << spreadNat << ") "
        << "VIV(std=" << stViv.stdDev << ",spread=" << spreadViv << ") "
        << "MON(std=" << stMon.stdDev << ",spread=" << spreadMon << ",maxDiff=" << maxMonoChannelDiff << ") "
        << "skinNAT=(" << sR << "," << sG << "," << sB << ",R/G=" << skinRg << ") "
        << (passed ? "PASS\n" : "FAIL\n");
    return passed;
}

/**
 * Concurrency & big.LITTLE scheduler unit test validating:
 *  A. 100% bit-exact equivalence between 1-thread execution and 4-worker persistent
 *     WorkerPool dynamic strip/tile scheduling across BOTH StreamingBurstAccumulator
 *     (tile merge) and developLinearBayerToPixels<true> (LSC+WB, Malvar+CCM+AgX,
 *     ISO 1600 YCbCr Chroma+Luma denoise, Local Clarity, 3x3 USM + 90-deg rotation).
 *  B. Cooperative burst pause (setCapturePriority(true -> false)) pauses worker strips
 *     without deadlock and reports accurate wall-clock pausedForBurstMs telemetry.
 */
inline bool testPersistentPoolBitExactAndCooperativePause(std::ostringstream& log) {
    auto& pool = getGlobalWorkerPool();
    struct PauseResetGuard {
        PersistentWorkerPool& p;
        ~PauseResetGuard() { p.setCapturePriority(false); }
    } pauseGuard{pool};

    // --- Subtest A: Bit-exact 1-thread vs 4-worker dynamic strips ---
    constexpr int32_t W = 256;
    constexpr int32_t H = 256;
    constexpr int32_t rowStride = W * 2;
    const float bl4[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    constexpr float kWhite = 1023.0f;

    std::mt19937 rng(20261214u);
    std::uniform_int_distribution<int> noiseDist(-18, 18);

    std::vector<uint8_t> rawFrame0(static_cast<size_t>(W) * H * 2, 0);
    std::vector<uint8_t> rawFrame1(static_cast<size_t>(W) * H * 2, 0);
    for (int32_t y = 0; y < H; ++y) {
        for (int32_t x = 0; x < W; ++x) {
            const float baseVal = 140.0f + 560.0f * (static_cast<float>(x) / static_cast<float>(W)) +
                                  ((x / 32 + y / 32) % 2 == 0 ? 110.0f : -45.0f);
            const int v0 = std::clamp(static_cast<int>(baseVal) + noiseDist(rng), 64, 1023);
            const int v1 = std::clamp(static_cast<int>(baseVal) + noiseDist(rng), 64, 1023);
            const size_t byteIdx = (static_cast<size_t>(y) * W + x) * 2;
            rawFrame0[byteIdx] = static_cast<uint8_t>(v0 & 0xFF);
            rawFrame0[byteIdx + 1] = static_cast<uint8_t>((v0 >> 8) & 0xFF);
            rawFrame1[byteIdx] = static_cast<uint8_t>(v1 & 0xFF);
            rawFrame1[byteIdx + 1] = static_cast<uint8_t>((v1 >> 8) & 0xFF);
        }
    }

    auto runMerge = [&](int32_t threads) {
        fireraw::burst::StreamingBurstAccumulator acc(
            W, H, CfaPattern::GBRG, bl4, kWhite, /*iso=*/1600, /*isNightMode=*/true, threads
        );
        acc.addReferenceFrame(rawFrame0.data(), rawFrame0.size(), rowStride);
        acc.accumulateFrame(rawFrame1.data(), rawFrame1.size(), rowStride);
        return acc.finalizeNormalizedLinearBayerAndRelease();
    };

    const std::vector<float> mergedSingle = runMerge(1);
    pool.resetJobTelemetry();
    const std::vector<float> mergedMulti = runMerge(4);
    const bool mergeBitExact =
        mergedSingle.size() == mergedMulti.size() &&
        std::memcmp(mergedSingle.data(), mergedMulti.data(), mergedSingle.size() * sizeof(float)) == 0;

    std::vector<float> lsc(17 * 13 * 4, 1.08f);
    auto runDevelop = [&](int32_t threads) {
        std::vector<float> bayerCopy = mergedSingle;
        RawProcessParams p{};
        p.width = W;
        p.height = H;
        p.fullSensorWidth = W;
        p.fullSensorHeight = H;
        p.cfa = CfaPattern::GBRG;
        p.colorProfile = ColorProfile::VIVID;
        p.iso = 1600;
        p.rotationDegrees = 90;
        p.mirrorHorizontal = true;
        p.lscMap = lsc.data();
        p.lscCols = 17;
        p.lscRows = 13;
        p.workerThreads = threads;

        std::vector<uint32_t> outPixels(static_cast<size_t>(W) * H, 0);
        int32_t outW = 0, outH = 0;
        ProcessedPipelineStats st{};
        developLinearBayerToPixels<true>(std::move(bayerCopy), p, outPixels.data(), H, outW, outH, st);
        return outPixels;
    };

    const std::vector<uint32_t> devSingle = runDevelop(1);
    pool.resetJobTelemetry();
    const std::vector<uint32_t> devMulti = runDevelop(4);
    const PoolJobTelemetry devStats = pool.getJobTelemetry();

    const bool developBitExact =
        devSingle.size() == devMulti.size() &&
        std::memcmp(devSingle.data(), devMulti.data(), devSingle.size() * sizeof(uint32_t)) == 0;
    const int32_t totalStrips =
        devStats.workerStrips[0] + devStats.workerStrips[1] +
        devStats.workerStrips[2] + devStats.workerStrips[3];
    const bool poolActiveOk = (devStats.workerCount >= 2) && (totalStrips > 0);

    // --- Subtest B: Cooperative burst pause & deadlock-free resume ---
    pool.resetJobTelemetry();
    pool.setCapturePriority(true);

    std::atomic<int32_t> processedRows{0};
    std::atomic<bool> jobFinished{false};
    std::thread bgJob([&]() {
        pool.parallelForRows(512, 32, 4, [&](int32_t y0, int32_t y1) {
            processedRows.fetch_add(y1 - y0, std::memory_order_relaxed);
        });
        jobFinished.store(true, std::memory_order_release);
    });

    std::this_thread::sleep_for(std::chrono::milliseconds(60));
    const bool stayedPausedWhileCapturing = !jobFinished.load(std::memory_order_acquire);
    pool.setCapturePriority(false);
    bgJob.join();

    const PoolJobTelemetry pauseStats = pool.getJobTelemetry();
    const bool resumedCleanly =
        jobFinished.load(std::memory_order_acquire) &&
        (processedRows.load(std::memory_order_relaxed) == 512) &&
        (pauseStats.pausedForBurstMs >= 25.0f);

    const bool passed = mergeBitExact && developBitExact && poolActiveOk &&
                        stayedPausedWhileCapturing && resumedCleanly;

    log << "[testPersistentPoolBitExactAndCooperativePause] "
        << "mergeBitExact=" << (mergeBitExact ? "1" : "0")
        << " devBitExact=" << (developBitExact ? "1" : "0")
        << " workers=" << devStats.workerCount
        << " nice=" << devStats.workerNice
        << " strips=[" << devStats.workerStrips[0] << "," << devStats.workerStrips[1]
        << "," << devStats.workerStrips[2] << "," << devStats.workerStrips[3] << "]"
        << " pausedHeld=" << (stayedPausedWhileCapturing ? "1" : "0")
        << " pausedMs=" << pauseStats.pausedForBurstMs
        << " rows=" << processedRows.load() << " "
        << (passed ? "PASS\n" : "FAIL\n");
    return passed;
}

/**
 * Mandatory sub-pixel 4-plane Bayer alignment test:
 *  - Synthesizes 4 GBRG RAW frames (256x256, 10-bit black=64, white=1023, ISO 200 noise)
 *    with a sharp 1-pixel vertical optical edge plus horizontal anchor edge, shifted by
 *    ODD and FRACTIONAL sub-pixel amounts: dx = {0, +0.7, -1.3, +1.1}, dy = {0, -0.3, +0.6, -0.4}.
 *  - Asserts:
 *      1. Merged 1-pixel edge contrast >= 92% of the single reference frame (proving NO
 *         2-pixel quantization blur!).
 *      2. Flat-region noise std-dev strictly decreases (proving real multi-frame merging).
 *      3. Sharpness diagnostics (sharpnessSingleRef / sharpnessAfterMerge) are populated and preserved.
 */
inline bool testSubpixelBayerPlaneMergePreservesSharpness(std::ostringstream& log) {
    constexpr int32_t W = 256;
    constexpr int32_t H = 256;
    constexpr int32_t kStride = W * 2;
    constexpr float kBlack[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    constexpr float kWhite = 1023.0f;
    constexpr int32_t kIso = 200;

    auto smoothstep = [](float e0, float e1, float x) noexcept -> float {
        const float t = std::clamp((x - e0) / (e1 - e0), 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    };

    std::mt19937 rng(20260713u);
    std::normal_distribution<float> iso200Noise(0.0f, 7.5f);

    // Continuous scene sampled at sub-pixel shifted sensor coordinates (x - dx, y - dy):
    //  - Sharp 1-pixel vertical step at x = 160.0 (interior of 64px tile [128..192), NOT on boundary!)
    //  - Sharp 1-pixel horizontal step at y = 160.0 (interior of 64px tile [128..192), strong Y lock
    //    while keeping [28..92, 28..92] completely flat for SNR measurement)
    auto makeFractionalShiftedFrame = [&](float dx, float dy) {
        std::vector<uint8_t> buf(static_cast<size_t>(H) * kStride, 0);
        for (int32_t y = 0; y < H; ++y) {
            auto* row = reinterpret_cast<uint16_t*>(buf.data() + static_cast<size_t>(y) * kStride);
            const float sy = static_cast<float>(y) - dy;
            const float hStep = smoothstep(159.5f, 160.5f, sy);
            for (int32_t x = 0; x < W; ++x) {
                const float sx = static_cast<float>(x) - dx;
                const float vStep = smoothstep(159.5f, 160.5f, sx);
                // Top area (y < 160): clean vertical 1-px edge; bottom area: inverted step for 2D lock
                const float sig = (1.0f - hStep) * (0.16f + 0.62f * vStep) +
                                  hStep * (0.72f - 0.54f * vStep);
                const int phase = ((y & 1) << 1) | (x & 1);
                const float dn = kBlack[phase] + sig * (kWhite - kBlack[phase]) + iso200Noise(rng);
                row[x] = static_cast<uint16_t>(std::clamp(dn + 0.5f, 0.0f, kWhite));
            }
        }
        return buf;
    };

    const float shifts[4][2] = {
        { 0.0f,  0.0f},
        {+0.7f, -0.3f},
        {-1.3f, +0.6f},
        {+1.1f, -0.4f}
    };

    std::vector<uint8_t> refBuf = makeFractionalShiftedFrame(shifts[0][0], shifts[0][1]);

    // Linearize reference single frame for direct 1-px edge & flat-noise comparison
    RawProcessParams refParams{};
    refParams.width = W;
    refParams.height = H;
    refParams.rowStrideBytes = kStride;
    for (int i = 0; i < 4; ++i) refParams.blackLevel[i] = kBlack[i];
    refParams.whiteLevel = kWhite;
    const std::vector<float> singleLin = linearizeRawBayerNormalized(refBuf.data(), refBuf.size(), refParams);

    fireraw::burst::StreamingBurstAccumulator acc(
        W, H, CfaPattern::GBRG, kBlack, kWhite, kIso, /*isNightMode=*/false, /*workerThreads=*/4
    );
    acc.addReferenceFrame(refBuf.data(), refBuf.size(), kStride);
    for (int f = 1; f < 4; ++f) {
        std::vector<uint8_t> frameBuf = makeFractionalShiftedFrame(shifts[f][0], shifts[f][1]);
        acc.accumulateFrame(frameBuf.data(), frameBuf.size(), kStride);
    }

    const std::vector<float> mergedLin = acc.finalizeNormalizedLinearBayerAndRelease();
    const auto metrics = acc.metrics();

    // Measure exact 1-pixel vertical edge contrast across x = 159 -> 160 along y in [40, 144)
    auto measureOnePxEdgeContrast = [&](const std::vector<float>& bayer) -> float {
        double sum = 0.0;
        int n = 0;
        for (int32_t y = 40; y < 144; ++y) {
            const float left = bayer[static_cast<size_t>(y) * W + 159];
            const float right = bayer[static_cast<size_t>(y) * W + 160];
            sum += static_cast<double>(right - left);
            ++n;
        }
        return static_cast<float>(sum / std::max(n, 1));
    };

    // Measure flat-region noise std-dev in x in [28, 92), y in [28, 92)
    auto measureFlatStd = [&](const std::vector<float>& bayer) -> float {
        double s = 0.0, s2 = 0.0;
        int n = 0;
        for (int32_t y = 28; y < 92; ++y) {
            for (int32_t x = 28; x < 92; ++x) {
                const double v = bayer[static_cast<size_t>(y) * W + x];
                s += v;
                s2 += v * v;
                ++n;
            }
        }
        const double mean = s / std::max(n, 1);
        return static_cast<float>(std::sqrt(std::max(0.0, s2 / std::max(n, 1) - mean * mean)));
    };

    const float singleEdge = measureOnePxEdgeContrast(singleLin);
    const float mergedEdge = measureOnePxEdgeContrast(mergedLin);
    const float edgeRetention = mergedEdge / std::max(singleEdge, 1e-5f);

    const float singleFlatStd = measureFlatStd(singleLin);
    const float mergedFlatStd = measureFlatStd(mergedLin);
    const float snrGain = singleFlatStd / std::max(mergedFlatStd, 1e-6f);

    const bool edgePreservedOk = (singleEdge >= 0.45f) && (edgeRetention >= 0.92f);
    const bool realMergeOk = (metrics.framesCaptured == 4) &&
                             (metrics.framesMergedEffective >= 2.2f) &&
                             (mergedFlatStd < singleFlatStd * 0.85f);
    const bool lapDiagOk = (metrics.sharpnessSingleRef > 0.0f) &&
                           (metrics.sharpnessAfterMerge >= 0.85f * metrics.sharpnessSingleRef);

    const bool passed = edgePreservedOk && realMergeOk && lapDiagOk;
    log << "[testSubpixelBayerPlaneMergePreservesSharpness] "
        << "edge(single/merged)=" << singleEdge << "/" << mergedEdge
        << " retention=" << (edgeRetention * 100.0f) << "%"
        << " flatStd=" << singleFlatStd << "->" << mergedFlatStd << " (" << snrGain << "x)"
        << " lap=" << metrics.sharpnessSingleRef << "->" << metrics.sharpnessAfterMerge
        << " eff=" << metrics.framesMergedEffective << " "
        << (passed ? "PASS\n" : "FAIL\n");
    return passed;
}

/**
 * Mandatory Front Camera (ID 1 / BGGR) LensShadingMap & Color Neutrality test:
 *  A. Verifies official Android Camera2 LensShadingMap channel order [0]=R, [1]=G_even,
 *     [2]=G_odd, [3]=B specifically for BGGR (and GBRG) at the exact pixel level.
 *  B. Verifies aggressive front-camera CCM soft damping preserves row sums == 1.0000
 *     and leaves rear camera untouched.
 *  C. Verifies hue-preserving softGamutCompressLinearSrgb prevents abrupt Blue=0 clipping
 *     on skin tones (no yellow-orange/ochre twist) and Red=0 clipping on cool backgrounds
 *     (no electric blue), while preserving exact neutral gray.
 */
inline bool testBggrLensShadingAndFrontColorNeutrality(std::ostringstream& log) {
    // --- Part A: Exact BGGR & GBRG LensShadingMap [R, G_even, G_odd, B] channel mapping ---
    const bool mapBggrOk =
        (lscChannelForCfaPixel(CfaPattern::BGGR, 0, 0) == 3) && // B -> lsc[3]
        (lscChannelForCfaPixel(CfaPattern::BGGR, 1, 0) == 1) && // G_even -> lsc[1]
        (lscChannelForCfaPixel(CfaPattern::BGGR, 0, 1) == 2) && // G_odd  -> lsc[2]
        (lscChannelForCfaPixel(CfaPattern::BGGR, 1, 1) == 0);   // R -> lsc[0]

    const bool mapGbrgOk =
        (lscChannelForCfaPixel(CfaPattern::GBRG, 0, 0) == 1) && // G_even -> lsc[1]
        (lscChannelForCfaPixel(CfaPattern::GBRG, 1, 0) == 3) && // B -> lsc[3]
        (lscChannelForCfaPixel(CfaPattern::GBRG, 0, 1) == 0) && // R -> lsc[0]
        (lscChannelForCfaPixel(CfaPattern::GBRG, 1, 1) == 2);   // G_odd  -> lsc[2]

    // Apply uniform 4-channel distinct LSC gains [R=2.0, Ge=1.2, Go=1.4, B=0.8] to a 16x16 BGGR buffer
    constexpr int32_t W = 16;
    constexpr int32_t H = 16;
    std::vector<float> bayer(static_cast<size_t>(W) * H, 0.25f);
    std::vector<float> lscMap(2 * 2 * 4, 1.0f);
    for (int i = 0; i < 4; ++i) {
        lscMap[i * 4 + 0] = 2.0f; // R
        lscMap[i * 4 + 1] = 1.2f; // G_even
        lscMap[i * 4 + 2] = 1.4f; // G_odd
        lscMap[i * 4 + 3] = 0.8f; // B
    }
    RawProcessParams lscParams{};
    lscParams.width = W;
    lscParams.height = H;
    lscParams.fullSensorWidth = W;
    lscParams.fullSensorHeight = H;
    lscParams.cfa = CfaPattern::BGGR;
    lscParams.lscMap = lscMap.data();
    lscParams.lscCols = 2;
    lscParams.lscRows = 2;
    lscParams.postRawSensitivityBoost = 100;
    const bool lscApplied = applyLensShadingWbAndExposureInPlace(bayer, lscParams, {1.0f, 1.0f, 1.0f}, 1);

    // BGGR pixel (x=4,y=4)=B, (5,4)=Ge, (4,5)=Go, (5,5)=R
    const float valB  = bayer[4 * W + 4];
    const float valGe = bayer[4 * W + 5];
    const float valGo = bayer[5 * W + 4];
    const float valR  = bayer[5 * W + 5];
    const bool bggrLscExactOk = lscApplied &&
        (std::abs(valB  - 0.25f * 0.8f) < 1e-4f) &&
        (std::abs(valGe - 0.25f * 1.2f) < 1e-4f) &&
        (std::abs(valGo - 0.25f * 1.4f) < 1e-4f) &&
        (std::abs(valR  - 0.25f * 2.0f) < 1e-4f);

    // --- Part B: Aggressive Front-Camera CCM Soft Damping & Exact Neutral Preservation ---
    Mat3 aggressiveFrontCcm{{
         1.78f, -0.68f, -0.10f,
        -0.32f,  1.52f, -0.20f,
        -0.18f, -0.74f,  1.92f
    }};
    normalizeWhiteRowPreserving(aggressiveFrontCcm);

    Mat3 rearCopy = aggressiveFrontCcm;
    float rearDamp = -1.0f;
    const bool rearUntouched = !dampenExtremeFrontCcmIfNeeded(rearCopy, /*isFrontCamera=*/false, rearDamp) &&
                               (rearDamp == 0.0f);

    float frontDamp = 0.0f;
    const bool frontDamped = dampenExtremeFrontCcmIfNeeded(aggressiveFrontCcm, /*isFrontCamera=*/true, frontDamp) &&
                             (frontDamp >= 0.08f && frontDamp <= 0.31f);
    const auto neutralAfterDamp = multiplyMat3Vec3(aggressiveFrontCcm, 1.0f, 1.0f, 1.0f);
    const bool rowSumsExactOk =
        (std::abs(neutralAfterDamp[0] - 1.0f) < 1e-4f) &&
        (std::abs(neutralAfterDamp[1] - 1.0f) < 1e-4f) &&
        (std::abs(neutralAfterDamp[2] - 1.0f) < 1e-4f);

    // --- Part C: Hue-Preserving Soft Gamut Compression on Skin & Cool Gray-Blue Wall ---
    // Simulate a skin pixel whose raw CCM output drove Blue negative: (0.42, 0.24, -0.05)
    const float inY = 0.2126f * 0.42f + 0.7152f * 0.24f + 0.0722f * (-0.05f);
    const auto compSkin = softGamutCompressLinearSrgb(0.42f, 0.24f, -0.05f);
    const float outY = 0.2126f * compSkin[0] + 0.7152f * compSkin[1] + 0.0722f * compSkin[2];
    const bool softClipBluePositive = (compSkin[2] > 0.002f) && (std::abs(outY - inY) < 1e-3f);

    // Final sRGB skin tone (both extreme negative-B input and standard linear skin 0.35/0.20/0.14)
    const auto srgbExtSkin = applyLuminanceToneMapAndSrgbFast(0.42f, 0.24f, -0.05f, ColorProfile::NATURAL, true);
    const int eR = static_cast<int>(srgbExtSkin[0] * 255.0f + 0.5f);
    const int eG = static_cast<int>(srgbExtSkin[1] * 255.0f + 0.5f);
    const int eB = static_cast<int>(srgbExtSkin[2] * 255.0f + 0.5f);
    const bool extSkinNoOchreClip = (eR > eG) && (eG > eB) && (eB >= 25);

    // Apply damped aggressive front CCM to a linear camera skin sample (0.36, 0.22, 0.16)
    const auto camSkinToLin = multiplyMat3Vec3(aggressiveFrontCcm, 0.36f, 0.22f, 0.16f);
    const auto srgbFrontSkin = applyLuminanceToneMapAndSrgbFast(
        camSkinToLin[0], camSkinToLin[1], camSkinToLin[2], ColorProfile::NATURAL, /*isFrontCamera=*/true
    );
    const int fR = static_cast<int>(srgbFrontSkin[0] * 255.0f + 0.5f);
    const int fG = static_cast<int>(srgbFrontSkin[1] * 255.0f + 0.5f);
    const int fB = static_cast<int>(srgbFrontSkin[2] * 255.0f + 0.5f);
    const float fRg = static_cast<float>(fR) / static_cast<float>(std::max(fG, 1));
    const bool frontSkinNaturalOk = (fR > fG) && (fG > fB) && (fB >= 65) && (fRg >= 1.12f && fRg <= 1.48f);

    // Cool gray-blue background with negative Red after CCM: (-0.04, 0.22, 0.36) -> must NOT clip Red to 0!
    const auto srgbCoolWall = applyLuminanceToneMapAndSrgbFast(-0.04f, 0.22f, 0.36f, ColorProfile::NATURAL, true);
    const int wR = static_cast<int>(srgbCoolWall[0] * 255.0f + 0.5f);
    const int wG = static_cast<int>(srgbCoolWall[1] * 255.0f + 0.5f);
    const int wB = static_cast<int>(srgbCoolWall[2] * 255.0f + 0.5f);
    const bool coolWallNoElectricBlue = (wR >= 25) && (wB > wG) && (wG > wR);

    // Neutral gray (0.30, 0.30, 0.30) under front camera stays bit-accurate neutral
    const auto srgbGray = applyLuminanceToneMapAndSrgbFast(0.30f, 0.30f, 0.30f, ColorProfile::NATURAL, true);
    const int gR = static_cast<int>(srgbGray[0] * 255.0f + 0.5f);
    const int gG = static_cast<int>(srgbGray[1] * 255.0f + 0.5f);
    const int gB = static_cast<int>(srgbGray[2] * 255.0f + 0.5f);
    const bool grayNeutralOk = (std::abs(gR - gG) <= 1) && (std::abs(gG - gB) <= 1);

    const bool passed = mapBggrOk && mapGbrgOk && bggrLscExactOk &&
                        rearUntouched && frontDamped && rowSumsExactOk &&
                        softClipBluePositive && extSkinNoOchreClip &&
                        frontSkinNaturalOk && coolWallNoElectricBlue && grayNeutralOk;

    log << "[testBggrLensShadingAndFrontColorNeutrality] "
        << "bggrLsc(B/Ge/Go/R)=" << valB << "/" << valGe << "/" << valGo << "/" << valR
        << " frontDamp=" << frontDamp
        << " extSkin=(" << eR << "," << eG << "," << eB << ")"
        << " frontSkin=(" << fR << "," << fG << "," << fB << ",R/G=" << fRg << ")"
        << " coolWall=(" << wR << "," << wG << "," << wB << ")"
        << " gray=(" << gR << "," << gG << "," << gB << ") "
        << (passed ? "PASS\n" : "FAIL\n");
    return passed;
}

inline SelfTestResult runAllFourCfaAndColorTests() {
    std::ostringstream log;
    bool allPassed = true;

    constexpr int32_t W = 64;
    constexpr int32_t H = 32;
    constexpr int32_t kStridePaddingBytes = 16;
    constexpr int32_t kRowStrideBytes = W * 2 + kStridePaddingBytes;
    constexpr float kBlack[4] = {64.0f, 65.0f, 63.0f, 64.0f};
    constexpr float kWhite = 1023.0f;
    constexpr float kNeutralPoint[3] = {0.52f, 1.00f, 0.64f};

    Mat3 d50ToSrgb = multiplyMat3(kXyzD65ToLinearSrgb, kBradfordD50ToD65);
    Mat3 canonicalForwardMatrix{};
    if (!invertMat3(d50ToSrgb, canonicalForwardMatrix)) {
        return {false, "FAIL: could not invert canonical D50->sRGB matrix"};
    }

    // === TEST 1: All 4 Bayer CFA Patterns (RGGB, GRBG, GBRG, BGGR) ===
    const CfaPattern patterns[4] = {
        CfaPattern::RGGB, CfaPattern::GRBG, CfaPattern::GBRG, CfaPattern::BGGR
    };
    const char* patternNames[4] = {"RGGB", "GRBG", "GBRG", "BGGR"};

    for (int p = 0; p < 4; ++p) {
        const CfaPattern cfa = patterns[p];
        std::vector<uint8_t> rawBuf(static_cast<size_t>(H) * kRowStrideBytes, 0xAA);

        for (int32_t y = 0; y < H; ++y) {
            auto* rowU16 = reinterpret_cast<uint16_t*>(rawBuf.data() + static_cast<size_t>(y) * kRowStrideBytes);
            for (int32_t x = 0; x < W; ++x) {
                const bool isGrayPatch = (x < W / 2);
                const float targetLinearRgb[3] = {
                    isGrayPatch ? 0.18f : 0.72f,
                    isGrayPatch ? 0.18f : 0.015f,
                    isGrayPatch ? 0.18f : 0.015f
                };
                const int ch = cfaChannelAt(cfa, x, y);
                const float sensorLinear = targetLinearRgb[ch] * kNeutralPoint[ch];
                const int phase = ((y & 1) << 1) | (x & 1);
                const float dn = kBlack[phase] + sensorLinear * (kWhite - kBlack[phase]);
                rowU16[x] = static_cast<uint16_t>(std::clamp(dn + 0.5f, 0.0f, kWhite));
            }
        }

        RawProcessParams params{};
        params.width = W;
        params.height = H;
        params.rowStrideBytes = kRowStrideBytes;
        params.cfa = cfa;
        params.colorProfile = ColorProfile::NATURAL;
        for (int i = 0; i < 4; ++i) params.blackLevel[i] = kBlack[i];
        params.whiteLevel = kWhite;
        for (int i = 0; i < 3; ++i) params.neutralColorPoint[i] = kNeutralPoint[i];
        params.hasNeutralColorPoint = true;
        for (int i = 0; i < 9; ++i) params.forwardMatrix[i] = canonicalForwardMatrix.m[i];
        params.hasForwardMatrix = true;
        params.iso = 100;
        params.postRawSensitivityBoost = 100;
        params.rotationDegrees = 0;
        params.lumaSharpenAmount = 0.0f;
        params.chromaDenoiseOverride = 0.0f;
        params.lumaDenoiseOverride = 0.0f;
        params.workerThreads = 1;

        const ProcessedArgbOutput out = processSingleRawToArgb(rawBuf.data(), rawBuf.size(), params);

        const uint32_t grayPx = out.argbPixels[16 * out.width + 16];
        const int gR = static_cast<int>((grayPx >> 16) & 0xFF);
        const int gG = static_cast<int>((grayPx >> 8) & 0xFF);
        const int gB = static_cast<int>((grayPx & 0xFF));

        const uint32_t redPx = out.argbPixels[16 * out.width + 48];
        const int rR = static_cast<int>((redPx >> 16) & 0xFF);
        const int rG = static_cast<int>((redPx >> 8) & 0xFF);
        const int rB = static_cast<int>((redPx & 0xFF));

        const float graySrgb = gG / 255.0f;
        const bool grayNeutralOk = (std::abs(gR - gG) <= 3) && (std::abs(gB - gG) <= 3);
        const bool grayMidtoneOk = (graySrgb >= 0.44f && graySrgb <= 0.53f);
        const bool redPureOk = (rR >= 175) && (rG <= 55) && (rB <= 55) && (rR > rG + 120);

        log << "[" << patternNames[p] << "] Gray=(" << gR << "," << gG << "," << gB
            << ") Red=(" << rR << "," << rG << "," << rB << ") "
            << ((grayNeutralOk && grayMidtoneOk && redPureOk) ? "PASS\n" : "FAIL\n");
        if (!(grayNeutralOk && grayMidtoneOk && redPureOk)) allPassed = false;
    }

    // === TEST 2: ColorTransform1 Inverse + PostRawBoost=200 + 90-deg Rotation ===
    {
        std::vector<uint8_t> rawBuf(static_cast<size_t>(H) * kRowStrideBytes, 0);
        for (int32_t y = 0; y < H; ++y) {
            auto* rowU16 = reinterpret_cast<uint16_t*>(rawBuf.data() + static_cast<size_t>(y) * kRowStrideBytes);
            for (int32_t x = 0; x < W; ++x) {
                const int ch = cfaChannelAt(CfaPattern::GRBG, x, y);
                const float sensorLinear = 0.09f * kNeutralPoint[ch];
                const int phase = ((y & 1) << 1) | (x & 1);
                rowU16[x] = static_cast<uint16_t>(kBlack[phase] + sensorLinear * (kWhite - kBlack[phase]) + 0.5f);
            }
        }

        Mat3 ct1{};
        invertMat3(canonicalForwardMatrix, ct1);

        RawProcessParams params{};
        params.width = W;
        params.height = H;
        params.rowStrideBytes = kRowStrideBytes;
        params.cfa = CfaPattern::GRBG;
        params.colorProfile = ColorProfile::NATURAL;
        for (int i = 0; i < 4; ++i) params.blackLevel[i] = kBlack[i];
        params.whiteLevel = kWhite;
        for (int i = 0; i < 3; ++i) params.neutralColorPoint[i] = kNeutralPoint[i];
        params.hasNeutralColorPoint = true;
        params.hasForwardMatrix = false;
        for (int i = 0; i < 9; ++i) params.colorTransform[i] = ct1.m[i];
        params.hasColorTransform = true;
        params.iso = 100;
        params.postRawSensitivityBoost = 200;
        params.rotationDegrees = 90;
        params.lumaSharpenAmount = 0.0f;
        params.chromaDenoiseOverride = 0.0f;
        params.lumaDenoiseOverride = 0.0f;
        params.workerThreads = 1;

        const ProcessedArgbOutput out = processSingleRawToArgb(rawBuf.data(), rawBuf.size(), params);
        const bool rotatedDimsOk = (out.width == H && out.height == W);
        const uint32_t px = out.argbPixels[(out.height / 2) * out.width + (out.width / 2)];
        const int r = static_cast<int>((px >> 16) & 0xFF);
        const int g = static_cast<int>((px >> 8) & 0xFF);
        const int b = static_cast<int>((px & 0xFF));
        const bool boostOk = (g >= 112 && g <= 136) && (std::abs(r - g) <= 4) && (std::abs(b - g) <= 4);

        log << "[CT1-Inv+Boost200+Rot90] dims=" << out.width << "x" << out.height
            << " Gray=(" << r << "," << g << "," << b << ") "
            << ((rotatedDimsOk && boostOk) ? "PASS\n" : "FAIL\n");
        if (!rotatedDimsOk || !boostOk) allPassed = false;
    }

    // === TEST 3: High-ISO Multi-Frame Fusion SNR Gain (10 Noisy Shifted Frames) ===
    {
        constexpr int32_t BW = 128;
        constexpr int32_t BH = 128;
        constexpr int32_t kStride = BW * 2;
        constexpr int32_t kFrames = 10;
        constexpr int32_t kIso = 3200;

        std::mt19937 rng(42);
        std::normal_distribution<float> highIsoNoise(0.0f, 42.0f);

        auto makeNoisyFrame = [&](int32_t shiftX, int32_t shiftY) {
            std::vector<uint8_t> buf(static_cast<size_t>(BH) * kStride, 0);
            for (int32_t y = 0; y < BH; ++y) {
                auto* row = reinterpret_cast<uint16_t*>(buf.data() + static_cast<size_t>(y) * kStride);
                for (int32_t x = 0; x < BW; ++x) {
                    const int32_t sx = x - shiftX;
                    const int32_t sy = y - shiftY;
                    float baseSignal = 0.22f;
                    if (sx > 16 && sx < 36 && sy > 16 && sy < 36) baseSignal = 0.70f;
                    const int phase = ((y & 1) << 1) | (x & 1);
                    const float dn = kBlack[phase] + baseSignal * (kWhite - kBlack[phase]) + highIsoNoise(rng);
                    row[x] = static_cast<uint16_t>(std::clamp(dn + 0.5f, 0.0f, kWhite));
                }
            }
            return buf;
        };

        auto refBuf = makeNoisyFrame(0, 0);
        fireraw::burst::StreamingBurstAccumulator acc(
            BW, BH, CfaPattern::GBRG, kBlack, kWhite, kIso, /*isNightMode=*/true, /*workerThreads=*/1
        );
        acc.addReferenceFrame(refBuf.data(), refBuf.size(), kStride);

        auto computeRoiStd = [&](const std::vector<float>& normPlane) -> float {
            double sum = 0.0, sumSq = 0.0;
            int n = 0;
            for (int y = 56; y < 112; ++y) {
                for (int x = 56; x < 112; ++x) {
                    const double v = normPlane[static_cast<size_t>(y) * BW + x];
                    sum += v;
                    sumSq += v * v;
                    ++n;
                }
            }
            const double mean = sum / n;
            return static_cast<float>(std::sqrt(std::max(0.0, sumSq / n - mean * mean)));
        };

        RawProcessParams refParams{};
        refParams.width = BW;
        refParams.height = BH;
        refParams.rowStrideBytes = kStride;
        for (int i = 0; i < 4; ++i) refParams.blackLevel[i] = kBlack[i];
        refParams.whiteLevel = kWhite;
        const float singleStd = computeRoiStd(linearizeRawBayerNormalized(refBuf.data(), refBuf.size(), refParams));

        const int32_t shifts[9][2] = {{2, 0}, {-2, 2}, {0, -2}, {4, 2}, {-2, 0}, {2, -2}, {0, 2}, {-4, -2}, {2, 2}};
        for (int f = 0; f < kFrames - 1; ++f) {
            auto frameBuf = makeNoisyFrame(shifts[f][0], shifts[f][1]);
            acc.accumulateFrame(frameBuf.data(), frameBuf.size(), kStride);
        }

        const auto metrics = acc.metrics();
        const auto mergedNorm = acc.finalizeNormalizedLinearBayerAndRelease();
        const float mergedStd = computeRoiStd(mergedNorm);
        const float snrGainFactor = singleStd / std::max(mergedStd, 1e-6f);

        const bool mergeCountOk = (metrics.framesCaptured == kFrames) && (metrics.framesMergedEffective >= 6.0f);
        const bool snrGainOk = (snrGainFactor >= 2.1f);

        log << "[NightFusion-ISO3200] frames=" << metrics.framesCaptured
            << " eff=" << metrics.framesMergedEffective
            << " stdSingle=" << singleStd << " stdMerged=" << mergedStd
            << " gain=" << snrGainFactor << "x "
            << ((mergeCountOk && snrGainOk) ? "PASS\n" : "FAIL\n");
        if (!mergeCountOk || !snrGainOk) allPassed = false;
    }

    // === TEST 4: Fast YCbCr Denoiser (ISO <= 300 Luma Bypass + Half-Res Chroma + Edge Preservation) ===
    {
        const auto lowIsoParams = computeAdaptiveDenoiseStrengths(/*iso=*/300, /*isNightMode=*/false, 4.0f);
        const auto highIsoParams = computeAdaptiveDenoiseStrengths(/*iso=*/3200, /*isNightMode=*/true, 8.0f);
        const bool lowIsoLumaOffOk = (lowIsoParams.lumaStrength == 0.0f && lowIsoParams.lumaSigmaRange == 0.0f);
        const bool sigmaBoundsOk = (highIsoParams.lumaSigmaRange >= 0.015f && highIsoParams.lumaSigmaRange <= 0.050f);

        constexpr int32_t DW = 96;
        constexpr int32_t DH = 64;
        std::vector<float> img(static_cast<size_t>(DW) * DH * 3, 0.0f);
        std::mt19937 rng(1337);
        std::normal_distribution<float> lumaNoise(0.0f, 0.024f);
        std::normal_distribution<float> chromaNoise(0.0f, 0.055f);

        for (int32_t y = 0; y < DH; ++y) {
            for (int32_t x = 0; x < DW; ++x) {
                const size_t idx = (static_cast<size_t>(y) * DW + x) * 3;
                if (x < 48) {
                    const float nY = lumaNoise(rng);
                    const float nR = chromaNoise(rng);
                    const float nB = chromaNoise(rng);
                    img[idx + 0] = std::clamp(0.45f + nY + nR, 0.0f, 1.0f);
                    img[idx + 1] = std::clamp(0.45f + nY - 0.4f * (nR + nB), 0.0f, 1.0f);
                    img[idx + 2] = std::clamp(0.45f + nY + nB, 0.0f, 1.0f);
                } else {
                    const float v = (x < 72) ? 0.15f : 0.85f;
                    img[idx + 0] = v;
                    img[idx + 1] = v;
                    img[idx + 2] = v;
                }
            }
        }

        auto measureFlatStats = [&](const std::vector<float>& buf, float& lumaStd, float& chromaStd) {
            double sY = 0, sY2 = 0, sC = 0, sC2 = 0;
            int n = 0;
            for (int y = 8; y < DH - 8; ++y) {
                for (int x = 8; x < 40; ++x) {
                    const size_t idx = (static_cast<size_t>(y) * DW + x) * 3;
                    const float r = buf[idx], g = buf[idx + 1], b = buf[idx + 2];
                    const float yv = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    const float rb = r - b;
                    sY += yv; sY2 += yv * yv;
                    sC += rb; sC2 += rb * rb;
                    ++n;
                }
            }
            lumaStd = static_cast<float>(std::sqrt(std::max(0.0, sY2 / n - (sY / n) * (sY / n))));
            chromaStd = static_cast<float>(std::sqrt(std::max(0.0, sC2 / n - (sC / n) * (sC / n))));
        };

        float beforeY = 0, beforeC = 0, afterY = 0, afterC = 0;
        float usedLumaSigma = 0, usedChromaSigma = 0;
        measureFlatStats(img, beforeY, beforeC);

        applyYCbCrLowLightDenoiser(
            img, DW, DH,
            highIsoParams.chromaStrength,
            highIsoParams.lumaStrength,
            /*workerThreads=*/1,
            &usedLumaSigma,
            &usedChromaSigma
        );
        measureFlatStats(img, afterY, afterC);

        const size_t leftEdgeIdx = (static_cast<size_t>(DH / 2) * DW + 71) * 3;
        const size_t rightEdgeIdx = (static_cast<size_t>(DH / 2) * DW + 72) * 3;
        const float edgeContrast = img[rightEdgeIdx] - img[leftEdgeIdx];

        const bool chromaReducedOk = (afterC < beforeC * 0.35f);
        const bool lumaReducedOk = (afterY < beforeY * 0.65f);
        const bool edgePreservedOk = (edgeContrast >= 0.66f);

        log << "[YCbCrDenoiser] lowIso400Off=" << lowIsoLumaOffOk
            << " lumaSigma=" << usedLumaSigma << " chromaSigma=" << usedChromaSigma
            << " chromaStd " << beforeC << "->" << afterC
            << " lumaStd " << beforeY << "->" << afterY
            << " edgeContrast=" << edgeContrast << " "
            << ((lowIsoLumaOffOk && sigmaBoundsOk && chromaReducedOk && lumaReducedOk && edgePreservedOk) ? "PASS\n" : "FAIL\n");
        if (!(lowIsoLumaOffOk && sigmaBoundsOk && chromaReducedOk && lumaReducedOk && edgePreservedOk)) allPassed = false;
    }

    // === TEST 5: Shifted Sharp Vertical & Horizontal Edge Alignment (6 Frames, +4 / -2 / +6 px) ===
    {
        constexpr int32_t EW = 160;
        constexpr int32_t EH = 160;
        constexpr int32_t kStride = EW * 2;
        constexpr int32_t kEdgeX = 80;
        constexpr int32_t kEdgeY = 80;
        constexpr int32_t kIso = 800;

        std::mt19937 rng(2026);
        std::normal_distribution<float> noiseDist(0.0f, 12.0f);

        auto makeShiftedEdgeFrame = [&](int32_t shiftX, int32_t shiftY) {
            std::vector<uint8_t> buf(static_cast<size_t>(EH) * kStride, 0);
            for (int32_t y = 0; y < EH; ++y) {
                auto* row = reinterpret_cast<uint16_t*>(buf.data() + static_cast<size_t>(y) * kStride);
                for (int32_t x = 0; x < EW; ++x) {
                    const int32_t sx = x - shiftX;
                    const int32_t sy = y - shiftY;
                    const bool rightHalf = (sx >= kEdgeX);
                    const bool bottomHalf = (sy >= kEdgeY);
                    const float sig = (rightHalf ^ bottomHalf) ? 0.78f : 0.14f;
                    const int phase = ((y & 1) << 1) | (x & 1);
                    const float dn = kBlack[phase] + sig * (kWhite - kBlack[phase]) + noiseDist(rng);
                    row[x] = static_cast<uint16_t>(std::clamp(dn + 0.5f, 0.0f, kWhite));
                }
            }
            return buf;
        };

        auto refBuf = makeShiftedEdgeFrame(0, 0);
        fireraw::burst::StreamingBurstAccumulator acc(
            EW, EH, CfaPattern::GBRG, kBlack, kWhite, kIso, /*isNightMode=*/false, /*workerThreads=*/1
        );
        acc.addReferenceFrame(refBuf.data(), refBuf.size(), kStride);

        const int32_t knownShifts[5][2] = {{4, 0}, {-2, 2}, {6, -2}, {-4, -2}, {2, 6}};
        for (int f = 0; f < 5; ++f) {
            auto fBuf = makeShiftedEdgeFrame(knownShifts[f][0], knownShifts[f][1]);
            acc.accumulateFrame(fBuf.data(), fBuf.size(), kStride);
        }

        const auto metrics = acc.metrics();
        const auto mergedNorm = acc.finalizeNormalizedLinearBayerAndRelease();

        auto meanRangeX = [&](int32_t x0, int32_t x1, int32_t y0, int32_t y1) -> float {
            double s = 0.0;
            int n = 0;
            for (int y = y0; y < y1; ++y) {
                for (int x = x0; x < x1; ++x) {
                    s += mergedNorm[static_cast<size_t>(y) * EW + x];
                    ++n;
                }
            }
            return static_cast<float>(s / std::max(n, 1));
        };

        const float vStepContrast = meanRangeX(kEdgeX, kEdgeX + 2, 24, 56) - meanRangeX(kEdgeX - 2, kEdgeX, 24, 56);
        const float vGhostLeft = meanRangeX(kEdgeX - 6, kEdgeX - 2, 24, 56);
        const float vGhostRight = meanRangeX(kEdgeX + 2, kEdgeX + 6, 24, 56);
        const float hStepContrast = meanRangeX(24, 56, kEdgeY, kEdgeY + 2) - meanRangeX(24, 56, kEdgeY - 2, kEdgeY);

        const bool mergedOk = (metrics.framesCaptured == 6) && (metrics.framesMergedEffective >= 4.5f);
        const bool shiftDetectedOk = (metrics.medianShiftPx >= 2.0f);
        const bool vEdgeSharpOk = (vStepContrast >= 0.56f) && (std::abs(vGhostLeft - 0.14f) < 0.04f) && (std::abs(vGhostRight - 0.78f) < 0.04f);
        const bool hEdgeSharpOk = (hStepContrast >= 0.56f);

        log << "[ShiftedEdge-6f] eff=" << metrics.framesMergedEffective
            << " medShift=" << metrics.medianShiftPx
            << " vStep=" << vStepContrast << " hStep=" << hStepContrast
            << " ghostL=" << vGhostLeft << " ghostR=" << vGhostRight << " "
            << ((mergedOk && shiftDetectedOk && vEdgeSharpOk && hEdgeSharpOk) ? "PASS\n" : "FAIL\n");
        if (!(mergedOk && shiftDetectedOk && vEdgeSharpOk && hEdgeSharpOk)) allPassed = false;
    }

    // === TEST 6: 2.0x Bayer-Phase-Pure RAW Zoom Crop + Catmull-Rom Upscale (GBRG + BGGR) ===
    {
        constexpr int32_t FullW = 128;
        constexpr int32_t FullH = 96;
        constexpr int32_t kStride = FullW * 2 + 16;
        constexpr float kZoom = 2.0f;

        const CfaPattern deviceCfas[2] = {CfaPattern::GBRG, CfaPattern::BGGR};
        const char* deviceNames[2] = {"GBRG-Cam0", "BGGR-Cam1"};

        for (int c = 0; c < 2; ++c) {
            const CfaPattern cfa = deviceCfas[c];
            const auto crop = fireraw::burst::computeBayerAlignedCropRect(FullW, FullH, kZoom);
            int32_t targetW = 0, targetH = 0;
            fireraw::burst::computeZoomTargetDimensions(FullW, FullH, kZoom, targetW, targetH);

            // Verify strict even alignment of crop origin and dimensions
            const bool evenAligned = ((crop.x & 1) == 0) && ((crop.y & 1) == 0) &&
                                     ((crop.width & 1) == 0) && ((crop.height & 1) == 0) &&
                                     crop.width == 64 && crop.height == 48 &&
                                     targetW == 128 && targetH == 96;

            // Fill full frame with blue border, and inside central 2x crop: left=neutral gray, right=pure red
            std::vector<uint8_t> rawBuf(static_cast<size_t>(FullH) * kStride, 0);
            for (int32_t y = 0; y < FullH; ++y) {
                auto* row = reinterpret_cast<uint16_t*>(rawBuf.data() + static_cast<size_t>(y) * kStride);
                for (int32_t x = 0; x < FullW; ++x) {
                    const bool inCrop = (x >= crop.x && x < crop.x + crop.width && y >= crop.y && y < crop.y + crop.height);
                    float rgb[3] = {0.02f, 0.02f, 0.60f}; // Outer border = pure blue (should be cropped OUT!)
                    if (inCrop) {
                        if (x < FullW / 2) {
                            rgb[0] = 0.18f; rgb[1] = 0.18f; rgb[2] = 0.18f; // Neutral gray
                        } else {
                            rgb[0] = 0.72f; rgb[1] = 0.015f; rgb[2] = 0.015f; // Pure red
                        }
                    }
                    const int ch = cfaChannelAt(cfa, x, y);
                    const float sensorLin = rgb[ch] * kNeutralPoint[ch];
                    const int phase = ((y & 1) << 1) | (x & 1);
                    row[x] = static_cast<uint16_t>(std::clamp(kBlack[phase] + sensorLin * (kWhite - kBlack[phase]) + 0.5f, 0.0f, kWhite));
                }
            }

            fireraw::burst::StreamingBurstAccumulator acc(
                crop.width, crop.height, cfa, kBlack, kWhite, /*iso=*/200, /*isNightMode=*/false,
                /*workerThreads=*/1, crop.x, crop.y
            );
            acc.addReferenceFrame(rawBuf.data(), rawBuf.size(), kStride);
            acc.accumulateFrame(rawBuf.data(), rawBuf.size(), kStride);
            auto merged = acc.finalizeNormalizedLinearBayerAndRelease();

            RawProcessParams params{};
            params.width = crop.width;
            params.height = crop.height;
            params.cropX = crop.x;
            params.cropY = crop.y;
            params.targetWidth = targetW;
            params.targetHeight = targetH;
            params.rowStrideBytes = kStride;
            params.cfa = cfa;
            params.colorProfile = ColorProfile::NATURAL;
            for (int i = 0; i < 4; ++i) params.blackLevel[i] = kBlack[i];
            params.whiteLevel = kWhite;
            for (int i = 0; i < 3; ++i) params.neutralColorPoint[i] = kNeutralPoint[i];
            params.hasNeutralColorPoint = true;
            for (int i = 0; i < 9; ++i) params.forwardMatrix[i] = canonicalForwardMatrix.m[i];
            params.hasForwardMatrix = true;
            params.iso = 200;
            params.lumaSharpenAmount = 0.0f;
            params.chromaDenoiseOverride = 0.0f;
            params.lumaDenoiseOverride = 0.0f;
            params.workerThreads = 1;

            std::vector<uint32_t> argb(static_cast<size_t>(targetW) * targetH, 0);
            int32_t outW = 0, outH = 0;
            ProcessedPipelineStats st{};
            developLinearBayerToPixels<false>(std::move(merged), params, argb.data(), targetW, outW, outH, st);

            // Sample left-center (neutral gray) and right-center (pure red); outer blue must be completely cropped out!
            const uint32_t grayPx = argb[(outH / 2) * outW + (outW / 4)];
            const int gR = static_cast<int>((grayPx >> 16) & 0xFF);
            const int gG = static_cast<int>((grayPx >> 8) & 0xFF);
            const int gB = static_cast<int>((grayPx & 0xFF));

            const uint32_t redPx = argb[(outH / 2) * outW + (outW * 3 / 4)];
            const int rR = static_cast<int>((redPx >> 16) & 0xFF);
            const int rG = static_cast<int>((redPx >> 8) & 0xFF);
            const int rB = static_cast<int>((redPx & 0xFF));

            // Also verify top-left corner is gray (proving blue outer border was actually cropped!)
            const uint32_t cornerPx = argb[6 * outW + 6];
            const int cR = static_cast<int>((cornerPx >> 16) & 0xFF);
            const int cB = static_cast<int>((cornerPx & 0xFF));
            const bool croppedOutBorderOk = (std::abs(cR - cB) <= 6);

            const bool grayOk = (std::abs(gR - gG) <= 3) && (std::abs(gB - gG) <= 3) && (gG >= 110 && gG <= 135);
            const bool redOk = (rR >= 175) && (rG <= 55) && (rB <= 55) && (rR > rG + 120);

            log << "[Zoom2x-" << deviceNames[c] << "] crop=" << crop.width << "x" << crop.height
                << "@" << crop.x << "," << crop.y << " out=" << outW << "x" << outH
                << " Gray=(" << gR << "," << gG << "," << gB << ") Red=(" << rR << "," << rG << "," << rB << ") "
                << ((evenAligned && croppedOutBorderOk && grayOk && redOk) ? "PASS\n" : "FAIL\n");
            if (!(evenAligned && croppedOutBorderOk && grayOk && redOk)) allPassed = false;
        }
    }

    // === TEST 7: AgX Punchy/Vivid/Neutral 1D LUT & 4096-entry sRGB LUT Accuracy & Color Richness ===
    {
        // 7a. Verify sRGB LUT accuracy against exact IEC 61966-2-1 pow()
        float maxSrgbLutErr = 0.0f;
        for (int i = 0; i <= 2000; ++i) {
            const float x = static_cast<float>(i) / 2000.0f;
            maxSrgbLutErr = std::max(maxSrgbLutErr, std::abs(linearToSrgbFast(x) - linearToSrgb(x)));
        }
        const bool srgbLutAccurate = (maxSrgbLutErr <= 0.001f);

        // 7b. Verify black anchor (0.0 -> <= 0.005) and mid-gray (0.18 -> ~0.45..0.52) across all 3 profiles
        const auto blkNat = applyAgxAndSrgbFast(0.0f, 0.0f, 0.0f, ColorProfile::NATURAL);
        const auto blkViv = applyAgxAndSrgbFast(0.0f, 0.0f, 0.0f, ColorProfile::VIVID);
        const auto blkNeu = applyAgxAndSrgbFast(0.0f, 0.0f, 0.0f, ColorProfile::NEUTRAL);
        const bool blackAnchoredOk = (blkNat[0] <= 0.005f && blkViv[0] <= 0.005f && blkNeu[0] <= 0.005f);

        const auto midNat = applyAgxAndSrgbFast(0.18f, 0.18f, 0.18f, ColorProfile::NATURAL);
        const bool midGrayOk = (midNat[1] >= 0.44f && midNat[1] <= 0.52f) &&
                               (std::abs(midNat[0] - midNat[1]) < 0.002f) &&
                               (std::abs(midNat[2] - midNat[1]) < 0.002f);

        // 7c. Verify saturation progression: NEUTRAL < NATURAL < VIVID on a warm terracotta patch
        const auto colNeu = applyLuminanceToneMapAndSrgbFast(0.42f, 0.18f, 0.12f, ColorProfile::NEUTRAL);
        const auto colNat = applyLuminanceToneMapAndSrgbFast(0.42f, 0.18f, 0.12f, ColorProfile::NATURAL);
        const auto colViv = applyLuminanceToneMapAndSrgbFast(0.42f, 0.18f, 0.12f, ColorProfile::VIVID);
        const float chromaNeu = colNeu[0] - colNeu[2];
        const float chromaNat = colNat[0] - colNat[2];
        const float chromaViv = colViv[0] - colViv[2];
        const bool chromaProgressionOk = (chromaNat > chromaNeu + 0.005f) && (chromaViv > chromaNat + 0.015f) && (colViv[0] < 0.99f);

        log << "[LuminanceTone-LUT] srgbMaxErr=" << maxSrgbLutErr
            << " black=" << blkNat[0] << " midGray=" << midNat[1]
            << " chroma(Neu/Nat/Viv)=" << chromaNeu << "/" << chromaNat << "/" << chromaViv << " "
            << ((srgbLutAccurate && blackAnchoredOk && midGrayOk && chromaProgressionOk) ? "PASS\n" : "FAIL\n");
        if (!(srgbLutAccurate && blackAnchoredOk && midGrayOk && chromaProgressionOk)) allPassed = false;
    }

    // === TEST 8: Adobe DNG Dual-Illuminant Interpolation (StandardA 2856K vs D65 6504K) + Skin-Tone Naturalness ===
    {
        // Construct realistic dual-illuminant matrices (Illuminant 1 = StandardA 2856K, Illuminant 2 = D65 6504K)
        // CT maps XYZ -> Camera; FM maps WB Camera -> XYZ D50.
        Mat3 ctStdA{{
             1.25f, -0.35f, -0.10f,
            -0.30f,  1.20f,  0.08f,
             0.04f, -0.22f,  0.95f
        }};
        Mat3 ctD65{{
             1.05f, -0.20f, -0.05f,
            -0.22f,  1.12f,  0.06f,
             0.02f, -0.15f,  0.88f
        }};
        // ForwardMatrix2 (D65) -> exact canonical sRGB mapping; ForwardMatrix1 (StdA) -> distinct tungsten calibration
        Mat3 fmD65 = canonicalForwardMatrix;
        Mat3 fmStdA = canonicalForwardMatrix;
        fmStdA(0, 0) *= 1.18f;
        fmStdA(2, 2) *= 0.86f;

        // Synthesize raw camera neutral points for StandardA (2856K) and D65 (6504K)
        // StandardA CIE XYZ (Y=1): (1.09850, 1.00000, 0.35585)
        // D65 CIE XYZ (Y=1):       (0.95047, 1.00000, 1.08883)
        // 4200K approx XYZ (Y=1):  (1.00000, 1.00000, 0.63000)
        const auto neutralA = multiplyMat3Vec3(ctStdA, 1.09850f, 1.00000f, 0.35585f);
        const auto neutralD65 = multiplyMat3Vec3(ctD65, 0.95047f, 1.00000f, 1.08883f);
        const auto ctMid = lerpMat3(ctStdA, ctD65, 0.43f);
        const auto neutralMid = multiplyMat3Vec3(ctMid, 1.00000f, 1.00000f, 0.63000f);

        auto solveCase = [&](const std::array<float, 3>& rawNeutral) {
            const float np[3] = {rawNeutral[0], rawNeutral[1], rawNeutral[2]};
            const float dummyCc[4] = {1, 1, 1, 1};
            const auto wb = computeWhiteBalanceGains(np, true, dummyCc, false);
            DualIlluminantCalibrationInput in{};
            in.illuminant1 = 17; // StandardA (2856K)
            in.illuminant2 = 21; // D65 (6504K)
            in.forwardMatrix1 = fmStdA.m.data();
            in.hasForwardMatrix1 = true;
            in.forwardMatrix2 = fmD65.m.data();
            in.hasForwardMatrix2 = true;
            in.colorTransform1 = ctStdA.m.data();
            in.hasColorTransform1 = true;
            in.colorTransform2 = ctD65.m.data();
            in.hasColorTransform2 = true;
            in.neutralColorPoint = np;
            in.hasNeutralColorPoint = true;
            return solveDualIlluminantCameraToLinearSrgb(in, wb);
        };

        const auto resA   = solveCase(neutralA);
        const auto resD65 = solveCase(neutralD65);
        const auto resMid = solveCase(neutralMid);

        // Verify CCT convergence and mired interpolation weights (proving NOT locked to illuminant 1!)
        const bool cctAOk   = (resA.estimatedCctKelvin >= 2650.0f && resA.estimatedCctKelvin <= 3080.0f) && (resA.interpWeight1 >= 0.85f);
        const bool cctD65Ok = (resD65.estimatedCctKelvin >= 6200.0f && resD65.estimatedCctKelvin <= 6850.0f) && (resD65.interpWeight1 <= 0.15f);
        const bool cctMidOk = (resMid.estimatedCctKelvin >= 3700.0f && resMid.estimatedCctKelvin <= 4800.0f) &&
                              (resMid.interpWeight1 > 0.25f && resMid.interpWeight1 < 0.75f);

        // Verify neutral gray stays neutral under BOTH illuminants
        const auto grayA = multiplyMat3Vec3(resA.camToLinSrgb, 0.18f, 0.18f, 0.18f);
        const auto grayD = multiplyMat3Vec3(resD65.camToLinSrgb, 0.18f, 0.18f, 0.18f);
        const bool neutralOk = (std::abs(grayA[0] - grayA[1]) < 0.002f) && (std::abs(grayA[2] - grayA[1]) < 0.002f) &&
                               (std::abs(grayD[0] - grayD[1]) < 0.002f) && (std::abs(grayD[2] - grayD[1]) < 0.002f);

        // Verify linear skin tone (0.35, 0.20, 0.14) stays natural peach (NO orange/red twist!)
        const auto skinLinD65 = multiplyMat3Vec3(resD65.camToLinSrgb, 0.35f, 0.20f, 0.14f);
        const auto skinSrgb = applyLuminanceToneMapAndSrgbFast(skinLinD65[0], skinLinD65[1], skinLinD65[2], ColorProfile::NATURAL);
        const int sR = static_cast<int>(skinSrgb[0] * 255.0f + 0.5f);
        const int sG = static_cast<int>(skinSrgb[1] * 255.0f + 0.5f);
        const int sB = static_cast<int>(skinSrgb[2] * 255.0f + 0.5f);
        const float rgRatio = static_cast<float>(sR) / static_cast<float>(std::max(sG, 1));
        const bool skinNaturalOk = (rgRatio >= 1.15f && rgRatio <= 1.38f) && (sG > sB + 8) && (sR < 215) && (sG >= 120);

        log << "[DualIlluminant+Skin] cctA=" << resA.estimatedCctKelvin << "K(w=" << resA.interpWeight1
            << ") cctD65=" << resD65.estimatedCctKelvin << "K(w=" << resD65.interpWeight1
            << ") cctMid=" << resMid.estimatedCctKelvin << "K(w=" << resMid.interpWeight1
            << ") skinRGB=(" << sR << "," << sG << "," << sB << ") R/G=" << rgRatio << " "
            << ((cctAOk && cctD65Ok && cctMidOk && neutralOk && skinNaturalOk) ? "PASS\n" : "FAIL\n");
        if (!(cctAOk && cctD65Ok && cctMidOk && neutralOk && skinNaturalOk)) allPassed = false;
    }

    // === TEST 9: Bilinear Lens Shading Correction (LSC) Corner Vignette Removal + Selfie Horizontal Mirror ===
    {
        constexpr int32_t LW = 128;
        constexpr int32_t LH = 96;
        constexpr int32_t kCols = 17;
        constexpr int32_t kRows = 13;

        auto vignetteGainAt = [&](float nx, float ny) -> float {
            const float dx = (nx - 0.5f) * 2.0f;
            const float dy = (ny - 0.5f) * 2.0f;
            const float r2 = std::min(1.0f, 0.5f * (dx * dx + dy * dy));
            return 1.0f - 0.45f * r2; // Corners drop to 0.55x of center brightness
        };

        std::vector<float> lscMap(static_cast<size_t>(kCols) * kRows * 4, 1.0f);
        for (int r = 0; r < kRows; ++r) {
            const float ny = static_cast<float>(r) / static_cast<float>(kRows - 1);
            for (int c = 0; c < kCols; ++c) {
                const float nx = static_cast<float>(c) / static_cast<float>(kCols - 1);
                const float invVig = 1.0f / vignetteGainAt(nx, ny);
                const size_t base = (static_cast<size_t>(r) * kCols + c) * 4;
                lscMap[base + 0] = invVig;
                lscMap[base + 1] = invVig;
                lscMap[base + 2] = invVig;
                lscMap[base + 3] = invVig;
            }
        }

        // Flat uniform gray 0.28 scene degraded by synthetic corner vignetting
        std::vector<float> vigBayer(static_cast<size_t>(LW) * LH, 0.0f);
        for (int y = 0; y < LH; ++y) {
            const float ny = static_cast<float>(y) / static_cast<float>(LH - 1);
            for (int x = 0; x < LW; ++x) {
                const float nx = static_cast<float>(x) / static_cast<float>(LW - 1);
                vigBayer[static_cast<size_t>(y) * LW + x] = 0.28f * vignetteGainAt(nx, ny);
            }
        }

        auto runLsc = [&](bool enableLsc) {
            std::vector<float> bayerCopy = vigBayer;
            RawProcessParams p{};
            p.width = LW;
            p.height = LH;
            p.fullSensorWidth = LW;
            p.fullSensorHeight = LH;
            p.cfa = CfaPattern::BGGR; // Redmi 12 Front camera CFA!
            p.colorProfile = ColorProfile::NATURAL;
            p.iso = 100;
            p.lumaSharpenAmount = 0.0f;
            p.chromaDenoiseOverride = 0.0f;
            p.lumaDenoiseOverride = 0.0f;
            p.workerThreads = 1;
            if (enableLsc) {
                p.lscMap = lscMap.data();
                p.lscCols = kCols;
                p.lscRows = kRows;
            }
            std::vector<uint32_t> argb(static_cast<size_t>(LW) * LH, 0);
            int32_t ow = 0, oh = 0;
            ProcessedPipelineStats st{};
            developLinearBayerToPixels<false>(std::move(bayerCopy), p, argb.data(), LW, ow, oh, st);
            return std::make_pair(argb, st);
        };

        const auto [noLscImg, noLscSt] = runLsc(false);
        const auto [withLscImg, withLscSt] = runLsc(true);

        auto greenAt = [&](const std::vector<uint32_t>& img, int x, int y) -> int {
            return static_cast<int>((img[static_cast<size_t>(y) * LW + x] >> 8) & 0xFF);
        };

        const int noLscCenter = greenAt(noLscImg, LW / 2, LH / 2);
        const int noLscCorner = greenAt(noLscImg, 4, 4);
        const int lscCenter   = greenAt(withLscImg, LW / 2, LH / 2);
        const int lscTL       = greenAt(withLscImg, 4, 4);
        const int lscTR       = greenAt(withLscImg, LW - 5, 4);
        const int lscBL       = greenAt(withLscImg, 4, LH - 5);
        const int lscBR       = greenAt(withLscImg, LW - 5, LH - 5);

        const int maxCornerErr = std::max({
            std::abs(lscCenter - lscTL),
            std::abs(lscCenter - lscTR),
            std::abs(lscCenter - lscBL),
            std::abs(lscCenter - lscBR)
        });
        const bool hadVignetteBefore = (noLscCenter - noLscCorner >= 30);
        const bool lscFlattenedOk = withLscSt.appliedLscMap && (maxCornerErr <= 4);

        // Verify horizontal selfie mirror flips left-half bright patch to right half
        std::vector<float> halfBayer(static_cast<size_t>(LW) * LH, 0.0f);
        for (int y = 0; y < LH; ++y) {
            for (int x = 0; x < LW; ++x) {
                halfBayer[static_cast<size_t>(y) * LW + x] = (x < LW / 2) ? 0.70f : 0.05f;
            }
        }
        RawProcessParams mirP{};
        mirP.width = LW;
        mirP.height = LH;
        mirP.cfa = CfaPattern::BGGR;
        mirP.rotationDegrees = 0;
        mirP.mirrorHorizontal = true;
        mirP.lumaSharpenAmount = 0.0f;
        mirP.chromaDenoiseOverride = 0.0f;
        mirP.lumaDenoiseOverride = 0.0f;
        mirP.workerThreads = 1;
        std::vector<uint32_t> mirArgb(static_cast<size_t>(LW) * LH, 0);
        int32_t mow = 0, moh = 0;
        ProcessedPipelineStats mirSt{};
        developLinearBayerToPixels<false>(std::move(halfBayer), mirP, mirArgb.data(), LW, mow, moh, mirSt);
        const int mirLeft = greenAt(mirArgb, LW / 4, LH / 2);
        const int mirRight = greenAt(mirArgb, (LW * 3) / 4, LH / 2);
        const bool mirrorOk = (mirRight > 200) && (mirLeft < 85);

        log << "[LSC-Vignette+Mirror] before(center/corner)=" << noLscCenter << "/" << noLscCorner
            << " after(center/TL/TR/BL/BR)=" << lscCenter << "/" << lscTL << "/" << lscTR << "/" << lscBL << "/" << lscBR
            << " maxErr=" << maxCornerErr << " mirror(L/R)=" << mirLeft << "/" << mirRight << " "
            << ((hadVignetteBefore && lscFlattenedOk && mirrorOk) ? "PASS\n" : "FAIL\n");
        if (!(hadVignetteBefore && lscFlattenedOk && mirrorOk)) allPassed = false;
    }

    if (!testToneCurveNoMilkyBlacks(log)) {
        allPassed = false;
    }

    if (!testColorProfilesAndContrast(log)) {
        allPassed = false;
    }

    if (!testPersistentPoolBitExactAndCooperativePause(log)) {
        allPassed = false;
    }

    if (!testSubpixelBayerPlaneMergePreservesSharpness(log)) {
        allPassed = false;
    }

    if (!testBggrLensShadingAndFrontColorNeutrality(log)) {
        allPassed = false;
    }

    return {allPassed, log.str()};
}

}  // namespace fireraw::core::tests
