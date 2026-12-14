#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <memory>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "BurstMergeEngine.h"
#include "BurstTypes.h"
#include "ColorScience.h"
#include "LinearImage.h"
#include "NeuralTypes.h"
#include "PipelineSelfTests.h"
#include "RawProcessor.h"
#include "WorkerPool.h"

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define FIRERAW_NEON_COMPILED 1
#else
#define FIRERAW_NEON_COMPILED 0
#endif

#if defined(__OPTIMIZE__)
#define FIRERAW_CPP_OPTIMIZED 1
#else
#define FIRERAW_CPP_OPTIMIZED 0
#endif

namespace {
constexpr const char* kLogTag = "FireRAW-Native";
constexpr int32_t kDefaultNativeRamBudgetMb = 360;

int32_t optimalWorkerCount() noexcept {
    // Persistent pool capped at 4 workers (nice +8) for MediaTek Helio G88 (2x Cortex-A75 + 6x Cortex-A55)
    return fireraw::core::getGlobalWorkerPool().workerCount();
}

const char* currentAbiName() {
#if defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__x86_64__)
    return "x86_64";
#elif defined(__arm__)
    return "armeabi-v7a";
#else
    return "unknown";
#endif
}

void copyFloatArrayIfPresent(JNIEnv* env, jfloatArray arr, int32_t expectedLen, float* dst, bool& outHas) {
    if (arr && env->GetArrayLength(arr) >= expectedLen) {
        env->GetFloatArrayRegion(arr, 0, expectedLen, dst);
        outHas = true;
    } else {
        outHas = false;
    }
}

struct NativeBurstHandle {
    std::unique_ptr<fireraw::burst::StreamingBurstAccumulator> accumulator;
    fireraw::core::RawProcessParams baseParams;
    float cumulativeMergeMs = 0.0f;
};
}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeGetRuntimeInfoJson(
    JNIEnv* env,
    jobject /* thiz */
) {
    const unsigned int cores = std::thread::hardware_concurrency();
    const int32_t workerThreads = optimalWorkerCount();

    const auto& pool = fireraw::core::getGlobalWorkerPool();
    std::ostringstream oss;
    oss << "{"
        << "\"engine\":\"FireRAW C++20 NDK (PersistentPool nice+" << pool.workerNice()
        << " + MFSR + NEON-Malvar5x5 + DualIllum-DNG + LSC + FastYCbCr)\","
        << "\"phase\":3,"
        << "\"abi\":\"" << currentAbiName() << "\","
        << "\"cppStandard\":" << __cplusplus << ","
        << "\"armNeonEnabled\":" << (FIRERAW_NEON_COMPILED ? "true" : "false") << ","
        << "\"cppOptimized\":" << (FIRERAW_CPP_OPTIMIZED ? "true" : "false") << ","
        << "\"cpuCores\":" << cores << ","
        << "\"recommendedWorkers\":" << workerThreads << ","
        << "\"nativeRamBudgetMb\":" << kDefaultNativeRamBudgetMb << ","
        << "\"ncnnReady\":false"
        << "}";

    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT void JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeSetCapturePriority(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean capturing
) {
    fireraw::core::getGlobalWorkerPool().setCapturePriority(capturing == JNI_TRUE);
}

JNIEXPORT jdouble JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeComputeRawSharpness(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray rawBytes,
    jint width,
    jint height,
    jint rowStrideBytes,
    jint cfaArrangement
) {
    if (!rawBytes || width <= 0 || height <= 0 || rowStrideBytes < width * 2) return 0.0;
    const jsize length = env->GetArrayLength(rawBytes);
    if (length < static_cast<int64_t>(height) * rowStrideBytes) return 0.0;

    jbyte* ptr = env->GetByteArrayElements(rawBytes, nullptr);
    if (!ptr) return 0.0;

    const double score = fireraw::core::computeRawCenterSharpness(
        reinterpret_cast<const uint16_t*>(ptr),
        width,
        height,
        rowStrideBytes / 2,
        fireraw::core::cfaFromInt(cfaArrangement)
    );
    env->ReleaseByteArrayElements(rawBytes, ptr, JNI_ABORT);
    return score;
}

JNIEXPORT jdouble JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeComputeLumaSharpness(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray yBytes,
    jint width,
    jint height,
    jint rowStrideBytes
) {
    if (!yBytes || width <= 0 || height <= 0 || rowStrideBytes < width) return 0.0;
    const jsize length = env->GetArrayLength(yBytes);
    if (length < static_cast<int64_t>(height) * rowStrideBytes) return 0.0;

    jbyte* ptr = env->GetByteArrayElements(yBytes, nullptr);
    if (!ptr) return 0.0;

    const double score = fireraw::core::computeLumaCenterSharpness(
        reinterpret_cast<const uint8_t*>(ptr),
        width,
        height,
        rowStrideBytes
    );
    env->ReleaseByteArrayElements(yBytes, ptr, JNI_ABORT);
    return score;
}

JNIEXPORT jlong JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeBeginBurst(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray refRawBytes,
    jint width,
    jint height,
    jint rowStrideBytes,
    jint cfaArrangement,
    jfloatArray blackLevel4,
    jfloat whiteLevel,
    jint iso,
    jboolean isNightMode,
    jfloat zoomRatio
) {
    if (!refRawBytes || width < 4 || height < 4 || rowStrideBytes < width * 2) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeBeginBurst: invalid args %dx%d stride=%d", width, height, rowStrideBytes);
        return 0L;
    }

    float bl[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    if (blackLevel4 && env->GetArrayLength(blackLevel4) >= 4) {
        env->GetFloatArrayRegion(blackLevel4, 0, 4, bl);
    }

    fireraw::core::getGlobalWorkerPool().resetJobTelemetry();
    const int32_t workers = optimalWorkerCount();
    const auto crop = fireraw::burst::computeBayerAlignedCropRect(width, height, zoomRatio);
    int32_t targetW = crop.width;
    int32_t targetH = crop.height;
    fireraw::burst::computeZoomTargetDimensions(width, height, zoomRatio, targetW, targetH);

    auto handle = std::make_unique<NativeBurstHandle>();
    handle->baseParams.width = crop.width;
    handle->baseParams.height = crop.height;
    handle->baseParams.cropX = crop.x;
    handle->baseParams.cropY = crop.y;
    handle->baseParams.fullSensorWidth = width;
    handle->baseParams.fullSensorHeight = height;
    handle->baseParams.targetWidth = targetW;
    handle->baseParams.targetHeight = targetH;
    handle->baseParams.rowStrideBytes = rowStrideBytes;
    handle->baseParams.cfa = fireraw::core::cfaFromInt(cfaArrangement);
    for (int i = 0; i < 4; ++i) handle->baseParams.blackLevel[i] = bl[i];
    handle->baseParams.whiteLevel = whiteLevel > 1.0f ? whiteLevel : 1023.0f;
    handle->baseParams.iso = iso > 0 ? iso : 100;
    handle->baseParams.isNightMode = (isNightMode == JNI_TRUE);
    handle->baseParams.workerThreads = workers;

    handle->accumulator = std::make_unique<fireraw::burst::StreamingBurstAccumulator>(
        crop.width,
        crop.height,
        handle->baseParams.cfa,
        bl,
        handle->baseParams.whiteLevel,
        handle->baseParams.iso,
        handle->baseParams.isNightMode,
        workers,
        crop.x,
        crop.y
    );

    const jsize len = env->GetArrayLength(refRawBytes);
    jbyte* ptr = env->GetByteArrayElements(refRawBytes, nullptr);
    if (!ptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeBeginBurst: GetByteArrayElements failed");
        return 0L;
    }

    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = handle->accumulator->addReferenceFrame(
        reinterpret_cast<const uint8_t*>(ptr),
        static_cast<size_t>(len),
        rowStrideBytes
    );
    handle->cumulativeMergeMs += std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t0).count();
    env->ReleaseByteArrayElements(refRawBytes, ptr, JNI_ABORT);

    if (!ok) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeBeginBurst: addReferenceFrame failed");
        return 0L;
    }

    return reinterpret_cast<jlong>(handle.release());
}

JNIEXPORT jfloat JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeAccumulateFrame(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr,
    jbyteArray rawBytes,
    jint rowStrideBytes
) {
    if (handlePtr == 0L || !rawBytes) return 0.0f;
    auto* handle = reinterpret_cast<NativeBurstHandle*>(handlePtr);
    if (!handle->accumulator) return 0.0f;

    const jsize len = env->GetArrayLength(rawBytes);
    jbyte* ptr = env->GetByteArrayElements(rawBytes, nullptr);
    if (!ptr) return 0.0f;

    const auto t0 = std::chrono::steady_clock::now();
    const float meanWeight = handle->accumulator->accumulateFrame(
        reinterpret_cast<const uint8_t*>(ptr),
        static_cast<size_t>(len),
        rowStrideBytes
    );
    handle->cumulativeMergeMs += std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t0).count();
    env->ReleaseByteArrayElements(rawBytes, ptr, JNI_ABORT);
    return meanWeight;
}

/**
 * Single-frame RAW -> sRGB Bitmap WITHOUT fusion, WITHOUT denoiser, WITHOUT sharpening
 * (used for 3-stage debug comparison: debug_01_single_raw.jpg).
 */
JNIEXPORT jboolean JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeDevelopSingleRawDebugToBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray rawBytes,
    jint width,
    jint height,
    jint rowStrideBytes,
    jint cfaArrangement,
    jfloatArray blackLevel4,
    jfloat whiteLevel,
    jfloatArray neutralColorPoint3,
    jfloatArray colorCorrectionGains4,
    jint illuminant1,
    jint illuminant2,
    jfloatArray forwardMatrix1_9,
    jfloatArray forwardMatrix2_9,
    jfloatArray colorTransform1_9,
    jfloatArray colorTransform2_9,
    jfloatArray calibrationTransform1_9,
    jfloatArray calibrationTransform2_9,
    jfloatArray lscMap,
    jint lscCols,
    jint lscRows,
    jint postRawSensitivityBoost,
    jfloat appliedAutoEvBiasStops,
    jint rotationDegrees,
    jboolean mirrorHorizontal,
    jboolean isFrontCamera,
    jfloat zoomRatio,
    jint colorProfile,
    jobject outBitmap
) {
    if (!rawBytes || !outBitmap || width < 4 || height < 4 || rowStrideBytes < width * 2) {
        return JNI_FALSE;
    }

    AndroidBitmapInfo bmpInfo{};
    if (AndroidBitmap_getInfo(env, outBitmap, &bmpInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        bmpInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }

    const auto crop = fireraw::burst::computeBayerAlignedCropRect(width, height, zoomRatio);
    int32_t targetW = crop.width;
    int32_t targetH = crop.height;
    fireraw::burst::computeZoomTargetDimensions(width, height, zoomRatio, targetW, targetH);

    fireraw::core::RawProcessParams params{};
    params.width = crop.width;
    params.height = crop.height;
    params.cropX = crop.x;
    params.cropY = crop.y;
    params.fullSensorWidth = width;
    params.fullSensorHeight = height;
    params.targetWidth = targetW;
    params.targetHeight = targetH;
    params.rowStrideBytes = rowStrideBytes;
    params.cfa = fireraw::core::cfaFromInt(cfaArrangement);
    params.colorProfile = fireraw::core::colorProfileFromInt(colorProfile);
    if (blackLevel4 && env->GetArrayLength(blackLevel4) >= 4) {
        env->GetFloatArrayRegion(blackLevel4, 0, 4, params.blackLevel);
    }
    params.whiteLevel = whiteLevel > 1.0f ? whiteLevel : 1023.0f;
    params.illuminant1 = illuminant1;
    params.illuminant2 = illuminant2;
    params.postRawSensitivityBoost = postRawSensitivityBoost > 0 ? postRawSensitivityBoost : 100;
    params.appliedAutoEvBiasStops = appliedAutoEvBiasStops;
    params.rotationDegrees = rotationDegrees;
    params.mirrorHorizontal = (mirrorHorizontal == JNI_TRUE);
    params.isFrontCamera = (isFrontCamera == JNI_TRUE);
    params.skipDenoiseAndSharpen = true;
    params.workerThreads = optimalWorkerCount();

    copyFloatArrayIfPresent(env, neutralColorPoint3, 3, params.neutralColorPoint, params.hasNeutralColorPoint);
    copyFloatArrayIfPresent(env, colorCorrectionGains4, 4, params.colorCorrectionGains, params.hasColorCorrectionGains);
    copyFloatArrayIfPresent(env, forwardMatrix1_9, 9, params.forwardMatrix, params.hasForwardMatrix);
    copyFloatArrayIfPresent(env, forwardMatrix2_9, 9, params.forwardMatrix2, params.hasForwardMatrix2);
    copyFloatArrayIfPresent(env, colorTransform1_9, 9, params.colorTransform, params.hasColorTransform);
    copyFloatArrayIfPresent(env, colorTransform2_9, 9, params.colorTransform2, params.hasColorTransform2);
    copyFloatArrayIfPresent(env, calibrationTransform1_9, 9, params.calibrationTransform1, params.hasCalibrationTransform1);
    copyFloatArrayIfPresent(env, calibrationTransform2_9, 9, params.calibrationTransform2, params.hasCalibrationTransform2);

    std::vector<float> lscBuf;
    if (lscMap && lscCols >= 2 && lscRows >= 2) {
        const jsize expected = lscCols * lscRows * 4;
        if (env->GetArrayLength(lscMap) >= expected) {
            lscBuf.resize(static_cast<size_t>(expected));
            env->GetFloatArrayRegion(lscMap, 0, expected, lscBuf.data());
            params.lscMap = lscBuf.data();
            params.lscCols = lscCols;
            params.lscRows = lscRows;
        }
    }

    const jsize len = env->GetArrayLength(rawBytes);
    jbyte* ptr = env->GetByteArrayElements(rawBytes, nullptr);
    if (!ptr) return JNI_FALSE;
    auto normalized = fireraw::core::linearizeRawBayerNormalized(
        reinterpret_cast<const uint8_t*>(ptr),
        static_cast<size_t>(len),
        params
    );
    env->ReleaseByteArrayElements(rawBytes, ptr, JNI_ABORT);

    void* bmpPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &bmpPixels) != ANDROID_BITMAP_RESULT_SUCCESS || !bmpPixels) {
        return JNI_FALSE;
    }

    int32_t outW = 0, outH = 0;
    fireraw::core::ProcessedPipelineStats stats{};
    fireraw::core::developLinearBayerToPixels<true>(
        std::move(normalized),
        params,
        reinterpret_cast<uint32_t*>(bmpPixels),
        static_cast<int32_t>(bmpInfo.stride / 4),
        outW,
        outH,
        stats
    );
    AndroidBitmap_unlockPixels(env, outBitmap);
    return JNI_TRUE;
}

/**
 * Finalizes the streaming burst accumulator -> Bilinear LSC + WB -> Dual-Illuminant DNG Matrix
 * -> L1-cache fused NEON Malvar 5x5 + CCM + Luminance ToneMap + Single sRGB LUT
 * -> Compact uint8_t Fast Half-Res Chroma + ISO>300 Luma Denoiser
 * -> Optional Catmull-Rom zoom upscale + 3x3 surgical Y-USM + Rotate + Optional Selfie Mirror -> outBitmap.
 *
 * Writes 36 metrics into outMetrics36:
 *  [0]=framesCaptured, [1]=framesMergedEffective, [2]=chromaDenoiseStrength,
 *  [3]=lumaDenoiseStrength, [4]=medianShiftPx, [5]=lumaSigmaRange, [6]=chromaSigmaRange,
 *  [7]=tMergeMs, [8]=tDemosaicColorMs, [9]=tColorAgxMs(0), [10]=tDenoiseMs, [11]=tUpscaleSharpenQuantMs,
 *  [12]=estimatedCctKelvin, [13]=interpWeight1, [14]=appliedLscMap(0/1), [15]=cppOptimized(0/1),
 *  [16]=tClarityMs, [17]=appliedContrast, [18]=appliedClarity, [19]=appliedVibrance,
 *  [20]=appliedColorProfileId, [21]=finalY_p05, [22]=finalY_p50, [23]=finalY_p95, [24]=finalY_stdDev,
 *  [25]=workerCount, [26]=workerNice, [27]=pausedForBurstMs,
 *  [28]=workerStrips[0], [29]=workerStrips[1], [30]=workerStrips[2], [31]=workerStrips[3],
 *  [32]=sharpnessSingleRef, [33]=sharpnessAfterMerge, [34]=sharpnessFinal, [35]=frontCcmDampFactor
 */
JNIEXPORT jboolean JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeFinalizeBurstToBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr,
    jfloatArray neutralColorPoint3,
    jfloatArray colorCorrectionGains4,
    jint illuminant1,
    jint illuminant2,
    jfloatArray forwardMatrix1_9,
    jfloatArray forwardMatrix2_9,
    jfloatArray colorTransform1_9,
    jfloatArray colorTransform2_9,
    jfloatArray calibrationTransform1_9,
    jfloatArray calibrationTransform2_9,
    jfloatArray lscMap,
    jint lscCols,
    jint lscRows,
    jint postRawSensitivityBoost,
    jfloat appliedAutoEvBiasStops,
    jint rotationDegrees,
    jboolean mirrorHorizontal,
    jboolean isFrontCamera,
    jint colorProfile,
    jobject outBitmap,
    jobject debugPreDenoiseBitmap,
    jfloatArray outMetrics36
) {
    if (handlePtr == 0L || !outBitmap) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeFinalizeBurstToBitmap: null handle or bitmap");
        return JNI_FALSE;
    }

    std::unique_ptr<NativeBurstHandle> handle(reinterpret_cast<NativeBurstHandle*>(handlePtr));
    if (!handle->accumulator) return JNI_FALSE;

    AndroidBitmapInfo bmpInfo{};
    if (AndroidBitmap_getInfo(env, outBitmap, &bmpInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        bmpInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Invalid outBitmap for nativeFinalizeBurstToBitmap");
        return JNI_FALSE;
    }

    fireraw::core::RawProcessParams params = handle->baseParams;
    const auto tFinStart = std::chrono::steady_clock::now();
    std::vector<float> mergedLinearBayer = handle->accumulator->finalizeNormalizedLinearBayerAndRelease();
    const auto mergeMetrics = handle->accumulator->metrics();
    handle->cumulativeMergeMs += std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - tFinStart).count();
    handle->accumulator.reset();

    params.framesMergedEffective = mergeMetrics.framesMergedEffective;
    params.illuminant1 = illuminant1;
    params.illuminant2 = illuminant2;
    params.postRawSensitivityBoost = postRawSensitivityBoost > 0 ? postRawSensitivityBoost : 100;
    params.appliedAutoEvBiasStops = appliedAutoEvBiasStops;
    params.rotationDegrees = rotationDegrees;
    params.mirrorHorizontal = (mirrorHorizontal == JNI_TRUE);
    params.isFrontCamera = (isFrontCamera == JNI_TRUE);
    params.colorProfile = fireraw::core::colorProfileFromInt(colorProfile);
    params.lumaSharpenAmount = 0.52f;

    copyFloatArrayIfPresent(env, neutralColorPoint3, 3, params.neutralColorPoint, params.hasNeutralColorPoint);
    copyFloatArrayIfPresent(env, colorCorrectionGains4, 4, params.colorCorrectionGains, params.hasColorCorrectionGains);
    copyFloatArrayIfPresent(env, forwardMatrix1_9, 9, params.forwardMatrix, params.hasForwardMatrix);
    copyFloatArrayIfPresent(env, forwardMatrix2_9, 9, params.forwardMatrix2, params.hasForwardMatrix2);
    copyFloatArrayIfPresent(env, colorTransform1_9, 9, params.colorTransform, params.hasColorTransform);
    copyFloatArrayIfPresent(env, colorTransform2_9, 9, params.colorTransform2, params.hasColorTransform2);
    copyFloatArrayIfPresent(env, calibrationTransform1_9, 9, params.calibrationTransform1, params.hasCalibrationTransform1);
    copyFloatArrayIfPresent(env, calibrationTransform2_9, 9, params.calibrationTransform2, params.hasCalibrationTransform2);

    std::vector<float> lscBuf;
    if (lscMap && lscCols >= 2 && lscRows >= 2) {
        const jsize expected = lscCols * lscRows * 4;
        if (env->GetArrayLength(lscMap) >= expected) {
            lscBuf.resize(static_cast<size_t>(expected));
            env->GetFloatArrayRegion(lscMap, 0, expected, lscBuf.data());
            params.lscMap = lscBuf.data();
            params.lscCols = lscCols;
            params.lscRows = lscRows;
        }
    }

    void* bmpPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &bmpPixels) != ANDROID_BITMAP_RESULT_SUCCESS || !bmpPixels) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "AndroidBitmap_lockPixels failed on outBitmap");
        return JNI_FALSE;
    }

    void* debugPixels = nullptr;
    int32_t debugStridePixels = 0;
    if (debugPreDenoiseBitmap) {
        AndroidBitmapInfo dbgInfo{};
        if (AndroidBitmap_getInfo(env, debugPreDenoiseBitmap, &dbgInfo) == ANDROID_BITMAP_RESULT_SUCCESS &&
            dbgInfo.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
            AndroidBitmap_lockPixels(env, debugPreDenoiseBitmap, &debugPixels) == ANDROID_BITMAP_RESULT_SUCCESS &&
            debugPixels != nullptr) {
            debugStridePixels = static_cast<int32_t>(dbgInfo.stride / 4);
        }
    }

    const int32_t dstStridePixels = static_cast<int32_t>(bmpInfo.stride / 4);
    int32_t outW = 0;
    int32_t outH = 0;
    fireraw::core::ProcessedPipelineStats stats{};

    fireraw::core::developLinearBayerToPixels<true>(
        std::move(mergedLinearBayer),
        params,
        reinterpret_cast<uint32_t*>(bmpPixels),
        dstStridePixels,
        outW,
        outH,
        stats,
        reinterpret_cast<uint32_t*>(debugPixels),
        debugStridePixels
    );

    if (debugPixels) {
        AndroidBitmap_unlockPixels(env, debugPreDenoiseBitmap);
    }
    AndroidBitmap_unlockPixels(env, outBitmap);

    const auto poolStats = fireraw::core::getGlobalWorkerPool().getJobTelemetry();

    if (outMetrics36) {
        const jsize outLen = env->GetArrayLength(outMetrics36);
        jfloat metricsOut[36] = {
            static_cast<float>(mergeMetrics.framesCaptured),
            mergeMetrics.framesMergedEffective,
            stats.chromaDenoiseStrength,
            stats.lumaDenoiseStrength,
            mergeMetrics.medianShiftPx,
            stats.lumaSigmaRange,
            stats.chromaSigmaRange,
            handle->cumulativeMergeMs,
            stats.tDemosaicMs,
            stats.tColorAgxMs,
            stats.tDenoiseMs,
            stats.tUpscaleAndQuantMs,
            stats.estimatedCctKelvin,
            stats.interpWeight1,
            stats.appliedLscMap ? 1.0f : 0.0f,
            FIRERAW_CPP_OPTIMIZED ? 1.0f : 0.0f,
            stats.tClarityMs,
            stats.appliedContrast,
            stats.appliedClarity,
            stats.appliedVibrance,
            static_cast<float>(stats.appliedColorProfileId),
            static_cast<float>(stats.finalJpegY.p05),
            static_cast<float>(stats.finalJpegY.p50),
            static_cast<float>(stats.finalJpegY.p95),
            stats.finalJpegY.stdDev,
            static_cast<float>(poolStats.workerCount),
            static_cast<float>(poolStats.workerNice),
            poolStats.pausedForBurstMs,
            static_cast<float>(poolStats.workerStrips[0]),
            static_cast<float>(poolStats.workerStrips[1]),
            static_cast<float>(poolStats.workerStrips[2]),
            static_cast<float>(poolStats.workerStrips[3]),
            mergeMetrics.sharpnessSingleRef,
            mergeMetrics.sharpnessAfterMerge,
            stats.sharpnessFinal,
            stats.frontCcmDampFactor
        };
        const jsize copyCount = std::min<jsize>(outLen, 36);
        if (copyCount > 0) {
            env->SetFloatArrayRegion(outMetrics36, 0, copyCount, metricsOut);
        }
    }

    const auto& cm = stats.finalCamToLinSrgb.m;
    const float rowSum0 = cm[0] + cm[1] + cm[2];
    const float rowSum1 = cm[3] + cm[4] + cm[5];
    const float rowSum2 = cm[6] + cm[7] + cm[8];
    __android_log_print(
        ANDROID_LOG_INFO,
        "FireRAW-ColorDiag",
        "jniColorProfile=%s(%d) | isFront=%d frontCcmDamp=%.2f | contrast=%.2f clarity=%.2f vibrance=%.2f sat=%.2f | "
        "illuminant1=%d illuminant2=%d usedDual=%d estimatedCCT=%.0fK interpWeight=%.3f "
        "hasLscMap=%d(%dx%d) mirror=%d cppOptimized=%d neon=%d | "
        "neutral=[%.4f,%.4f,%.4f] | ccGains=[%.3f,%.3f,%.3f,%.3f] | "
        "camToSrgb=[%.4f,%.4f,%.4f; %.4f,%.4f,%.4f; %.4f,%.4f,%.4f] rowSums=[%.4f,%.4f,%.4f]",
        fireraw::core::colorProfileName(params.colorProfile),
        stats.appliedColorProfileId,
        params.isFrontCamera ? 1 : 0,
        stats.frontCcmDampFactor,
        stats.appliedContrast,
        stats.appliedClarity,
        stats.appliedVibrance,
        stats.appliedSaturation,
        illuminant1,
        illuminant2,
        stats.usedDualIlluminant ? 1 : 0,
        stats.estimatedCctKelvin,
        stats.interpWeight1,
        stats.appliedLscMap ? 1 : 0,
        params.lscCols,
        params.lscRows,
        params.mirrorHorizontal ? 1 : 0,
        FIRERAW_CPP_OPTIMIZED,
        FIRERAW_NEON_COMPILED,
        params.neutralColorPoint[0],
        params.neutralColorPoint[1],
        params.neutralColorPoint[2],
        params.colorCorrectionGains[0],
        params.colorCorrectionGains[1],
        params.colorCorrectionGains[2],
        params.colorCorrectionGains[3],
        cm[0], cm[1], cm[2], cm[3], cm[4], cm[5], cm[6], cm[7], cm[8],
        rowSum0, rowSum1, rowSum2
    );

    const float sharpRatio = (mergeMetrics.sharpnessSingleRef > 1e-4f)
        ? (mergeMetrics.sharpnessAfterMerge / mergeMetrics.sharpnessSingleRef)
        : 1.0f;
    __android_log_print(
        ANDROID_LOG_INFO,
        "FireRAW-SharpnessDiag",
        "sharpnessSingleRef=%.2f | sharpnessAfterMerge=%.2f (ratio=%.3f) | sharpnessFinal=%.2f | "
        "effUsm=%.2f coring=%.4f | outputWidth=%d outputHeight=%d | frames=%d eff=%.2f medianShift=%.2fpx",
        mergeMetrics.sharpnessSingleRef,
        mergeMetrics.sharpnessAfterMerge,
        sharpRatio,
        stats.sharpnessFinal,
        stats.effectiveSharpenAmount,
        stats.effectiveCoringThreshold,
        outW,
        outH,
        mergeMetrics.framesCaptured,
        mergeMetrics.framesMergedEffective,
        mergeMetrics.medianShiftPx
    );

    __android_log_print(
        ANDROID_LOG_INFO,
        "FireRAW-ToneDiag",
        "jniColorProfile=%s(%d) | tClarityMs=%.1f | finalJpegY[min=%d p01=%d p05=%d p50=%d p95=%d p99=%d max=%d stdDev=%.2f]",
        fireraw::core::colorProfileName(params.colorProfile),
        stats.appliedColorProfileId,
        stats.tClarityMs,
        stats.finalJpegY.min,
        stats.finalJpegY.p01,
        stats.finalJpegY.p05,
        stats.finalJpegY.p50,
        stats.finalJpegY.p95,
        stats.finalJpegY.p99,
        stats.finalJpegY.max,
        stats.finalJpegY.stdDev
    );

    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeAbortBurst(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr != 0L) {
        delete reinterpret_cast<NativeBurstHandle*>(handlePtr);
    }
}

JNIEXPORT jstring JNICALL
Java_com_computationalcam_pipeline_NativePipelineBridge_nativeRunSelfTests(
    JNIEnv* env,
    jobject /* thiz */
) {
    const auto res = fireraw::core::tests::runAllFourCfaAndColorTests();
    std::string out = (res.passed ? "ALL_PASS\n" : "FAILED\n") + res.report;
    return env->NewStringUTF(out.c_str());
}

}  // extern "C"
