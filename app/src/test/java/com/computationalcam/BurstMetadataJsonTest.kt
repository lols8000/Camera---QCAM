package com.computationalcam

import android.util.Size
import com.computationalcam.camera.BurstFrameJsonSummary
import com.computationalcam.camera.BurstPlan
import com.computationalcam.camera.CameraLensInfo
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.LensFacing
import com.computationalcam.pipeline.BurstMetadataSerializer
import com.computationalcam.pipeline.NativeRuntimeInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BurstMetadataJsonTest {

    @Test
    fun serializerProducesValidStructuredMetadataJson() {
        val lens = CameraLensInfo(
            cameraId = "0",
            facing = LensFacing.BACK,
            displayLabel = "Principal (0)",
            hardwareLevelCode = 1,
            hardwareLevelName = "FULL",
            supportsRaw = true,
            supportsManualSensor = true,
            supportsOis = false,
            sensorOrientation = 90,
            activeArrayWidth = 4080,
            activeArrayHeight = 3072,
            physicalWidthMm = 5.2f,
            physicalHeightMm = 3.9f,
            focalLengthsMm = listOf(4.74f),
            apertures = listOf(1.8f),
            rawSizes = listOf(Size(4080, 3072)),
            yuvSizes = listOf(Size(4080, 3072)),
            jpegSizes = listOf(Size(4080, 3072)),
            isoRange = null,
            exposureRangeNs = null,
            evRange = null,
            evStep = null,
            blackLevelPattern = listOf(64, 64, 64, 64),
            whiteLevel = 1023,
            cfaLayoutName = "RGGB",
            hasColorTransform1 = true,
            hasForwardMatrix1 = true
        )

        val plan = BurstPlan(
            frameCount = 8,
            targetEvBiasStops = -0.5f,
            aeCompensationSteps = -2,
            useManualExposure = false,
            targetIso = 200,
            targetExposureNs = 10_000_000L,
            maxHandheldExposureNs = 33_333_333L,
            reason = "Natural 1x | 8f | EV -0.5"
        )

        val frames = listOf(
            BurstFrameJsonSummary(
                index = 0,
                format = "RAW_SENSOR",
                width = 4080,
                height = 3072,
                rowStrideBytes = 8160,
                timestampNs = 1000L,
                iso = 200,
                exposureTimeNs = 10_000_000L,
                focusDistance = 1.5f,
                sharpnessScore = 1234.5,
                awbGains = listOf(1.9f, 1.0f, 1.0f, 1.6f)
            ),
            BurstFrameJsonSummary(
                index = 1,
                format = "RAW_SENSOR",
                width = 4080,
                height = 3072,
                rowStrideBytes = 8160,
                timestampNs = 2000L,
                iso = 200,
                exposureTimeNs = 10_000_000L,
                focusDistance = 1.5f,
                sharpnessScore = 2450.0,
                awbGains = listOf(1.9f, 1.0f, 1.0f, 1.6f)
            )
        )

        val nativeInfo = NativeRuntimeInfo(
            loaded = true,
            engine = "FireRAW C++20 NDK",
            phase = 1,
            abi = "arm64-v8a",
            cppStandard = 202002L,
            armNeonEnabled = true,
            cpuCores = 8,
            recommendedWorkers = 6,
            nativeRamBudgetMb = 360,
            ncnnReady = false
        )

        val jsonText = BurstMetadataSerializer.toJson(
            sessionId = "abc12345",
            createdAtMs = 1700000000000L,
            lensInfo = lens,
            mode = CaptureMode.NIGHT,
            zoomRatio = 1.0f,
            burstPlan = plan,
            saveRawDng = false,
            debugMode = false,
            hiRes2x = false,
            jpegOrientation = 90,
            selectedReferenceFrameIndex = 1,
            frames = frames,
            savedFiles = listOf("FireRAW_test.jpg"),
            nativeInfo = nativeInfo,
            framesMergedEffective = 8.75f,
            chromaDenoiseStrength = 0.85f,
            lumaDenoiseStrength = 0.62f
        )

        val parsed = JSONObject(jsonText)
        assertEquals("abc12345", parsed.getString("sessionId"))
        assertEquals(90, parsed.getInt("jpegOrientation"))
        assertEquals(1, parsed.getInt("selectedReferenceFrameIndex"))
        assertEquals(2, parsed.getJSONArray("frames").length())
        assertEquals("RGGB", parsed.getJSONObject("camera").getString("cfaLayout"))
        assertEquals(0, parsed.getJSONObject("camera").getInt("cfaArrangement"))
        assertEquals(false, parsed.getJSONObject("captureSettings").getBoolean("saveRawDng"))
        assertEquals(8.75, parsed.getJSONObject("fusionStats").getDouble("framesMergedEffective"), 0.01)
        assertEquals(0.85, parsed.getJSONObject("fusionStats").getDouble("chromaDenoiseStrength"), 0.01)
        assertTrue(parsed.getJSONObject("nativeEngine").getBoolean("armNeonEnabled"))
    }
}
