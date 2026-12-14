package com.computationalcam.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.computationalcam.camera.AuxiliaryProbeResult
import com.computationalcam.camera.CameraLensInfo
import com.computationalcam.camera.ExposurePlanner
import com.computationalcam.pipeline.NativeRuntimeInfo
import com.example.R
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    uiState: CameraUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onProbeAuxiliary: (attemptDirectOpen: Boolean) -> Unit,
    onSelectCameraAndReturn: (String) -> Unit,
    onBuildJsonReport: () -> String
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.diagnostics_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("diagnostics_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back_cd)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            val report = onBuildJsonReport()
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("FireRAW Diagnostics", report))
                            scope.launch {
                                snackbarHostState.showSnackbar("Relatório JSON copiado para a área de transferência.")
                            }
                        },
                        modifier = Modifier.testTag("diagnostics_copy_json_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = stringResource(R.string.copy_diagnostics_report)
                        )
                    }
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("diagnostics_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Atualizar diagnóstico"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item(key = "native_runtime") {
                NativeRuntimeCard(
                    runtimeInfo = uiState.nativeRuntimeInfo,
                    modifier = Modifier.widthIn(max = 640.dp)
                )
            }

            item(key = "aux_probe") {
                AuxiliaryProbeCard(
                    isProbing = uiState.isProbingAux,
                    hasCameraPermission = uiState.hasCameraPermission,
                    results = uiState.auxProbeResults,
                    onProbeCharacteristicsOnly = { onProbeAuxiliary(false) },
                    onProbeWithDirectOpen = { onProbeAuxiliary(true) },
                    onUseLens = onSelectCameraAndReturn,
                    modifier = Modifier.widthIn(max = 640.dp)
                )
            }

            item(key = "cameras_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Sensores Camera2 Detectados (${uiState.lenses.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    if (uiState.isLoadingDiagnostics) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }
            }

            if (uiState.lenses.isEmpty() && !uiState.isLoadingDiagnostics) {
                item(key = "no_cameras") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 640.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Nenhuma câmera listada pelo CameraManager",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "Verifique a permissão de câmera ou teste em um dispositivo físico como o Xiaomi Redmi 12 4G.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(uiState.lenses, key = { it.cameraId }) { lens ->
                    CameraLensDiagnosticCard(
                        lens = lens,
                        isSelected = lens.cameraId == uiState.selectedCameraId,
                        onSelectLens = { onSelectCameraAndReturn(lens.cameraId) },
                        modifier = Modifier.widthIn(max = 640.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun NativeRuntimeCard(
    runtimeInfo: NativeRuntimeInfo,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("native_runtime_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Motor Nativo NDK / C++20",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                StatusChip(
                    text = if (runtimeInfo.loaded) "JNI ATIVO" else "FALLBACK JVM",
                    containerColor = if (runtimeInfo.loaded) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                    contentColor = if (runtimeInfo.loaded) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricBox("ABI", runtimeInfo.abi, Modifier.weight(1f))
                MetricBox(
                    "NEON",
                    if (runtimeInfo.armNeonEnabled) "ARM64 ON" else "OFF",
                    Modifier.weight(1f)
                )
                MetricBox("CPUs", "${runtimeInfo.cpuCores} (${runtimeInfo.recommendedWorkers}T)", Modifier.weight(1f))
                MetricBox("Teto RAM", "${runtimeInfo.nativeRamBudgetMb} MB", Modifier.weight(1f))
            }

            Text(
                text = "Engine: ${runtimeInfo.engine} • C++${if (runtimeInfo.cppStandard >= 202002L) "20" else runtimeInfo.cppStandard} • Android API ${Build.VERSION.SDK_INT}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            var selfTestOutput by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
            OutlinedButton(
                onClick = { selfTestOutput = com.computationalcam.pipeline.NativePipelineBridge.runNativeSelfTests() },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("run_native_selftest_button")
            ) {
                Text(
                    text = "Executar Auto-Teste C++ (4 CFAs + AgX + Rotação)",
                    style = MaterialTheme.typography.labelMedium
                )
            }
            selfTestOutput?.let { report ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = report.trim(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (report.startsWith("ALL_PASS")) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AuxiliaryProbeCard(
    isProbing: Boolean,
    hasCameraPermission: Boolean,
    results: List<AuxiliaryProbeResult>,
    onProbeCharacteristicsOnly: () -> Unit,
    onProbeWithDirectOpen: () -> Unit,
    onUseLens: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("auxiliary_probe_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Sonda Segura de Lentes Auxiliares",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            Text(
                text = "Em firmwares Xiaomi (MIUI/HyperOS), as lentes Ultrawide (ID 2) e Macro (ID 3) podem ficar ocultas de getCameraIdList(). Use a sonda controlada para testar acesso sem crash.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onProbeCharacteristicsOnly,
                    enabled = !isProbing,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("probe_aux_chars_button")
                ) {
                    Text(
                        text = "Ler Characteristics",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                Button(
                    onClick = onProbeWithDirectOpen,
                    enabled = !isProbing && hasCameraPermission,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("probe_aux_open_button")
                ) {
                    if (isProbing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Text(
                            text = "Testar Abertura (2/3/4)",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            if (results.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                results.forEach { res ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Camera ID \"${res.cameraId}\"",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            StatusChip(
                                text = if (res.characteristicsReadable) "LEGÍVEL" else "OCULTA / BLOQ.",
                                containerColor = if (res.characteristicsReadable) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                contentColor = if (res.characteristicsReadable) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        Text(
                            text = res.diagnosticNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Abertura direta: ${res.directOpenStatus}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                        if (res.lensInfo != null) {
                            OutlinedButton(
                                onClick = { onUseLens(res.cameraId) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.padding(top = 2.dp)
                            ) {
                                Text(
                                    text = "Abrir ${res.lensInfo.displayLabel} no Viewfinder",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraLensDiagnosticCard(
    lens: CameraLensInfo,
    isSelected: Boolean,
    onSelectLens: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("camera_diag_card_${lens.cameraId}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = null,
                        tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = lens.displayLabel,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "${lens.facing.label} • Orientação ${lens.sensorOrientation}°" +
                                if (lens.isAuxiliaryProbed) " • Sonda Aux" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusChip(
                        text = lens.hardwareLevelName,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    StatusChip(
                        text = if (lens.supportsRaw) "RAW OK" else "YUV ONLY",
                        containerColor = if (lens.supportsRaw) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.tertiaryContainer
                        },
                        contentColor = if (lens.supportsRaw) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        }
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            SpecRow("Sensor Ativo", "${lens.activeArrayWidth}×${lens.activeArrayHeight} (${String.format("%.2f×%.2f", lens.physicalWidthMm, lens.physicalHeightMm)} mm)")
            SpecRow(
                "RAW_SENSOR",
                if (lens.rawSizes.isEmpty()) "Não suportado (fallback YUV)"
                else lens.rawSizes.take(3).joinToString(", ") { "${it.width}×${it.height}" }
            )
            SpecRow(
                "YUV_420_888",
                lens.yuvSizes.take(3).joinToString(", ") { "${it.width}×${it.height}" }.ifEmpty { "N/D" }
            )
            SpecRow(
                "Faixa ISO",
                lens.isoRange?.let { "ISO ${it.lower} – ${it.upper}" } ?: "N/D"
            )
            SpecRow(
                "Exposição",
                lens.exposureRangeNs?.let {
                    "${ExposurePlanner.formatShutter(it.lower)} – ${ExposurePlanner.formatShutter(it.upper)}"
                } ?: "N/D"
            )
            SpecRow(
                "CFA / White / Black",
                "${lens.cfaLayoutName} • WL=${lens.whiteLevel ?: "N/D"} • BL=${lens.blackLevelPattern.joinToString(",")}"
            )
            SpecRow(
                "Ótica & Calibração",
                "f/${lens.apertures.firstOrNull() ?: 0f} • ${lens.focalLengthsMm.firstOrNull() ?: 0f}mm • " +
                    "OIS=${if (lens.supportsOis) "SIM" else "NÃO"} • " +
                    "CT1=${if (lens.hasColorTransform1) "OK" else "N/D"} • " +
                    "FM1=${if (lens.hasForwardMatrix1) "OK" else "N/D"}"
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                OutlinedButton(
                    onClick = onSelectLens,
                    modifier = Modifier.testTag("select_lens_button_${lens.cameraId}")
                ) {
                    Text(
                        text = if (isSelected) "Lente Ativa" else "Usar Esta Lente",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricBox(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(126.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun StatusChip(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}
