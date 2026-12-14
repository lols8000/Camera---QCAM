package com.computationalcam

import com.computationalcam.camera.LensFacing
import com.computationalcam.camera.OrientationHelper
import org.junit.Assert.assertEquals
import org.junit.Test

class OrientationHelperTest {

    @Test
    fun rearCameraOrientationFollowsSensorPlusDeviceMod360() {
        // Redmi 12 rear camera sensorOrientation = 90
        assertEquals(90, OrientationHelper.computeJpegOrientation(90, 0, LensFacing.BACK))
        assertEquals(180, OrientationHelper.computeJpegOrientation(90, 90, LensFacing.BACK))
        assertEquals(270, OrientationHelper.computeJpegOrientation(90, 180, LensFacing.BACK))
        assertEquals(0, OrientationHelper.computeJpegOrientation(90, 270, LensFacing.BACK))
    }

    @Test
    fun frontCameraOrientationFollowsSensorMinusDeviceMod360() {
        // Redmi 12 front camera sensorOrientation = 270
        assertEquals(270, OrientationHelper.computeJpegOrientation(270, 0, LensFacing.FRONT))
        assertEquals(180, OrientationHelper.computeJpegOrientation(270, 90, LensFacing.FRONT))
        assertEquals(90, OrientationHelper.computeJpegOrientation(270, 180, LensFacing.FRONT))
        assertEquals(0, OrientationHelper.computeJpegOrientation(270, 270, LensFacing.FRONT))
    }

    @Test
    fun quantizesArbitrarySensorDegreesCleanly() {
        assertEquals(0, OrientationHelper.quantizeDegrees(12))
        assertEquals(90, OrientationHelper.quantizeDegrees(88))
        assertEquals(180, OrientationHelper.quantizeDegrees(190))
        assertEquals(270, OrientationHelper.quantizeDegrees(265))
        assertEquals(0, OrientationHelper.quantizeDegrees(350))
    }
}
