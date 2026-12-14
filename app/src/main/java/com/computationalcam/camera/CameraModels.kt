package com.computationalcam.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import android.util.Rational
import android.util.Size

enum class CaptureMode(val label: String, val shortLabel: String) {
    NATURAL_1X("Natural 1x", "NAT"),
    NIGHT("Noite", "NOITE"),
    ZOOM_SR("Zoom SR", "Z-SR"),
    PRO_MANUAL("Pro Manual", "PRO")
}

enum class ColorProfile(val code: Int, val label: String, val shortLabel: String) {
    NATURAL(0, "Natural", "NAT"),
    VIVID(1, "Vívido", "VIV"),
    NEUTRAL(2, "Neutro", "NEU"),
    MONOCHROME(3, "P&B", "P&B");

    fun next(): ColorProfile = when (this) {
        NATURAL -> VIVID
        VIVID -> NEUTRAL
        NEUTRAL -> MONOCHROME
        MONOCHROME -> NATURAL
    }

    companion object {
        fun fromCode(code: Int): ColorProfile = entries.firstOrNull { it.code == code } ?: NATURAL
    }
}

enum class BurstFormat(val label: String) {
    RAW_SENSOR("RAW 10/12-bit"),
    YUV_420_888("YUV Fallback"),
    JPEG("JPEG Fallback")
}

enum class LensFacing(val label: String) {
    BACK("Traseira"),
    FRONT("Frontal"),
    EXTERNAL("Externa"),
    UNKNOWN("Desconhecida")
}

data class CameraLensInfo(
    val cameraId: String,
    val facing: LensFacing,
    val displayLabel: String,
    val hardwareLevelCode: Int,
    val hardwareLevelName: String,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    val supportsOis: Boolean,
    val sensorOrientation: Int,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val physicalWidthMm: Float,
    val physicalHeightMm: Float,
    val focalLengthsMm: List<Float>,
    val apertures: List<Float>,
    val rawSizes: List<Size>,
    val yuvSizes: List<Size>,
    val jpegSizes: List<Size>,
    val isoRange: Range<Int>?,
    val exposureRangeNs: Range<Long>?,
    val evRange: Range<Int>?,
    val evStep: Rational?,
    val blackLevelPattern: List<Int>,
    val whiteLevel: Int?,
    val cfaArrangement: Int = 0,
    val cfaLayoutName: String,
    val hasColorTransform1: Boolean,
    val hasForwardMatrix1: Boolean,
    val illuminant1: Int = 0,
    val illuminant2: Int = 0,
    val forwardMatrix1: List<Float> = emptyList(),
    val forwardMatrix2: List<Float> = emptyList(),
    val colorTransform1: List<Float> = emptyList(),
    val colorTransform2: List<Float> = emptyList(),
    val calibrationTransform1: List<Float> = emptyList(),
    val calibrationTransform2: List<Float> = emptyList(),
    val isAuxiliaryProbed: Boolean = false
) {
    val maxRawSize: Size?
        get() = rawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }

    val maxYuvSize: Size?
        get() = yuvSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }

    val maxJpegSize: Size?
        get() = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }

    val primaryFormat: BurstFormat
        get() = if (supportsRaw && maxRawSize != null) BurstFormat.RAW_SENSOR else BurstFormat.YUV_420_888
}

data class AuxiliaryProbeResult(
    val cameraId: String,
    val listedInStandardIds: Boolean,
    val characteristicsReadable: Boolean,
    val directOpenStatus: String,
    val lensInfo: CameraLensInfo?,
    val diagnosticNote: String
)

data class CaptureSettings(
    val mode: CaptureMode = CaptureMode.NATURAL_1X,
    val colorProfile: ColorProfile = ColorProfile.NATURAL,
    val zoomRatio: Float = 1.0f,
    val evCompensationStops: Float = 0.0f,
    val burstFrameCount: Int = 6,
    val saveRawDng: Boolean = false,
    val mirrorFrontCamera: Boolean = true,
    val debugMode: Boolean = false,
    val hiRes2x: Boolean = false,
    val showGrid: Boolean = true,
    val aeAfLocked: Boolean = false,
    val manualIso: Int = 400,
    val manualExposureNs: Long = 16_666_666L
)

data class LiveTelemetry(
    val activeFormat: BurstFormat = BurstFormat.RAW_SENSOR,
    val iso: Int = 100,
    val exposureTimeNs: Long = 16_666_666L,
    val focusDistanceDiopters: Float = 0f,
    val afStateLabel: String = "AF",
    val afStateCode: Int = CaptureResult.CONTROL_AF_STATE_INACTIVE,
    val aeStateLabel: String = "AE",
    val evBiasAppliedStops: Float = -0.4f,
    val isCapturingBurst: Boolean = false,
    val burstProgressFrames: Int = 0,
    val burstTotalFrames: Int = 0
)

data class HistogramData(
    val bins: List<Float> = List(64) { 0f },
    val highlightClipPercent: Float = 0f,
    val shadowClipPercent: Float = 0f
)

data class BurstPlan(
    val frameCount: Int,
    val targetEvBiasStops: Float,
    val aeCompensationSteps: Int,
    val useManualExposure: Boolean,
    val targetIso: Int,
    val targetExposureNs: Long,
    val maxHandheldExposureNs: Long,
    val reason: String
)

data class BurstFramePayload(
    val index: Int,
    val format: BurstFormat,
    val width: Int,
    val height: Int,
    val rowStrideBytes: Int,
    val timestampNs: Long,
    var primaryBuffer: ByteArray?,
    var uPlane: ByteArray? = null,
    var vPlane: ByteArray? = null,
    val uvPixelStride: Int = 1,
    val uvRowStride: Int = 0,
    var sharpnessScore: Double = -1.0,
    val iso: Int = 0,
    val exposureTimeNs: Long = 0L,
    val focusDistance: Float = 0f,
    val awbGains: List<Float> = emptyList(),
    val neutralColorPoint: List<Float> = emptyList(),
    val dynamicBlackLevel: List<Float> = emptyList(),
    val postRawSensitivityBoost: Int = 100,
    val lscMap: FloatArray? = null,
    val lscCols: Int = 0,
    val lscRows: Int = 0,
    var captureResult: TotalCaptureResult? = null,
    var spillPrimaryPath: String? = null,
    var spillUPath: String? = null,
    var spillVPath: String? = null
) {
    /** Releases large pixel byte buffers from RAM immediately after disk-spill or native accumulation. */
    fun releaseBuffers() {
        primaryBuffer = null
        uPlane = null
        vPlane = null
        captureResult = null
    }
}

data class BurstSessionPayload(
    val sessionId: String,
    val createdAtMs: Long,
    val cameraId: String,
    val lensInfo: CameraLensInfo,
    val characteristics: CameraCharacteristics?,
    val format: BurstFormat,
    val mode: CaptureMode,
    val colorProfile: ColorProfile = ColorProfile.NATURAL,
    val uiColorProfile: ColorProfile = colorProfile,
    var queuedColorProfile: ColorProfile = colorProfile,
    val zoomRatio: Float,
    val burstPlan: BurstPlan,
    val saveRawDng: Boolean,
    val mirrorFrontCamera: Boolean = true,
    val debugMode: Boolean,
    val hiRes2x: Boolean,
    val jpegOrientation: Int,
    val frames: List<BurstFramePayload>,
    val afStateName: String = "UNKNOWN",
    val lensFocusDistance: Float = 0f,
    val lensStateName: String = "UNKNOWN",
    val burstCopyDurationMs: Long = 0L,
    var enqueuedAtMonotonicMs: Long = 0L,
    var spillDirPath: String? = null
)

data class BurstFrameJsonSummary(
    val index: Int,
    val format: String,
    val width: Int,
    val height: Int,
    val rowStrideBytes: Int,
    val timestampNs: Long,
    val iso: Int,
    val exposureTimeNs: Long,
    val focusDistance: Float,
    val sharpnessScore: Double,
    val awbGains: List<Float>,
    val neutralColorPoint: List<Float> = emptyList(),
    val dynamicBlackLevel: List<Float> = emptyList(),
    val postRawSensitivityBoost: Int = 100
)
