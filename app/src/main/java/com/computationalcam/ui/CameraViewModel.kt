package com.computationalcam.ui

import android.app.Application
import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CaptureResult
import android.net.Uri
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.computationalcam.camera.AuxiliaryProbeResult
import com.computationalcam.camera.Camera2Controller
import com.computationalcam.camera.Camera2DiagnosticsProbe
import com.computationalcam.camera.CameraLensInfo
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.CaptureSettings
import com.computationalcam.camera.ColorProfile
import com.computationalcam.camera.ExposurePlanner
import com.computationalcam.camera.HistogramData
import com.computationalcam.camera.LiveTelemetry
import com.computationalcam.pipeline.CameraPreferences
import com.computationalcam.pipeline.CaptureProcessingService
import com.computationalcam.pipeline.FireRawDispatchers
import com.computationalcam.pipeline.JobStatus
import com.computationalcam.pipeline.NativePipelineBridge
import com.computationalcam.pipeline.NativeRuntimeInfo
import com.computationalcam.pipeline.ProcessingJob
import com.computationalcam.pipeline.ProcessingQueueManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FocusReticleState(
    val normX: Float,
    val normY: Float,
    val locked: Boolean,
    val id: Long,
    val converged: Boolean = false
)

data class CameraUiState(
    val lenses: List<CameraLensInfo> = emptyList(),
    val selectedCameraId: String? = null,
    val auxProbeResults: List<AuxiliaryProbeResult> = emptyList(),
    val isProbingAux: Boolean = false,
    val isLoadingDiagnostics: Boolean = true,
    val nativeRuntimeInfo: NativeRuntimeInfo = NativePipelineBridge.getRuntimeInfo(),
    val settings: CaptureSettings = CaptureSettings(),
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val histogram: HistogramData = HistogramData(),
    val processingJobs: List<ProcessingJob> = emptyList(),
    val latestPhotoUri: Uri? = null,
    val pendingPreviewBitmap: Bitmap? = null,
    val focusReticle: FocusReticleState? = null,
    val statusBanner: String? = null,
    val hasCameraPermission: Boolean = false,
    val showEvControls: Boolean = false
) {
    val activeLens: CameraLensInfo?
        get() = lenses.firstOrNull { it.cameraId == selectedCameraId } ?: lenses.firstOrNull()
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val diagnosticsProbe = Camera2DiagnosticsProbe(application)
    private val preferences = CameraPreferences(application)

    private val _uiState = MutableStateFlow(
        CameraUiState(
            settings = CaptureSettings(
                burstFrameCount = preferences.burstFrameCount,
                saveRawDng = preferences.saveRawDng,
                mirrorFrontCamera = preferences.mirrorFrontCamera,
                debugMode = preferences.debugMode,
                showGrid = preferences.showGrid,
                colorProfile = preferences.colorProfile
            )
        )
    )
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private var currentSurfaceTexture: SurfaceTexture? = null
    private val notifiedFailedJobIds = mutableSetOf<String>()
    private val seenCompletedJobIds = mutableSetOf<String>()

    private val cameraController = Camera2Controller(
        context = application,
        onTelemetryUpdate = { telemetry ->
            _uiState.update { state ->
                val reticle = state.focusReticle
                val updatedReticle = if (
                    reticle != null &&
                    !reticle.converged &&
                    telemetry.afStateCode == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                ) {
                    reticle.copy(converged = true)
                } else {
                    reticle
                }
                state.copy(telemetry = telemetry, focusReticle = updatedReticle)
            }
        },
        onHistogramUpdate = { histogram ->
            _uiState.update { it.copy(histogram = histogram) }
        },
        onCameraError = { message ->
            showBanner(message)
        }
    )

    init {
        viewModelScope.launch(FireRawDispatchers.diskIoLane) {
            ProcessingQueueManager.cleanupOrphanedSpillDirs(application.cacheDir)
        }
        viewModelScope.launch {
            ProcessingQueueManager.jobs.collect { jobs ->
                var newlyCompletedUri: Uri? = null
                jobs.forEach { job ->
                    if (
                        job.status == JobStatus.COMPLETED &&
                        job.primaryPreviewUri != null &&
                        seenCompletedJobIds.add(job.sessionId)
                    ) {
                        newlyCompletedUri = job.primaryPreviewUri
                    }
                }
                val hasActiveWork = jobs.any {
                    it.status == JobStatus.QUEUED || it.status == JobStatus.PROCESSING
                }
                _uiState.update { state ->
                    val shouldClearPending = !hasActiveWork && !state.telemetry.isCapturingBurst
                    state.copy(
                        processingJobs = jobs,
                        latestPhotoUri = newlyCompletedUri ?: state.latestPhotoUri,
                        pendingPreviewBitmap = if (shouldClearPending) null else state.pendingPreviewBitmap
                    )
                }
                val newFailure = jobs.firstOrNull {
                    it.status == JobStatus.FAILED && notifiedFailedJobIds.add(it.sessionId)
                }
                if (newFailure != null) {
                    showBanner("Falha ao processar #${newFailure.sessionId}: ${newFailure.errorMessage ?: "Erro interno"}")
                }
            }
        }
        refreshLatestPhoto()
        refreshDiagnostics()
    }

    fun refreshLatestPhoto() {
        viewModelScope.launch {
            val latest = queryLatestFireRawPhotoUri()
            _uiState.update { it.copy(latestPhotoUri = latest) }
        }
    }

    private suspend fun queryLatestFireRawPhotoUri(): Uri? = withContext(FireRawDispatchers.diskIoLane) {
        runCatching {
            val resolver = getApplication<Application>().contentResolver
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.RELATIVE_PATH
            )
            val selection =
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?"
            val selectionArgs = arrayOf("Pictures/FireRAW%", "image/jpeg")
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"

            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val id = cursor.getLong(idIdx)
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    fun onPermissionChanged(granted: Boolean) {
        val wasGranted = _uiState.value.hasCameraPermission
        _uiState.update { it.copy(hasCameraPermission = granted) }
        if (granted) {
            if (_uiState.value.lenses.isEmpty() && !_uiState.value.isLoadingDiagnostics) {
                refreshDiagnostics()
            } else if (!wasGranted) {
                reopenActiveCameraIfAttached()
            }
        }
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingDiagnostics = true) }
            val standardLenses = diagnosticsProbe.inspectStandardCameras()
            val runtimeInfo = NativePipelineBridge.getRuntimeInfo()
            _uiState.update { state ->
                val keptSelected = state.selectedCameraId?.takeIf { id ->
                    standardLenses.any { it.cameraId == id }
                }
                val defaultId = keptSelected
                    ?: standardLenses.firstOrNull { it.cameraId == "0" }?.cameraId
                    ?: standardLenses.firstOrNull()?.cameraId
                state.copy(
                    lenses = standardLenses,
                    selectedCameraId = defaultId,
                    nativeRuntimeInfo = runtimeInfo,
                    isLoadingDiagnostics = false
                )
            }
            reopenActiveCameraIfAttached()
        }
    }

    fun probeAuxiliaryLenses(attemptDirectOpen: Boolean) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProbingAux = true) }
            val results = diagnosticsProbe.probeAuxiliaryCameras(
                candidateIds = listOf("2", "3", "4"),
                attemptDirectOpen = attemptDirectOpen
            )
            _uiState.update { state ->
                val discoveredExtras = results
                    .mapNotNull { it.lensInfo }
                    .filter { extra -> state.lenses.none { it.cameraId == extra.cameraId } }
                state.copy(
                    auxProbeResults = results,
                    lenses = state.lenses + discoveredExtras,
                    isProbingAux = false
                )
            }
            val foundCount = results.count { it.characteristicsReadable }
            showBanner("Sonda concluída: $foundCount ID(s) auxiliar(es) legível(is).")
        }
    }

    fun attachSurface(surfaceTexture: SurfaceTexture) {
        currentSurfaceTexture = surfaceTexture
        reopenActiveCameraIfAttached()
    }

    /**
     * Called on ON_PAUSE: safely closes session/device/readers without killing Camera2 background
     * threads or blocking the Main Thread, preventing black screen / hang on app resume.
     */
    fun onPauseCamera() {
        cameraController.pauseCamera()
    }

    /**
     * Called on ON_RESUME: reopens the active camera immediately using the already-available
     * TextureView SurfaceTexture (since onSurfaceTextureAvailable does not re-fire on resume).
     */
    fun onResumeCamera(surfaceTexture: SurfaceTexture? = null) {
        if (surfaceTexture != null) {
            currentSurfaceTexture = surfaceTexture
        }
        reopenActiveCameraIfAttached()
    }

    /**
     * Called when the TextureView surface is destroyed or ViewfinderScreen leaves composition.
     * Uses pauseCamera() (keeps background threads alive for fast re-open on return).
     */
    fun detachSurface() {
        currentSurfaceTexture = null
        cameraController.pauseCamera()
    }

    fun selectCamera(cameraId: String) {
        if (_uiState.value.selectedCameraId == cameraId) return
        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
                settings = it.settings.copy(zoomRatio = 1.0f, aeAfLocked = false),
                focusReticle = null
            )
        }
        reopenActiveCameraIfAttached()
    }

    fun switchFrontBackCamera() {
        val state = _uiState.value
        val current = state.activeLens ?: return
        val next = state.lenses.firstOrNull { it.facing != current.facing } ?: return
        selectCamera(next.cameraId)
    }

    fun onModeSelected(mode: CaptureMode) {
        val nextZoom = if (mode == CaptureMode.ZOOM_SR && _uiState.value.settings.zoomRatio < 2.0f) {
            2.0f
        } else {
            _uiState.value.settings.zoomRatio
        }
        updateSettings { it.copy(mode = mode, zoomRatio = nextZoom) }
        if (mode == CaptureMode.PRO_MANUAL) {
            _uiState.update { it.copy(showEvControls = true) }
        }
    }

    fun onZoomSelected(zoom: Float) {
        val nextMode = when {
            zoom >= 2.0f && _uiState.value.settings.mode == CaptureMode.NATURAL_1X -> CaptureMode.ZOOM_SR
            zoom < 2.0f && _uiState.value.settings.mode == CaptureMode.ZOOM_SR -> CaptureMode.NATURAL_1X
            else -> _uiState.value.settings.mode
        }
        updateSettings { it.copy(zoomRatio = zoom, mode = nextMode) }
    }

    fun onEvChanged(evStops: Float) {
        updateSettings { it.copy(evCompensationStops = evStops.coerceIn(-2.0f, 2.0f)) }
    }

    fun onManualIsoChanged(iso: Int) {
        updateSettings { it.copy(manualIso = iso.coerceIn(50, 6400)) }
    }

    fun onManualExposureChanged(exposureNs: Long) {
        updateSettings {
            it.copy(manualExposureNs = exposureNs.coerceIn(100_000L, ExposurePlanner.S5KJN1_MAX_SHUTTER_NS))
        }
    }

    fun onBurstCountChanged(count: Int) {
        val clamped = count.coerceIn(
            ExposurePlanner.MIN_BURST_FRAMES,
            ExposurePlanner.MAX_BURST_FRAMES
        )
        preferences.burstFrameCount = clamped
        updateSettings { it.copy(burstFrameCount = clamped) }
    }

    fun onColorProfileSelected(profile: ColorProfile) {
        preferences.colorProfile = profile
        updateSettings { it.copy(colorProfile = profile) }
    }

    fun cycleColorProfile() {
        val entries = ColorProfile.entries
        val currentIdx = entries.indexOf(_uiState.value.settings.colorProfile).coerceAtLeast(0)
        val next = entries[(currentIdx + 1) % entries.size]
        onColorProfileSelected(next)
        showBanner("Perfil de cor: ${next.label}")
    }

    fun toggleSaveDng() {
        val next = !_uiState.value.settings.saveRawDng
        preferences.saveRawDng = next
        updateSettings { it.copy(saveRawDng = next) }
    }

    fun toggleMirrorFrontCamera() {
        val next = !_uiState.value.settings.mirrorFrontCamera
        preferences.mirrorFrontCamera = next
        updateSettings { it.copy(mirrorFrontCamera = next) }
    }

    fun toggleDebugMode() {
        val next = !_uiState.value.settings.debugMode
        preferences.debugMode = next
        updateSettings { it.copy(debugMode = next) }
    }

    fun toggleHiRes2x() = updateSettings { it.copy(hiRes2x = !it.hiRes2x) }

    fun toggleGrid() {
        val next = !_uiState.value.settings.showGrid
        preferences.showGrid = next
        updateSettings { it.copy(showGrid = next) }
    }

    fun toggleAeAfLock() = updateSettings { it.copy(aeAfLocked = !it.aeAfLocked) }
    fun toggleEvControls() = _uiState.update { it.copy(showEvControls = !it.showEvControls) }

    fun onTapToFocus(
        normX: Float,
        normY: Float,
        lockAeAf: Boolean,
        viewWidth: Int = 0,
        viewHeight: Int = 0
    ) {
        val reticleId = System.currentTimeMillis()
        _uiState.update {
            it.copy(
                settings = it.settings.copy(aeAfLocked = lockAeAf),
                focusReticle = FocusReticleState(
                    normX = normX,
                    normY = normY,
                    locked = lockAeAf,
                    id = reticleId,
                    converged = false
                )
            )
        }
        cameraController.triggerTouchFocus(normX, normY, lockAeAf, viewWidth, viewHeight)

        if (!lockAeAf) {
            viewModelScope.launch {
                delay(4000L)
                _uiState.update { state ->
                    if (state.focusReticle?.id == reticleId) state.copy(focusReticle = null) else state
                }
            }
        }
    }

    fun triggerBurstCapture(quickPreview: Bitmap? = null) {
        val state = _uiState.value
        if (!state.hasCameraPermission) {
            showBanner("Permita o acesso à câmera para capturar.")
            return
        }
        if (state.telemetry.isCapturingBurst) return
        if (!ProcessingQueueManager.canAcceptMoreWork()) {
            showBanner("Fila cheia (máx. ${ProcessingQueueManager.MAX_PENDING_JOBS} fotos) — aguarde um instante.")
            return
        }

        // Immediately show lightweight preview thumbnail in gallery button while background pipeline runs
        if (quickPreview != null) {
            _uiState.update { it.copy(pendingPreviewBitmap = quickPreview) }
        }

        // Freeze an immutable snapshot of colorProfileId + zoomRatio at the exact shutter click instant
        val shutterSnapshot = state.settings.copy()
        android.util.Log.i(
            "FireRAW-ColorProof",
            "ShutterClick | uiColorProfile=${shutterSnapshot.colorProfile.name}(${shutterSnapshot.colorProfile.code}) | " +
                "zoom=${shutterSnapshot.zoomRatio}x | mode=${shutterSnapshot.mode.name}"
        )

        cameraController.captureBurst(
            settings = shutterSnapshot,
            onProgress = { _, _ -> },
            onBurstComplete = { payload ->
                // Lane 2 (FireRAW-DiskIoLane): disk-spill runs exclusively off Camera2 & Native lanes
                viewModelScope.launch(FireRawDispatchers.diskIoLane) {
                    val app = getApplication<Application>()
                    val enqueued = ProcessingQueueManager.enqueue(payload, app.cacheDir)
                    if (enqueued == null) {
                        showBanner("Fila cheia (máx. ${ProcessingQueueManager.MAX_PENDING_JOBS} fotos) — aguarde concluir.")
                        return@launch
                    }
                    CaptureProcessingService.startForQueuedWork(app)
                    val pendingCount = ProcessingQueueManager.activeOrPendingCount()
                    val queueSuffix = if (pendingCount > 1) " ($pendingCount na fila)" else ""
                    showBanner(
                        "Rajada #${payload.sessionId} (${payload.frames.size}f • ${payload.queuedColorProfile.label}) em processamento$queueSuffix."
                    )
                }
            },
            onError = { error ->
                if (ProcessingQueueManager.activeOrPendingCount() == 0) {
                    _uiState.update { it.copy(pendingPreviewBitmap = null) }
                }
                showBanner(error)
            }
        )
    }

    fun buildDiagnosticsJsonReport(): String {
        val s = _uiState.value
        return Camera2DiagnosticsProbe.buildDiagnosticsJson(
            lenses = s.lenses,
            auxProbes = s.auxProbeResults,
            nativeInfo = s.nativeRuntimeInfo
        )
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    private fun updateSettings(transform: (CaptureSettings) -> CaptureSettings) {
        _uiState.update { state ->
            val updated = transform(state.settings)
            cameraController.updateSettings(updated)
            state.copy(settings = updated)
        }
    }

    private fun reopenActiveCameraIfAttached() {
        val state = _uiState.value
        val surface = currentSurfaceTexture ?: return
        val lens = state.activeLens ?: return
        if (!state.hasCameraPermission) return
        cameraController.openCamera(lens, surface, state.settings)
    }

    private fun showBanner(message: String) {
        _uiState.update { it.copy(statusBanner = message) }
        viewModelScope.launch {
            delay(3600L)
            _uiState.update { state ->
                if (state.statusBanner == message) state.copy(statusBanner = null) else state
            }
        }
    }

    override fun onCleared() {
        cameraController.stopAndRelease()
        super.onCleared()
    }
}
