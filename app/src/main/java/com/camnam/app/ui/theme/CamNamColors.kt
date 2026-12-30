package com.camnam.app.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Exact Dark-First OLED color tokens per `docs/UI_UX_SPEC.md §1.1`.
 * Light mode is intentionally omitted in v1.0 to preserve low-glare stealth contrast.
 */
object CamNamColors {
    val SurfaceBase = Color(0xFF0B0E12)
    val SurfaceContainerLow = Color(0xFF12161D)
    val SurfaceContainer = Color(0xFF181E27)
    val SurfaceContainerHigh = Color(0xFF202834)
    val SurfaceContainerHighest = Color(0xFF2A3444)

    val Outline = Color(0xFF394557)
    val OutlineVariant = Color(0xFF262F3D)

    val OnSurface = Color(0xFFF1F5F9)
    val OnSurfaceVariant = Color(0xFF94A3B8)
    val OnSurfaceDisabled = Color(0xFF64748B)

    val Primary = Color(0xFF38BDF8)
    val OnPrimary = Color(0xFF042233)
    val PrimaryContainer = Color(0xFF0C354D)
    val OnPrimaryContainer = Color(0xFFBAE6FD)

    val StealthSurface = Color(0xFF14181F)
    val StealthBorder = Color(0xFF334155)
    val StealthAccent = Color(0xFF94A3B8)

    val SosCrimson = Color(0xFFDC2626)
    val SosCrimsonBright = Color(0xFFEF4444)
    val OnSos = Color(0xFFFFFFFF)
    val SosContainer = Color(0xFF450A0A)
    val OnSosContainer = Color(0xFFFECACA)

    val SimulationAmber = Color(0xFFF59E0B)
    val OnSimulationAmber = Color(0xFF1C1200)
    val SimulationContainer = Color(0xFF452803)
    val OnSimulationContainer = Color(0xFFFDE68A)

    val StatusReady = Color(0xFF22C55E)
    val StatusReadyContainer = Color(0xFF052E16)
    val OnStatusReadyContainer = Color(0xFFBBF7D0)

    val StatusWarning = Color(0xFFEAB308)
    val StatusWarningContainer = Color(0xFF422006)
    val OnStatusWarningContainer = Color(0xFFFEF08A)

    val StatusError = Color(0xFFEF4444)
    val StatusErrorContainer = Color(0xFF450A0A)
    val OnStatusErrorContainer = Color(0xFFFECACA)
}

internal val CamNamDarkColorScheme = darkColorScheme(
    primary = CamNamColors.Primary,
    onPrimary = CamNamColors.OnPrimary,
    primaryContainer = CamNamColors.PrimaryContainer,
    onPrimaryContainer = CamNamColors.OnPrimaryContainer,
    secondary = CamNamColors.StealthAccent,
    onSecondary = CamNamColors.SurfaceBase,
    secondaryContainer = CamNamColors.SurfaceContainerHighest,
    onSecondaryContainer = CamNamColors.OnSurface,
    tertiary = CamNamColors.SimulationAmber,
    onTertiary = CamNamColors.OnSimulationAmber,
    tertiaryContainer = CamNamColors.SimulationContainer,
    onTertiaryContainer = CamNamColors.OnSimulationContainer,
    error = CamNamColors.StatusError,
    onError = CamNamColors.OnSos,
    errorContainer = CamNamColors.StatusErrorContainer,
    onErrorContainer = CamNamColors.OnStatusErrorContainer,
    background = CamNamColors.SurfaceBase,
    onBackground = CamNamColors.OnSurface,
    surface = CamNamColors.SurfaceBase,
    onSurface = CamNamColors.OnSurface,
    surfaceVariant = CamNamColors.SurfaceContainer,
    onSurfaceVariant = CamNamColors.OnSurfaceVariant,
    surfaceContainerLowest = CamNamColors.SurfaceBase,
    surfaceContainerLow = CamNamColors.SurfaceContainerLow,
    surfaceContainer = CamNamColors.SurfaceContainer,
    surfaceContainerHigh = CamNamColors.SurfaceContainerHigh,
    surfaceContainerHighest = CamNamColors.SurfaceContainerHighest,
    surfaceTint = Color.Transparent,
    outline = CamNamColors.Outline,
    outlineVariant = CamNamColors.OutlineVariant,
    scrim = Color.Black,
)
