package com.camnam.app.coordinator

/**
 * Result of evaluating local debounce and global SOS cooldown rules.
 */
sealed interface CooldownDecision {
    data object Allowed : CooldownDecision
    data class RejectedLocalDebounce(val remainingMs: Long) : CooldownDecision
    data class RejectedGlobalSosCooldown(val remainingMs: Long) : CooldownDecision
}

/**
 * Pure-Kotlin monotonic anti-spam guard enforcing:
 * - `3_000ms` local trigger debounce (UI / 4x Power / Widget / QS Tile)
 * - `60_000ms` global SOS re-trigger cooldown (bypassed by `TriggerSource.SAFETY_TIMER`
 *   when `SafetyTimerGraceExpired` fires)
 *
 * Uses strictly monotonic `elapsedRealtime` timestamps (never wall-clock `System.currentTimeMillis`)
 * so user or network clock jumps cannot bypass or extend cooldown windows.
 */
class CooldownGuard(
    private val localDebounceMs: Long = DEFAULT_LOCAL_DEBOUNCE_MS,
    private val globalSosCooldownMs: Long = DEFAULT_GLOBAL_SOS_COOLDOWN_MS,
) {
    private var lastLocalTriggerAtElapsedMs: Long? = null
    private var lastSosTriggeredAtElapsedMs: Long? = null

    fun evaluateLocalTrigger(
        nowElapsedMs: Long,
        lastLocalMs: Long? = lastLocalTriggerAtElapsedMs,
    ): CooldownDecision {
        if (lastLocalMs != null) {
            val delta = nowElapsedMs - lastLocalMs
            if (delta in 0 until localDebounceMs) {
                return CooldownDecision.RejectedLocalDebounce(localDebounceMs - delta)
            }
        }
        return CooldownDecision.Allowed
    }

    fun evaluateSosTrigger(
        source: TriggerSource,
        nowElapsedMs: Long,
        lastLocalMs: Long? = lastLocalTriggerAtElapsedMs,
        lastSosMs: Long? = lastSosTriggeredAtElapsedMs,
    ): CooldownDecision {
        // Automatic SafetyTimer grace expiration bypasses manual local/global SOS cooldowns.
        if (source == TriggerSource.SAFETY_TIMER) {
            return CooldownDecision.Allowed
        }

        if (isLocalTriggerSource(source)) {
            val localDecision = evaluateLocalTrigger(nowElapsedMs, lastLocalMs)
            if (localDecision !is CooldownDecision.Allowed) {
                return localDecision
            }
        }

        if (lastSosMs != null) {
            val delta = nowElapsedMs - lastSosMs
            if (delta in 0 until globalSosCooldownMs) {
                return CooldownDecision.RejectedGlobalSosCooldown(globalSosCooldownMs - delta)
            }
        }
        return CooldownDecision.Allowed
    }

    fun tryAcquireLocalTrigger(nowElapsedMs: Long): CooldownDecision {
        val decision = evaluateLocalTrigger(nowElapsedMs)
        if (decision is CooldownDecision.Allowed) {
            lastLocalTriggerAtElapsedMs = nowElapsedMs
        }
        return decision
    }

    fun tryAcquireSosTrigger(
        source: TriggerSource,
        nowElapsedMs: Long,
    ): CooldownDecision {
        val decision = evaluateSosTrigger(source, nowElapsedMs)
        if (decision is CooldownDecision.Allowed) {
            if (isLocalTriggerSource(source)) {
                lastLocalTriggerAtElapsedMs = nowElapsedMs
            }
            lastSosTriggeredAtElapsedMs = nowElapsedMs
        }
        return decision
    }

    fun recordLocalTrigger(nowElapsedMs: Long) {
        lastLocalTriggerAtElapsedMs = nowElapsedMs
    }

    fun recordSosTriggered(nowElapsedMs: Long) {
        lastSosTriggeredAtElapsedMs = nowElapsedMs
    }

    fun reset() {
        lastLocalTriggerAtElapsedMs = null
        lastSosTriggeredAtElapsedMs = null
    }

    private fun isLocalTriggerSource(source: TriggerSource): Boolean = when (source) {
        TriggerSource.UI_TAP,
        TriggerSource.POWER_BUTTON_4X,
        TriggerSource.HOME_WIDGET,
        TriggerSource.QS_TILE,
        -> true

        else -> false
    }

    companion object {
        const val DEFAULT_LOCAL_DEBOUNCE_MS = 3_000L
        const val DEFAULT_GLOBAL_SOS_COOLDOWN_MS = 60_000L
    }
}
