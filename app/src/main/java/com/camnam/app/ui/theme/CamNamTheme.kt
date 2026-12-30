package com.camnam.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

/**
 * Root Dark-First OLED Material 3 theme for CamNam (`docs/UI_UX_SPEC.md §1`).
 * Uses tonal surface stepping and 1dp strokes with zero drop shadows and offline system fonts.
 */
@Composable
fun CamNamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CamNamDarkColorScheme,
        typography = CamNamTypography,
        shapes = CamNamShapes.MaterialShapes,
        content = content,
    )
}
