#include <cassert>
#include <chrono>
#include <iomanip>
#include <iostream>
#include <vector>

#include "PipelineSelfTests.h"

namespace {
void runStageBenchmark(const char* label, int32_t w, int32_t h, fireraw::core::CfaPattern cfa, int32_t iso) {
    using namespace fireraw::core;

    std::vector<float> bayer(static_cast<size_t>(w) * h, 0.22f);
    for (int32_t y = 0; y < h; ++y) {
        float* row = bayer.data() + static_cast<size_t>(y) * w;
        for (int32_t x = 0; x < w; ++x) {
            row[x] = 0.18f + 0.10f * static_cast<float>((x + y) & 15) / 15.0f;
        }
    }

    // Synthetic 17x13 LSC map
    std::vector<float> lsc(17 * 13 * 4, 1.15f);

    RawProcessParams p{};
    p.width = w;
    p.height = h;
    p.fullSensorWidth = w;
    p.fullSensorHeight = h;
    p.cfa = cfa;
    p.colorProfile = ColorProfile::NATURAL;
    p.iso = iso;
    p.rotationDegrees = 90;
    p.mirrorHorizontal = (cfa == CfaPattern::BGGR);
    p.lscMap = lsc.data();
    p.lscCols = 17;
    p.lscRows = 13;
    p.workerThreads = 4;

    std::vector<uint32_t> outPixels(static_cast<size_t>(w) * h, 0);
    int32_t outW = 0, outH = 0;
    ProcessedPipelineStats st{};

    const auto t0 = std::chrono::steady_clock::now();
    developLinearBayerToPixels<true>(std::move(bayer), p, outPixels.data(), h, outW, outH, st);
    const float totalMs = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t0).count();

    std::cout << std::fixed << std::setprecision(1)
              << "[Benchmark " << label << " " << w << "x" << h << " ISO=" << iso << " 4t] "
              << "tDemosaicColorMs=" << (st.tDemosaicMs + st.tColorAgxMs)
              << " tDenoiseMs=" << st.tDenoiseMs
              << " tClarityMs=" << st.tClarityMs
              << " tSharpenRotMs=" << st.tUpscaleAndQuantMs
              << " totalStageCMs=" << totalMs << "ms"
              << " finalY(p05/p50/p95/std)=" << st.finalJpegY.p05 << "/"
              << st.finalJpegY.p50 << "/" << st.finalJpegY.p95 << "/" << st.finalJpegY.stdDev << "\n";
}
}  // namespace

int main() {
    std::ostringstream toneLog;
    const bool toneCurvePassed = fireraw::core::tests::testToneCurveNoMilkyBlacks(toneLog);
    assert(toneCurvePassed);

    std::ostringstream profileLog;
    const bool profileContrastPassed = fireraw::core::tests::testColorProfilesAndContrast(profileLog);
    std::cout << profileLog.str();
    assert(profileContrastPassed);

    std::ostringstream poolLog;
    const bool concurrencyPassed = fireraw::core::tests::testPersistentPoolBitExactAndCooperativePause(poolLog);
    std::cout << poolLog.str();
    assert(concurrencyPassed);

    std::ostringstream subpixelLog;
    const bool subpixelPassed = fireraw::core::tests::testSubpixelBayerPlaneMergePreservesSharpness(subpixelLog);
    std::cout << subpixelLog.str();
    assert(subpixelPassed);

    std::ostringstream frontColorLog;
    const bool frontColorPassed = fireraw::core::tests::testBggrLensShadingAndFrontColorNeutrality(frontColorLog);
    std::cout << frontColorLog.str();
    assert(frontColorPassed);

    const auto result = fireraw::core::tests::runAllFourCfaAndColorTests();
    std::cout << result.report;
    if (!toneCurvePassed || !profileContrastPassed || !concurrencyPassed ||
        !subpixelPassed || !frontColorPassed || !result.passed) {
        std::cerr << "FireRAW C++20 Pipeline Unit Test FAILED!\n";
        return 1;
    }

    runStageBenchmark("Redmi12-Front-BGGR", 3264, 2448, fireraw::core::CfaPattern::BGGR, 160);
    runStageBenchmark("Redmi12-Main-GBRG",  4080, 3072, fireraw::core::CfaPattern::GBRG, 160);

    std::cout << "FireRAW C++20 Pipeline Unit Tests & Benchmarks PASSED!\n";
    return 0;
}
