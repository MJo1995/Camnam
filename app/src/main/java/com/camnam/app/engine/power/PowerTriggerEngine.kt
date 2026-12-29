package com.camnam.app.engine.power

/**
 * Pure-Kotlin 4x Power Button sequence detector (`ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF`).
 * Contains ZERO `android.*` imports so JVM unit tests run deterministically with a virtual clock.
 *
 * Canonical contract: `docs/ARCHITECTURE.md §2.6`.
 */
class PowerTriggerEngine(
    private val clockElapsedMs: () -> Long,
    private val requiredPresses: Int = DEFAULT_REQUIRED_PRESSES,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxInterPressGapMs: Long = DEFAULT_MAX_INTER_PRESS_GAP_MS,
    private val duplicateDebounceMs: Long = DEFAULT_DUPLICATE_DEBOUNCE_MS,
    private val postTriggerCooldownMs: Long = DEFAULT_POST_TRIGGER_COOLDOWN_MS,
) {

    init {
        require(requiredPresses >= 2) { "requiredPresses must be >= 2" }
        require(windowMs > 0L) { "windowMs must be > 0" }
        require(maxInterPressGapMs > 0L) { "maxInterPressGapMs must be > 0" }
        require(duplicateDebounceMs >= 0L) { "duplicateDebounceMs must be >= 0" }
        require(postTriggerCooldownMs >= 0L) { "postTriggerCooldownMs must be >= 0" }
    }

    sealed interface TriggerResult {
        data object IgnoredDuplicate : TriggerResult
        data object IgnoredCooldown : TriggerResult
        data class PressRecorded(val count: Int, val required: Int) : TriggerResult
        data class Triggered(val triggeredAtMs: Long) : TriggerResult
    }

    private val lock = Any()
    private val presses = ArrayDeque<Long>()
    private var lastTriggerMs: Long = UNSET
    private var lastAcceptedEventMs: Long = UNSET

    /**
     * Records a screen toggle (`ACTION_SCREEN_ON` or `ACTION_SCREEN_OFF`) at the current
     * monotonic clock timestamp and evaluates whether the 4x trigger sequence has completed.
     */
    fun onScreenToggle(): TriggerResult = synchronized(lock) {
        val now = clockElapsedMs()

        // 1. Post-trigger cooldown gate
        if (lastTriggerMs != UNSET && (now - lastTriggerMs) < postTriggerCooldownMs) {
            return@synchronized TriggerResult.IgnoredCooldown
        }

        // 2. Duplicate / hardware bounce debounce gate
        if (lastAcceptedEventMs != UNSET && (now - lastAcceptedEventMs) < duplicateDebounceMs) {
            return@synchronized TriggerResult.IgnoredDuplicate
        }

        lastAcceptedEventMs = now

        // 3. Inter-press gap check: reset sequence if gap exceeds maxInterPressGapMs
        if (presses.isNotEmpty() && (now - presses.last()) > maxInterPressGapMs) {
            presses.clear()
        }

        // 4. Append press and prune timestamps older than windowMs
        presses.addLast(now)
        while (presses.isNotEmpty() && (now - presses.first()) > windowMs) {
            presses.removeFirst()
        }

        // 5. Trigger once requiredPresses accumulate inside the rolling window
        if (presses.size >= requiredPresses) {
            presses.clear()
            lastTriggerMs = now
            return@synchronized TriggerResult.Triggered(now)
        }

        TriggerResult.PressRecorded(count = presses.size, required = requiredPresses)
    }

    fun reset() = synchronized(lock) {
        presses.clear()
        lastTriggerMs = UNSET
        lastAcceptedEventMs = UNSET
    }

    companion object {
        const val DEFAULT_REQUIRED_PRESSES = 4
        const val DEFAULT_WINDOW_MS = 5_000L
        const val DEFAULT_MAX_INTER_PRESS_GAP_MS = 1_800L
        const val DEFAULT_DUPLICATE_DEBOUNCE_MS = 180L
        const val DEFAULT_POST_TRIGGER_COOLDOWN_MS = 4_000L

        private const val UNSET = Long.MIN_VALUE
    }
}
