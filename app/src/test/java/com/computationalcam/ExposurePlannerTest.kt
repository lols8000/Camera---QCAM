package com.computationalcam

import android.util.Range
import android.util.Rational
import com.computationalcam.camera.BurstFormat
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.ExposurePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExposurePlannerTest {

    private val redmiIsoRange = Range(50, 6400)
    private val redmiExposureRange = Range(100_000L, 500_000_000L)
    private val redmiEvRange = Range(-12, 12)
    private val redmiEvStep = Rational(1, 3)

    @Test
    fun brightDaylightNaturalBurstUsesFast4FramesAndHighlightUnderexposure() {
        val plan = ExposurePlanner.planBurst(
            mode = CaptureMode.NATURAL_1X,
            requestedFrameCount = 10,
            userEvStops = 0f,
            currentIso = 100,
            currentExposureNs = 2_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = false
        )

        assertEquals("Bright daylight ISO <= 120 should use 2 frames on Helio G88", 2, plan.frameCount)
        assertTrue("Expected highlight underexposure between -0.7 and -0.3 EV", plan.targetEvBiasStops in -0.75f..-0.25f)
        assertFalse(plan.useManualExposure)
    }

    @Test
    fun adaptiveNaturalBurstScalesWithIsoAndRespectsLowRamCaps() {
        val indoorBrightPlan = ExposurePlanner.planBurst(
            mode = CaptureMode.NATURAL_1X,
            requestedFrameCount = 12,
            userEvStops = 0f,
            currentIso = 200,
            currentExposureNs = 10_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = true
        )
        assertEquals("ISO 121..250 should use 3 frames", 3, indoorBrightPlan.frameCount)

        val mediumPlan = ExposurePlanner.planBurst(
            mode = CaptureMode.NATURAL_1X,
            requestedFrameCount = 12,
            userEvStops = 0f,
            currentIso = 500,
            currentExposureNs = 16_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = true
        )
        assertEquals("Medium ISO (251..800) should use 4 frames", 4, mediumPlan.frameCount)

        val lowLightPlan = ExposurePlanner.planBurst(
            mode = CaptureMode.NATURAL_1X,
            requestedFrameCount = 12,
            userEvStops = 0f,
            currentIso = 1800,
            currentExposureNs = 25_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = true
        )
        assertEquals("High ISO (> 800) Natural should use 6 frames", 6, lowLightPlan.frameCount)

        val nightLowRamPlan = ExposurePlanner.planBurst(
            mode = CaptureMode.NIGHT,
            requestedFrameCount = 12,
            userEvStops = 0f,
            currentIso = 1600,
            currentExposureNs = 80_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = true
        )
        assertEquals("Low-RAM Night Mode should use 6 frames", 6, nightLowRamPlan.frameCount)
    }

    @Test
    fun nightModePrioritizesAnalogIsoCeilingWithin1Over20sHandheldCap() {
        // Preview chose ISO 4800 @ 1/30s (33ms): Night Mode should lower ISO to <= 3200 within 1/20s (50ms)
        val plan = ExposurePlanner.planBurst(
            mode = CaptureMode.NIGHT,
            requestedFrameCount = 12,
            userEvStops = 0f,
            currentIso = 4800,
            currentExposureNs = 33_333_333L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = false
        )

        assertTrue("Night Mode should engage manual override to pull ISO into analog range", plan.useManualExposure)
        assertEquals("Standard RAM Night Mode should use 8 frames", 8, plan.frameCount)
        assertTrue(
            "Night Mode ISO must be lowered to <= 3200 analog ceiling",
            plan.targetIso <= ExposurePlanner.S5KJN1_ANALOG_ISO_CEILING
        )
        assertTrue(
            "Night Mode handheld exposure must stay <= 1/20s (50ms) without OIS",
            plan.targetExposureNs <= ExposurePlanner.HANDHELD_NIGHT_MAX_NS
        )
        assertEquals(50_000_000L, ExposurePlanner.HANDHELD_NIGHT_MAX_NS)
    }

    @Test
    fun noOisAntiShakeCapsHandheldExposureAndRespectsAnalogIsoCeiling() {
        val plan = ExposurePlanner.planBurst(
            mode = CaptureMode.NATURAL_1X,
            requestedFrameCount = 8,
            userEvStops = 0f,
            currentIso = 800,
            currentExposureNs = 100_000_000L, // 1/10s too slow without OIS for Natural 1x
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = true
        )

        assertTrue("Anti-shake manual override should engage", plan.useManualExposure)
        assertTrue(
            "Exposure must be capped to <= 1/30s for handheld natural burst",
            plan.targetExposureNs <= ExposurePlanner.HANDHELD_NATURAL_MAX_NS
        )
        assertTrue(
            "ISO should stay within S5KJN1 analog ceiling (<= 3200)",
            plan.targetIso <= ExposurePlanner.S5KJN1_ANALOG_ISO_CEILING
        )
    }

    @Test
    fun proManualRespectsExplicitIsoShutterAndRequestedFrameCount() {
        val plan = ExposurePlanner.planBurst(
            mode = CaptureMode.PRO_MANUAL,
            requestedFrameCount = 4,
            userEvStops = 0f,
            currentIso = 100,
            currentExposureNs = 8_000_000L,
            format = BurstFormat.RAW_SENSOR,
            isoRange = redmiIsoRange,
            exposureRangeNs = redmiExposureRange,
            evRange = redmiEvRange,
            evStep = redmiEvStep,
            isLowRamDevice = false,
            manualIso = 1600,
            manualExposureNs = 66_666_666L
        )

        assertTrue(plan.useManualExposure)
        assertEquals(1600, plan.targetIso)
        assertEquals(66_666_666L, plan.targetExposureNs)
        assertEquals(4, plan.frameCount)
    }
}
