package com.computationalcam.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.computationalcam.camera.CaptureSettings
import com.computationalcam.camera.ColorProfile
import com.computationalcam.camera.ExposurePlanner
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: CaptureSettings,
    onBurstCountChanged: (Int) -> Unit,
    onColorProfileSelected: (ColorProfile) -> Unit,
    onToggleSaveDng: () -> Unit,
    onToggleMirrorFrontCamera: () -> Unit,
    onToggleDebugMode: () -> Unit,
    onToggleHiRes2x: () -> Unit,
    onToggleGrid: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Configurações do Pipeline",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            // Color Profile selector (Natural / Vívido / Neutro / P&B)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Perfil de Cor (Curva S + Clarity)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ColorProfile.entries.forEach { profile ->
                        val selected = settings.colorProfile == profile
                        Surface(
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onColorProfileSelected(profile) }
                                .testTag("settings_color_profile_${profile.name.lowercase()}")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = profile.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }
                        }
                    }
                }
                Text(
                    text = when (settings.colorProfile) {
                        ColorProfile.NATURAL -> "Natural (padrão): contraste 1.18, clarity 0.14 e vibrância 1.10 com proteção para tons de pele."
                        ColorProfile.VIVID -> "Vívido: contraste 1.30, clarity 0.22 e cores marcantes sem estourar rostos."
                        ColorProfile.NEUTRAL -> "Neutro: contraste suave (1.02), clarity 0.04 e saturação fiel 1.00 para edição posterior."
                        ColorProfile.MONOCHROME -> "P&B (Monocromático): preto e branco fotográfico com contraste 1.28 e microcontraste 0.24."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            // Burst frame count slider (4 - 12 frames)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Frames na Rajada (Modo Pro)",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = "${settings.burstFrameCount} frames",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = settings.burstFrameCount.toFloat(),
                    onValueChange = { onBurstCountChanged(it.roundToInt()) },
                    valueRange = ExposurePlanner.MIN_BURST_FRAMES.toFloat()..ExposurePlanner.MAX_BURST_FRAMES.toFloat(),
                    steps = (ExposurePlanner.MAX_BURST_FRAMES - ExposurePlanner.MIN_BURST_FRAMES - 1),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("burst_count_slider")
                )
                Text(
                    text = "Nos modos automáticos a rajada se adapta à luz (2–3f dia, 4f interno, 6–8f noite) para máxima velocidade no Helio G88.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            SettingsToggleRow(
                title = "Espelhar selfie (Câmera Frontal)",
                subtitle = "Ligado por padrão. Mantém a selfie com a mesma orientação do preview e da câmera nativa.",
                checked = settings.mirrorFrontCamera,
                onCheckedChange = { onToggleMirrorFrontCamera() },
                testTag = "settings_mirror_front_switch"
            )

            SettingsToggleRow(
                title = "Salvar arquivo RAW (DNG)",
                subtitle = "Desligado por padrão. A captura interna continua em RAW 10/12-bit no motor C++, mas somente o JPEG final é salvo na galeria.",
                checked = settings.saveRawDng,
                onCheckedChange = { onToggleSaveDng() },
                testTag = "settings_save_dng_switch"
            )

            SettingsToggleRow(
                title = "Modo Debug (Metadados JSON + DNGs se RAW ativo)",
                subtitle = "Grava relatório JSON completo com tempos por etapa em Download/FireRAW (e frames DNG somente quando RAW estiver ligado).",
                checked = settings.debugMode,
                onCheckedChange = { onToggleDebugMode() },
                testTag = "settings_debug_mode_switch"
            )

            SettingsToggleRow(
                title = "Hi-Res 2x (Super-Resolution Manual)",
                subtitle = "Marca a captura 1x para upscaling neural seletivo 2x (ativado no motor NCNN na Fase 4).",
                checked = settings.hiRes2x,
                onCheckedChange = { onToggleHiRes2x() },
                testTag = "settings_hires_switch"
            )

            SettingsToggleRow(
                title = "Grade de Composição (3x3)",
                subtitle = "Exibe linhas guias discretas no viewfinder.",
                checked = settings.showGrid,
                onCheckedChange = { onToggleGrid() },
                testTag = "settings_grid_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            Text(
                text = "FASE 3 ATIVA • Camera2 RAW + C++20 NEON + AgX-LUT + Disk-Spill",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
