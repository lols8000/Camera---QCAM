package com.computationalcam.camera

import android.content.Context
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager

/**
 * Tracks physical device orientation quantized to 0, 90, 180, 270 degrees clockwise
 * and computes exact Camera2 JPEG output rotation for both rear and front sensors.
 */
object OrientationHelper {

    fun quantizeDegrees(orientationDegrees: Int): Int {
        if (orientationDegrees == OrientationEventListener.ORIENTATION_UNKNOWN) return 0
        return (((orientationDegrees + 45) / 90) * 90) % 360
    }

    /**
     * Converts Display.rotation (Surface.ROTATION_*) into clockwise physical device degrees
     * matching OrientationEventListener convention.
     */
    fun displayRotationToDeviceDegrees(displayRotation: Int): Int = when (displayRotation) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 270
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 90
        else -> 0
    }

    /**
     * Computes exact clockwise pixel rotation needed so the saved JPEG is upright:
     *  - Back camera:  (sensorOrientation + deviceDegrees) % 360
     *  - Front camera: (sensorOrientation - deviceDegrees + 360) % 360
     */
    fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceDegrees: Int,
        facing: LensFacing
    ): Int {
        val normSensor = ((sensorOrientation % 360) + 360) % 360
        val normDevice = quantizeDegrees(deviceDegrees)
        return if (facing == LensFacing.FRONT) {
            (normSensor - normDevice + 360) % 360
        } else {
            (normSensor + normDevice) % 360
        }
    }
}

class DeviceOrientationTracker(private val context: Context) {

    @Volatile
    var currentDeviceDegrees: Int = 0
        private set

    private var listener: OrientationEventListener? = null

    fun start() {
        currentDeviceDegrees = readFallbackDisplayDegrees()
        if (listener == null) {
            listener = object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation != ORIENTATION_UNKNOWN) {
                        currentDeviceDegrees = OrientationHelper.quantizeDegrees(orientation)
                    }
                }
            }
        }
        runCatching {
            if (listener?.canDetectOrientation() == true) {
                listener?.enable()
            }
        }
    }

    fun stop() {
        runCatching { listener?.disable() }
    }

    @Suppress("DEPRECATION")
    private fun readFallbackDisplayDegrees(): Int {
        return runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val rot = wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            OrientationHelper.displayRotationToDeviceDegrees(rot)
        }.getOrDefault(0)
    }
}
