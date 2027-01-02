package com.camnam.app.direct

import com.camnam.app.direct.sms.SmsEngine
import com.camnam.app.direct.sms.SmsRateLimiter

/**
 * Pure-Kotlin dynamic `PARTIAL_WAKE_LOCK` timeout budget calculator (`ISS-10`, zero `android.*`).
 *
 * Ensures locked-screen / Doze telemetry bursts (SOS fallback, Intruder, SIM-Change, Low-Battery,
 * `LOCATE`, `TRACK`) never drop CPU wake mid-burst across location acquisition, cell fallback,
 * per-contact SMS #1→#2 spacing, `sentIntent` wait, and bounded retry/failover, while remaining
 * strictly upper-bounded and always released immediately in `try/finally`.
 */
object WakeLockBudgetPolicy {

    const val DEFAULT_LOCATION_WINDOW_MS = 25_000L
    const val DEFAULT_CELL_FALLBACK_MS = 3_000L
    const val DEFAULT_SAFETY_BUFFER_MS = 5_000L
    const val CALL_SETTLE_MARGIN_MS = 3_000L
    const val MIN_BUDGET_MS = 20_000L
    const val MAX_BUDGET_MS = 180_000L

    fun computeAlertPairBurstBudgetMs(
        contactCount: Int,
        locationWindowMs: Long = DEFAULT_LOCATION_WINDOW_MS,
        cellFallbackMs: Long = DEFAULT_CELL_FALLBACK_MS,
        pairSpacingMs: Long = SmsRateLimiter.DEFAULT_MIN_RECIPIENT_SPACING_MS,
        sentIntentTimeoutMs: Long = SmsEngine.SENT_INTENT_TIMEOUT_MS,
        retryMarginMs: Long = SmsEngine.RETRY_DELAY_MS + SmsEngine.SENT_INTENT_TIMEOUT_MS,
        includeCallMargin: Boolean = false,
        safetyBufferMs: Long = DEFAULT_SAFETY_BUFFER_MS,
    ): Long {
        val safeContacts = contactCount.coerceIn(1, 2)
        val perContactMs = pairSpacingMs.coerceAtLeast(0L) +
            (2L * sentIntentTimeoutMs.coerceAtLeast(0L)) +
            retryMarginMs.coerceAtLeast(0L)
        val total = locationWindowMs.coerceAtLeast(0L) +
            cellFallbackMs.coerceAtLeast(0L) +
            (safeContacts * perContactMs) +
            (if (includeCallMargin) CALL_SETTLE_MARGIN_MS else 0L) +
            safetyBufferMs.coerceAtLeast(0L)
        return total.coerceIn(MIN_BUDGET_MS, MAX_BUDGET_MS)
    }

    fun computeSingleSmsBurstBudgetMs(
        contactCount: Int,
        sentIntentTimeoutMs: Long = SmsEngine.SENT_INTENT_TIMEOUT_MS,
        retryMarginMs: Long = SmsEngine.RETRY_DELAY_MS + SmsEngine.SENT_INTENT_TIMEOUT_MS,
        safetyBufferMs: Long = DEFAULT_SAFETY_BUFFER_MS,
    ): Long {
        val safeContacts = contactCount.coerceIn(1, 2)
        val perContactMs = sentIntentTimeoutMs.coerceAtLeast(0L) + retryMarginMs.coerceAtLeast(0L)
        val total = (safeContacts * perContactMs) + safetyBufferMs.coerceAtLeast(0L)
        return total.coerceIn(MIN_BUDGET_MS, MAX_BUDGET_MS)
    }
}
