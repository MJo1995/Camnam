package com.camnam.app.direct.widget

import com.camnam.app.coordinator.SafetyState

/**
 * Transient tap-sequence state persisted by `Sos3TapWidgetProvider` across widget clicks.
 */
data class SosTapSequenceState(
    val tapCount: Int = 0,
    val lastTapElapsedMs: Long = -1L,
)

/**
 * Deterministic outcome of a tap on `Sos3TapWidgetProvider`.
 */
sealed interface SosTapDecision {
    data class Advance(
        val nextState: SosTapSequenceState,
        val dotCount: Int,
        val scheduleResetAtElapsedMs: Long,
    ) : SosTapDecision

    data class Trigger(
        val nextState: SosTapSequenceState,
    ) : SosTapDecision

    data class IgnoredBusy(
        val resetState: SosTapSequenceState,
    ) : SosTapDecision
}

/**
 * Pure-Kotlin 3-tap SOS progress-dot state machine (zero `android.*` imports).
 *
 * Prevents pocket triggers by requiring 3 taps within a rolling `2_000ms` window (`elapsedRealtime`).
 */
object Sos3TapWidgetPolicy {

    const val REQUIRED_TAPS = 3
    const val RESET_WINDOW_MS = 2_000L

    fun isBusyState(state: SafetyState): Boolean =
        state is SafetyState.SosCountdown ||
            state is SafetyState.SosActive ||
            state is SafetyState.RemoteWipe

    fun onTap(
        current: SosTapSequenceState,
        activeState: SafetyState,
        nowElapsedMs: Long,
    ): SosTapDecision {
        if (isBusyState(activeState)) {
            return SosTapDecision.IgnoredBusy(resetState = SosTapSequenceState())
        }

        val canContinueSequence = current.tapCount in 1 until REQUIRED_TAPS &&
            current.lastTapElapsedMs >= 0L &&
            nowElapsedMs >= current.lastTapElapsedMs &&
            (nowElapsedMs - current.lastTapElapsedMs) <= RESET_WINDOW_MS

        val nextCount = if (canContinueSequence) current.tapCount + 1 else 1
        val nextState = SosTapSequenceState(
            tapCount = nextCount.coerceAtMost(REQUIRED_TAPS),
            lastTapElapsedMs = nowElapsedMs,
        )

        return if (nextCount >= REQUIRED_TAPS) {
            SosTapDecision.Trigger(nextState = nextState)
        } else {
            SosTapDecision.Advance(
                nextState = nextState,
                dotCount = nextState.tapCount,
                scheduleResetAtElapsedMs = nowElapsedMs + RESET_WINDOW_MS,
            )
        }
    }

    /**
     * Evaluates a scheduled reset timeout. Resets the sequence only if at least [RESET_WINDOW_MS]
     * has elapsed since `lastTapElapsedMs` (or if the clock rolled back / state is invalid),
     * ensuring a delayed alarm never wipes a fresh tap.
     */
    fun onResetTimeout(
        current: SosTapSequenceState,
        nowElapsedMs: Long,
    ): SosTapSequenceState {
        if (current.tapCount <= 0) {
            return SosTapSequenceState()
        }
        val isInvalidOrExpired = current.lastTapElapsedMs < 0L ||
            nowElapsedMs < current.lastTapElapsedMs ||
            (nowElapsedMs - current.lastTapElapsedMs) >= RESET_WINDOW_MS
        return if (isInvalidOrExpired) SosTapSequenceState() else current
    }

    /**
     * Returns the visible filled-dot count (`0..3`) at [nowElapsedMs], collapsing expired or
     * clock-rolled-back tap sequences to `0`.
     */
    fun effectiveDotCount(
        current: SosTapSequenceState,
        nowElapsedMs: Long,
    ): Int {
        if (current.tapCount <= 0 || current.lastTapElapsedMs < 0L) {
            return 0
        }
        if (nowElapsedMs < current.lastTapElapsedMs) {
            return 0
        }
        if ((nowElapsedMs - current.lastTapElapsedMs) > RESET_WINDOW_MS) {
            return 0
        }
        return current.tapCount.coerceIn(0, REQUIRED_TAPS)
    }
}
