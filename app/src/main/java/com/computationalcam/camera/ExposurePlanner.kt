package com.computationalcam.camera

import android.util.Range
import android.util.Rational
import kotlin.math.roundToInt

/**
 * Exposure and adaptive burst planner tuned specifically for Xiaomi Redmi 12 4G (23053RN02A / "fire"):
 * - Primary sensor Samsung S5KJN1 (~12.5 MP Quad Bayer RAW_SENSOR), no OIS.
 * - Adaptive frame count to maximize processing speed on MediaTek Helio G88:
 *     * Natural 1x bright (ISO <= 300): 4 frames
 *     * Natural 1x medium (ISO 301..1000): 6 frames
 *     * Natural 1x low-light (ISO > 1000): 8 frames
 *     * Night Mode: 8-10 frames
 *     * Zoom SR: 6 frames (fast because RAW is cropped 4x-16x before fusion)
 *     * Pro Manual: user-requested frame count
 * - Analog ISO ceiling ~3200; hardware max shutter ~1/2 s.
 * - Highlight-preserving underexposure (-0.3 to -0.7 EV) for HDR+ style bursts.
 */
object ExposurePlanner {

    const val MIN_BURST_FRAMES = 2
    const val MAX_BURST_FRAMES = 12
    const val LOW_RAM_RAW_FRAME_CAP = 6
    const val LOW_RAM_NIGHT_RAW_FRAME_CAP = 8            // Safe with streaming C++ accumulator

    const val S5KJN1_ANALOG_ISO_CEILING = 3200
    const val S5KJN1_MAX_SHUTTER_NS = 500_000_000L       // 1/2 s hardware ceiling

    const val HANDHELD_NATURAL_MAX_NS = 33_333_333L      // 1/30 s (33 ms) without OIS
    const val HANDHELD_ZOOM_SR_MAX_NS = 22_222_222L      // 1/45 s tighter anti-shake for zoom
    const val HANDHELD_NIGHT_MAX_NS = 50_000_000L        // 1/20 s (50 ms) max handheld in Night Mode (no OIS)

    fun planBurst(
        mode: CaptureMode,
        requestedFrameCount: Int,
        userEvStops: Float,
        currentIso: Int,
        currentExposureNs: Long,
        format: BurstFormat,
        isoRange: Range<Int>?,
        exposureRangeNs: Range<Long>?,
        evRange: Range<Int>?,
        evStep: Rational?,
        isLowRamDevice: Boolean,
        manualIso: Int = 400,
        manualExposureNs: Long = 16_666_666L
    ): BurstPlan {
        // 1. Sharpness-first adaptive burst frame count for MediaTek Helio G88:
        //    Bright light (ISO <= 200): 2f (with ISO <= 120 single-sharpest bypass in pipeline)
        //    Medium (ISO 201-800): 4f | Low-light / Night (ISO > 800): 6-8f
        val baseCount = when (mode) {
            CaptureMode.NATURAL_1X -> when {
                currentIso <= 200 -> 2
                currentIso <= 800 -> 4
                else -> 6
            }
            CaptureMode.NIGHT -> if (isLowRamDevice) 6 else 8
            CaptureMode.ZOOM_SR -> when {
                currentIso <= 200 -> 2
                currentIso <= 800 -> 4
                else -> 6
            }
            CaptureMode.PRO_MANUAL -> requestedFrameCount
        }.coerceIn(MIN_BURST_FRAMES, MAX_BURST_FRAMES)

        val ramSafeCount = if (isLowRamDevice && format == BurstFormat.RAW_SENSOR) {
            val cap = if (mode == CaptureMode.NIGHT) LOW_RAM_NIGHT_RAW_FRAME_CAP else LOW_RAM_RAW_FRAME_CAP
            baseCount.coerceAtMost(cap)
        } else {
            baseCount
        }

        // 2. Highlight-protection underexposure (-0.3 to -0.7 EV for RAW_SENSOR;
        //    keep non-RAW YUV/JPEG fallback neutral in low light to avoid dark JPEGs)
        val autoUnderExposureStops = when {
            mode == CaptureMode.PRO_MANUAL -> 0.0f
            format != BurstFormat.RAW_SENSOR -> {
                if (currentIso <= 200 && currentExposureNs <= 5_000_000L) -0.2f else 0.0f
            }
            mode == CaptureMode.NIGHT -> -0.3f
            mode == CaptureMode.ZOOM_SR -> -0.4f
            else -> {
                when {
                    currentIso <= 150 && currentExposureNs <= 4_000_000L -> -0.7f
                    currentIso <= 400 -> -0.5f
                    else -> -0.3f
                }
            }
        }
        val combinedEvStops = (autoUnderExposureStops + userEvStops).coerceIn(-2.0f, 2.0f)

        val stepFloat = evStep?.toFloat()?.takeIf { it > 0f } ?: (1f / 3f)
        val rawAeSteps = (combinedEvStops / stepFloat).roundToInt()
        val clampedAeSteps = if (evRange != null) {
            rawAeSteps.coerceIn(evRange.lower, evRange.upper)
        } else {
            rawAeSteps
        }

        // 3. Anti-shake exposure ceiling & analog ISO cap (no OIS on Redmi 12 4G)
        val minIso = isoRange?.lower ?: 50
        val hwMaxIso = isoRange?.upper ?: 6400
        val minExpNs = exposureRangeNs?.lower ?: 100_000L
        val hwMaxExpNs = (exposureRangeNs?.upper ?: S5KJN1_MAX_SHUTTER_NS)
            .coerceAtMost(S5KJN1_MAX_SHUTTER_NS)

        val handheldMaxNs = when (mode) {
            CaptureMode.NATURAL_1X -> HANDHELD_NATURAL_MAX_NS
            CaptureMode.ZOOM_SR -> HANDHELD_ZOOM_SR_MAX_NS
            CaptureMode.NIGHT -> HANDHELD_NIGHT_MAX_NS
            CaptureMode.PRO_MANUAL -> hwMaxExpNs
        }.coerceIn(minExpNs, hwMaxExpNs)

        val analogCeiling = S5KJN1_ANALOG_ISO_CEILING.coerceIn(minIso, hwMaxIso)

        if (mode == CaptureMode.PRO_MANUAL) {
            val targetIso = manualIso.coerceIn(minIso, hwMaxIso)
            val targetExp = manualExposureNs.coerceIn(minExpNs, hwMaxExpNs)
            return BurstPlan(
                frameCount = ramSafeCount,
                targetEvBiasStops = combinedEvStops,
                aeCompensationSteps = clampedAeSteps,
                useManualExposure = true,
                targetIso = targetIso,
                targetExposureNs = targetExp,
                maxHandheldExposureNs = handheldMaxNs,
                reason = "Pro Manual: ISO $targetIso, ${formatShutter(targetExp)}"
            )
        }

        val safeBaseIso = currentIso.coerceIn(minIso, hwMaxIso)
        val safeBaseExp = currentExposureNs.coerceIn(minExpNs, hwMaxExpNs)
        val evMultiplier = Math.pow(2.0, combinedEvStops.toDouble())

        var desiredExpNs = (safeBaseExp * evMultiplier).toLong().coerceIn(minExpNs, hwMaxExpNs)
        var desiredIso = safeBaseIso
        var enforceManualAntiShake = false

        if (desiredExpNs > handheldMaxNs) {
            val speedUpRatio = desiredExpNs.toDouble() / handheldMaxNs.toDouble()
            val boostedIso = (desiredIso * speedUpRatio).roundToInt()
            desiredExpNs = handheldMaxNs
            desiredIso = if (mode == CaptureMode.NIGHT) {
                boostedIso.coerceIn(minIso, hwMaxIso.coerceAtMost(4800))
            } else {
                boostedIso.coerceIn(minIso, analogCeiling)
            }
            enforceManualAntiShake = true
        } else if (desiredIso > analogCeiling) {
            val isoRatio = desiredIso.toDouble() / analogCeiling.toDouble()
            val compensatedExp = (desiredExpNs * isoRatio).toLong()
            if (compensatedExp <= handheldMaxNs) {
                desiredIso = analogCeiling
                desiredExpNs = compensatedExp
                enforceManualAntiShake = true
            } else if (mode == CaptureMode.NIGHT && desiredExpNs < handheldMaxNs) {
                val slowDownRatio = handheldMaxNs.toDouble() / desiredExpNs.toDouble()
                desiredExpNs = handheldMaxNs
                desiredIso = (desiredIso / slowDownRatio).roundToInt()
                    .coerceIn(analogCeiling, hwMaxIso.coerceAtMost(4800))
                enforceManualAntiShake = true
            }
        }

        val note = buildString {
            append(mode.label)
            append(" | ${ramSafeCount}f")
            append(" | EV ${String.format("%.1f", combinedEvStops)}")
            if (enforceManualAntiShake) {
                append(" | Anti-tremido <= ${formatShutter(handheldMaxNs)}, ISO $desiredIso")
            }
            if (isLowRamDevice && format == BurstFormat.RAW_SENSOR && baseCount > ramSafeCount) {
                append(" | Guard 4GB RAM")
            }
        }

        return BurstPlan(
            frameCount = ramSafeCount,
            targetEvBiasStops = combinedEvStops,
            aeCompensationSteps = clampedAeSteps,
            useManualExposure = enforceManualAntiShake,
            targetIso = desiredIso,
            targetExposureNs = desiredExpNs,
            maxHandheldExposureNs = handheldMaxNs,
            reason = note
        )
    }

    fun formatShutter(exposureNs: Long): String {
        if (exposureNs <= 0L) return "--"
        val seconds = exposureNs / 1_000_000_000.0
        return if (seconds >= 0.5) {
            String.format("%.2fs", seconds)
        } else {
            val denom = (1_000_000_000.0 / exposureNs).roundToInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }
}
