package com.computationalcam.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.util.Size
import android.view.TextureView
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Exposure
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.computationalcam.camera.BurstFormat
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.ColorProfile
import com.computationalcam.camera.ExposurePlanner
import com.computationalcam.camera.HistogramData
import com.computationalcam.pipeline.FireRawDispatchers
import com.computationalcam.pipeline.JobStatus
import com.computationalcam.pipeline.ProcessingJob
import com.example.R
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun ViewfinderScreen(
    uiState: CameraUiState,
    onPermissionChanged: (Boolean) -> Unit,
    onAttachSurface: (SurfaceTexture) -> Unit,
    onDetachSurface: () -> Unit,
    onPauseCamera: () -> Unit,
    onResumeCamera: (SurfaceTexture?) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenPhotoViewer: () -> Unit,
    onSelectCamera: (String) -> Unit,
    onSwitchFrontBack: () -> Unit,
    onModeSelected: (CaptureMode) -> Unit,
    onZoomSelected: (Float) -> Unit,
    onEvChanged: (Float) -> Unit,
    onManualIsoChanged: (Int) -> Unit,
    onManualExposureChanged: (Long) -> Unit,
    onBurstCountChanged: (Int) -> Unit,
    onColorProfileSelected: (ColorProfile) -> Unit,
    onCycleColorProfile: () -> Unit,
    onToggleSaveDng: () -> Unit,
    onToggleMirrorFrontCamera: () -> Unit,
    onToggleDebugMode: () -> Unit,
    onToggleHiRes2x: () -> Unit,
    onToggleGrid: () -> Unit,
    onToggleAeAfLock: () -> Unit,
    onToggleEvControls: () -> Unit,
    onTapToFocus: (normX: Float, normY: Float, lockAeAf: Boolean, viewWidth: Int, viewHeight: Int) -> Unit,
    onTriggerShutter: (quickPreview: Bitmap?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showSettingsSheet by remember { mutableStateOf(false) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        onPermissionChanged(granted)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* Optional notification channel permission for FGS */ }

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        onPermissionChanged(granted)
        if (!granted) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Lifecycle-safe Camera2 pause/resume: prevents black screen or freeze when switching apps / locking screen
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> onPauseCamera()
                Lifecycle.Event.ON_RESUME -> {
                    val availableSurface = textureViewRef
                        ?.takeIf { it.isAvailable }
                        ?.surfaceTexture
                    onResumeCamera(availableSurface)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    if (!uiState.hasCameraPermission) {
        CameraPermissionGate(
            onRequestPermission = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
            onOpenDiagnostics = onOpenDiagnostics
        )
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Full-bleed optical camera stage (4:3 sensor aspect centered)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .align(Alignment.Center),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(3f / 4f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { offset ->
                                val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                                onTapToFocus(nx, ny, false, size.width, size.height)
                            },
                            onLongPress = { offset ->
                                val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                                onTapToFocus(nx, ny, true, size.width, size.height)
                            }
                        )
                    }
            ) {
                CameraTextureHost(
                    colorProfile = uiState.settings.colorProfile,
                    onTextureViewCreated = { tv -> textureViewRef = tv },
                    onSurfaceReady = onAttachSurface,
                    onSurfaceDestroyed = {
                        textureViewRef = null
                        onDetachSurface()
                    }
                )

                if (uiState.settings.showGrid) {
                    RuleOfThirdsGridOverlay()
                }

                // Animated tap-to-focus & AE/AF lock reticle reacting to FOCUSED_LOCKED
                val reticle = uiState.focusReticle
                if (reticle != null) {
                    FocusReticleOverlay(
                        reticle = reticle,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        // Top Translucent Telemetry & Histogram HUD
        TopOpticalHud(
            uiState = uiState,
            onOpenDiagnostics = onOpenDiagnostics,
            onOpenSettings = { showSettingsSheet = true },
            onCycleColorProfile = onCycleColorProfile,
            onToggleSaveDng = onToggleSaveDng,
            onToggleDebugMode = onToggleDebugMode,
            onToggleHiRes2x = onToggleHiRes2x,
            onToggleAeAfLock = onToggleAeAfLock,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
        )

        // Discrete background processing queue pill + toast banners
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 104.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val activeOrLatestJob = uiState.processingJobs.firstOrNull()
            AnimatedVisibility(
                visible = activeOrLatestJob != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                if (activeOrLatestJob != null) {
                    ProcessingQueuePill(
                        job = activeOrLatestJob,
                        totalQueued = uiState.processingJobs.count {
                            it.status == JobStatus.QUEUED || it.status == JobStatus.PROCESSING
                        }
                    )
                }
            }

            AnimatedVisibility(
                visible = uiState.statusBanner != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                uiState.statusBanner?.let { msg ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        // Bottom Optical Control Deck
        BottomOpticalControlDeck(
            uiState = uiState,
            onSelectCamera = onSelectCamera,
            onSwitchFrontBack = onSwitchFrontBack,
            onModeSelected = onModeSelected,
            onZoomSelected = onZoomSelected,
            onEvChanged = onEvChanged,
            onManualIsoChanged = onManualIsoChanged,
            onManualExposureChanged = onManualExposureChanged,
            onToggleEvControls = onToggleEvControls,
            onOpenPhotoViewer = onOpenPhotoViewer,
            onTriggerShutter = {
                val quickThumb = captureQuickPreviewBitmap(textureViewRef, uiState.settings.colorProfile)
                onTriggerShutter(quickThumb)
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
        )
    }

    if (showSettingsSheet) {
        SettingsSheet(
            settings = uiState.settings,
            onBurstCountChanged = onBurstCountChanged,
            onColorProfileSelected = onColorProfileSelected,
            onToggleSaveDng = onToggleSaveDng,
            onToggleMirrorFrontCamera = onToggleMirrorFrontCamera,
            onToggleDebugMode = onToggleDebugMode,
            onToggleHiRes2x = onToggleHiRes2x,
            onToggleGrid = onToggleGrid,
            onDismiss = { showSettingsSheet = false }
        )
    }
}

@Composable
private fun CameraTextureHost(
    colorProfile: ColorProfile,
    onTextureViewCreated: (TextureView) -> Unit,
    onSurfaceReady: (SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit
) {
    val previewPaint = remember(colorProfile) { buildPreviewColorMatrixPaint(colorProfile) }

    DisposableEffect(Unit) {
        onDispose { onSurfaceDestroyed() }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                setLayerType(View.LAYER_TYPE_HARDWARE, previewPaint)
                onTextureViewCreated(this)
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                        onSurfaceReady(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        },
        update = { tv ->
            tv.setLayerType(View.LAYER_TYPE_HARDWARE, previewPaint)
        },
        modifier = Modifier.fillMaxSize()
    )
}

/**
 * Lightweight hardware ColorMatrix approximation so the live TextureView preview
 * visibly reflects the active C++ FireRAW color profile (especially P&B / Vívido / Natural)
 * without touching Camera2 ISP CONTROL_EFFECT_MODE or adding CPU frame copy overhead.
 */
private fun buildPreviewColorMatrixPaint(profile: ColorProfile): Paint? {
    if (profile == ColorProfile.NEUTRAL) return null
    val matrix = ColorMatrix()
    when (profile) {
        ColorProfile.NATURAL -> {
            matrix.setSaturation(1.05f)
            val c = 1.07f
            val t = -0.5f * (c - 1f) * 255f
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, t,
                        0f, c, 0f, 0f, t,
                        0f, 0f, c, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        ColorProfile.VIVID -> {
            matrix.setSaturation(1.18f)
            val c = 1.15f
            val t = -0.5f * (c - 1f) * 255f
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, t,
                        0f, c, 0f, 0f, t,
                        0f, 0f, c, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        ColorProfile.MONOCHROME -> {
            matrix.setSaturation(0f)
            val c = 1.16f
            val t = -0.5f * (c - 1f) * 255f
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        c, 0f, 0f, 0f, t,
                        0f, c, 0f, 0f, t,
                        0f, 0f, c, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        ColorProfile.NEUTRAL -> return null
    }
    return Paint().apply {
        colorFilter = ColorMatrixColorFilter(matrix)
    }
}

@Composable
private fun TopOpticalHud(
    uiState: CameraUiState,
    onOpenDiagnostics: () -> Unit,
    onOpenSettings: () -> Unit,
    onCycleColorProfile: () -> Unit,
    onToggleSaveDng: () -> Unit,
    onToggleDebugMode: () -> Unit,
    onToggleHiRes2x: () -> Unit,
    onToggleAeAfLock: () -> Unit,
    modifier: Modifier = Modifier
) {
    val telemetry = uiState.telemetry
    val isRaw = telemetry.activeFormat == BurstFormat.RAW_SENSOR

    Column(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xE6090B0E),
                        Color(0x99090B0E),
                        Color.Transparent
                    )
                )
            )
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Row 1: Telemetry badges + Live Histogram + Action Icons
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val formatTag = when (telemetry.activeFormat) {
                    BurstFormat.RAW_SENSOR -> "RAW"
                    BurstFormat.YUV_420_888 -> "YUV"
                    BurstFormat.JPEG -> "JPG"
                }
                Surface(
                    color = if (isRaw) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = formatTag,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isRaw) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }

                Text(
                    text = "ISO ${telemetry.iso}  ${ExposurePlanner.formatShutter(telemetry.exposureTimeNs)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                LiveHistogramWidget(
                    histogram = uiState.histogram,
                    modifier = Modifier
                        .width(78.dp)
                        .height(28.dp)
                )

                IconButton(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("open_diagnostics_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.DeveloperBoard,
                        contentDescription = stringResource(R.string.open_diagnostics_cd),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }

                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("open_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = stringResource(R.string.open_settings_cd),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        }

        // Row 2: Compact quick toggles (Color Profile, RAW DNG, DEBUG, Hi-Res 2x, AE/AF Lock)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuickHudToggle(
                label = "COR: ${uiState.settings.colorProfile.label.uppercase()}",
                active = uiState.settings.colorProfile != ColorProfile.NEUTRAL,
                onClick = onCycleColorProfile,
                testTag = "quick_toggle_color_profile"
            )
            QuickHudToggle(
                label = "RAW DNG",
                active = uiState.settings.saveRawDng,
                onClick = onToggleSaveDng,
                testTag = "quick_toggle_dng"
            )
            QuickHudToggle(
                label = "DEBUG",
                active = uiState.settings.debugMode,
                onClick = onToggleDebugMode,
                testTag = "quick_toggle_debug"
            )
            QuickHudToggle(
                label = "HI-RES 2X",
                active = uiState.settings.hiRes2x,
                onClick = onToggleHiRes2x,
                testTag = "quick_toggle_hires"
            )
            QuickHudToggle(
                label = if (uiState.settings.aeAfLocked) "AE/AF LOCK" else "AE/AF",
                active = uiState.settings.aeAfLocked,
                onClick = onToggleAeAfLock,
                testTag = "quick_toggle_aeaf"
            )
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Text(
                    text = "${uiState.settings.burstFrameCount}F • ${telemetry.afStateLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun QuickHudToggle(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        shape = RoundedCornerShape(6.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .testTag(testTag)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun LiveHistogramWidget(
    histogram: HistogramData,
    modifier: Modifier = Modifier
) {
    val barColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.85f)
    val clipColor = MaterialTheme.colorScheme.error
    val bgColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    val borderColor = MaterialTheme.colorScheme.outline

    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(2.dp)
    ) {
        val bins = histogram.bins
        if (bins.isEmpty()) return@Canvas
        val path = Path()
        val stepX = size.width / (bins.size - 1).coerceAtLeast(1)
        path.moveTo(0f, size.height)
        bins.forEachIndexed { idx, value ->
            val x = idx * stepX
            val y = size.height * (1f - value.coerceIn(0f, 1f))
            path.lineTo(x, y)
        }
        path.lineTo(size.width, size.height)
        path.close()
        drawPath(path = path, color = barColor)

        if (histogram.highlightClipPercent > 1.5f) {
            drawCircle(
                color = clipColor,
                radius = 3.dp.toPx(),
                center = Offset(size.width - 4.dp.toPx(), 4.dp.toPx())
            )
        }
    }
}

@Composable
private fun BottomOpticalControlDeck(
    uiState: CameraUiState,
    onSelectCamera: (String) -> Unit,
    onSwitchFrontBack: () -> Unit,
    onModeSelected: (CaptureMode) -> Unit,
    onZoomSelected: (Float) -> Unit,
    onEvChanged: (Float) -> Unit,
    onManualIsoChanged: (Int) -> Unit,
    onManualExposureChanged: (Long) -> Unit,
    onToggleEvControls: () -> Unit,
    onOpenPhotoViewer: () -> Unit,
    onTriggerShutter: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings = uiState.settings
    val telemetry = uiState.telemetry
    val zoomStops = listOf(1.0f, 2.0f, 3.0f, 4.0f)
    val activeQueueCount = uiState.processingJobs.count {
        it.status == JobStatus.QUEUED || it.status == JobStatus.PROCESSING
    }
    val activeJobProgress = uiState.processingJobs.firstOrNull {
        it.status == JobStatus.PROCESSING || it.status == JobStatus.QUEUED
    }?.progress ?: 0f

    Column(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color(0xD9090B0E),
                        Color(0xFA090B0E)
                    )
                )
            )
            .padding(top = 12.dp, start = 14.dp, end = 14.dp)
            .navigationBarsPadding()
            .padding(bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Optional EV / Pro Manual precision drawer
        AnimatedVisibility(visible = uiState.showEvControls || settings.mode == CaptureMode.PRO_MANUAL) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (settings.mode == CaptureMode.PRO_MANUAL) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("ISO Manual", style = MaterialTheme.typography.labelMedium)
                            Text(
                                text = "ISO ${settings.manualIso}" + if (settings.manualIso <= 3200) " (Analógico)" else " (Digital)",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (settings.manualIso <= 3200) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = settings.manualIso.toFloat(),
                            onValueChange = { onManualIsoChanged(it.roundToInt()) },
                            valueRange = 50f..4800f,
                            colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Obturador", style = MaterialTheme.typography.labelMedium)
                            Text(
                                text = ExposurePlanner.formatShutter(settings.manualExposureNs),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        val shutterStops = listOf(
                            1_000_000L, 4_000_000L, 8_333_333L, 16_666_666L,
                            33_333_333L, 66_666_666L, 125_000_000L, 250_000_000L, 500_000_000L
                        )
                        val nearestIdx = shutterStops.indices.minByOrNull {
                            kotlin.math.abs(shutterStops[it] - settings.manualExposureNs)
                        } ?: 3
                        Slider(
                            value = nearestIdx.toFloat(),
                            onValueChange = { idx ->
                                onManualExposureChanged(shutterStops[idx.roundToInt().coerceIn(shutterStops.indices)])
                            },
                            valueRange = 0f..(shutterStops.lastIndex.toFloat()),
                            steps = shutterStops.size - 2
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Compensação EV", style = MaterialTheme.typography.labelMedium)
                            Text(
                                text = String.format("%+.1f EV", settings.evCompensationStops),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = settings.evCompensationStops,
                            onValueChange = { onEvChanged((it * 10f).roundToInt() / 10f) },
                            valueRange = -2.0f..2.0f,
                            modifier = Modifier.testTag("ev_compensation_slider")
                        )
                    }
                }
            }
        }

        // Lens selector + Zoom stops row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Detected lenses pills
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                uiState.lenses.forEach { lens ->
                    val active = lens.cameraId == uiState.selectedCameraId
                    Surface(
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                        border = BorderStroke(
                            1.dp,
                            if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        ),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelectCamera(lens.cameraId) }
                            .testTag("lens_chip_${lens.cameraId}")
                    ) {
                        Text(
                            text = "ID ${lens.cameraId}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Zoom presets: 1x, 2x, 3x, 4x
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                zoomStops.forEach { zoom ->
                    val active = kotlin.math.abs(settings.zoomRatio - zoom) < 0.1f
                    Surface(
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                        shape = CircleShape,
                        border = BorderStroke(
                            1.dp,
                            if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable { onZoomSelected(zoom) }
                            .testTag("zoom_preset_${zoom.toInt()}x")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "${zoom.toInt()}x",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        // Capture Modes Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CaptureMode.entries.forEach { mode ->
                val selected = settings.mode == mode
                Text(
                    text = mode.label.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onModeSelected(mode) }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("mode_tab_${mode.name.lowercase()}")
                )
            }
        }

        // Shutter Row: Last-Photo Thumbnail | Tactile Shutter Button | EV + Switch Camera
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.width(106.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                LastPhotoThumbnailButton(
                    photoUri = uiState.latestPhotoUri,
                    pendingPreviewBitmap = uiState.pendingPreviewBitmap,
                    activeQueueCount = activeQueueCount,
                    isCapturing = telemetry.isCapturingBurst,
                    progress = activeJobProgress,
                    onClick = onOpenPhotoViewer
                )
            }

            OpticalShutterButton(
                isCapturing = telemetry.isCapturingBurst,
                progressFrames = telemetry.burstProgressFrames,
                totalFrames = telemetry.burstTotalFrames,
                onClick = onTriggerShutter
            )

            Row(
                modifier = Modifier.width(106.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onToggleEvControls,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(
                            if (uiState.showEvControls) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface
                        )
                        .testTag("toggle_ev_drawer_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Exposure,
                        contentDescription = "Ajustar exposição EV",
                        tint = if (uiState.showEvControls) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = onSwitchFrontBack,
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .testTag("switch_camera_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Cameraswitch,
                        contentDescription = stringResource(R.string.switch_camera_cd),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun LastPhotoThumbnailButton(
    photoUri: Uri?,
    pendingPreviewBitmap: Bitmap?,
    activeQueueCount: Int,
    isCapturing: Boolean,
    progress: Float,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val loadedThumb by produceState<Pair<Uri?, Bitmap?>>(initialValue = null to null, key1 = photoUri) {
        val bmp = if (photoUri != null) loadThumbnailBitmap(context, photoUri) else null
        value = photoUri to bmp
    }
    var heldPreview by remember { mutableStateOf<Bitmap?>(null) }
    if (pendingPreviewBitmap != null) {
        heldPreview = pendingPreviewBitmap
    } else if (loadedThumb.first == photoUri && loadedThumb.second != null) {
        heldPreview = null
    }
    val isBusy = activeQueueCount > 0 || isCapturing
    val awaitingNewSavedThumb = photoUri != null && loadedThumb.first != photoUri
    val displayedBitmap = when {
        pendingPreviewBitmap != null && isBusy -> pendingPreviewBitmap
        heldPreview != null && (isBusy || awaitingNewSavedThumb) -> heldPreview
        else -> loadedThumb.second
    }
    val hasPhoto = photoUri != null

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(56.dp)
            .testTag("last_photo_thumbnail_button")
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .border(
                    width = 1.5.dp,
                    color = if (displayedBitmap != null) Color.White.copy(alpha = 0.85f) else MaterialTheme.colorScheme.outline,
                    shape = CircleShape
                )
                .clickable(enabled = hasPhoto, onClick = onClick)
        ) {
            Crossfade(targetState = displayedBitmap, label = "last_photo_thumb_fade") { bmp ->
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Abrir última foto capturada",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Photo,
                        contentDescription = "Nenhuma foto recente",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        if (isBusy) {
            CircularProgressIndicator(
                progress = { progress.coerceIn(0.08f, 1f) },
                modifier = Modifier.size(56.dp),
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.primary,
                trackColor = Color.White.copy(alpha = 0.2f)
            )
            if (activeQueueCount > 0) {
                Surface(
                    color = MaterialTheme.colorScheme.primary,
                    shape = CircleShape,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "$activeQueueCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
        }
    }
}

/**
 * Captures a lightweight ~240px preview thumbnail directly from TextureView (~2 ms)
 * so the gallery button updates instantaneously with the active color profile while C++20
 * finishes developing the full 12.5 MP RAW burst in the background.
 */
private fun captureQuickPreviewBitmap(textureView: TextureView?, profile: ColorProfile): Bitmap? {
    val tv = textureView ?: return null
    if (!tv.isAvailable) return null
    return runCatching {
        val raw = tv.getBitmap(240, 320) ?: return null
        val paint = buildPreviewColorMatrixPaint(profile) ?: return raw
        val styled = Bitmap.createBitmap(raw.width, raw.height, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(styled)
        canvas.drawBitmap(raw, 0f, 0f, paint)
        raw.recycle()
        styled
    }.getOrNull()
}

private suspend fun loadThumbnailBitmap(context: Context, uri: Uri): Bitmap? =
    withContext(FireRawDispatchers.diskIoLane) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(144, 144), null)
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull()
    }

@Composable
private fun OpticalShutterButton(
    isCapturing: Boolean,
    progressFrames: Int,
    totalFrames: Int,
    onClick: () -> Unit
) {
    val progress by animateFloatAsState(
        targetValue = if (isCapturing && totalFrames > 0) {
            (progressFrames.toFloat() / totalFrames.toFloat()).coerceIn(0.08f, 1f)
        } else {
            0f
        },
        animationSpec = spring(),
        label = "shutter_burst_progress"
    )
    val amber = MaterialTheme.colorScheme.primary
    val white = MaterialTheme.colorScheme.onBackground

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(78.dp)
            .clip(CircleShape)
            .clickable(enabled = !isCapturing, onClick = onClick)
            .testTag("shutter_button")
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                color = white.copy(alpha = 0.25f),
                style = Stroke(width = 4.dp.toPx())
            )
            if (isCapturing) {
                drawArc(
                    color = amber,
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                )
            } else {
                drawCircle(
                    color = amber,
                    radius = size.minDimension / 2f - 2.dp.toPx(),
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(if (isCapturing) 54.dp else 62.dp)
                .clip(CircleShape)
                .background(if (isCapturing) amber else white)
        ) {
            if (isCapturing) {
                Text(
                    text = "$progressFrames/$totalFrames",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            }
        }
    }
}

@Composable
private fun ProcessingQueuePill(
    job: ProcessingJob,
    totalQueued: Int
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.testTag("processing_queue_pill")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (job.status) {
                JobStatus.QUEUED, JobStatus.PROCESSING -> {
                    CircularProgressIndicator(
                        progress = { job.progress },
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                JobStatus.COMPLETED -> {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                JobStatus.FAILED -> {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Text(
                text = buildString {
                    append(job.stageLabel)
                    if (totalQueued > 1) append(" (+${totalQueued - 1} na fila)")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun RuleOfThirdsGridOverlay() {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val lineColor = Color.White.copy(alpha = 0.16f)
        val stroke = 1.dp.toPx()
        for (i in 1..2) {
            val x = size.width * i / 3f
            val y = size.height * i / 3f
            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
            drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
        }
    }
}

@Composable
private fun FocusReticleOverlay(
    reticle: FocusReticleState,
    modifier: Modifier = Modifier
) {
    val targetColor = when {
        reticle.locked -> MaterialTheme.colorScheme.primary
        reticle.converged -> Color(0xFF4ADE80)
        else -> Color.White
    }
    val color by animateColorAsState(targetValue = targetColor, label = "focus_reticle_color")
    val scaleAnim = remember(reticle.id) { Animatable(1.30f) }

    LaunchedEffect(reticle.id) {
        scaleAnim.animateTo(
            targetValue = 1.0f,
            animationSpec = spring(dampingRatio = 0.62f, stiffness = 420f)
        )
    }

    val reticleSizeDp = 58.dp
    val halfSizePx = with(LocalDensity.current) { (reticleSizeDp / 2f).toPx().roundToInt() }

    BoxWithConstraints(modifier = modifier) {
        val px = (reticle.normX * constraints.maxWidth).roundToInt()
        val py = (reticle.normY * constraints.maxHeight).roundToInt()
        Box(
            modifier = Modifier
                .offset { IntOffset(px - halfSizePx, py - halfSizePx) }
                .size(reticleSizeDp)
                .graphicsLayer(
                    scaleX = scaleAnim.value,
                    scaleY = scaleAnim.value
                )
                .border(1.75.dp, color, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.TopEnd
        ) {
            Icon(
                imageVector = if (reticle.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                contentDescription = null,
                tint = color,
                modifier = Modifier
                    .padding(4.dp)
                    .size(14.dp)
            )
        }
    }
}

@Composable
private fun CameraPermissionGate(
    onRequestPermission: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = CircleShape,
                modifier = Modifier.size(72.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
            Text(
                text = stringResource(R.string.camera_permission_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = stringResource(R.string.camera_permission_rationale),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = onRequestPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("grant_camera_permission_button")
            ) {
                Text(stringResource(R.string.grant_camera_permission))
            }
            OutlinedButton(
                onClick = onOpenDiagnostics,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("permission_gate_diagnostics_button")
            ) {
                Text(stringResource(R.string.open_diagnostics))
            }
        }
    }
}
