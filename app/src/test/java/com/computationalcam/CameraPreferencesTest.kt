package com.computationalcam

import androidx.test.core.app.ApplicationProvider
import com.computationalcam.camera.CaptureSettings
import com.computationalcam.camera.ColorProfile
import com.computationalcam.pipeline.CameraPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CameraPreferencesTest {

    @Test
    fun saveRawDngDefaultsStrictlyToFalseAndColorProfilePersists() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = CameraPreferences(context)

        // Default CaptureSettings and fresh CameraPreferences MUST have saveRawDng == false and mirrorFrontCamera == true
        assertFalse("CaptureSettings.saveRawDng must default to false", CaptureSettings().saveRawDng)
        assertFalse("CameraPreferences.saveRawDng must default to false", prefs.saveRawDng)
        assertTrue("CaptureSettings.mirrorFrontCamera must default to true", CaptureSettings().mirrorFrontCamera)
        assertTrue("CameraPreferences.mirrorFrontCamera must default to true", prefs.mirrorFrontCamera)
        assertEquals("Default ColorProfile must be NATURAL", ColorProfile.NATURAL, CaptureSettings().colorProfile)
        assertEquals("CameraPreferences.colorProfile must default to NATURAL", ColorProfile.NATURAL, prefs.colorProfile)

        prefs.saveRawDng = true
        assertTrue("Updated saveRawDng=true must persist", CameraPreferences(context).saveRawDng)

        prefs.saveRawDng = false
        assertFalse("Updated saveRawDng=false must persist", CameraPreferences(context).saveRawDng)

        prefs.mirrorFrontCamera = false
        assertFalse("Updated mirrorFrontCamera=false must persist", CameraPreferences(context).mirrorFrontCamera)

        prefs.mirrorFrontCamera = true
        assertTrue("Updated mirrorFrontCamera=true must persist", CameraPreferences(context).mirrorFrontCamera)

        prefs.colorProfile = ColorProfile.VIVID
        assertEquals(ColorProfile.VIVID, CameraPreferences(context).colorProfile)

        prefs.colorProfile = ColorProfile.NEUTRAL
        assertEquals(ColorProfile.NEUTRAL, CameraPreferences(context).colorProfile)

        prefs.burstFrameCount = 10
        assertEquals(10, CameraPreferences(context).burstFrameCount)
    }
}
