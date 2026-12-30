package com.camnam.app.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Flat dark-mode container relying strictly on tonal surface stepping and a 1dp stroke
 * (zero drop shadows, zero tonal elevation overlay) per `docs/UI_UX_SPEC.md §1.3`.
 */
@Composable
fun CamNamCard(
    modifier: Modifier = Modifier,
    shape: Shape = CamNamShapes.Card,
    containerColor: Color = CamNamColors.SurfaceContainer,
    contentColor: Color = CamNamColors.OnSurface,
    borderColor: Color = CamNamColors.OutlineVariant,
    borderWidth: Dp = CamNamSpacing.CardBorderWidth,
    contentPadding: PaddingValues = PaddingValues(CamNamSpacing.Lg),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

/**
 * Forces left-to-right layout direction for technical tokens (device codes, license keys,
 * phone numbers, GPS/Cell IDs, SMS commands, PIN keypads, timers, and ADB commands).
 */
@Composable
fun LtrIsolated(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        content()
    }
}

/**
 * Wraps interpolated LTR values inside Arabic text with Unicode Left-to-Right Isolate markers.
 */
fun bidiLtrIsolate(value: String): String = "\u2066$value\u2069"
