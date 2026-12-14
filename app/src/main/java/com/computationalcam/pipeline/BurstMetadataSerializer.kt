package com.computationalcam.pipeline

import android.os.Build
import com.computationalcam.camera.BurstFrameJsonSummary
import com.computationalcam.camera.BurstPlan
import com.computationalcam.camera.CameraLensInfo
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.ColorProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON metadata serializer for burst captures, AF telemetry, fusion/denoising stats,
 * per-stage timing breakdown, and hardware calibration debug dumps.
 */
object BurstMetadataSerializer {

    fun toJson(
        sessionId: String,
        createdAtMs: Long,
        lensInfo: CameraLensInfo,
        mode: CaptureMode,
        zoomRatio: Float,
        burstPlan: BurstPlan,
        saveRawDng: Boolean,
        debugMode: Boolean,
        hiRes2x: Boolean,
        jpegOrientation: Int,
        selectedReferenceFrameIndex: Int,
        frames: List<BurstFrameJsonSummary>,
        savedFiles: List<String>,
        nativeInfo: NativeRuntimeInfo,
        colorProfile: ColorProfile = ColorProfile.NATURAL,
        afStateName: String = "UNKNOWN",
        lensFocusDistance: Float = 0f,
        lensStateName: String = "UNKNOWN",
        framesKeptAfterSharpnessFilter: Int = frames.size.coerceAtLeast(1),
        framesMergedEffective: Float = 1.0f,
        medianShiftPx: Float = 0.0f,
        lumaSigmaRange: Float = 0.0f,
        chromaSigmaRange: Float = 0.0f,
        chromaDenoiseStrength: Float = 0.0f,
        lumaDenoiseStrength: Float = 0.0f,
        tBurstCopyMs: Long = 0L,
        tMergeMs: Long = 0L,
        tDemosaicMs: Long = 0L,
        tColorAgxMs: Long = 0L,
        tDenoiseMs: Long = 0L,
        tJpegMs: Long = 0L,
        totalMs: Long = 0L
    ): String {
        val root = JSONObject()
        root.put("schemaVersion", 5)
        root.put("pipelinePhase", nativeInfo.phase)
        root.put("sessionId", sessionId)
        root.put("createdAtMs", createdAtMs)
        root.put("jpegOrientation", jpegOrientation)

        root.put(
            "device",
            JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER ?: "unknown")
                put("model", Build.MODEL ?: "unknown")
                put("codename", Build.DEVICE ?: "unknown")
                put("sdkInt", Build.VERSION.SDK_INT)
            }
        )

        root.put(
            "autofocus",
            JSONObject().apply {
                put("afState", afStateName)
                put("lensFocusDistance", lensFocusDistance.toDouble())
                put("lensState", lensStateName)
            }
        )

        root.put(
            "timingsMs",
            JSONObject().apply {
                put("tBurstCopyMs", tBurstCopyMs)
                put("tMergeMs", tMergeMs)
                put("tDemosaicMs", tDemosaicMs)
                put("tColorAgxMs", tColorAgxMs)
                put("tDenoiseMs", tDenoiseMs)
                put("tJpegMs", tJpegMs)
                put("totalMs", totalMs)
            }
        )

        root.put(
            "nativeEngine",
            JSONObject().apply {
                put("loaded", nativeInfo.loaded)
                put("engine", nativeInfo.engine)
                put("abi", nativeInfo.abi)
                put("armNeonEnabled", nativeInfo.armNeonEnabled)
                put("cppStandard", nativeInfo.cppStandard)
                put("recommendedWorkers", nativeInfo.recommendedWorkers)
                put("nativeRamBudgetMb", nativeInfo.nativeRamBudgetMb)
            }
        )

        root.put(
            "fusionStats",
            JSONObject().apply {
                put("framesCaptured", frames.size)
                put("framesKeptAfterSharpnessFilter", framesKeptAfterSharpnessFilter)
                put("framesMergedEffective", framesMergedEffective.toDouble())
                put("medianShiftPx", medianShiftPx.toDouble())
                put("lumaSigmaRange", lumaSigmaRange.toDouble())
                put("chromaSigmaRange", chromaSigmaRange.toDouble())
                put("chromaDenoiseStrength", chromaDenoiseStrength.toDouble())
                put("lumaDenoiseStrength", lumaDenoiseStrength.toDouble())
            }
        )

        root.put(
            "camera",
            JSONObject().apply {
                put("cameraId", lensInfo.cameraId)
                put("label", lensInfo.displayLabel)
                put("facing", lensInfo.facing.name)
                put("sensorOrientation", lensInfo.sensorOrientation)
                put("hardwareLevel", lensInfo.hardwareLevelName)
                put("supportsRaw", lensInfo.supportsRaw)
                put("supportsOis", lensInfo.supportsOis)
                put("cfaArrangement", lensInfo.cfaArrangement)
                put("cfaLayout", lensInfo.cfaLayoutName)
                put("whiteLevel", lensInfo.whiteLevel ?: -1)
                put("blackLevelPattern", JSONArray(lensInfo.blackLevelPattern))
                put("hasColorTransform1", lensInfo.hasColorTransform1)
                put("hasForwardMatrix1", lensInfo.hasForwardMatrix1)
                put("forwardMatrix1", JSONArray(lensInfo.forwardMatrix1.map { it.toDouble() }))
                put("forwardMatrix2", JSONArray(lensInfo.forwardMatrix2.map { it.toDouble() }))
                put("colorTransform1", JSONArray(lensInfo.colorTransform1.map { it.toDouble() }))
            }
        )

        root.put(
            "captureSettings",
            JSONObject().apply {
                put("mode", mode.name)
                put("colorProfile", colorProfile.name)
                put("zoomRatio", zoomRatio.toDouble())
                put("saveRawDng", saveRawDng)
                put("debugMode", debugMode)
                put("hiRes2x", hiRes2x)
                put("plannedFrames", burstPlan.frameCount)
                put("targetEvBiasStops", burstPlan.targetEvBiasStops.toDouble())
                put("useManualExposure", burstPlan.useManualExposure)
                put("targetIso", burstPlan.targetIso)
                put("targetExposureNs", burstPlan.targetExposureNs)
                put("maxHandheldExposureNs", burstPlan.maxHandheldExposureNs)
                put("planReason", burstPlan.reason)
            }
        )

        root.put("selectedReferenceFrameIndex", selectedReferenceFrameIndex)
        root.put("capturedFrameCount", frames.size)
        root.put("savedFiles", JSONArray(savedFiles))

        val framesArray = JSONArray()
        frames.forEach { f ->
            framesArray.put(
                JSONObject().apply {
                    put("index", f.index)
                    put("format", f.format)
                    put("width", f.width)
                    put("height", f.height)
                    put("rowStrideBytes", f.rowStrideBytes)
                    put("timestampNs", f.timestampNs)
                    put("iso", f.iso)
                    put("exposureTimeNs", f.exposureTimeNs)
                    put("focusDistance", f.focusDistance.toDouble())
                    put("sharpnessScore", f.sharpnessScore)
                    put("postRawSensitivityBoost", f.postRawSensitivityBoost)
                    put("blackLevel", JSONArray(f.dynamicBlackLevel.map { it.toDouble() }))
                    put("neutralColorPoint", JSONArray(f.neutralColorPoint.map { it.toDouble() }))
                    put("awbGains", JSONArray(f.awbGains.map { it.toDouble() }))
                }
            )
        }
        root.put("frames", framesArray)

        return root.toString(2)
    }
}
