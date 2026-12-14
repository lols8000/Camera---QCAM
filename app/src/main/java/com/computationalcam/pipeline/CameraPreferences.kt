package com.computationalcam.pipeline

import android.content.Context
import android.content.SharedPreferences
import com.computationalcam.camera.ColorProfile
import com.computationalcam.camera.ExposurePlanner

/**
 * Persisted user preferences for FireRAW.
 * CRITICAL DEFAULTS:
 *  - saveRawDng is strictly FALSE by default.
 *  - colorProfile defaults to ColorProfile.NATURAL (calibrated AgX Punchy).
 */
class CameraPreferences(context: Context) {

    companion object {
        private const val PREFS_NAME = "fireraw_camera_prefs"
        const val KEY_SAVE_RAW_DNG = "saveRawDng"
        const val KEY_MIRROR_FRONT_CAMERA = "mirrorFrontCamera"
        const val KEY_DEBUG_MODE = "debugMode"
        const val KEY_BURST_FRAME_COUNT = "burstFrameCount"
        const val KEY_SHOW_GRID = "showGrid"
        const val KEY_COLOR_PROFILE = "colorProfile"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var saveRawDng: Boolean
        get() = prefs.getBoolean(KEY_SAVE_RAW_DNG, false)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_RAW_DNG, value).apply()

    var mirrorFrontCamera: Boolean
        get() = prefs.getBoolean(KEY_MIRROR_FRONT_CAMERA, true)
        set(value) = prefs.edit().putBoolean(KEY_MIRROR_FRONT_CAMERA, value).apply()

    var debugMode: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DEBUG_MODE, value).apply()

    var burstFrameCount: Int
        get() = prefs.getInt(KEY_BURST_FRAME_COUNT, 6)
            .coerceIn(ExposurePlanner.MIN_BURST_FRAMES, ExposurePlanner.MAX_BURST_FRAMES)
        set(value) = prefs.edit().putInt(
            KEY_BURST_FRAME_COUNT,
            value.coerceIn(ExposurePlanner.MIN_BURST_FRAMES, ExposurePlanner.MAX_BURST_FRAMES)
        ).apply()

    var showGrid: Boolean
        get() = prefs.getBoolean(KEY_SHOW_GRID, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_GRID, value).apply()

    var colorProfile: ColorProfile
        get() = ColorProfile.fromCode(prefs.getInt(KEY_COLOR_PROFILE, ColorProfile.NATURAL.code))
        set(value) = prefs.edit().putInt(KEY_COLOR_PROFILE, value.code).apply()
}
