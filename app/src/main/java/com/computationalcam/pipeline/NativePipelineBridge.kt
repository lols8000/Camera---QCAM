package com.computationalcam.pipeline

import android.graphics.Bitmap
import android.util.Log
import org.json.JSONObject
import kotlin.math.floor

data class NativeRuntimeInfo(
    val loaded: Boolean,
    val engine: String,
    val phase: Int,
    val abi: String,
    val cppStandard: Long,
    val armNeonEnabled: Boolean,
    val cppOptimized: Boolean = true,
    val cpuCores: Int,
    val recommendedWorkers: Int,
    val nativeRamBudgetMb: Int,
    val ncnnReady: Boolean,
    val loadError: String? = null
)

data class NativeBurstFinalizeResult(
    val framesCaptured: Int,
    val framesMergedEffective: Float,
    val chromaDenoiseStrength: Float,
    val lumaDenoiseStrength: Float,
    val medianShiftPx: Float = 0f,
    val lumaSigmaRange: Float = 0f,
    val chromaSigmaRange: Float = 0f,
    val tMergeMs: Float = 0f,
    val tDemosaicMs: Float = 0f,
    val tColorAgxMs: Float = 0f,
    val tDenoiseMs: Float = 0f,
    val tClarityMs: Float = 0f,
    val tUpscaleAndQuantMs: Float = 0f,
    val estimatedCctKelvin: Float = 5500f,
    val interpWeight1: Float = 1f,
    val appliedLscMap: Boolean = false,
    val cppOptimized: Boolean = true,
    val appliedContrast: Float = 1.18f,
    val appliedClarity: Float = 0.14f,
    val appliedVibrance: Float = 1.10f,
    val appliedColorProfileId: Int = 0,
    val finalYP05: Int = 0,
    val finalYP50: Int = 0,
    val finalYP95: Int = 0,
    val finalYStdDev: Float = 0f,
    val workerCount: Int = 4,
    val workerNice: Int = 8,
    val pausedForBurstMs: Float = 0f,
    val workerStrips: List<Int> = listOf(0, 0, 0, 0),
    val sharpnessSingleRef: Float = 0f,
    val sharpnessAfterMerge: Float = 0f,
    val sharpnessFinal: Float = 0f,
    val frontCcmDampFactor: Float = 0f
)

/**
 * JNI bridge to libcomputationalcam.so (C++20 NDK + ARM NEON + jnigraphics).
 * Supports Bayer-phase-pure RAW zoom cropping, Adobe DNG dual-illuminant calibration,
 * bilinear Lens Shading Correction, NEON 5x5 Malvar demosaicing, luminance-preserving tone mapping,
 * compact uint8_t half-res chroma denoising, surgical 3x3 Y-USM, and front selfie mirroring.
 */
object NativePipelineBridge {

    private const val TAG = "FireRAW-JNI"

    private val libraryLoaded: Boolean
    private val loadErrorMessage: String?

    init {
        var loaded = false
        var err: String? = null
        try {
            System.loadLibrary("computationalcam")
            loaded = true
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
            runCatching { Log.e(TAG, "Failed to load libcomputationalcam.so: $err", t) }
        }
        libraryLoaded = loaded
        loadErrorMessage = err
    }

    /**
     * Computes exact final (post-zoom-upscale, post-rotation) Bitmap dimensions matching C++
     * fireraw::burst::computeZoomTargetDimensions().
     */
    fun computeZoomOutputDimensions(
        fullWidth: Int,
        fullHeight: Int,
        zoomRatio: Float,
        rotationDegrees: Int
    ): Pair<Int, Int> {
        val evenFullW = fullWidth and 1.inv()
        val evenFullH = fullHeight and 1.inv()
        val preRotW: Int
        val preRotH: Int
        if (zoomRatio <= 1.01f || evenFullW < 4 || evenFullH < 4) {
            preRotW = evenFullW.coerceAtLeast(fullWidth)
            preRotH = evenFullH.coerceAtLeast(fullHeight)
        } else {
            val safeZoom = zoomRatio.coerceIn(1.0f, 10.0f)
            val minSide = minOf(16, minOf(evenFullW, evenFullH)) and 1.inv()
            val cw = (floor(evenFullW.toDouble() / safeZoom).toInt() and 1.inv()).coerceIn(minSide, evenFullW)
            val ch = (floor(evenFullH.toDouble() / safeZoom).toInt() and 1.inv()).coerceIn(minSide, evenFullH)
            preRotW = minOf(evenFullW, cw * 2) and 1.inv()
            preRotH = minOf(evenFullH, ch * 2) and 1.inv()
        }
        val normRot = ((rotationDegrees % 360) + 360) % 360
        return if (normRot == 90 || normRot == 270) {
            preRotH to preRotW
        } else {
            preRotW to preRotH
        }
    }

    private external fun nativeGetRuntimeInfoJson(): String

    private external fun nativeSetCapturePriority(capturing: Boolean)

    private external fun nativeComputeRawSharpness(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int
    ): Double

    private external fun nativeComputeLumaSharpness(
        yBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int
    ): Double

    private external fun nativeBeginBurst(
        refRawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int,
        blackLevel4: FloatArray,
        whiteLevel: Float,
        iso: Int,
        isNightMode: Boolean,
        zoomRatio: Float
    ): Long

    private external fun nativeAccumulateFrame(
        handlePtr: Long,
        rawBytes: ByteArray,
        rowStrideBytes: Int
    ): Float

    private external fun nativeDevelopSingleRawDebugToBitmap(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int,
        blackLevel4: FloatArray,
        whiteLevel: Float,
        neutralColorPoint3: FloatArray?,
        colorCorrectionGains4: FloatArray?,
        illuminant1: Int,
        illuminant2: Int,
        forwardMatrix1_9: FloatArray?,
        forwardMatrix2_9: FloatArray?,
        colorTransform1_9: FloatArray?,
        colorTransform2_9: FloatArray?,
        calibrationTransform1_9: FloatArray?,
        calibrationTransform2_9: FloatArray?,
        lscMap: FloatArray?,
        lscCols: Int,
        lscRows: Int,
        postRawSensitivityBoost: Int,
        appliedAutoEvBiasStops: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        isFrontCamera: Boolean,
        zoomRatio: Float,
        colorProfile: Int,
        outBitmap: Bitmap
    ): Boolean

    private external fun nativeFinalizeBurstToBitmap(
        handlePtr: Long,
        neutralColorPoint3: FloatArray?,
        colorCorrectionGains4: FloatArray?,
        illuminant1: Int,
        illuminant2: Int,
        forwardMatrix1_9: FloatArray?,
        forwardMatrix2_9: FloatArray?,
        colorTransform1_9: FloatArray?,
        colorTransform2_9: FloatArray?,
        calibrationTransform1_9: FloatArray?,
        calibrationTransform2_9: FloatArray?,
        lscMap: FloatArray?,
        lscCols: Int,
        lscRows: Int,
        postRawSensitivityBoost: Int,
        appliedAutoEvBiasStops: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        isFrontCamera: Boolean,
        colorProfile: Int,
        outBitmap: Bitmap,
        debugPreDenoiseBitmap: Bitmap?,
        outMetrics36: FloatArray
    ): Boolean

    private external fun nativeAbortBurst(handlePtr: Long)

    private external fun nativeRunSelfTests(): String

    fun isNativeLoaded(): Boolean = libraryLoaded

    /**
     * Signals the persistent C++ worker pool whether a Camera2 burst capture is currently active.
     * When true, background nice+8 workers cooperatively pause between strips (max 800 ms safety timeout)
     * so Camera2 capture & UI stay completely stutter-free.
     */
    fun setCapturePriority(capturing: Boolean) {
        if (libraryLoaded) {
            runCatching { nativeSetCapturePriority(capturing) }
                .onFailure { runCatching { Log.w(TAG, "nativeSetCapturePriority($capturing) falhou: ${it.message}") } }
        }
    }

    fun runNativeSelfTests(): String {
        if (!libraryLoaded) return "JNI_UNAVAILABLE: ${loadErrorMessage ?: "not loaded"}"
        return runCatching { nativeRunSelfTests() }.getOrElse { "JNI_ERROR: ${it.message}" }
    }

    fun beginBurst(
        refRawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int,
        blackLevel4: FloatArray,
        whiteLevel: Float,
        iso: Int,
        isNightMode: Boolean,
        zoomRatio: Float = 1.0f
    ): Long {
        check(libraryLoaded) {
            "Biblioteca nativa C++20 não carregada: ${loadErrorMessage ?: "unknown"}"
        }
        val handle = nativeBeginBurst(
            refRawBytes = refRawBytes,
            width = width,
            height = height,
            rowStrideBytes = rowStrideBytes,
            cfaArrangement = cfaArrangement,
            blackLevel4 = blackLevel4,
            whiteLevel = whiteLevel,
            iso = iso,
            isNightMode = isNightMode,
            zoomRatio = zoomRatio
        )
        if (handle == 0L) {
            throw IllegalStateException(
                "nativeBeginBurst falhou para RAW ${width}x${height} stride=$rowStrideBytes cfa=$cfaArrangement zoom=$zoomRatio"
            )
        }
        return handle
    }

    fun accumulateFrame(
        handlePtr: Long,
        rawBytes: ByteArray,
        rowStrideBytes: Int
    ): Float {
        check(libraryLoaded && handlePtr != 0L) {
            "Handle nativo de rajada inválido ao acumular frame"
        }
        return nativeAccumulateFrame(handlePtr, rawBytes, rowStrideBytes)
    }

    fun developSingleRawDebugToBitmap(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int,
        blackLevel4: FloatArray,
        whiteLevel: Float,
        neutralColorPoint3: FloatArray?,
        colorCorrectionGains4: FloatArray?,
        illuminant1: Int = 0,
        illuminant2: Int = 0,
        forwardMatrix1_9: FloatArray?,
        forwardMatrix2_9: FloatArray? = null,
        colorTransform1_9: FloatArray?,
        colorTransform2_9: FloatArray? = null,
        calibrationTransform1_9: FloatArray? = null,
        calibrationTransform2_9: FloatArray? = null,
        lscMap: FloatArray? = null,
        lscCols: Int = 0,
        lscRows: Int = 0,
        postRawSensitivityBoost: Int,
        appliedAutoEvBiasStops: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean = false,
        isFrontCamera: Boolean = false,
        zoomRatio: Float = 1.0f,
        colorProfile: Int = 0,
        outBitmap: Bitmap
    ): Boolean {
        if (!libraryLoaded) return false
        return nativeDevelopSingleRawDebugToBitmap(
            rawBytes = rawBytes,
            width = width,
            height = height,
            rowStrideBytes = rowStrideBytes,
            cfaArrangement = cfaArrangement,
            blackLevel4 = blackLevel4,
            whiteLevel = whiteLevel,
            neutralColorPoint3 = neutralColorPoint3,
            colorCorrectionGains4 = colorCorrectionGains4,
            illuminant1 = illuminant1,
            illuminant2 = illuminant2,
            forwardMatrix1_9 = forwardMatrix1_9,
            forwardMatrix2_9 = forwardMatrix2_9,
            colorTransform1_9 = colorTransform1_9,
            colorTransform2_9 = colorTransform2_9,
            calibrationTransform1_9 = calibrationTransform1_9,
            calibrationTransform2_9 = calibrationTransform2_9,
            lscMap = lscMap,
            lscCols = lscCols,
            lscRows = lscRows,
            postRawSensitivityBoost = postRawSensitivityBoost,
            appliedAutoEvBiasStops = appliedAutoEvBiasStops,
            rotationDegrees = rotationDegrees,
            mirrorHorizontal = mirrorHorizontal,
            isFrontCamera = isFrontCamera,
            zoomRatio = zoomRatio,
            colorProfile = colorProfile,
            outBitmap = outBitmap
        )
    }

    fun finalizeBurstToBitmap(
        handlePtr: Long,
        neutralColorPoint3: FloatArray?,
        colorCorrectionGains4: FloatArray?,
        illuminant1: Int = 0,
        illuminant2: Int = 0,
        forwardMatrix1_9: FloatArray?,
        forwardMatrix2_9: FloatArray? = null,
        colorTransform1_9: FloatArray?,
        colorTransform2_9: FloatArray? = null,
        calibrationTransform1_9: FloatArray? = null,
        calibrationTransform2_9: FloatArray? = null,
        lscMap: FloatArray? = null,
        lscCols: Int = 0,
        lscRows: Int = 0,
        postRawSensitivityBoost: Int,
        appliedAutoEvBiasStops: Float,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean = false,
        isFrontCamera: Boolean = false,
        colorProfile: Int = 0,
        outBitmap: Bitmap,
        debugPreDenoiseBitmap: Bitmap? = null
    ): NativeBurstFinalizeResult {
        check(libraryLoaded && handlePtr != 0L) {
            "Handle nativo inválido ao finalizar rajada"
        }
        val outMetrics = FloatArray(36)
        val ok = nativeFinalizeBurstToBitmap(
            handlePtr = handlePtr,
            neutralColorPoint3 = neutralColorPoint3,
            colorCorrectionGains4 = colorCorrectionGains4,
            illuminant1 = illuminant1,
            illuminant2 = illuminant2,
            forwardMatrix1_9 = forwardMatrix1_9,
            forwardMatrix2_9 = forwardMatrix2_9,
            colorTransform1_9 = colorTransform1_9,
            colorTransform2_9 = colorTransform2_9,
            calibrationTransform1_9 = calibrationTransform1_9,
            calibrationTransform2_9 = calibrationTransform2_9,
            lscMap = lscMap,
            lscCols = lscCols,
            lscRows = lscRows,
            postRawSensitivityBoost = postRawSensitivityBoost,
            appliedAutoEvBiasStops = appliedAutoEvBiasStops,
            rotationDegrees = rotationDegrees,
            mirrorHorizontal = mirrorHorizontal,
            isFrontCamera = isFrontCamera,
            colorProfile = colorProfile,
            outBitmap = outBitmap,
            debugPreDenoiseBitmap = debugPreDenoiseBitmap,
            outMetrics36 = outMetrics
        )
        if (!ok) {
            throw IllegalStateException(
                "nativeFinalizeBurstToBitmap falhou (outBitmap=${outBitmap.width}x${outBitmap.height} rot=$rotationDegrees)"
            )
        }
        return NativeBurstFinalizeResult(
            framesCaptured = outMetrics[0].toInt().coerceAtLeast(1),
            framesMergedEffective = outMetrics[1].coerceAtLeast(1f),
            chromaDenoiseStrength = outMetrics[2],
            lumaDenoiseStrength = outMetrics[3],
            medianShiftPx = outMetrics[4],
            lumaSigmaRange = outMetrics[5],
            chromaSigmaRange = outMetrics[6],
            tMergeMs = outMetrics[7],
            tDemosaicMs = outMetrics[8],
            tColorAgxMs = outMetrics[9],
            tDenoiseMs = outMetrics[10],
            tUpscaleAndQuantMs = outMetrics[11],
            estimatedCctKelvin = outMetrics[12],
            interpWeight1 = outMetrics[13],
            appliedLscMap = outMetrics[14] > 0.5f,
            cppOptimized = outMetrics[15] > 0.5f,
            tClarityMs = outMetrics[16],
            appliedContrast = outMetrics[17],
            appliedClarity = outMetrics[18],
            appliedVibrance = outMetrics[19],
            appliedColorProfileId = outMetrics[20].toInt(),
            finalYP05 = outMetrics[21].toInt(),
            finalYP50 = outMetrics[22].toInt(),
            finalYP95 = outMetrics[23].toInt(),
            finalYStdDev = outMetrics[24],
            workerCount = outMetrics[25].toInt().coerceAtLeast(1),
            workerNice = outMetrics[26].toInt(),
            pausedForBurstMs = outMetrics[27].coerceAtLeast(0f),
            workerStrips = listOf(
                outMetrics[28].toInt(),
                outMetrics[29].toInt(),
                outMetrics[30].toInt(),
                outMetrics[31].toInt()
            ),
            sharpnessSingleRef = outMetrics[32],
            sharpnessAfterMerge = outMetrics[33],
            sharpnessFinal = outMetrics[34],
            frontCcmDampFactor = outMetrics[35]
        )
    }

    fun abortBurst(handlePtr: Long) {
        if (libraryLoaded && handlePtr != 0L) {
            runCatching { nativeAbortBurst(handlePtr) }
                .onFailure { runCatching { Log.e(TAG, "Erro ao abortar handle nativo: ${it.message}", it) } }
        }
    }

    fun getRuntimeInfo(): NativeRuntimeInfo {
        if (!libraryLoaded) {
            return NativeRuntimeInfo(
                loaded = false,
                engine = "JVM Fallback (sem JNI)",
                phase = 3,
                abi = System.getProperty("os.arch") ?: "jvm",
                cppStandard = 0L,
                armNeonEnabled = false,
                cppOptimized = false,
                cpuCores = Runtime.getRuntime().availableProcessors(),
                recommendedWorkers = Runtime.getRuntime().availableProcessors().coerceAtMost(4),
                nativeRamBudgetMb = 360,
                ncnnReady = false,
                loadError = loadErrorMessage
            )
        }

        return runCatching {
            val json = JSONObject(nativeGetRuntimeInfoJson())
            NativeRuntimeInfo(
                loaded = true,
                engine = json.optString("engine", "FireRAW C++20 NDK (MFSR + NEON-Malvar5x5 + DualIllum + LSC)"),
                phase = json.optInt("phase", 3),
                abi = json.optString("abi", "unknown"),
                cppStandard = json.optLong("cppStandard", 202002L),
                armNeonEnabled = json.optBoolean("armNeonEnabled", false),
                cppOptimized = json.optBoolean("cppOptimized", true),
                cpuCores = json.optInt("cpuCores", 4),
                recommendedWorkers = json.optInt("recommendedWorkers", 4),
                nativeRamBudgetMb = json.optInt("nativeRamBudgetMb", 360),
                ncnnReady = json.optBoolean("ncnnReady", false)
            )
        }.getOrElse {
            NativeRuntimeInfo(
                loaded = false,
                engine = "JNI parse error",
                phase = 3,
                abi = "unknown",
                cppStandard = 0L,
                armNeonEnabled = false,
                cppOptimized = false,
                cpuCores = Runtime.getRuntime().availableProcessors(),
                recommendedWorkers = 4,
                nativeRamBudgetMb = 360,
                ncnnReady = false,
                loadError = it.message
            )
        }
    }

    fun computeRawSharpness(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        cfaArrangement: Int = 0
    ): Double {
        if (libraryLoaded) {
            return runCatching {
                nativeComputeRawSharpness(rawBytes, width, height, rowStrideBytes, cfaArrangement)
            }.getOrDefault(0.0)
        }
        return computeRawSharpnessJvmFallback(rawBytes, width, height, rowStrideBytes)
    }

    fun computeLumaSharpness(
        yBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int
    ): Double {
        if (libraryLoaded) {
            return runCatching {
                nativeComputeLumaSharpness(yBytes, width, height, rowStrideBytes)
            }.getOrDefault(0.0)
        }
        return computeLumaSharpnessJvmFallback(yBytes, width, height, rowStrideBytes)
    }

    private fun computeRawSharpnessJvmFallback(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int
    ): Double {
        if (width < 16 || height < 16 || rawBytes.size < height * rowStrideBytes) return 0.0
        val xStart = ((width * 25) / 100) and 1.inv()
        val xEnd = ((width * 75) / 100) and 1.inv()
        val yStart = ((height * 25) / 100) and 1.inv()
        val yEnd = ((height * 75) / 100) and 1.inv()

        fun sampleU16(x: Int, y: Int): Int {
            val offset = y * rowStrideBytes + x * 2
            val lo = rawBytes[offset].toInt() and 0xFF
            val hi = rawBytes[offset + 1].toInt() and 0xFF
            return lo or (hi shl 8)
        }

        var sumSq = 0.0
        var count = 0L
        var y = maxOf(2, yStart)
        while (y < minOf(height - 2, yEnd)) {
            var x = maxOf(2, xStart)
            while (x < minOf(width - 2, xEnd)) {
                val lap = 4.0 * sampleU16(x, y) -
                    sampleU16(x - 2, y) - sampleU16(x + 2, y) -
                    sampleU16(x, y - 2) - sampleU16(x, y + 2)
                sumSq += lap * lap
                count++
                x += 4
            }
            y += 4
        }
        return if (count > 0) sumSq / count else 0.0
    }

    private fun computeLumaSharpnessJvmFallback(
        yBytes: ByteArray,
        width: Int,
        height: Int,
        rowStrideBytes: Int
    ): Double {
        if (width < 16 || height < 16 || yBytes.size < height * rowStrideBytes) return 0.0
        val xStart = (width * 25) / 100
        val xEnd = (width * 75) / 100
        val yStart = (height * 25) / 100
        val yEnd = (height * 75) / 100

        var sumSq = 0.0
        var count = 0L
        var y = maxOf(1, yStart)
        while (y < minOf(height - 1, yEnd)) {
            val rowPrev = (y - 1) * rowStrideBytes
            val rowCurr = y * rowStrideBytes
            val rowNext = (y + 1) * rowStrideBytes
            var x = maxOf(1, xStart)
            while (x < minOf(width - 1, xEnd)) {
                val c = yBytes[rowCurr + x].toInt() and 0xFF
                val l = yBytes[rowCurr + x - 1].toInt() and 0xFF
                val r = yBytes[rowCurr + x + 1].toInt() and 0xFF
                val u = yBytes[rowPrev + x].toInt() and 0xFF
                val d = yBytes[rowNext + x].toInt() and 0xFF
                val lap = 4.0 * c - l - r - u - d
                sumSq += lap * lap
                count++
                x += 2
            }
            y += 2
        }
        return if (count > 0) sumSq / count else 0.0
    }
}
