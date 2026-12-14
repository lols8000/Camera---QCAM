package com.computationalcam

import com.computationalcam.camera.BurstFormat
import com.computationalcam.camera.BurstFramePayload
import com.computationalcam.camera.BurstPlan
import com.computationalcam.camera.BurstSessionPayload
import com.computationalcam.camera.CameraLensInfo
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.ColorProfile
import com.computationalcam.camera.LensFacing
import com.computationalcam.pipeline.JobStatus
import com.computationalcam.pipeline.NativePipelineBridge
import com.computationalcam.pipeline.ProcessingQueueManager
import com.computationalcam.pipeline.SavedBurstResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProcessingQueueManagerTest {

    @Before
    fun resetQueue() {
        ProcessingQueueManager.clearForTesting()
    }

    private fun makeDummyPayload(
        sessionId: String,
        withFrameBytes: Boolean = false,
        colorProfile: ColorProfile = ColorProfile.NATURAL,
        zoomRatio: Float = 1.0f
    ): BurstSessionPayload {
        val dummyLens = CameraLensInfo(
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
            focalLengthsMm = listOf(4.7f),
            apertures = listOf(1.8f),
            rawSizes = emptyList(),
            yuvSizes = emptyList(),
            jpegSizes = emptyList(),
            isoRange = null,
            exposureRangeNs = null,
            evRange = null,
            evStep = null,
            blackLevelPattern = listOf(64, 64, 64, 64),
            whiteLevel = 1023,
            cfaLayoutName = "GBRG",
            hasColorTransform1 = true,
            hasForwardMatrix1 = true
        )

        val frames = if (withFrameBytes) {
            listOf(
                BurstFramePayload(
                    index = 0,
                    format = BurstFormat.RAW_SENSOR,
                    width = 16,
                    height = 16,
                    rowStrideBytes = 32,
                    timestampNs = 1000L,
                    iso = 100,
                    exposureTimeNs = 10_000_000L,
                    focusDistance = 1.0f,
                    sharpnessScore = 100.0,
                    primaryBuffer = ByteArray(16 * 16 * 2) { 42 }
                )
            )
        } else {
            emptyList()
        }

        return BurstSessionPayload(
            sessionId = sessionId,
            createdAtMs = 100L,
            cameraId = "0",
            lensInfo = dummyLens,
            characteristics = null,
            format = BurstFormat.RAW_SENSOR,
            mode = CaptureMode.NATURAL_1X,
            colorProfile = colorProfile,
            uiColorProfile = colorProfile,
            queuedColorProfile = colorProfile,
            zoomRatio = zoomRatio,
            burstPlan = BurstPlan(4, -0.5f, -2, false, 100, 10_000_000L, 33_333_333L, "test"),
            saveRawDng = false,
            debugMode = false,
            hiRes2x = false,
            jpegOrientation = 90,
            frames = frames
        )
    }

    @Test
    fun enqueuePollAndCompleteTransitionsCorrectly() {
        val payload = makeDummyPayload("job001")

        assertNotNull(ProcessingQueueManager.enqueue(payload))
        assertEquals(JobStatus.QUEUED, ProcessingQueueManager.jobs.value.first().status)

        val polled = ProcessingQueueManager.pollNextPayload()
        assertEquals("job001", polled?.sessionId)
        assertNull(ProcessingQueueManager.pollNextPayload())

        ProcessingQueueManager.markProcessing("job001", 0.5f, "Fundindo frames C++20...")
        assertEquals(JobStatus.PROCESSING, ProcessingQueueManager.jobs.value.first().status)

        ProcessingQueueManager.markCompleted(
            "job001",
            SavedBurstResult(null, listOf("a.jpg", "a.json"), 0, 0, 1, true)
        )
        val finalJob = ProcessingQueueManager.jobs.value.first()
        assertEquals(JobStatus.COMPLETED, finalJob.status)
        assertEquals("1 JPG + JSON", finalJob.stageLabel)
    }

    @Test
    fun queueEnforcesMaxPendingCapOfThreeAndSpillsQueuedFramesToDisk() {
        val tempCache = Files.createTempDirectory("fireraw_queue_test").toFile()
        try {
            val p1 = makeDummyPayload("shot1", withFrameBytes = true)
            val p2 = makeDummyPayload("shot2", withFrameBytes = true)
            val p3 = makeDummyPayload("shot3", withFrameBytes = true)
            val p4 = makeDummyPayload("shot4", withFrameBytes = true)

            assertNotNull(ProcessingQueueManager.enqueue(p1, tempCache))
            assertNotNull("First shot stays in RAM", p1.frames[0].primaryBuffer)
            assertNull(p1.frames[0].spillPrimaryPath)

            // 2nd and 3rd shots spill to disk automatically because 1st is already in-flight
            assertNotNull(ProcessingQueueManager.enqueue(p2, tempCache))
            assertNull("Second shot must spill primaryBuffer out of RAM", p2.frames[0].primaryBuffer)
            assertNotNull("Second shot must have spill file on disk", p2.frames[0].spillPrimaryPath)
            assertTrue(File(p2.frames[0].spillPrimaryPath!!).exists())

            assertNotNull(ProcessingQueueManager.enqueue(p3, tempCache))
            assertFalse("Queue at cap=3 must report canAcceptMoreWork=false", ProcessingQueueManager.canAcceptMoreWork())

            // 4th shot must be cleanly rejected
            assertNull("4th shot must be rejected when MAX_PENDING_JOBS=3", ProcessingQueueManager.enqueue(p4, tempCache))
            assertNull("Rejected shot buffers must be released", p4.frames[0].primaryBuffer)

            // Cleanup disk spill directories
            ProcessingQueueManager.deleteSpillDir(p2)
            ProcessingQueueManager.deleteSpillDir(p3)
            assertFalse(File(p2.frames[0].spillPrimaryPath!!).exists())
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun sharpnessMetricDistinguishesFlatAndHighContrastBuffers() {
        val w = 64
        val h = 64
        val flat = ByteArray(w * h) { 100.toByte() }
        val pattern = ByteArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if ((x + y) % 2 == 0) 20.toByte() else 220.toByte()
        }

        val flatScore = NativePipelineBridge.computeLumaSharpness(flat, w, h, w)
        val sharpScore = NativePipelineBridge.computeLumaSharpness(pattern, w, h, w)

        assertEquals(0.0, flatScore, 0.001)
        assertTrue("High contrast pattern should score higher than flat field", sharpScore > 1000.0)
    }

    @Test
    fun diskSpillPreservesColorProfileAndZoomSnapshot() {
        val tempCache = Files.createTempDirectory("fireraw_color_meta_test").toFile()
        try {
            val p1 = makeDummyPayload("shot_nat", withFrameBytes = true, colorProfile = ColorProfile.NATURAL, zoomRatio = 1.0f)
            val p2 = makeDummyPayload("shot_pb", withFrameBytes = true, colorProfile = ColorProfile.MONOCHROME, zoomRatio = 2.0f)

            assertNotNull(ProcessingQueueManager.enqueue(p1, tempCache))
            assertNotNull(ProcessingQueueManager.enqueue(p2, tempCache))

            // p2 was spilled to disk with job_meta.json
            val metaFile = File(tempCache, "fireraw_spill/shot_pb/job_meta.json")
            assertTrue("job_meta.json must exist in spill dir", metaFile.exists())
            assertTrue(metaFile.readText().contains("\"colorProfileId\":3"))

            val firstPolled = ProcessingQueueManager.pollNextPayload()
            assertEquals("shot_nat", firstPolled?.sessionId)
            assertEquals(ColorProfile.NATURAL, firstPolled?.queuedColorProfile)

            val secondPolled = ProcessingQueueManager.pollNextPayload()
            assertEquals("shot_pb", secondPolled?.sessionId)
            assertEquals(ColorProfile.MONOCHROME, secondPolled?.queuedColorProfile)
            assertEquals(ColorProfile.MONOCHROME, secondPolled?.colorProfile)
            assertEquals(2.0f, secondPolled?.zoomRatio ?: 0f, 0.001f)

            ProcessingQueueManager.deleteSpillDir(p2)
        } finally {
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun handoffToDiskIoKeepsPendingCapAndReleasesOnComplete() {
        val p1 = makeDummyPayload("lane_shot_1")
        val p2 = makeDummyPayload("lane_shot_2")
        val p3 = makeDummyPayload("lane_shot_3")
        val p4 = makeDummyPayload("lane_shot_4")

        assertNotNull(ProcessingQueueManager.enqueue(p1))
        assertNotNull(ProcessingQueueManager.enqueue(p2))

        // Poll shot 1 onto NativeLane, finish Native stage, and hand off to DiskIoLane.
        val polled1 = ProcessingQueueManager.pollNextPayload()
        assertEquals("lane_shot_1", polled1?.sessionId)
        ProcessingQueueManager.markHandedToDiskIo("lane_shot_1")

        // Poll shot 2 onto NativeLane concurrently while shot 1 is still saving on DiskIoLane.
        val polled2 = ProcessingQueueManager.pollNextPayload()
        assertEquals("lane_shot_2", polled2?.sessionId)

        // Active count must be 2 (1 on DiskIoLane + 1 on NativeLane), allowing 1 more queued shot.
        assertEquals(2, ProcessingQueueManager.activeOrPendingCount())
        assertTrue(ProcessingQueueManager.canAcceptMoreWork())
        assertNotNull(ProcessingQueueManager.enqueue(p3))
        assertEquals(3, ProcessingQueueManager.activeOrPendingCount())
        assertFalse(ProcessingQueueManager.canAcceptMoreWork())
        assertNull("4th shot must be rejected while DiskIoLane + NativeLane + Queue == 3", ProcessingQueueManager.enqueue(p4))

        // Completing shot 1 on DiskIoLane frees a slot immediately.
        ProcessingQueueManager.markCompleted(
            "lane_shot_1",
            SavedBurstResult(null, listOf("lane_shot_1.jpg"), 0, 0, 1, true)
        )
        assertEquals(2, ProcessingQueueManager.activeOrPendingCount())
        assertTrue(ProcessingQueueManager.canAcceptMoreWork())
    }
}
