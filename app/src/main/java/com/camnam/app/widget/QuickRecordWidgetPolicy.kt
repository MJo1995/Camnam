package com.camnam.app.widget

import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyState

/**
 * Visual presentation states for `QuickRecordWidgetProvider` (`docs/UI_UX_SPEC.md §4.3`).
 */
enum class QuickRecordWidgetVisualState {
    IDLE,
    RECORDING,
    BUSY,
    SETUP_REQUIRED,
}

/**
 * Deterministic tap actions for `QuickRecordWidgetProvider`.
 */
enum class QuickRecordWidgetTapAction {
    DISPATCH_TOGGLE,
    SHOW_BUSY_TOAST,
    SHOW_SETUP_TOAST,
}

/**
 * Pure-Kotlin policy engine for `QuickRecordWidgetProvider` (zero `android.*` imports).
 *
 * Priority rules:
 * - Active `StealthRecord` always resolves to `RECORDING` (`DISPATCH_TOGGLE`) so the user can
 *   always stop an active recording even if permissions changed mid-session.
 * - `FlushingMedia` or any P1–P3 higher-priority state (`state.priority.dominatesOrEquals(P3_ANTI_THEFT)`)
 *   resolves to `BUSY` (`SHOW_BUSY_TOAST`) without interrupting higher-priority safety modes.
 * - Missing `CAMERA` permission resolves to `SETUP_REQUIRED` (`SHOW_SETUP_TOAST`).
 * - `Idle` and P5 standalone modes (`ChargerAlarm`, `ManualSiren`, `IntruderCapture`) resolve to
 *   `IDLE` (`DISPATCH_TOGGLE`), allowing P4 stealth recording to preempt P5 cleanly.
 */
object QuickRecordWidgetPolicy {

    fun resolveVisualState(
        state: SafetyState,
        hasCameraPermission: Boolean,
    ): QuickRecordWidgetVisualState = when {
        state is SafetyState.StealthRecord -> QuickRecordWidgetVisualState.RECORDING
        state is SafetyState.FlushingMedia ||
            state.priority.dominatesOrEquals(ModePriority.P3_ANTI_THEFT) ->
            QuickRecordWidgetVisualState.BUSY
        !hasCameraPermission -> QuickRecordWidgetVisualState.SETUP_REQUIRED
        else -> QuickRecordWidgetVisualState.IDLE
    }

    fun resolveTapAction(
        state: SafetyState,
        hasCameraPermission: Boolean,
    ): QuickRecordWidgetTapAction = when (resolveVisualState(state, hasCameraPermission)) {
        QuickRecordWidgetVisualState.IDLE,
        QuickRecordWidgetVisualState.RECORDING,
        -> QuickRecordWidgetTapAction.DISPATCH_TOGGLE

        QuickRecordWidgetVisualState.BUSY -> QuickRecordWidgetTapAction.SHOW_BUSY_TOAST
        QuickRecordWidgetVisualState.SETUP_REQUIRED -> QuickRecordWidgetTapAction.SHOW_SETUP_TOAST
    }
}
