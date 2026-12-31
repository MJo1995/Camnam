package com.camnam.app.service

import com.camnam.app.compat.NotificationPolicy
import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyState

/**
 * Pure-Kotlin visual states for `CamNamTileService` (`docs/UI_UX_SPEC.md §4.3`).
 */
enum class QsTileVisualState {
    INACTIVE_READY,
    ACTIVE_RECORDING,
    UNAVAILABLE_SAVING,
    UNAVAILABLE_EMERGENCY,
    UNAVAILABLE_SETUP,
}

/**
 * Pure-Kotlin click actions for `CamNamTileService`.
 */
enum class QsTileClickAction {
    DISPATCH_TOGGLE,
    IGNORE,
}

/**
 * Pure-Kotlin Quick Settings Tile policy (zero `android.*` imports) so every state mapping
 * and neutral-title sanitization rule is deterministically JVM unit-tested.
 */
object QsTilePolicy {

    /**
     * Maps the active [SafetyState] and `CAMERA` runtime permission state into the
     * Quick Settings Tile visual state (`docs/UI_UX_SPEC.md §4.3`):
     * - `StealthRecord` -> `ACTIVE_RECORDING`
     * - `FlushingMedia` -> `UNAVAILABLE_SAVING`
     * - P1–P3 (`priority.dominatesOrEquals(P3_ANTI_THEFT)`) -> `UNAVAILABLE_EMERGENCY`
     * - Missing `CAMERA` permission -> `UNAVAILABLE_SETUP`
     * - `Idle` / P5 standalone modes -> `INACTIVE_READY`
     */
    fun resolveVisualState(
        state: SafetyState,
        hasCameraPermission: Boolean,
    ): QsTileVisualState = when {
        state is SafetyState.StealthRecord -> QsTileVisualState.ACTIVE_RECORDING
        state is SafetyState.FlushingMedia -> QsTileVisualState.UNAVAILABLE_SAVING
        state.priority.dominatesOrEquals(ModePriority.P3_ANTI_THEFT) ->
            QsTileVisualState.UNAVAILABLE_EMERGENCY
        !hasCameraPermission -> QsTileVisualState.UNAVAILABLE_SETUP
        else -> QsTileVisualState.INACTIVE_READY
    }

    /**
     * Maps the active [SafetyState] and `CAMERA` runtime permission state into the
     * Quick Settings Tile tap behavior.
     */
    fun resolveClickAction(
        state: SafetyState,
        hasCameraPermission: Boolean,
    ): QsTileClickAction = when (resolveVisualState(state, hasCameraPermission)) {
        QsTileVisualState.INACTIVE_READY,
        QsTileVisualState.ACTIVE_RECORDING,
        -> QsTileClickAction.DISPATCH_TOGGLE

        QsTileVisualState.UNAVAILABLE_SETUP,
        QsTileVisualState.UNAVAILABLE_SAVING,
        QsTileVisualState.UNAVAILABLE_EMERGENCY,
        -> QsTileClickAction.IGNORE
    }

    /**
     * Awaits cold-start coordinator reconciliation before evaluating [resolveClickAction],
     * preventing stale `Idle` state (`revision == 0`) from misclassifying a tile click.
     */
    suspend fun handleClickAfterReconcile(
        awaitReconciled: suspend () -> Unit,
        currentState: () -> SafetyState,
        hasCameraPermission: () -> Boolean,
        dispatchToggle: () -> Unit,
    ): QsTileClickAction {
        awaitReconciled()
        val action = resolveClickAction(
            state = currentState(),
            hasCameraPermission = hasCameraPermission(),
        )
        if (action == QsTileClickAction.DISPATCH_TOGGLE) {
            dispatchToggle()
        }
        return action
    }

    /**
     * Resolves the neutral tile label by delegating strictly to [NotificationPolicy.resolveNeutralTitle]
     * (fail-closed: blank or banned EN/AR terms always fall back to [defaultRecordLabel], and
     * multi-byte code points / surrogate pairs are clamped safely to 32 code points).
     */
    fun resolveNeutralTileLabel(
        customTitle: String?,
        defaultRecordLabel: String,
    ): String = NotificationPolicy.resolveNeutralTitle(
        customTitle = customTitle,
        defaultTitle = defaultRecordLabel,
    )
}
