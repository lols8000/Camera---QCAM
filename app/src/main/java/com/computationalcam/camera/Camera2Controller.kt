package com.computationalcam.camera

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.computationalcam.pipeline.FireRawDispatchers
import com.computationalcam.pipeline.NativePipelineBridge
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Direct Android Camera2 controller (no CameraX) optimized for Redmi 12 4G and resilient
 * across FULL, LIMITED, LEGACY, and virtual emulator Camera2 HALs:
 * - Serializes all camera lifecycle, pause/resume, and AF callbacks on a dedicated HandlerThread
 *   (kept alive across ON_PAUSE/ON_RESUME to eliminate resume freezes and lost Handler posts).
 * - Proper 3-step Tap-to-Focus with sensor orientation, front-camera mirror, centerCrop, and active
 *   zoomRatio coordinate projection + 4s automatic return to CONTINUOUS_PICTURE.
 * - Fast 350 ms max pre-capture AF convergence (0 ms wait when already PASSIVE_FOCUSED/FOCUSED_LOCKED).
 * - Immediately copies and closes every android.media.Image inside try/finally.
 */
class Camera2Controller(
    private val context: Context,
    private val onTelemetryUpdate: (LiveTelemetry) -> Unit,
    private val onHistogramUpdate: (HistogramData) -> Unit,
    private val onCameraError: (String) -> Unit
) {

    companion object {
        private const val TAG = "FireRAW-Camera2"
        private const val HISTOGRAM_INTERVAL_MS = 140L
        private const val CAPTURE_READER_MAX_IMAGES = 5
        private const val AF_LOCK_TIMEOUT_MS = 350L
        private const val TOUCH_AF_AUTO_RESET_MS = 4000L
    }

    private enum class SessionTier {
        RAW_WITH_HISTOGRAM,
        RAW_ONLY,
        YUV_MAX_WITH_HISTOGRAM,
        YUV_PREVIEW_ONLY,
        JPEG_FALLBACK,
        PREVIEW_ONLY
    }

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val orientationTracker = DeviceOrientationTracker(context)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraExecutor: Executor? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null

    private val openGeneration = AtomicLong(0L)
    private var openedCameraId: String? = null
    private var attachedSurfaceTexture: SurfaceTexture? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var captureImageReader: ImageReader? = null
    private var histogramImageReader: ImageReader? = null

    private var activeLensInfo: CameraLensInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeFormat: BurstFormat = BurstFormat.RAW_SENSOR
    private var activePreviewSize: Size = Size(1280, 960)
    private var activeSessionHasHistogram: Boolean = false

    // Tap-to-focus state (only ever modified on cameraHandler)
    private var isTouchFocusActive: Boolean = false
    private var touchAfRegions: Array<MeteringRectangle>? = null
    private var touchAeRegions: Array<MeteringRectangle>? = null
    private var pendingTouchAfResetRunnable: Runnable? = null

    private var currentSettings: CaptureSettings = CaptureSettings()
    private val lastHistogramMs = AtomicLong(0L)
    private val isBurstActive = AtomicBoolean(false)

    @Volatile
    private var latestIso: Int = 100

    @Volatile
    private var latestExposureNs: Long = 16_666_666L

    @Volatile
    private var latestFocusDistance: Float = 0f

    @Volatile
    private var latestAfState: String = "AF"

    @Volatile
    private var latestAfStateCode: Int = CaptureResult.CONTROL_AF_STATE_INACTIVE

    @Volatile
    private var latestLensStateCode: Int = CaptureResult.LENS_STATE_STATIONARY

    @Volatile
    private var latestAeState: String = "AE"

    private var pendingBurstCollector: BurstCollector? = null
    private var pendingAfConvergeCallback: ((Int, Int) -> Unit)? = null
    private var pendingAfTimeoutRunnable: Runnable? = null

    fun startThreads() {
        orientationTracker.start()
        if (cameraThread == null || cameraThread?.isAlive != true) {
            cameraThread = HandlerThread(
                "FireRAW-Camera2",
                FireRawDispatchers.CAMERA_THREAD_PRIORITY
            ).apply { start() }
            val handler = Handler(cameraThread!!.looper)
            cameraHandler = handler
            cameraExecutor = Executor { runnable -> handler.post(runnable) }
        }
        if (imageThread == null || imageThread?.isAlive != true) {
            imageThread = HandlerThread(
                "FireRAW-ImageReader",
                FireRawDispatchers.CAMERA_THREAD_PRIORITY
            ).apply { start() }
            imageHandler = Handler(imageThread!!.looper)
        }
    }

    /**
     * Safe ON_PAUSE lifecycle teardown: stops repeating requests and closes Session -> CameraDevice
     * -> ImageReaders in strict order on cameraHandler WITHOUT quitting the HandlerThreads or
     * blocking the Main Thread, ensuring instant, freeze-free recovery on ON_RESUME.
     */
    fun pauseCamera() {
        orientationTracker.stop()
        openGeneration.incrementAndGet()
        val handler = cameraHandler
        if (handler != null && cameraThread?.isAlive == true) {
            handler.post {
                closeCameraInternal()
            }
        } else {
            closeCameraInternal()
        }
    }

    /**
     * Full teardown for ViewModel.onCleared(): closes camera and quits background HandlerThreads.
     */
    fun stopAndRelease() {
        orientationTracker.stop()
        openGeneration.incrementAndGet()
        val handler = cameraHandler
        if (handler != null && cameraThread?.isAlive == true) {
            handler.post {
                closeCameraInternal()
            }
        } else {
            closeCameraInternal()
        }
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        cameraExecutor = null
        imageThread?.quitSafely()
        imageThread = null
        imageHandler = null
    }

    fun updateSettings(settings: CaptureSettings) {
        val prevZoom = currentSettings.zoomRatio
        val prevLock = currentSettings.aeAfLocked
        currentSettings = settings
        cameraHandler?.post {
            // If zoom changed or AE/AF lock was released, return to smooth continuous AF
            if ((abs(prevZoom - settings.zoomRatio) > 0.05f || (prevLock && !settings.aeAfLocked)) && isTouchFocusActive) {
                clearTouchFocusState(sendCancel = true)
            }
            if (captureSession != null && !isBurstActive.get()) {
                applyRepeatingPreviewRequest()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        lensInfo: CameraLensInfo,
        surfaceTexture: SurfaceTexture,
        settings: CaptureSettings
    ) {
        startThreads()
        currentSettings = settings
        cameraHandler?.post {
            if (openedCameraId == lensInfo.cameraId &&
                attachedSurfaceTexture === surfaceTexture &&
                cameraDevice != null &&
                captureSession != null
            ) {
                if (!isBurstActive.get()) {
                    applyRepeatingPreviewRequest()
                }
                return@post
            }

            val generation = openGeneration.incrementAndGet()
            closeCameraInternal()

            try {
                val chars = cameraManager.getCameraCharacteristics(lensInfo.cameraId)
                openedCameraId = lensInfo.cameraId
                attachedSurfaceTexture = surfaceTexture
                activeLensInfo = lensInfo
                activeCharacteristics = chars
                activeFormat = lensInfo.primaryFormat

                cameraManager.openCamera(
                    lensInfo.cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (generation != openGeneration.get()) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            val tiers = buildTierCascade(lensInfo)
                            configureNextTier(camera, lensInfo, chars, surfaceTexture, tiers, 0, generation)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            Log.w(TAG, "Camera ${lensInfo.cameraId} disconnected")
                            if (generation == openGeneration.get()) {
                                closeCameraInternal()
                            } else {
                                runCatching { camera.close() }
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "Camera ${lensInfo.cameraId} error=$error")
                            if (generation == openGeneration.get()) {
                                closeCameraInternal()
                                onCameraError("Erro Camera2 (ID ${lensInfo.cameraId}, code=$error)")
                            } else {
                                runCatching { camera.close() }
                            }
                        }
                    },
                    cameraHandler
                )
            } catch (e: SecurityException) {
                closeCameraInternal()
                onCameraError("Permissão de câmera necessária para abrir ID ${lensInfo.cameraId}.")
            } catch (e: CameraAccessException) {
                closeCameraInternal()
                onCameraError("Não foi possível acessar câmera ${lensInfo.cameraId}: ${e.message}")
            } catch (e: IllegalArgumentException) {
                closeCameraInternal()
                onCameraError("Lente ${lensInfo.cameraId} rejeitada pelo firmware.")
            } catch (e: Throwable) {
                closeCameraInternal()
                onCameraError("Falha ao inicializar Camera2: ${e.message}")
            }
        }
    }

    private fun buildTierCascade(lensInfo: CameraLensInfo): List<SessionTier> = buildList {
        if (lensInfo.supportsRaw && lensInfo.maxRawSize != null) {
            add(SessionTier.RAW_WITH_HISTOGRAM)
            add(SessionTier.RAW_ONLY)
        }
        if (lensInfo.yuvSizes.isNotEmpty()) {
            add(SessionTier.YUV_MAX_WITH_HISTOGRAM)
            add(SessionTier.YUV_PREVIEW_ONLY)
        }
        if (lensInfo.jpegSizes.isNotEmpty()) {
            add(SessionTier.JPEG_FALLBACK)
        }
        add(SessionTier.PREVIEW_ONLY)
    }

    private fun configureNextTier(
        camera: CameraDevice,
        lensInfo: CameraLensInfo,
        chars: CameraCharacteristics,
        surfaceTexture: SurfaceTexture,
        tiers: List<SessionTier>,
        tierIndex: Int,
        generation: Long
    ) {
        if (generation != openGeneration.get() || cameraDevice !== camera) return
        if (tierIndex >= tiers.size) {
            onCameraError("Nenhuma combinação de streams Camera2 foi aceita pela HAL (ID ${lensInfo.cameraId}).")
            return
        }

        val tier = tiers[tierIndex]
        val executor = cameraExecutor ?: return

        releaseSessionSurfacesOnly()

        val captureSpec = resolveCaptureSpecForTier(tier, lensInfo)
        val targetAspect = captureSpec?.let { it.size.width.toFloat() / it.size.height.toFloat() } ?: (4f / 3f)
        val maxPreviewLongEdge = when (tier) {
            SessionTier.YUV_PREVIEW_ONLY, SessionTier.JPEG_FALLBACK, SessionTier.PREVIEW_ONLY -> 1280
            else -> 1440
        }

        activePreviewSize = choosePreviewSize(chars, targetAspect, maxPreviewLongEdge)
        surfaceTexture.setDefaultBufferSize(activePreviewSize.width, activePreviewSize.height)
        val newPreviewSurface = Surface(surfaceTexture)
        previewSurface = newPreviewSurface

        if (captureSpec != null) {
            activeFormat = captureSpec.burstFormat
            captureImageReader = ImageReader.newInstance(
                captureSpec.size.width,
                captureSpec.size.height,
                captureSpec.imageFormat,
                CAPTURE_READER_MAX_IMAGES
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        handleCapturedImage(image)
                    } finally {
                        runCatching { image.close() }
                    }
                }, imageHandler)
            }
        } else {
            activeFormat = BurstFormat.YUV_420_888
        }

        val wantsHistogram = tier == SessionTier.RAW_WITH_HISTOGRAM || tier == SessionTier.YUV_MAX_WITH_HISTOGRAM
        if (wantsHistogram) {
            val histSize = chooseHistogramSize(chars)
            if (histSize != null) {
                histogramImageReader = ImageReader.newInstance(
                    histSize.width,
                    histSize.height,
                    ImageFormat.YUV_420_888,
                    2
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                        try {
                            val now = System.currentTimeMillis()
                            if (!isBurstActive.get() && now - lastHistogramMs.get() >= HISTOGRAM_INTERVAL_MS) {
                                lastHistogramMs.set(now)
                                onHistogramUpdate(computeLumaHistogram(image))
                            }
                        } finally {
                            runCatching { image.close() }
                        }
                    }, imageHandler)
                }
            }
        }

        val surfaces = buildList {
            if (newPreviewSurface.isValid) add(newPreviewSurface)
            captureImageReader?.surface?.takeIf { it.isValid }?.let { add(it) }
            histogramImageReader?.surface?.takeIf { it.isValid }?.let { add(it) }
        }

        if (surfaces.isEmpty()) {
            configureNextTier(camera, lensInfo, chars, surfaceTexture, tiers, tierIndex + 1, generation)
            return
        }

        val outputConfigs = surfaces.map { OutputConfiguration(it) }
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (generation != openGeneration.get() || cameraDevice !== camera) {
                    runCatching { session.close() }
                    return
                }
                Log.i(
                    TAG,
                    "CameraCaptureSession configured on tier=$tier (preview=$activePreviewSize, capture=${captureSpec?.size}, format=$activeFormat)"
                )
                captureSession = session
                activeSessionHasHistogram = histogramImageReader != null
                emitTelemetry(
                    isCapturing = false,
                    progress = 0,
                    total = 0,
                    evBias = currentSettings.evCompensationStops
                )
                applyRepeatingPreviewRequest()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (generation != openGeneration.get() || cameraDevice !== camera) return
                Log.w(TAG, "Tier $tier failed configureStreams; advancing to fallback tier...")
                configureNextTier(camera, lensInfo, chars, surfaceTexture, tiers, tierIndex + 1, generation)
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputConfigs,
            executor,
            stateCallback
        )

        val preCheckSupported = runCatching {
            camera.isSessionConfigurationSupported(sessionConfig)
        }.getOrDefault(true)

        if (!preCheckSupported) {
            Log.i(TAG, "HAL reported tier $tier unsupported via isSessionConfigurationSupported; skipping.")
            configureNextTier(camera, lensInfo, chars, surfaceTexture, tiers, tierIndex + 1, generation)
            return
        }

        try {
            camera.createCaptureSession(sessionConfig)
        } catch (e: Throwable) {
            Log.w(TAG, "createCaptureSession threw on tier $tier: ${e.message}")
            configureNextTier(camera, lensInfo, chars, surfaceTexture, tiers, tierIndex + 1, generation)
        }
    }

    private data class CaptureStreamSpec(
        val imageFormat: Int,
        val burstFormat: BurstFormat,
        val size: Size
    )

    private fun resolveCaptureSpecForTier(tier: SessionTier, lensInfo: CameraLensInfo): CaptureStreamSpec? {
        return when (tier) {
            SessionTier.RAW_WITH_HISTOGRAM, SessionTier.RAW_ONLY -> {
                val raw = lensInfo.maxRawSize ?: return null
                CaptureStreamSpec(ImageFormat.RAW_SENSOR, BurstFormat.RAW_SENSOR, raw)
            }
            SessionTier.YUV_MAX_WITH_HISTOGRAM -> {
                val yuv = lensInfo.maxYuvSize ?: return null
                CaptureStreamSpec(ImageFormat.YUV_420_888, BurstFormat.YUV_420_888, yuv)
            }
            SessionTier.YUV_PREVIEW_ONLY -> {
                val yuv = lensInfo.yuvSizes
                    .filter { it.width <= 1920 && it.height <= 1440 }
                    .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: lensInfo.yuvSizes.lastOrNull()
                    ?: return null
                CaptureStreamSpec(ImageFormat.YUV_420_888, BurstFormat.YUV_420_888, yuv)
            }
            SessionTier.JPEG_FALLBACK -> {
                val jpeg = lensInfo.jpegSizes
                    .filter { it.width <= 4096 && it.height <= 3072 }
                    .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: lensInfo.jpegSizes.firstOrNull()
                    ?: return null
                CaptureStreamSpec(ImageFormat.JPEG, BurstFormat.JPEG, jpeg)
            }
            SessionTier.PREVIEW_ONLY -> null
        }
    }

    /**
     * Always sets CONTROL_AF_TRIGGER = IDLE in setRepeatingRequest (never START!).
     * Uses CONTROL_AF_MODE_CONTINUOUS_PICTURE normally, or CONTROL_AF_MODE_AUTO + regions during
     * active tap-to-focus hold window.
     */
    private fun applyRepeatingPreviewRequest() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val preview = previewSurface?.takeIf { it.isValid } ?: return
        val chars = activeCharacteristics ?: return

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                if (activeSessionHasHistogram) {
                    histogramImageReader?.surface?.takeIf { it.isValid }?.let { addTarget(it) }
                }
                applyCommonControls(this, chars, currentSettings)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)

                if (isTouchFocusActive) {
                    touchAfRegions?.let {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_REGIONS, it)
                    }
                    touchAeRegions?.let {
                        set(CaptureRequest.CONTROL_AE_REGIONS, it)
                    }
                }
            }

            session.setRepeatingRequest(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        updateLiveTelemetryFromResult(result)
                    }
                },
                cameraHandler
            )
        } catch (e: Throwable) {
            Log.w(TAG, "applyRepeatingPreviewRequest failed: ${e.message}")
        }
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        settings: CaptureSettings
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        )

        if (settings.mode == CaptureMode.PRO_MANUAL && activeLensInfo?.supportsManualSensor == true) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val clampedIso = isoRange?.clamp(settings.manualIso) ?: settings.manualIso
            val clampedExp = expRange?.clamp(settings.manualExposureNs) ?: settings.manualExposureNs
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, settings.aeAfLocked)

            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            if (evRange != null && evStep != null && evStep.toFloat() > 0f) {
                val steps = (settings.evCompensationStops / evStep.toFloat()).roundToInt()
                    .coerceIn(evRange.lower, evRange.upper)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
            }
        }

        applyZoom(builder, chars, settings.zoomRatio)
    }

    private fun applyZoom(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        zoomRatio: Float
    ) {
        val clampedZoom = zoomRatio.coerceAtLeast(1.0f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zoomRange != null) {
                builder.set(
                    CaptureRequest.CONTROL_ZOOM_RATIO,
                    clampedZoom.coerceIn(zoomRange.lower, zoomRange.upper)
                )
                return
            }
        }
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
        val z = clampedZoom.coerceIn(1.0f, maxDigital)
        val cropW = (activeRect.width() / z).roundToInt()
        val cropH = (activeRect.height() / z).roundToInt()
        val left = (activeRect.width() - cropW) / 2
        val top = (activeRect.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    /**
     * Proper 3-step Camera2 Tap-to-Focus with accurate coordinate mapping accounting for:
     * - SENSOR_ORIENTATION (0 / 90 / 180 / 270)
     * - Front-camera horizontal mirroring
     * - Active zoomRatio (maps inside zoomed visible crop region of activeArray)
     * - ~12% MeteringRectangle weight=1000 respecting CONTROL_MAX_REGIONS_AF/AE
     * - Automatic return to CONTROL_AF_MODE_CONTINUOUS_PICTURE after 4 seconds (unless lockAeAf == true)
     */
    fun triggerTouchFocus(
        normX: Float,
        normY: Float,
        lockAeAf: Boolean,
        viewWidth: Int = 0,
        viewHeight: Int = 0
    ) {
        cameraHandler?.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val preview = previewSurface?.takeIf { it.isValid } ?: return@post
            val chars = activeCharacteristics ?: return@post
            val lensInfo = activeLensInfo ?: return@post
            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            if (isBurstActive.get()) return@post

            val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAfRegions <= 0 && maxAeRegions <= 0) return@post

            val meteringRect = buildTouchMeteringRect(
                normX = normX,
                normY = normY,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                activeRect = activeRect,
                sensorOrientation = lensInfo.sensorOrientation,
                isFrontCamera = lensInfo.facing == LensFacing.FRONT,
                zoomRatio = currentSettings.zoomRatio
            )

            try {
                // Cancel any pending auto-reset timer from a previous tap
                pendingTouchAfResetRunnable?.let { cameraHandler?.removeCallbacks(it) }
                pendingTouchAfResetRunnable = null

                // Step 1: Single capture with AF_TRIGGER_CANCEL to reset prior focus state
                val cancelBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(preview)
                    applyCommonControls(this, chars, currentSettings)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                }
                session.capture(cancelBuilder.build(), null, cameraHandler)

                // Step 2: Update repeating request with AUTO + regions + TRIGGER_IDLE (never START in repeating!)
                isTouchFocusActive = true
                touchAfRegions = if (maxAfRegions > 0) arrayOf(meteringRect) else null
                touchAeRegions = if (maxAeRegions > 0) arrayOf(meteringRect) else null
                applyRepeatingPreviewRequest()

                // Step 3: Single capture with AF_TRIGGER_START (+ AE precapture trigger)
                val startBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(preview)
                    applyCommonControls(this, chars, currentSettings.copy(aeAfLocked = lockAeAf))
                    if (maxAfRegions > 0) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    if (maxAeRegions > 0) {
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                        set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }
                }
                session.capture(startBuilder.build(), null, cameraHandler)

                Log.i(
                    TAG,
                    "TouchAF triggered: norm=(%.2f,%.2f) zoom=%.2fx rect=%s lock=%b".format(
                        normX, normY, currentSettings.zoomRatio, meteringRect.rect.toShortString(), lockAeAf
                    )
                )

                // Step 4: Return smoothly to CONTINUOUS_PICTURE after 4s unless AE/AF lock was requested
                if (!lockAeAf) {
                    val resetRunnable = Runnable {
                        if (!isBurstActive.get() && isTouchFocusActive && !currentSettings.aeAfLocked) {
                            clearTouchFocusState(sendCancel = true)
                            applyRepeatingPreviewRequest()
                        }
                    }
                    pendingTouchAfResetRunnable = resetRunnable
                    cameraHandler?.postDelayed(resetRunnable, TOUCH_AF_AUTO_RESET_MS)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "triggerTouchFocus failed: ${e.message}")
            }
        }
    }

    private fun buildTouchMeteringRect(
        normX: Float,
        normY: Float,
        viewWidth: Int,
        viewHeight: Int,
        activeRect: Rect,
        sensorOrientation: Int,
        isFrontCamera: Boolean,
        zoomRatio: Float
    ): MeteringRectangle {
        val rawU = normX.coerceIn(0f, 1f)
        val rawV = normY.coerceIn(0f, 1f)

        // Account for front camera horizontal mirroring on screen
        val uScreen = if (isFrontCamera) (1f - rawU) else rawU
        val vScreen = rawV

        // Visible zoomed sub-rect inside SENSOR_INFO_ACTIVE_ARRAY_SIZE
        val safeZoom = zoomRatio.coerceAtLeast(1.0f)
        val visibleSensorW = (activeRect.width() / safeZoom).coerceAtLeast(64f)
        val visibleSensorH = (activeRect.height() / safeZoom).coerceAtLeast(64f)
        var visibleLeft = (activeRect.width() - visibleSensorW) * 0.5f
        var visibleTop = (activeRect.height() - visibleSensorH) * 0.5f
        var effectiveW = visibleSensorW
        var effectiveH = visibleSensorH

        // Adjust for centerCrop aspect ratio mismatch between TextureView container and sensor
        if (viewWidth > 0 && viewHeight > 0) {
            val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
            val rotatedSensorAspect = if (sensorOrientation == 90 || sensorOrientation == 270) {
                visibleSensorH / visibleSensorW
            } else {
                visibleSensorW / visibleSensorH
            }
            if (abs(viewAspect - rotatedSensorAspect) > 0.02f) {
                if (viewAspect > rotatedSensorAspect) {
                    // View is wider -> vertical sensor axis is cropped
                    val scale = rotatedSensorAspect / viewAspect
                    if (sensorOrientation == 90 || sensorOrientation == 270) {
                        val newW = visibleSensorW * scale
                        visibleLeft += (visibleSensorW - newW) * 0.5f
                        effectiveW = newW
                    } else {
                        val newH = visibleSensorH * scale
                        visibleTop += (visibleSensorH - newH) * 0.5f
                        effectiveH = newH
                    }
                } else {
                    // View is taller -> horizontal sensor axis is cropped
                    val scale = viewAspect / rotatedSensorAspect
                    if (sensorOrientation == 90 || sensorOrientation == 270) {
                        val newH = visibleSensorH * scale
                        visibleTop += (visibleSensorH - newH) * 0.5f
                        effectiveH = newH
                    } else {
                        val newW = visibleSensorW * scale
                        visibleLeft += (visibleSensorW - newW) * 0.5f
                        effectiveW = newW
                    }
                }
            }
        }

        // Map portrait screen (uScreen, vScreen) -> sensor-native normalized (sx, sy)
        val (sx, sy) = when ((sensorOrientation + 360) % 360) {
            90 -> vScreen to (1f - uScreen)
            180 -> (1f - uScreen) to (1f - vScreen)
            270 -> (1f - vScreen) to uScreen
            else -> uScreen to vScreen
        }

        val centerX = (visibleLeft + sx * effectiveW).roundToInt()
        val centerY = (visibleTop + sy * effectiveH).roundToInt()
        // ~12% of visible zoomed area
        val halfW = (effectiveW * 0.06f).roundToInt().coerceAtLeast(32)
        val halfH = (effectiveH * 0.06f).roundToInt().coerceAtLeast(32)

        val rect = Rect(
            (centerX - halfW).coerceIn(activeRect.left, activeRect.right - 2),
            (centerY - halfH).coerceIn(activeRect.top, activeRect.bottom - 2),
            (centerX + halfW).coerceIn(activeRect.left + 2, activeRect.right),
            (centerY + halfH).coerceIn(activeRect.top + 2, activeRect.bottom)
        )
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private fun clearTouchFocusState(sendCancel: Boolean) {
        pendingTouchAfResetRunnable?.let { cameraHandler?.removeCallbacks(it) }
        pendingTouchAfResetRunnable = null
        isTouchFocusActive = false
        touchAfRegions = null
        touchAeRegions = null

        if (sendCancel) {
            val camera = cameraDevice
            val session = captureSession
            val preview = previewSurface?.takeIf { it.isValid }
            val chars = activeCharacteristics
            if (camera != null && session != null && preview != null && chars != null) {
                runCatching {
                    val cancelBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                        applyCommonControls(this, chars, currentSettings)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    }
                    session.capture(cancelBuilder.build(), null, cameraHandler)
                }
            }
        }
    }

    fun captureBurst(
        settings: CaptureSettings,
        onProgress: (captured: Int, total: Int) -> Unit,
        onBurstComplete: (BurstSessionPayload) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isBurstActive.compareAndSet(false, true)) {
            onError("Rajada já em andamento.")
            return
        }

        val handler = cameraHandler
        if (handler == null || cameraThread?.isAlive != true) {
            isBurstActive.set(false)
            NativePipelineBridge.setCapturePriority(false)
            onError("Thread de captura da câmera indisponível.")
            return
        }

        // Cooperatively pause background C++ nice+8 workers while the Camera2 burst is capturing
        NativePipelineBridge.setCapturePriority(true)

        val posted = handler.post {
            val camera = cameraDevice
            val session = captureSession
            val captureSurface = captureImageReader?.surface?.takeIf { it.isValid }
            val lensInfo = activeLensInfo
            val chars = activeCharacteristics

            if (camera == null || session == null || captureSurface == null || lensInfo == null || chars == null) {
                isBurstActive.set(false)
                NativePipelineBridge.setCapturePriority(false)
                onError("Stream de captura indisponível nesta câmera.")
                return@post
            }

            runPreCaptureAfLock(
                camera = camera,
                session = session,
                chars = chars,
                onReady = {
                    executeBurstRequests(
                        camera = camera,
                        session = session,
                        captureSurface = captureSurface,
                        lensInfo = lensInfo,
                        chars = chars,
                        settings = settings,
                        onProgress = onProgress,
                        onBurstComplete = onBurstComplete,
                        onError = onError
                    )
                }
            )
        }
        if (!posted) {
            isBurstActive.set(false)
            NativePipelineBridge.setCapturePriority(false)
            onError("Falha ao agendar rajada na thread da câmera.")
        }
    }

    private fun runPreCaptureAfLock(
        camera: CameraDevice,
        session: CameraCaptureSession,
        chars: CameraCharacteristics,
        onReady: () -> Unit
    ) {
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val availAfModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
        val hasAutofocus = minFocusDist > 0f && (
            availAfModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ||
                availAfModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)
            )
        val preview = previewSurface?.takeIf { it.isValid }

        if (!hasAutofocus || preview == null) {
            onReady()
            return
        }

        val afNow = latestAfStateCode
        val lensNow = latestLensStateCode
        val alreadyFocused = afNow == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            (afNow == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED && lensNow == CaptureResult.LENS_STATE_STATIONARY)

        try {
            // If already FOCUSED_LOCKED (e.g. from tap-to-focus), fire burst immediately with zero delay!
            if (alreadyFocused) {
                if (afNow != CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                    val lockBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                        applyCommonControls(this, chars, currentSettings)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(lockBuilder.build(), null, cameraHandler)
                }
                Log.i(
                    TAG,
                    "PreCaptureAF: imediato (${afStateToName(afNow)}) | focusDist=$latestFocusDistance | lens=${lensStateToName(lensNow)}"
                )
                onReady()
                return
            }

            // Otherwise trigger AF and wait up to 350 ms max
            val lockBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                applyCommonControls(this, chars, currentSettings)
                if (isTouchFocusActive && touchAfRegions != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_REGIONS, touchAfRegions)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            session.capture(lockBuilder.build(), null, cameraHandler)

            Log.i(
                TAG,
                "PreCaptureAF: convergindo (estado=${afStateToName(afNow)}, timeout=${AF_LOCK_TIMEOUT_MS}ms)..."
            )
            var fired = false
            val proceedOnce: (String) -> Unit = { reason ->
                if (!fired) {
                    fired = true
                    pendingAfConvergeCallback = null
                    pendingAfTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                    pendingAfTimeoutRunnable = null
                    Log.i(
                        TAG,
                        "PreCaptureAF ($reason) | afState=${afStateToName(latestAfStateCode)} | focusDist=$latestFocusDistance"
                    )
                    onReady()
                }
            }

            pendingAfConvergeCallback = { afState, lensState ->
                val converged = (
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                    ) && lensState == CaptureResult.LENS_STATE_STATIONARY
                if (converged) {
                    proceedOnce("converged")
                }
            }

            val timeoutRunnable = Runnable {
                proceedOnce("timeout_${AF_LOCK_TIMEOUT_MS}ms")
            }
            pendingAfTimeoutRunnable = timeoutRunnable
            cameraHandler?.postDelayed(timeoutRunnable, AF_LOCK_TIMEOUT_MS)
        } catch (e: Throwable) {
            Log.w(TAG, "PreCaptureAF falhou (${e.message}), prosseguindo com rajada")
            pendingAfConvergeCallback = null
            pendingAfTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
            pendingAfTimeoutRunnable = null
            onReady()
        }
    }

    private fun unlockAfAndResumePreview() {
        if (!currentSettings.aeAfLocked) {
            clearTouchFocusState(sendCancel = true)
        }
        applyRepeatingPreviewRequest()
    }

    private fun executeBurstRequests(
        camera: CameraDevice,
        session: CameraCaptureSession,
        captureSurface: Surface,
        lensInfo: CameraLensInfo,
        chars: CameraCharacteristics,
        settings: CaptureSettings,
        onProgress: (captured: Int, total: Int) -> Unit,
        onBurstComplete: (BurstSessionPayload) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val capturedAfStateName = afStateToName(latestAfStateCode)
            val capturedLensStateName = lensStateToName(latestLensStateCode)
            val capturedFocusDist = latestFocusDistance

            Log.i(
                TAG,
                "BurstStart | mode=${settings.mode} | zoom=${settings.zoomRatio}x | " +
                    "afState=$capturedAfStateName | lensFocusDistance=$capturedFocusDist | lensState=$capturedLensStateName"
            )

            val isLowRam = detectIsLowRamDevice()
            val burstPlan = ExposurePlanner.planBurst(
                mode = settings.mode,
                requestedFrameCount = settings.burstFrameCount,
                userEvStops = settings.evCompensationStops,
                currentIso = latestIso,
                currentExposureNs = latestExposureNs,
                format = activeFormat,
                isoRange = lensInfo.isoRange,
                exposureRangeNs = lensInfo.exposureRangeNs,
                evRange = lensInfo.evRange,
                evStep = lensInfo.evStep,
                isLowRamDevice = isLowRam,
                manualIso = settings.manualIso,
                manualExposureNs = settings.manualExposureNs
            )

            val computedJpegOrientation = OrientationHelper.computeJpegOrientation(
                sensorOrientation = lensInfo.sensorOrientation,
                deviceDegrees = orientationTracker.currentDeviceDegrees,
                facing = lensInfo.facing
            )

            val burstStartElapsedMs = SystemClock.elapsedRealtime()
            val collector = BurstCollector(
                sessionId = UUID.randomUUID().toString().take(8),
                createdAtMs = System.currentTimeMillis(),
                burstStartElapsedMs = burstStartElapsedMs,
                lensInfo = lensInfo,
                characteristics = chars,
                format = activeFormat,
                settings = settings,
                burstPlan = burstPlan,
                jpegOrientation = computedJpegOrientation,
                afStateName = capturedAfStateName,
                lensFocusDistance = capturedFocusDist,
                lensStateName = capturedLensStateName,
                onProgress = { count, total ->
                    onProgress(count, total)
                    emitTelemetry(isCapturing = true, progress = count, total = total, evBias = burstPlan.targetEvBiasStops)
                },
                onComplete = { payload ->
                    pendingBurstCollector = null
                    isBurstActive.set(false)
                    // Resume background C++ workers immediately now that all burst frames are copied
                    NativePipelineBridge.setCapturePriority(false)
                    emitTelemetry(isCapturing = false, progress = 0, total = 0, evBias = burstPlan.targetEvBiasStops)
                    onBurstComplete(payload)
                    unlockAfAndResumePreview()
                }
            )
            pendingBurstCollector = collector

            val requests = (0 until burstPlan.frameCount).map {
                buildBurstCaptureRequest(camera, captureSurface, chars, settings, burstPlan, computedJpegOrientation)
            }

            emitTelemetry(isCapturing = true, progress = 0, total = burstPlan.frameCount, evBias = burstPlan.targetEvBiasStops)

            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        collector.onCaptureResult(result)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        collector.onFrameDropped()
                    }
                },
                cameraHandler
            )
        } catch (e: Throwable) {
            pendingBurstCollector = null
            isBurstActive.set(false)
            NativePipelineBridge.setCapturePriority(false)
            unlockAfAndResumePreview()
            onError("Falha ao disparar rajada Camera2: ${e.message}")
        }
    }

    private fun buildBurstCaptureRequest(
        camera: CameraDevice,
        captureSurface: Surface,
        chars: CameraCharacteristics,
        settings: CaptureSettings,
        plan: BurstPlan,
        jpegOrientation: Int
    ): CaptureRequest {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(captureSurface)
        previewSurface?.takeIf { it.isValid }?.let { builder.addTarget(it) }

        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (isTouchFocusActive && touchAfRegions != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, touchAfRegions)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)

        if (plan.useManualExposure && activeLensInfo?.supportsManualSensor == true) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, plan.targetIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.targetExposureNs)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, plan.aeCompensationSteps)
        }

        val availEdge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet()
        if (availEdge.contains(CaptureRequest.EDGE_MODE_OFF)) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        }

        val availNr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet()
            ?: emptySet()
        when {
            availNr.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            availNr.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
        }

        if (activeFormat != BurstFormat.RAW_SENSOR) {
            val availTonemap = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet()
                ?: emptySet()
            if (availTonemap.contains(CaptureRequest.TONEMAP_MODE_FAST)) {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            }
            applyZoom(builder, chars, settings.zoomRatio)
        } else {
            // Keep preview zoomed during RAW burst capture (RAW itself is cropped Bayer-pure in C++)
            applyZoom(builder, chars, settings.zoomRatio)
        }

        if (activeFormat == BurstFormat.JPEG) {
            builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
        }

        val shadingModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            ?.toSet() ?: emptySet()
        if (shadingModes.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        }

        return builder.build()
    }

    /**
     * Lane 1 (FireRAW-ImageReader @ URGENT_DISPLAY): strictly copies the RAW/YUV/JPEG plane buffers
     * into memory and returns immediately so image.close() runs with zero JNI and zero disk I/O.
     * Frame sharpness scoring is deferred to the background native/disk-spill lanes.
     */
    private fun handleCapturedImage(image: Image) {
        val collector = pendingBurstCollector ?: return
        val timestamp = image.timestamp
        val width = image.width
        val height = image.height

        when (image.format) {
            ImageFormat.RAW_SENSOR -> {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                val rowStride = plane.rowStride
                collector.onImageCopied(
                    timestampNs = timestamp,
                    format = BurstFormat.RAW_SENSOR,
                    width = width,
                    height = height,
                    rowStride = rowStride,
                    primaryBuffer = bytes,
                    uPlane = null,
                    vPlane = null,
                    uvPixelStride = 1,
                    uvRowStride = 0,
                    sharpnessScore = -1.0
                )
            }
            ImageFormat.YUV_420_888 -> if (image.planes.size >= 3) {
                val yPlane = image.planes[0]
                val uPlane = image.planes[1]
                val vPlane = image.planes[2]

                val yBytes = ByteArray(yPlane.buffer.remaining()).also { yPlane.buffer.get(it) }
                val uBytes = ByteArray(uPlane.buffer.remaining()).also { uPlane.buffer.get(it) }
                val vBytes = ByteArray(vPlane.buffer.remaining()).also { vPlane.buffer.get(it) }

                collector.onImageCopied(
                    timestampNs = timestamp,
                    format = BurstFormat.YUV_420_888,
                    width = width,
                    height = height,
                    rowStride = yPlane.rowStride,
                    primaryBuffer = yBytes,
                    uPlane = uBytes,
                    vPlane = vBytes,
                    uvPixelStride = uPlane.pixelStride,
                    uvRowStride = uPlane.rowStride,
                    sharpnessScore = -1.0
                )
            }
            ImageFormat.JPEG -> {
                val plane = image.planes[0]
                val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
                collector.onImageCopied(
                    timestampNs = timestamp,
                    format = BurstFormat.JPEG,
                    width = width,
                    height = height,
                    rowStride = bytes.size,
                    primaryBuffer = bytes,
                    uPlane = null,
                    vPlane = null,
                    uvPixelStride = 1,
                    uvRowStride = 0,
                    sharpnessScore = bytes.size.toDouble()
                )
            }
        }
    }

    private fun computeLumaHistogram(image: Image): HistogramData {
        val yPlane = image.planes.firstOrNull() ?: return HistogramData()
        val buf = yPlane.buffer
        val width = image.width
        val height = image.height
        val rowStride = yPlane.rowStride
        val counts = IntArray(64)
        var total = 0
        var highlightClip = 0
        var shadowClip = 0

        val rowStep = max(2, height / 60)
        val colStep = max(2, width / 80)

        var y = 0
        while (y < height) {
            val rowOffset = y * rowStride
            var x = 0
            while (x < width) {
                val idx = rowOffset + x
                if (idx < buf.limit()) {
                    val luma = buf.get(idx).toInt() and 0xFF
                    counts[luma ushr 2]++
                    if (luma >= 248) highlightClip++
                    if (luma <= 7) shadowClip++
                    total++
                }
                x += colStep
            }
            y += rowStep
        }

        if (total == 0) return HistogramData()
        val peak = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
        val normalized = counts.map { (it.toFloat() / peak.toFloat()).coerceIn(0f, 1f) }
        return HistogramData(
            bins = normalized,
            highlightClipPercent = (highlightClip * 100f) / total,
            shadowClipPercent = (shadowClip * 100f) / total
        )
    }

    private fun updateLiveTelemetryFromResult(result: TotalCaptureResult) {
        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { latestIso = it }
        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { latestExposureNs = it }
        result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { latestFocusDistance = it }

        val afCode = result.get(CaptureResult.CONTROL_AF_STATE) ?: CaptureResult.CONTROL_AF_STATE_INACTIVE
        val lensCode = result.get(CaptureResult.LENS_STATE) ?: CaptureResult.LENS_STATE_STATIONARY
        latestAfStateCode = afCode
        latestLensStateCode = lensCode

        pendingAfConvergeCallback?.invoke(afCode, lensCode)

        latestAfState = when (afCode) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "AF OK"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "AF..."
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "AF!"
            else -> "AF"
        }

        latestAeState = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
            CaptureResult.CONTROL_AE_STATE_CONVERGED -> "AE OK"
            CaptureResult.CONTROL_AE_STATE_LOCKED -> "AE LOCK"
            CaptureResult.CONTROL_AE_STATE_SEARCHING -> "AE..."
            else -> "AE"
        }

        if (!isBurstActive.get()) {
            emitTelemetry(
                isCapturing = false,
                progress = 0,
                total = 0,
                evBias = currentSettings.evCompensationStops
            )
        }
    }

    private fun afStateToName(state: Int): String = when (state) {
        CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
        CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
        else -> "UNKNOWN($state)"
    }

    private fun lensStateToName(state: Int): String = when (state) {
        CaptureResult.LENS_STATE_STATIONARY -> "STATIONARY"
        CaptureResult.LENS_STATE_MOVING -> "MOVING"
        else -> "UNKNOWN($state)"
    }

    private fun emitTelemetry(
        isCapturing: Boolean,
        progress: Int,
        total: Int,
        evBias: Float
    ) {
        onTelemetryUpdate(
            LiveTelemetry(
                activeFormat = activeFormat,
                iso = latestIso,
                exposureTimeNs = latestExposureNs,
                focusDistanceDiopters = latestFocusDistance,
                afStateLabel = latestAfState,
                afStateCode = latestAfStateCode,
                aeStateLabel = latestAeState,
                evBiasAppliedStops = evBias,
                isCapturingBurst = isCapturing,
                burstProgressFrames = progress,
                burstTotalFrames = total
            )
        )
    }

    private fun choosePreviewSize(
        chars: CameraCharacteristics,
        targetAspect: Float,
        maxLongEdge: Int
    ): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1280, 960)
        val candidates = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 960)
        val bounded = candidates.filter { it.width <= maxLongEdge && it.height <= 1080 }
            .ifEmpty { candidates.toList() }

        return bounded.sortedByDescending { size ->
            val aspect = size.width.toFloat() / size.height.toFloat()
            val aspectDiff = abs(aspect - targetAspect)
            val area = min(size.width * size.height, maxLongEdge * 1080)
            if (aspectDiff < 0.08f) area + 10_000_000 else area
        }.firstOrNull() ?: Size(1280, 960)
    }

    private fun chooseHistogramSize(chars: CameraCharacteristics): Size? {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return null
        return yuvSizes
            .filter { it.width in 160..640 && it.height in 120..480 }
            .minByOrNull { it.width * it.height }
            ?: yuvSizes.minByOrNull { it.width * it.height }
    }

    private fun detectIsLowRamDevice(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        return totalGb <= 4.6
    }

    private fun releaseSessionSurfacesOnly() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { captureImageReader?.close() }
        captureImageReader = null
        runCatching { histogramImageReader?.close() }
        histogramImageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        activeSessionHasHistogram = false
    }

    private fun closeCameraInternal() {
        pendingAfConvergeCallback = null
        pendingAfTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        pendingAfTimeoutRunnable = null
        pendingTouchAfResetRunnable?.let { cameraHandler?.removeCallbacks(it) }
        pendingTouchAfResetRunnable = null
        isTouchFocusActive = false
        touchAfRegions = null
        touchAeRegions = null

        // Strict teardown order: stopRepeating -> CaptureSession -> CameraDevice -> ImageReaders & Surface
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        runCatching { captureImageReader?.close() }
        captureImageReader = null
        runCatching { histogramImageReader?.close() }
        histogramImageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null

        activeSessionHasHistogram = false
        openedCameraId = null
        attachedSurfaceTexture = null
        pendingBurstCollector = null
        isBurstActive.set(false)
        NativePipelineBridge.setCapturePriority(false)
    }

    private class BurstCollector(
        private val sessionId: String,
        private val createdAtMs: Long,
        private val burstStartElapsedMs: Long,
        private val lensInfo: CameraLensInfo,
        private val characteristics: CameraCharacteristics,
        private val format: BurstFormat,
        private val settings: CaptureSettings,
        private val burstPlan: BurstPlan,
        private val jpegOrientation: Int,
        private val afStateName: String,
        private val lensFocusDistance: Float,
        private val lensStateName: String,
        private val onProgress: (Int, Int) -> Unit,
        private val onComplete: (BurstSessionPayload) -> Unit
    ) {
        private val lock = Any()
        private val resultsByTs = ConcurrentHashMap<Long, TotalCaptureResult>()
        private val buffersByTs = ConcurrentHashMap<Long, CopiedFrame>()
        private val orderedFrames = mutableListOf<BurstFramePayload>()
        private var droppedCount = 0
        private var completed = false

        private data class CopiedFrame(
            val timestampNs: Long,
            val format: BurstFormat,
            val width: Int,
            val height: Int,
            val rowStride: Int,
            val primaryBuffer: ByteArray,
            val uPlane: ByteArray?,
            val vPlane: ByteArray?,
            val uvPixelStride: Int,
            val uvRowStride: Int,
            val sharpnessScore: Double
        )

        fun onCaptureResult(result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            synchronized(lock) {
                if (completed) return
                resultsByTs[ts] = result
                tryPair(ts)
            }
        }

        fun onImageCopied(
            timestampNs: Long,
            format: BurstFormat,
            width: Int,
            height: Int,
            rowStride: Int,
            primaryBuffer: ByteArray,
            uPlane: ByteArray?,
            vPlane: ByteArray?,
            uvPixelStride: Int,
            uvRowStride: Int,
            sharpnessScore: Double
        ) {
            synchronized(lock) {
                if (completed) return
                buffersByTs[timestampNs] = CopiedFrame(
                    timestampNs = timestampNs,
                    format = format,
                    width = width,
                    height = height,
                    rowStride = rowStride,
                    primaryBuffer = primaryBuffer,
                    uPlane = uPlane,
                    vPlane = vPlane,
                    uvPixelStride = uvPixelStride,
                    uvRowStride = uvRowStride,
                    sharpnessScore = sharpnessScore
                )
                tryPair(timestampNs)
            }
        }

        fun onFrameDropped() {
            synchronized(lock) {
                if (completed) return
                droppedCount++
                checkFinished()
            }
        }

        private fun tryPair(ts: Long) {
            val frame = buffersByTs[ts]
            val result = resultsByTs[ts]
            if (frame != null && result != null) {
                buffersByTs.remove(ts)
                resultsByTs.remove(ts)

                val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                    listOf(it.red, it.greenEven, it.greenOdd, it.blue)
                } ?: emptyList()

                val neutralPoint = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { arr ->
                    if (arr.size >= 3) arr.take(3).map { r -> r.toFloat().takeIf { it.isFinite() } ?: 0f }
                    else emptyList()
                } ?: emptyList()

                val dynamicBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { arr ->
                    if (arr.size >= 4) arr.take(4) else emptyList()
                }?.takeIf { it.size == 4 }
                    ?: lensInfo.blackLevelPattern.map { it.toFloat() }.takeIf { it.size == 4 }
                    ?: listOf(64f, 64f, 64f, 64f)

                val postRawBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100

                var lscArray: FloatArray? = null
                var lscCols = 0
                var lscRows = 0
                val lscObj = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
                if (lscObj != null && lscObj.columnCount >= 2 && lscObj.rowCount >= 2) {
                    val count = lscObj.gainFactorCount
                    if (count == lscObj.columnCount * lscObj.rowCount * 4) {
                        val factors = FloatArray(count)
                        lscObj.copyGainFactors(factors, 0)
                        lscArray = factors
                        lscCols = lscObj.columnCount
                        lscRows = lscObj.rowCount
                    }
                }

                orderedFrames.add(
                    BurstFramePayload(
                        index = orderedFrames.size,
                        format = frame.format,
                        width = frame.width,
                        height = frame.height,
                        rowStrideBytes = frame.rowStride,
                        timestampNs = ts,
                        primaryBuffer = frame.primaryBuffer,
                        uPlane = frame.uPlane,
                        vPlane = frame.vPlane,
                        uvPixelStride = frame.uvPixelStride,
                        uvRowStride = frame.uvRowStride,
                        sharpnessScore = frame.sharpnessScore,
                        iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                        exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                        focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                        awbGains = gains,
                        neutralColorPoint = neutralPoint,
                        dynamicBlackLevel = dynamicBl,
                        postRawSensitivityBoost = postRawBoost,
                        lscMap = lscArray,
                        lscCols = lscCols,
                        lscRows = lscRows,
                        captureResult = result
                    )
                )
                onProgress(orderedFrames.size, burstPlan.frameCount)
                checkFinished()
            }
        }

        private fun checkFinished() {
            if (completed) return
            if (orderedFrames.size + droppedCount >= burstPlan.frameCount) {
                completed = true
                val copyElapsedMs = (SystemClock.elapsedRealtime() - burstStartElapsedMs).coerceAtLeast(0L)
                val payload = BurstSessionPayload(
                    sessionId = sessionId,
                    createdAtMs = createdAtMs,
                    cameraId = lensInfo.cameraId,
                    lensInfo = lensInfo,
                    characteristics = characteristics,
                    format = format,
                    mode = settings.mode,
                    colorProfile = settings.colorProfile,
                    uiColorProfile = settings.colorProfile,
                    queuedColorProfile = settings.colorProfile,
                    zoomRatio = settings.zoomRatio,
                    burstPlan = burstPlan,
                    saveRawDng = settings.saveRawDng,
                    mirrorFrontCamera = settings.mirrorFrontCamera,
                    debugMode = settings.debugMode,
                    hiRes2x = settings.hiRes2x,
                    jpegOrientation = jpegOrientation,
                    frames = orderedFrames.toList(),
                    afStateName = afStateName,
                    lensFocusDistance = lensFocusDistance,
                    lensStateName = lensStateName,
                    burstCopyDurationMs = copyElapsedMs
                )
                onComplete(payload)
            }
        }
    }
}
