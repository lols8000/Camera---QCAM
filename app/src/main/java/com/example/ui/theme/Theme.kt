package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val FireRawDarkColorScheme = darkColorScheme(
    primary = OpticalAmber,
    onPrimary = OnOpticalAmber,
    primaryContainer = OpticalAmberContainer,
    onPrimaryContainer = OpticalAmber,
    secondary = TelemetryEmerald,
    onSecondary = ObsidianBackground,
    secondaryContainer = TelemetryEmeraldContainer,
    onSecondaryContainer = TelemetryEmerald,
    tertiary = TelemetryCyan,
    onTertiary = ObsidianBackground,
    tertiaryContainer = TelemetryCyanContainer,
    onTertiaryContainer = TelemetryCyan,
    error = AlertCrimson,
    onError = ObsidianBackground,
    errorContainer = AlertCrimsonContainer,
    onErrorContainer = AlertCrimson,
    background = ObsidianBackground,
    onBackground = BoneWhite,
    surface = CharcoalSurface,
    onSurface = BoneWhite,
    surfaceVariant = GraphiteSurfaceVariant,
    onSurfaceVariant = SlateMuted,
    outline = OpticalBorder,
    outlineVariant = OpticalBorder
)

@Composable
fun FireRawTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FireRawDarkColorScheme,
        typography = FireRawTypography,
        content = content
    )
}
