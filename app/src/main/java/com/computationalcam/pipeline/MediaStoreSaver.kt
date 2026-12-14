package com.computationalcam.pipeline

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.computationalcam.camera.BurstFormat
import com.computationalcam.camera.BurstFrameJsonSummary
import com.computationalcam.camera.BurstFramePayload
import com.computationalcam.camera.BurstSessionPayload
import com.computationalcam.camera.CaptureMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedBurstResult(
    val primaryPreviewUri: Uri?,
    val savedFileNames: List<String>,
    val referenceFrameIndex: Int,
    val dngCount: Int,
    val jpegCount: Int,
    val jsonSaved: Boolean,
    val framesKeptAfterSharpnessFilter: Int = 1,
    val framesMergedEffective: Float = 1f,
    val medianShiftPx: Float = 0f,
    val lumaSigmaRange: Float = 0f,
    val chromaSigmaRange: Float = 0f,
    val chromaDenoiseStrength: Float = 0f,
    val lumaDenoiseStrength: Float = 0f,
    val jpegSavedPath: String? = null,
    val totalProcessingMs: Long = 0L,
    val tBurstCopyMs: Long = 0L,
    val tMergeMs: Long = 0L,
    val tDemosaicMs: Long = 0L,
    val tColorAgxMs: Long = 0L,
    val tDenoiseMs: Long = 0L,
    val tJpegMs: Long = 0L,
    val tQueueWaitMs: Long = 0L,
    val tNativeTotalMs: Long = 0L,
    val tDiskIoMs: Long = 0L,
    val pausedForBurstMs: Float = 0f
)

/**
 * Intermediate handoff payload passed from Lane 3 (Native C++ Processing Lane) to
 * Lane 2 (Dedicated Disk I/O & MediaStore Lane) so JPEG compression and eMMC flash writes
 * never block native burst processing or Camera2 capture.
 */
data class PreparedBurstArtifacts(
    val session: BurstSessionPayload,
    val baseName: String,
    val frameJsonSummaries: List<BurstFrameJsonSummary>,
    val referenceFrameIndex: Int,
    val refIso: Int,
    val startElapsedMs: Long,
    val tQueueWaitMs: Long,
    val tNativeTotalMs: Long,
    val tSpillReadMs: Long,
    val framesKeptAfterSharpnessFilter: Int = 1,
    val nativeResult: NativeBurstFinalizeResult? = null,
    val finalBitmap: Bitmap? = null,
    val debugSingleRawBitmap: Bitmap? = null,
    val debugPreDenoiseBitmap: Bitmap? = null,
    val dngFramesToSave: List<DngWriteTask> = emptyList(),
    val fallbackFramesToSave: List<BurstFramePayload> = emptyList()
) {
    fun recycleBitmaps() {
        runCatching { if (finalBitmap?.isRecycled == false) finalBitmap.recycle() }
        runCatching { if (debugSingleRawBitmap?.isRecycled == false) debugSingleRawBitmap.recycle() }
        runCatching { if (debugPreDenoiseBitmap?.isRecycled == false) debugPreDenoiseBitmap.recycle() }
    }
}

data class DngWriteTask(
    val fileName: String,
    val frame: BurstFramePayload,
    val rawBytes: ByteArray
)

/**
 * Scoped-Storage MediaStore saver split cleanly into 2 execution lanes:
 *  - Lane 3 (`processNativeStage` on FireRawDispatchers.nativeLane):
 *      Deferred sharpness scoring + C++20 persistent nice+8 pool burst alignment/merge/develop -> Bitmap.
 *  - Lane 2 (`persistArtifactsOnDiskIoLane` on FireRawDispatchers.diskIoLane):
 *      Bitmap.compress(JPEG, 95), optional DNG, MediaStore writes, JSON sidecar, and cleanup.
 *
 * Logs complete concurrency telemetry under `FireRAW-Concurrency`, color proof under
 * `FireRAW-ColorProof`, and full stage breakdown under `FireRAW-Summary`.
 */
class MediaStoreSaver(private val context: Context) {

    companion object {
        private const val TAG = "FireRAW-ColorMeta"
        private const val SUMMARY_TAG = "FireRAW-Summary"
        private const val COLOR_PROOF_TAG = "FireRAW-ColorProof"
        private const val CONCURRENCY_TAG = "FireRAW-Concurrency"
        private const val PICTURES_SUBDIR = "Pictures/FireRAW"
        private const val DEBUG_PICTURES_SUBDIR = "Pictures/FireRAW/Debug"
        private const val DOWNLOADS_SUBDIR = "Download/FireRAW"
        private const val SHARPNESS_RETENTION_RATIO = 0.75
    }

    /**
     * Convenience single-call wrapper (runs both stages sequentially).
     */
    fun saveBurstSession(
        session: BurstSessionPayload,
        tQueueWaitMs: Long = 0L,
        onStepProgress: (Float, String) -> Unit
    ): SavedBurstResult {
        val prepared = processNativeStage(session, tQueueWaitMs, onStepProgress)
        return persistArtifactsOnDiskIoLane(prepared, onStepProgress)
    }

    /**
     * LANE 3 (FireRAW-NativeLane): Executes deferred sharpness scoring and all C++20 native stages
     * (MFSR alignment, NEON Malvar 5x5, Dual-Illuminant DNG CCM, Clarity, YCbCr Denoise, USM, Rotate/Mirror).
     * Never writes to MediaStore or encodes JPEG — returns PreparedBurstArtifacts for Lane 2 handoff.
     */
    fun processNativeStage(
        session: BurstSessionPayload,
        tQueueWaitMs: Long,
        onStepProgress: (Float, String) -> Unit
    ): PreparedBurstArtifacts {
        val startMs = SystemClock.elapsedRealtime()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(session.createdAtMs))
        val baseName = "FireRAW_${stamp}_${session.sessionId}"
        val frames = session.frames
        if (frames.isEmpty()) {
            throw IllegalStateException("Rajada vazia recebida na sessão ${session.sessionId}")
        }

        var tSpillReadMs = 0L

        // Deferred sharpness scoring (moved off FireRAW-ImageReader thread so onImageAvailable never runs JNI!)
        val cfaArrangement = session.lensInfo.cfaArrangement
        frames.forEach { frame ->
            if (frame.sharpnessScore < 0.0) {
                val tRead0 = SystemClock.elapsedRealtime()
                val bytes = loadPrimaryBytes(frame)
                if (frame.primaryBuffer == null && frame.spillPrimaryPath != null) {
                    tSpillReadMs += (SystemClock.elapsedRealtime() - tRead0)
                }
                frame.sharpnessScore = if (bytes == null) {
                    0.0
                } else {
                    when (frame.format) {
                        BurstFormat.RAW_SENSOR -> NativePipelineBridge.computeRawSharpness(
                            rawBytes = bytes,
                            width = frame.width,
                            height = frame.height,
                            rowStrideBytes = frame.rowStrideBytes,
                            cfaArrangement = cfaArrangement
                        )
                        BurstFormat.YUV_420_888 -> NativePipelineBridge.computeLumaSharpness(
                            yBytes = bytes,
                            width = frame.width,
                            height = frame.height,
                            rowStrideBytes = frame.rowStrideBytes
                        )
                        BurstFormat.JPEG -> bytes.size.toDouble()
                    }
                }
            }
        }

        val frameJsonSummaries = frames.map {
            BurstFrameJsonSummary(
                index = it.index,
                format = it.format.name,
                width = it.width,
                height = it.height,
                rowStrideBytes = it.rowStrideBytes,
                timestampNs = it.timestampNs,
                iso = it.iso,
                exposureTimeNs = it.exposureTimeNs,
                focusDistance = it.focusDistance,
                sharpnessScore = it.sharpnessScore,
                awbGains = it.awbGains,
                neutralColorPoint = it.neutralColorPoint,
                dynamicBlackLevel = it.dynamicBlackLevel,
                postRawSensitivityBoost = it.postRawSensitivityBoost
            )
        }

        val referenceFrame = frames.maxByOrNull { it.sharpnessScore } ?: frames.first()
        val refIndex = referenceFrame.index
        val refIso = referenceFrame.iso
        logCaptureCalibration(session, referenceFrame)

        if (session.format != BurstFormat.RAW_SENSOR) {
            val framesToSave = if (session.debugMode) frames else listOf(referenceFrame)
            frames.filter { f -> framesToSave.none { it.index == f.index } }
                .forEach { releaseFrameAndSpillFiles(it) }
            val nativeElapsed = (SystemClock.elapsedRealtime() - startMs - tSpillReadMs).coerceAtLeast(0L)
            return PreparedBurstArtifacts(
                session = session,
                baseName = baseName,
                frameJsonSummaries = frameJsonSummaries,
                referenceFrameIndex = refIndex,
                refIso = refIso,
                startElapsedMs = startMs,
                tQueueWaitMs = tQueueWaitMs,
                tNativeTotalMs = nativeElapsed,
                tSpillReadMs = tSpillReadMs,
                fallbackFramesToSave = framesToSave
            )
        }

        // RAW_SENSOR C++20 streaming pipeline
        val lens = session.lensInfo
        val blackLevel4 = resolveBlackLevel4(referenceFrame, lens)
        val whiteLevel = (lens.whiteLevel ?: 1023).toFloat()
        val neutralPoint3 = referenceFrame.neutralColorPoint.takeIf { it.size == 3 }?.toFloatArray()
        val ccGains4 = referenceFrame.awbGains.takeIf { it.size == 4 }?.toFloatArray()
        val forwardMatrix1_9 = lens.forwardMatrix1.takeIf { it.size == 9 }?.toFloatArray()
        val forwardMatrix2_9 = lens.forwardMatrix2.takeIf { it.size == 9 }?.toFloatArray()
        val colorTransform1_9 = lens.colorTransform1.takeIf { it.size == 9 }?.toFloatArray()
        val colorTransform2_9 = lens.colorTransform2.takeIf { it.size == 9 }?.toFloatArray()
        val calibrationTransform1_9 = lens.calibrationTransform1.takeIf { it.size == 9 }?.toFloatArray()
        val calibrationTransform2_9 = lens.calibrationTransform2.takeIf { it.size == 9 }?.toFloatArray()
        val lscMap = referenceFrame.lscMap
        val lscCols = referenceFrame.lscCols
        val lscRows = referenceFrame.lscRows
        val isFrontCamera = (lens.facing == com.computationalcam.camera.LensFacing.FRONT)
        val mirrorHorizontal = (isFrontCamera && session.mirrorFrontCamera)
        val postRawBoost = referenceFrame.postRawSensitivityBoost
        val refW = referenceFrame.width
        val refH = referenceFrame.height
        val refStride = referenceFrame.rowStrideBytes
        val effectiveRefIso = refIso.takeIf { it > 0 } ?: session.burstPlan.targetIso
        val isNightMode = session.mode == CaptureMode.NIGHT
        val normRot = ((session.jpegOrientation % 360) + 360) % 360
        val (outW, outH) = NativePipelineBridge.computeZoomOutputDimensions(
            fullWidth = refW,
            fullHeight = refH,
            zoomRatio = session.zoomRatio,
            rotationDegrees = normRot
        )

        val evToRecover = if (session.mode == CaptureMode.PRO_MANUAL) {
            0.0f
        } else {
            session.burstPlan.targetEvBiasStops
        }

        val tRefRead0 = SystemClock.elapsedRealtime()
        val refBytes = loadPrimaryBytes(referenceFrame)
            ?: throw IllegalStateException("Buffer RAW do frame de referência #${referenceFrame.index} indisponível")
        if (referenceFrame.primaryBuffer == null && referenceFrame.spillPrimaryPath != null) {
            tSpillReadMs += (SystemClock.elapsedRealtime() - tRefRead0)
        }

        val dngTasks = mutableListOf<DngWriteTask>()
        if (session.saveRawDng) {
            val suffix = if (session.debugMode) String.format(Locale.US, "_f%02d", referenceFrame.index) else ""
            dngTasks.add(DngWriteTask("${baseName}${suffix}.dng", referenceFrame, refBytes))
        }

        // Optional Debug Stage 1: single RAW without fusion
        var debugSingleRawBitmap: Bitmap? = null
        if (session.debugMode) {
            onStepProgress(0.10f, "Debug 1/3: single RAW sem fusão...")
            val singleBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val ok = NativePipelineBridge.developSingleRawDebugToBitmap(
                rawBytes = refBytes,
                width = refW,
                height = refH,
                rowStrideBytes = refStride,
                cfaArrangement = lens.cfaArrangement,
                blackLevel4 = blackLevel4,
                whiteLevel = whiteLevel,
                neutralColorPoint3 = neutralPoint3,
                colorCorrectionGains4 = ccGains4,
                illuminant1 = lens.illuminant1,
                illuminant2 = lens.illuminant2,
                forwardMatrix1_9 = forwardMatrix1_9,
                forwardMatrix2_9 = forwardMatrix2_9,
                colorTransform1_9 = colorTransform1_9,
                colorTransform2_9 = colorTransform2_9,
                calibrationTransform1_9 = calibrationTransform1_9,
                calibrationTransform2_9 = calibrationTransform2_9,
                lscMap = lscMap,
                lscCols = lscCols,
                lscRows = lscRows,
                postRawSensitivityBoost = postRawBoost,
                appliedAutoEvBiasStops = evToRecover,
                rotationDegrees = normRot,
                mirrorHorizontal = mirrorHorizontal,
                isFrontCamera = isFrontCamera,
                zoomRatio = session.zoomRatio,
                colorProfile = session.queuedColorProfile.code,
                outBitmap = singleBmp
            )
            if (ok) {
                debugSingleRawBitmap = singleBmp
            } else {
                singleBmp.recycle()
            }
        }

        onStepProgress(0.14f, "Inicializando fusão C++20 (${frames.size}f, ${String.format(Locale.US, "%.1fx", session.zoomRatio)})...")
        var handle = NativePipelineBridge.beginBurst(
            refRawBytes = refBytes,
            width = refW,
            height = refH,
            rowStrideBytes = refStride,
            cfaArrangement = lens.cfaArrangement,
            blackLevel4 = blackLevel4,
            whiteLevel = whiteLevel,
            iso = effectiveRefIso,
            isNightMode = isNightMode,
            zoomRatio = session.zoomRatio
        )

        // Release reference frame RAM & spill file immediately (unless retained for optional DNG write)
        if (!session.saveRawDng) {
            releaseFrameAndSpillFiles(referenceFrame)
        } else {
            referenceFrame.primaryBuffer = null
            referenceFrame.spillPrimaryPath?.let { runCatching { File(it).delete() } }
            referenceFrame.spillPrimaryPath = null
        }

        val bestSharpness = referenceFrame.sharpnessScore
        val sharpnessThreshold = bestSharpness * SHARPNESS_RETENTION_RATIO
        var framesKept = 1

        // In bright daylight (ISO <= 120, Natural 1x, no zoom, non-Night, non-Pro), bypass multi-frame
        // merge and develop the single sharpest frame for maximum crispness + near-instant latency.
        // At ISO 121..200 in Natural 1x, cap fusion to 2 frames total (reference + 1 sharpest alternate).
        val singleFrameGoodLightBypass =
            (session.mode == CaptureMode.NATURAL_1X) &&
                !isNightMode &&
                effectiveRefIso <= 120 &&
                session.zoomRatio <= 1.01f &&
                !session.debugMode
        val maxAltFramesToMerge = when {
            singleFrameGoodLightBypass -> 0
            session.mode == CaptureMode.NATURAL_1X && !isNightMode && effectiveRefIso <= 200 -> 1
            else -> Int.MAX_VALUE
        }

        val otherFrames = frames
            .filter { it.index != referenceFrame.index }
            .sortedByDescending { it.sharpnessScore }
        val finalizeResult: NativeBurstFinalizeResult
        val outBitmap: Bitmap
        var debugPreDenoiseBitmap: Bitmap? = null

        try {
            var altMergedCount = 0
            otherFrames.forEachIndexed { idx, frame ->
                val needsExtraDng = session.saveRawDng && session.debugMode
                if (altMergedCount >= maxAltFramesToMerge && !needsExtraDng) {
                    releaseFrameAndSpillFiles(frame)
                    return@forEachIndexed
                }

                val stepProgress = 0.16f + 0.56f * ((idx + 1).toFloat() / (otherFrames.size.coerceAtLeast(1)))
                onStepProgress(
                    stepProgress.coerceIn(0.16f, 0.72f),
                    "Alinhando sub-pixel e fundindo frame ${idx + 2}/${frames.size}..."
                )

                val isSharpEnough = (bestSharpness <= 0.0) || (frame.sharpnessScore >= sharpnessThreshold)

                if (!isSharpEnough && !needsExtraDng) {
                    Log.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "SharpnessFilter: descartado frame #%d (score=%.1f < 75%% de %.1f)",
                            frame.index,
                            frame.sharpnessScore,
                            bestSharpness
                        )
                    )
                    releaseFrameAndSpillFiles(frame)
                    return@forEachIndexed
                }

                val tRead0 = SystemClock.elapsedRealtime()
                val bytes = loadPrimaryBytes(frame)
                if (frame.primaryBuffer == null && frame.spillPrimaryPath != null) {
                    tSpillReadMs += (SystemClock.elapsedRealtime() - tRead0)
                }

                if (needsExtraDng && bytes != null) {
                    val dngName = "${baseName}${String.format(Locale.US, "_f%02d", frame.index)}.dng"
                    dngTasks.add(DngWriteTask(dngName, frame, bytes))
                }

                if (altMergedCount < maxAltFramesToMerge && isSharpEnough && bytes != null && frame.width == refW && frame.height == refH) {
                    NativePipelineBridge.accumulateFrame(
                        handlePtr = handle,
                        rawBytes = bytes,
                        rowStrideBytes = frame.rowStrideBytes
                    )
                    framesKept++
                    altMergedCount++
                }

                if (!needsExtraDng) {
                    releaseFrameAndSpillFiles(frame)
                } else {
                    frame.primaryBuffer = null
                    frame.spillPrimaryPath?.let { runCatching { File(it).delete() } }
                    frame.spillPrimaryPath = null
                }
            }

            onStepProgress(
                0.78f,
                "NEON Malvar 5x5 + Dual-Illuminant + Micro-USM (${session.queuedColorProfile.label})..."
            )
            outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            if (session.debugMode) {
                debugPreDenoiseBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            }

            val activeHandle = handle
            handle = 0L
            try {
                finalizeResult = NativePipelineBridge.finalizeBurstToBitmap(
                    handlePtr = activeHandle,
                    neutralColorPoint3 = neutralPoint3,
                    colorCorrectionGains4 = ccGains4,
                    illuminant1 = lens.illuminant1,
                    illuminant2 = lens.illuminant2,
                    forwardMatrix1_9 = forwardMatrix1_9,
                    forwardMatrix2_9 = forwardMatrix2_9,
                    colorTransform1_9 = colorTransform1_9,
                    colorTransform2_9 = colorTransform2_9,
                    calibrationTransform1_9 = calibrationTransform1_9,
                    calibrationTransform2_9 = calibrationTransform2_9,
                    lscMap = lscMap,
                    lscCols = lscCols,
                    lscRows = lscRows,
                    postRawSensitivityBoost = postRawBoost,
                    appliedAutoEvBiasStops = evToRecover,
                    rotationDegrees = normRot,
                    mirrorHorizontal = mirrorHorizontal,
                    isFrontCamera = isFrontCamera,
                    colorProfile = session.queuedColorProfile.code,
                    outBitmap = outBitmap,
                    debugPreDenoiseBitmap = debugPreDenoiseBitmap
                )
            } catch (t: Throwable) {
                debugSingleRawBitmap?.recycle()
                debugPreDenoiseBitmap?.recycle()
                outBitmap.recycle()
                throw t
            }
        } catch (t: Throwable) {
            if (handle != 0L) {
                NativePipelineBridge.abortBurst(handle)
                handle = 0L
            }
            debugSingleRawBitmap?.recycle()
            frames.forEach { releaseFrameAndSpillFiles(it) }
            throw t
        }

        val tNativeTotalMs = (SystemClock.elapsedRealtime() - startMs - tSpillReadMs).coerceAtLeast(0L)
        return PreparedBurstArtifacts(
            session = session,
            baseName = baseName,
            frameJsonSummaries = frameJsonSummaries,
            referenceFrameIndex = refIndex,
            refIso = refIso,
            startElapsedMs = startMs,
            tQueueWaitMs = tQueueWaitMs,
            tNativeTotalMs = tNativeTotalMs,
            tSpillReadMs = tSpillReadMs,
            framesKeptAfterSharpnessFilter = framesKept,
            nativeResult = finalizeResult,
            finalBitmap = outBitmap,
            debugSingleRawBitmap = debugSingleRawBitmap,
            debugPreDenoiseBitmap = debugPreDenoiseBitmap,
            dngFramesToSave = dngTasks
        )
    }

    /**
     * LANE 2 (FireRAW-DiskIoLane @ THREAD_PRIORITY_BACKGROUND): Executes all flash I/O —
     * optional DNG writes, Bitmap.compress(JPEG, 95), MediaStore insertion, JSON sidecar write,
     * and bitmap/spill cleanup — completely off the Camera2 and Native processing lanes.
     */
    fun persistArtifactsOnDiskIoLane(
        artifacts: PreparedBurstArtifacts,
        onStepProgress: (Float, String) -> Unit
    ): SavedBurstResult {
        val diskStartMs = SystemClock.elapsedRealtime()
        val session = artifacts.session
        val baseName = artifacts.baseName
        val savedNames = mutableListOf<String>()
        var dngCount = 0
        var jpegCount = 0
        var previewUri: Uri? = null
        var jpegSavedPath: String? = null
        var tJpegMs = 0L

        try {
            // 1. Optional DNG writes (ONLY when saveRawDng == true)
            if (session.saveRawDng && artifacts.dngFramesToSave.isNotEmpty()) {
                artifacts.dngFramesToSave.forEachIndexed { idx, task ->
                    onStepProgress(0.82f, "Gravando DNG ${idx + 1}/${artifacts.dngFramesToSave.size}...")
                    val uri = saveDngFrame(
                        fileName = task.fileName,
                        frame = task.frame,
                        rawBytes = task.rawBytes,
                        characteristics = session.characteristics,
                        orientation = session.jpegOrientation
                    )
                    if (uri != null) {
                        savedNames.add(task.fileName)
                        dngCount++
                    }
                    task.frame.releaseBuffers()
                }
            }

            // 2. Optional Debug Stage 1 & Stage 2 JPEGs
            artifacts.debugSingleRawBitmap?.let { bmp ->
                val dbg1Name = "${baseName}_debug_01_single_raw.jpg"
                saveBitmapJpeg(dbg1Name, bmp, quality = 95, subdir = DEBUG_PICTURES_SUBDIR)
                savedNames.add("Debug/$dbg1Name")
            }
            artifacts.debugPreDenoiseBitmap?.let { bmp ->
                val dbg2Name = "${baseName}_debug_02_merged_raw.jpg"
                saveBitmapJpeg(dbg2Name, bmp, quality = 95, subdir = DEBUG_PICTURES_SUBDIR)
                savedNames.add("Debug/$dbg2Name")
            }

            // 3. Final JPEG encode + MediaStore write
            val finalBmp = artifacts.finalBitmap
            if (session.format == BurstFormat.RAW_SENSOR && finalBmp != null) {
                onStepProgress(0.88f, "Codificando JPEG final (${finalBmp.width}x${finalBmp.height})...")
                val jpegName = "${baseName}.jpg"
                val tJpegStart = SystemClock.elapsedRealtime()
                val jpegUri = saveBitmapJpeg(jpegName, finalBmp, quality = 95, subdir = PICTURES_SUBDIR)
                    ?: throw IllegalStateException("MediaStore retornou URI nula ao gravar $jpegName")
                previewUri = jpegUri
                jpegSavedPath = "$PICTURES_SUBDIR/$jpegName"
                savedNames.add(jpegName)
                jpegCount++

                if (session.debugMode) {
                    val dbg3Name = "${baseName}_debug_03_final.jpg"
                    saveBitmapJpeg(dbg3Name, finalBmp, quality = 95, subdir = DEBUG_PICTURES_SUBDIR)
                    savedNames.add("Debug/$dbg3Name")
                }
                tJpegMs = SystemClock.elapsedRealtime() - tJpegStart
            } else if (session.format == BurstFormat.YUV_420_888) {
                val framesToSave = artifacts.fallbackFramesToSave
                framesToSave.forEachIndexed { idx, frame ->
                    val suffix = if (session.debugMode) String.format(Locale.US, "_f%02d", frame.index) else ""
                    val fileName = "${baseName}${suffix}_yuv.jpg"
                    onStepProgress(
                        (0.20f + 0.68f * (idx.toFloat() / framesToSave.size.coerceAtLeast(1))).coerceIn(0.2f, 0.88f),
                        "Gravando JPEG YUV ${idx + 1}/${framesToSave.size}..."
                    )
                    val t0 = SystemClock.elapsedRealtime()
                    val uri = saveYuvFrameAsJpeg(fileName, frame, session.jpegOrientation)
                        ?: throw IllegalStateException("Falha ao gravar JPEG YUV: $fileName")
                    tJpegMs += (SystemClock.elapsedRealtime() - t0)
                    if (previewUri == null || frame.index == artifacts.referenceFrameIndex) {
                        previewUri = uri
                        jpegSavedPath = "$PICTURES_SUBDIR/$fileName"
                    }
                    savedNames.add(fileName)
                    jpegCount++
                    releaseFrameAndSpillFiles(frame)
                }
            } else {
                val framesToSave = artifacts.fallbackFramesToSave
                framesToSave.forEachIndexed { idx, frame ->
                    val suffix = if (session.debugMode) String.format(Locale.US, "_f%02d", frame.index) else ""
                    val fileName = "${baseName}${suffix}.jpg"
                    onStepProgress(
                        (0.20f + 0.68f * (idx.toFloat() / framesToSave.size.coerceAtLeast(1))).coerceIn(0.2f, 0.88f),
                        "Gravando JPEG ${idx + 1}/${framesToSave.size}..."
                    )
                    val bytes = loadPrimaryBytes(frame)
                        ?: throw IllegalStateException("Buffer JPEG ausente no frame ${frame.index}")
                    val t0 = SystemClock.elapsedRealtime()
                    val uri = writeJpegBytes(fileName, bytes, PICTURES_SUBDIR)
                        ?: throw IllegalStateException("Falha ao gravar JPEG no MediaStore: $fileName")
                    tJpegMs += (SystemClock.elapsedRealtime() - t0)
                    if (previewUri == null || frame.index == artifacts.referenceFrameIndex) {
                        previewUri = uri
                        jpegSavedPath = "$PICTURES_SUBDIR/$fileName"
                    }
                    savedNames.add(fileName)
                    jpegCount++
                    releaseFrameAndSpillFiles(frame)
                }
            }

            if (jpegCount == 0 || previewUri == null) {
                throw IllegalStateException(
                    "Pipeline concluiu sem gerar JPEG final (mode=${session.mode}, format=${session.format})"
                )
            }

            val native = artifacts.nativeResult
            val framesMergedEffective = native?.framesMergedEffective ?: 1.0f
            val medianShiftPx = native?.medianShiftPx ?: 0.0f
            val lumaSigmaRange = native?.lumaSigmaRange ?: 0.0f
            val chromaSigmaRange = native?.chromaSigmaRange ?: 0.0f
            val chromaDenoiseStrength = native?.chromaDenoiseStrength ?: 0.0f
            val lumaDenoiseStrength = native?.lumaDenoiseStrength ?: 0.0f
            val tMergeMs = native?.tMergeMs?.toLong() ?: 0L
            val tDemosaicMs = native?.tDemosaicMs?.toLong() ?: 0L
            val tColorAgxMs = native?.tColorAgxMs?.toLong() ?: 0L
            val tDenoiseMs = native?.tDenoiseMs?.toLong() ?: 0L
            val tClarityMs = native?.tClarityMs ?: 0f
            val tDenoiseSharpenMs = native?.let { (it.tDenoiseMs + it.tClarityMs + it.tUpscaleAndQuantMs).toLong() } ?: 0L
            val estimatedCctKelvin = native?.estimatedCctKelvin ?: 5500f
            val hasLscMapApplied = native?.appliedLscMap ?: false
            val cppOptimized = native?.cppOptimized ?: true
            val appliedContrast = native?.appliedContrast ?: 1.18f
            val appliedClarity = native?.appliedClarity ?: 0.14f
            val appliedVibrance = native?.appliedVibrance ?: 1.10f
            val jniColorProfileId = native?.appliedColorProfileId ?: session.queuedColorProfile.code
            val finalYP05 = native?.finalYP05 ?: 0
            val finalYP50 = native?.finalYP50 ?: 0
            val finalYP95 = native?.finalYP95 ?: 0
            val finalYStdDev = native?.finalYStdDev ?: 0f
            val workerCount = native?.workerCount ?: 4
            val workerNice = native?.workerNice ?: 8
            val pausedForBurstMs = native?.pausedForBurstMs ?: 0f
            val workerStrips = native?.workerStrips ?: listOf(0, 0, 0, 0)

            val totalBeforeJsonMs = SystemClock.elapsedRealtime() - artifacts.startElapsedMs

            // 4. Lightweight JSON metadata sidecar in Download/FireRAW
            onStepProgress(0.95f, "Gravando metadados JSON...")
            val jsonName = "${baseName}_meta.json"
            val jsonContent = BurstMetadataSerializer.toJson(
                sessionId = session.sessionId,
                createdAtMs = session.createdAtMs,
                lensInfo = session.lensInfo,
                mode = session.mode,
                colorProfile = session.colorProfile,
                zoomRatio = session.zoomRatio,
                burstPlan = session.burstPlan,
                saveRawDng = session.saveRawDng,
                debugMode = session.debugMode,
                hiRes2x = session.hiRes2x,
                jpegOrientation = session.jpegOrientation,
                selectedReferenceFrameIndex = artifacts.referenceFrameIndex,
                frames = artifacts.frameJsonSummaries,
                savedFiles = savedNames,
                nativeInfo = NativePipelineBridge.getRuntimeInfo(),
                afStateName = session.afStateName,
                lensFocusDistance = session.lensFocusDistance,
                lensStateName = session.lensStateName,
                framesKeptAfterSharpnessFilter = artifacts.framesKeptAfterSharpnessFilter,
                framesMergedEffective = framesMergedEffective,
                medianShiftPx = medianShiftPx,
                lumaSigmaRange = lumaSigmaRange,
                chromaSigmaRange = chromaSigmaRange,
                chromaDenoiseStrength = chromaDenoiseStrength,
                lumaDenoiseStrength = lumaDenoiseStrength,
                tBurstCopyMs = session.burstCopyDurationMs,
                tMergeMs = tMergeMs,
                tDemosaicMs = tDemosaicMs,
                tColorAgxMs = tColorAgxMs,
                tDenoiseMs = tDenoiseMs,
                tJpegMs = tJpegMs,
                totalMs = totalBeforeJsonMs
            )
            val jsonUri = saveJsonToDownloads(jsonName, jsonContent)
            if (jsonUri != null) {
                savedNames.add(jsonName)
            }

            val tDiskIoMs = artifacts.tSpillReadMs + (SystemClock.elapsedRealtime() - diskStartMs)
            val totalMs = SystemClock.elapsedRealtime() - artifacts.startElapsedMs
            val tDemosaicColorMs = tDemosaicMs + tColorAgxMs
            val jniProfileName = com.computationalcam.camera.ColorProfile.fromCode(jniColorProfileId).name

            val s0 = workerStrips.getOrElse(0) { 0 }
            val s1 = workerStrips.getOrElse(1) { 0 }
            val s2 = workerStrips.getOrElse(2) { 0 }
            val s3 = workerStrips.getOrElse(3) { 0 }

            Log.i(
                CONCURRENCY_TAG,
                String.format(
                    Locale.US,
                    "session=#%s | workerCount=%d | workerNice=%d | pausedForBurstMs=%.1f | " +
                        "tQueueWaitMs=%d | tNativeTotalMs=%d | tDiskIoMs=%d | workerStrips=[%d,%d,%d,%d]",
                    session.sessionId,
                    workerCount,
                    workerNice,
                    pausedForBurstMs,
                    artifacts.tQueueWaitMs,
                    artifacts.tNativeTotalMs,
                    tDiskIoMs,
                    s0, s1, s2, s3
                )
            )

            Log.i(
                COLOR_PROOF_TAG,
                String.format(
                    Locale.US,
                    "uiColorProfile=%s(%d) | queuedColorProfile=%s(%d) | jniColorProfile=%s(%d) | " +
                        "contrast=%.2f | clarity=%.2f | vibrance=%.2f | " +
                        "finalY_p05=%d | finalY_p50=%d | finalY_p95=%d | finalY_stdDev=%.2f | " +
                        "tClarityMs=%.1f | totalMs=%d",
                    session.uiColorProfile.name,
                    session.uiColorProfile.code,
                    session.queuedColorProfile.name,
                    session.queuedColorProfile.code,
                    jniProfileName,
                    jniColorProfileId,
                    appliedContrast,
                    appliedClarity,
                    appliedVibrance,
                    finalYP05,
                    finalYP50,
                    finalYP95,
                    finalYStdDev,
                    tClarityMs,
                    totalMs
                )
            )

            val outWidthLog = artifacts.finalBitmap?.width ?: 0
            val outHeightLog = artifacts.finalBitmap?.height ?: 0
            val sharpSingleRef = native?.sharpnessSingleRef ?: 0f
            val sharpAfterMerge = native?.sharpnessAfterMerge ?: 0f
            val sharpFinal = native?.sharpnessFinal ?: 0f

            Log.i(
                SUMMARY_TAG,
                String.format(
                    Locale.US,
                    "cameraId=%s | iso=%d | framesCaptured=%d | framesMerged=%d | estimatedCCT=%.0fK | hasLscMap=%b | cppOptimized=%b | " +
                        "sharpnessSingleRef=%.2f | sharpnessAfterMerge=%.2f | sharpnessFinal=%.2f | output=%dx%d | " +
                        "tCaptureMs=%d | tMergeMs=%d | tDemosaicColorMs=%d | tClarityMs=%.1f | tDenoiseSharpenMs=%d | tJpegEncodeMs=%d | totalMs=%d | " +
                        "mode=%s | profile=%s | zoom=%.2fx | saveRawDng=%b | mirror=%b | eff=%.2f | path=%s",
                    session.cameraId,
                    artifacts.refIso,
                    session.frames.size,
                    artifacts.framesKeptAfterSharpnessFilter,
                    estimatedCctKelvin,
                    hasLscMapApplied,
                    cppOptimized,
                    sharpSingleRef,
                    sharpAfterMerge,
                    sharpFinal,
                    outWidthLog,
                    outHeightLog,
                    session.burstCopyDurationMs,
                    tMergeMs,
                    tDemosaicColorMs,
                    tClarityMs,
                    tDenoiseSharpenMs,
                    tJpegMs,
                    totalMs,
                    session.mode.name,
                    session.queuedColorProfile.name,
                    session.zoomRatio,
                    session.saveRawDng,
                    session.lensInfo.facing == com.computationalcam.camera.LensFacing.FRONT && session.mirrorFrontCamera,
                    framesMergedEffective,
                    jpegSavedPath ?: "NONE"
                )
            )

            onStepProgress(1.0f, "Concluído")

            return SavedBurstResult(
                primaryPreviewUri = previewUri,
                savedFileNames = savedNames,
                referenceFrameIndex = artifacts.referenceFrameIndex,
                dngCount = dngCount,
                jpegCount = jpegCount,
                jsonSaved = jsonUri != null,
                framesKeptAfterSharpnessFilter = artifacts.framesKeptAfterSharpnessFilter,
                framesMergedEffective = framesMergedEffective,
                medianShiftPx = medianShiftPx,
                lumaSigmaRange = lumaSigmaRange,
                chromaSigmaRange = chromaSigmaRange,
                chromaDenoiseStrength = chromaDenoiseStrength,
                lumaDenoiseStrength = lumaDenoiseStrength,
                jpegSavedPath = jpegSavedPath,
                totalProcessingMs = totalMs,
                tBurstCopyMs = session.burstCopyDurationMs,
                tMergeMs = tMergeMs,
                tDemosaicMs = tDemosaicMs,
                tColorAgxMs = tColorAgxMs,
                tDenoiseMs = tDenoiseMs,
                tJpegMs = tJpegMs,
                tQueueWaitMs = artifacts.tQueueWaitMs,
                tNativeTotalMs = artifacts.tNativeTotalMs,
                tDiskIoMs = tDiskIoMs,
                pausedForBurstMs = pausedForBurstMs
            )
        } finally {
            artifacts.recycleBitmaps()
            session.frames.forEach { releaseFrameAndSpillFiles(it) }
            ProcessingQueueManager.deleteSpillDir(session)
        }
    }

    private fun loadPrimaryBytes(frame: BurstFramePayload): ByteArray? {
        frame.primaryBuffer?.let { return it }
        val path = frame.spillPrimaryPath ?: return null
        val file = File(path)
        return if (file.exists()) file.readBytes() else null
    }

    private fun loadUBytes(frame: BurstFramePayload): ByteArray? {
        frame.uPlane?.let { return it }
        val path = frame.spillUPath ?: return null
        val file = File(path)
        return if (file.exists()) file.readBytes() else null
    }

    private fun loadVBytes(frame: BurstFramePayload): ByteArray? {
        frame.vPlane?.let { return it }
        val path = frame.spillVPath ?: return null
        val file = File(path)
        return if (file.exists()) file.readBytes() else null
    }

    private fun releaseFrameAndSpillFiles(frame: BurstFramePayload) {
        frame.releaseBuffers()
        frame.spillPrimaryPath?.let { runCatching { File(it).delete() } }
        frame.spillUPath?.let { runCatching { File(it).delete() } }
        frame.spillVPath?.let { runCatching { File(it).delete() } }
        frame.spillPrimaryPath = null
        frame.spillUPath = null
        frame.spillVPath = null
    }

    private fun logCaptureCalibration(session: BurstSessionPayload, refFrame: BurstFramePayload) {
        val lens = session.lensInfo
        fun fmtList(vals: List<Float>) = vals.joinToString(",") { String.format(Locale.US, "%.4f", it) }

        val black = resolveBlackLevel4(refFrame, lens).joinToString(",") { String.format(Locale.US, "%.1f", it) }
        val neutral = fmtList(refFrame.neutralColorPoint)
        val ccGains = fmtList(refFrame.awbGains)
        val cal1 = fmtList(lens.calibrationTransform1)
        val cal2 = fmtList(lens.calibrationTransform2)
        val ct1 = fmtList(lens.colorTransform1)
        val ct2 = fmtList(lens.colorTransform2)
        val fm1 = fmtList(lens.forwardMatrix1)
        val fm2 = fmtList(lens.forwardMatrix2)

        val lscCenterStr = refFrame.lscMap?.let { map ->
            if (refFrame.lscCols >= 2 && refFrame.lscRows >= 2) {
                val cMid = refFrame.lscCols / 2
                val rMid = refFrame.lscRows / 2
                val base = (rMid * refFrame.lscCols + cMid) * 4
                if (base + 3 < map.size) {
                    String.format(
                        Locale.US,
                        "center[R=%.3f,Ge=%.3f,Go=%.3f,B=%.3f] corner00[R=%.3f,Ge=%.3f,Go=%.3f,B=%.3f]",
                        map[base], map[base + 1], map[base + 2], map[base + 3],
                        map[0], map[1], map[2], map[3]
                    )
                } else "sizeMismatch"
            } else "none"
        } ?: "none"

        Log.i(
            TAG,
            "CaptureCalibration | cameraId=${session.cameraId} (${lens.facing}) | mode=${session.mode} | " +
                "profile=${session.colorProfile} | zoom=${session.zoomRatio}x | saveRawDng=${session.saveRawDng} | " +
                "afState=${session.afStateName} | focusDist=${session.lensFocusDistance} | " +
                "cfa=${lens.cfaArrangement}(${lens.cfaLayoutName}) | whiteLevel=${lens.whiteLevel ?: 1023} | " +
                "black=[$black] | iso=${refFrame.iso} | expNs=${refFrame.exposureTimeNs} | " +
                "boost=${refFrame.postRawSensitivityBoost} | illuminant1=${lens.illuminant1} | illuminant2=${lens.illuminant2} | " +
                "neutral=[$neutral] | ccGains=[$ccGains] | lsc=$lscCenterStr | " +
                "evBias=${session.burstPlan.targetEvBiasStops} | rot=${session.jpegOrientation} | stride=${refFrame.rowStrideBytes}"
        )
        Log.i(
            TAG,
            "CaptureMatrices | cameraId=${session.cameraId} | cal1=[$cal1] | cal2=[$cal2] | " +
                "ct1=[$ct1] | ct2=[$ct2] | fm1=[$fm1] | fm2=[$fm2]"
        )
    }

    private fun resolveBlackLevel4(
        frame: BurstFramePayload,
        lens: com.computationalcam.camera.CameraLensInfo
    ): FloatArray {
        if (frame.dynamicBlackLevel.size == 4) {
            return frame.dynamicBlackLevel.toFloatArray()
        }
        if (lens.blackLevelPattern.size == 4) {
            return lens.blackLevelPattern.map { it.toFloat() }.toFloatArray()
        }
        return floatArrayOf(64f, 64f, 64f, 64f)
    }

    private fun saveDngFrame(
        fileName: String,
        frame: BurstFramePayload,
        rawBytes: ByteArray,
        characteristics: CameraCharacteristics?,
        orientation: Int
    ): Uri? {
        val chars = characteristics ?: return null
        val result = frame.captureResult ?: return null

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, PICTURES_SUBDIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                DngCreator(chars, result).use { creator ->
                    creator.setOrientation(toExifOrientation(orientation))
                    creator.setDescription("FireRAW Burst Frame #${frame.index}")
                    val rawBuffer = ByteBuffer.wrap(rawBytes)
                    creator.writeByteBuffer(
                        out,
                        Size(frame.width, frame.height),
                        rawBuffer,
                        0L
                    )
                }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write DNG $fileName: ${t.message}", t)
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun saveYuvFrameAsJpeg(
        fileName: String,
        frame: BurstFramePayload,
        rotationDegrees: Int
    ): Uri? {
        val yBytes = loadPrimaryBytes(frame) ?: return null
        val uBytes = loadUBytes(frame) ?: return null
        val vBytes = loadVBytes(frame) ?: return null
        val nv21 = yuv420ToNv21(
            yBytes = yBytes,
            uBytes = uBytes,
            vBytes = vBytes,
            width = frame.width,
            height = frame.height,
            yRowStride = frame.rowStrideBytes,
            uvRowStride = frame.uvRowStride,
            uvPixelStride = frame.uvPixelStride
        )

        val baos = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, frame.width, frame.height, null)
        yuvImage.compressToJpeg(Rect(0, 0, frame.width, frame.height), 96, baos)
        val rawJpeg = baos.toByteArray()

        val normRot = ((rotationDegrees % 360) + 360) % 360
        if (normRot == 0) {
            return writeJpegBytes(fileName, rawJpeg, PICTURES_SUBDIR)
        }

        val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size)
            ?: return writeJpegBytes(fileName, rawJpeg, PICTURES_SUBDIR)
        val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) {
            decoded.recycle()
        }
        return try {
            saveBitmapJpeg(fileName, rotated, quality = 95, subdir = PICTURES_SUBDIR)
        } finally {
            rotated.recycle()
        }
    }

    private fun saveBitmapJpeg(
        fileName: String,
        bitmap: Bitmap,
        quality: Int,
        subdir: String = PICTURES_SUBDIR
    ): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, subdir)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val compressed = resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            } ?: false
            if (!compressed) {
                throw IllegalStateException("Bitmap.compress retornou false para $fileName")
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write Bitmap JPEG $fileName: ${t.message}", t)
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun writeJpegBytes(fileName: String, jpegBytes: ByteArray, subdir: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, subdir)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { it.write(jpegBytes) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write JPEG $fileName: ${t.message}", t)
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun saveJsonToDownloads(fileName: String, jsonContent: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
            put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOADS_SUBDIR)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jsonContent.toByteArray(Charsets.UTF_8))
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write JSON $fileName: ${t.message}", t)
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun yuv420ToNv21(
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int
    ): ByteArray {
        val nv21 = ByteArray(width * height + (width * height) / 2)
        var dst = 0
        for (row in 0 until height) {
            val srcOffset = row * yRowStride
            val copyLen = minOf(width, yBytes.size - srcOffset).coerceAtLeast(0)
            if (copyLen > 0) {
                System.arraycopy(yBytes, srcOffset, nv21, dst, copyLen)
            }
            dst += width
        }
        val uvHeight = height / 2
        val uvWidth = width / 2
        for (row in 0 until uvHeight) {
            for (col in 0 until uvWidth) {
                val uvIdx = row * uvRowStride + col * uvPixelStride
                val vVal = if (uvIdx < vBytes.size) vBytes[uvIdx] else 128.toByte()
                val uVal = if (uvIdx < uBytes.size) uBytes[uvIdx] else 128.toByte()
                nv21[dst++] = vVal
                nv21[dst++] = uVal
            }
        }
        return nv21
    }

    private fun toExifOrientation(sensorOrientation: Int): Int = when ((sensorOrientation + 360) % 360) {
        90 -> 6
        180 -> 3
        270 -> 8
        else -> 1
    }
}
