package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.computationalcam.ui.CameraViewModel
import com.computationalcam.ui.DiagnosticsScreen
import com.computationalcam.ui.PhotoViewerScreen
import com.computationalcam.ui.ViewfinderScreen
import com.example.ui.theme.FireRawTheme

const val ROUTE_VIEWFINDER = "viewfinder"
const val ROUTE_DIAGNOSTICS = "diagnostics"
const val ROUTE_PHOTO_VIEWER = "photo_viewer"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            FireRawTheme {
                FireRawApp()
            }
        }
    }
}

@Composable
fun FireRawApp(viewModel: CameraViewModel = viewModel()) {
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    NavHost(
        navController = navController,
        startDestination = ROUTE_VIEWFINDER
    ) {
        composable(ROUTE_VIEWFINDER) {
            ViewfinderScreen(
                uiState = uiState,
                onPermissionChanged = viewModel::onPermissionChanged,
                onAttachSurface = viewModel::attachSurface,
                onDetachSurface = viewModel::detachSurface,
                onPauseCamera = viewModel::onPauseCamera,
                onResumeCamera = viewModel::onResumeCamera,
                onOpenDiagnostics = { navController.navigate(ROUTE_DIAGNOSTICS) },
                onOpenPhotoViewer = {
                    if (uiState.latestPhotoUri != null) {
                        navController.navigate(ROUTE_PHOTO_VIEWER)
                    }
                },
                onSelectCamera = viewModel::selectCamera,
                onSwitchFrontBack = viewModel::switchFrontBackCamera,
                onModeSelected = viewModel::onModeSelected,
                onZoomSelected = viewModel::onZoomSelected,
                onEvChanged = viewModel::onEvChanged,
                onManualIsoChanged = viewModel::onManualIsoChanged,
                onManualExposureChanged = viewModel::onManualExposureChanged,
                onBurstCountChanged = viewModel::onBurstCountChanged,
                onColorProfileSelected = viewModel::onColorProfileSelected,
                onCycleColorProfile = viewModel::cycleColorProfile,
                onToggleSaveDng = viewModel::toggleSaveDng,
                onToggleMirrorFrontCamera = viewModel::toggleMirrorFrontCamera,
                onToggleDebugMode = viewModel::toggleDebugMode,
                onToggleHiRes2x = viewModel::toggleHiRes2x,
                onToggleGrid = viewModel::toggleGrid,
                onToggleAeAfLock = viewModel::toggleAeAfLock,
                onToggleEvControls = viewModel::toggleEvControls,
                onTapToFocus = viewModel::onTapToFocus,
                onTriggerShutter = { quickPreview -> viewModel.triggerBurstCapture(quickPreview) }
            )
        }

        composable(ROUTE_DIAGNOSTICS) {
            DiagnosticsScreen(
                uiState = uiState,
                onBack = { navController.popBackStack() },
                onRefresh = viewModel::refreshDiagnostics,
                onProbeAuxiliary = viewModel::probeAuxiliaryLenses,
                onSelectCameraAndReturn = { cameraId ->
                    viewModel.selectCamera(cameraId)
                    navController.popBackStack()
                },
                onBuildJsonReport = viewModel::buildDiagnosticsJsonReport
            )
        }

        composable(ROUTE_PHOTO_VIEWER) {
            PhotoViewerScreen(
                photoUri = uiState.latestPhotoUri,
                onBack = { navController.popBackStack() },
                onPhotoDeleted = viewModel::refreshLatestPhoto
            )
        }
    }
}
