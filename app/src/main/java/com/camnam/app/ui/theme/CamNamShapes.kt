package com.camnam.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Strict 4dp spacing grid, minimum touch targets, and adaptive breakpoints
 * per `docs/UI_UX_SPEC.md §1.3`.
 */
object CamNamSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Xl = 20.dp
    val Xxl = 24.dp
    val Xxxl = 32.dp

    val MinTouchTarget = 48.dp
    val SimulationBannerMinHeight = 40.dp
    val StateBannerMinHeight = 48.dp
    val PrimaryCtaMinHeight = 52.dp
    val StickyCtaMinHeight = 56.dp
    val HeroTriggerMinHeight = 64.dp
    val HeroTriggerLargeMinHeight = 72.dp
    val NavBarMinHeight = 64.dp
    val CardBorderWidth = 1.dp
    val AdaptiveRailBreakpoint = 600.dp
}

/**
 * Shape tokens relying on tonal stepping + 1dp OutlineVariant strokes (zero drop shadows).
 */
object CamNamShapes {
    val Card = RoundedCornerShape(16.dp)
    val HeroButton = RoundedCornerShape(16.dp)
    val Pill = RoundedCornerShape(50)
    val Dialog = RoundedCornerShape(24.dp)
    val BottomSheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)

    val MaterialShapes = Shapes(
        small = RoundedCornerShape(12.dp),
        medium = Card,
        large = Dialog,
        extraLarge = RoundedCornerShape(28.dp),
    )
}
