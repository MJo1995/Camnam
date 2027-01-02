package com.camnam.app.direct.sms

import java.util.ArrayDeque
import kotlinx.coroutines.delay

sealed interface RateLimitDecision {
    data object Allowed : RateLimitDecision
    data class WaitRequired(val waitMs: Long) : RateLimitDecision
    data class RateLimited(val retryAfterMs: Long) : RateLimitDecision
}

/**
 * Pure-Kotlin thread-safe rolling-window SMS burst limiter (zero `android.*` imports).
 *
 * Enforces `ARCHITECTURE.md §2.5`:
 * - Maximum [maxSegmentsPerWindow] segments (`6`) across all recipients in any [windowMs] (`60_000ms`)
 *   rolling window — matching a full 3-contact Zero-URL 2-SMS SOS burst (`3 x 2 = 6`).
 * - Minimum [minRecipientSpacingMs] (`1_500ms`) spacing between consecutive sends to the same
 *   normalized recipient so SMS #1 and SMS #2 never collide or trigger spam filters.
 */
class SmsRateLimiter(
    private val clockElapsedMs: () -> Long,
    private val maxSegmentsPerWindow: Int = DEFAULT_MAX_SEGMENTS_PER_WINDOW,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val minRecipientSpacingMs: Long = DEFAULT_MIN_RECIPIENT_SPACING_MS,
) {
    private val lock = Any()
    private val segmentTimestamps = ArrayDeque<Long>()
    private val lastSentByRecipient = HashMap<String, Long>()
    private var lastObservedNowMs: Long? = null

    init {
        require(maxSegmentsPerWindow > 0) { "maxSegmentsPerWindow must be > 0" }
        require(windowMs > 0L) { "windowMs must be > 0" }
        require(minRecipientSpacingMs >= 0L) { "minRecipientSpacingMs must be >= 0" }
    }

    data class Reservation(
        val normalizedRecipient: String,
        val timestampMs: Long,
        val segments: Int,
        val previousRecipientTimestampMs: Long?,
    )

    data class PairReservation(
        val first: Reservation,
        val second: Reservation?,
    )

    fun currentClockElapsedMs(): Long = clockElapsedMs()

    fun hasWindowCapacity(segments: Int): Boolean {
        if (segments <= 0 || segments > maxSegmentsPerWindow) return false
        synchronized(lock) {
            pruneExpiredLocked(clockElapsedMs())
            return segments <= maxSegmentsPerWindow - segmentTimestamps.size
        }
    }

    fun tryAcquire(
        recipient: String,
        segments: Int = 1,
    ): RateLimitDecision = tryAcquireWithReservation(recipient, segments).first

    private fun tryAcquireWithReservation(
        recipient: String,
        segments: Int = 1,
    ): Pair<RateLimitDecision, Reservation?> {
        if (segments <= 0 || segments > maxSegmentsPerWindow) {
            return RateLimitDecision.RateLimited(retryAfterMs = windowMs) to null
        }
        val normalizedRecipient = normalizeRecipient(recipient)
        if (normalizedRecipient.isEmpty()) {
            return RateLimitDecision.RateLimited(retryAfterMs = windowMs) to null
        }

        synchronized(lock) {
            val now = clockElapsedMs()
            pruneExpiredLocked(now)

            if (segments > maxSegmentsPerWindow - segmentTimestamps.size) {
                val neededToExpire = segments - (maxSegmentsPerWindow - segmentTimestamps.size)
                val targetTs = timestampAt(neededToExpire - 1)
                val elapsed = if (now >= targetTs) now - targetTs else 0L
                val retryAfter = (windowMs - elapsed).coerceIn(1L, windowMs)
                return RateLimitDecision.RateLimited(retryAfterMs = retryAfter) to null
            }

            val lastSent = lastSentByRecipient[normalizedRecipient]
            if (lastSent != null && now >= lastSent) {
                val elapsedSinceRecipient = now - lastSent
                if (elapsedSinceRecipient < minRecipientSpacingMs) {
                    return RateLimitDecision.WaitRequired(
                        waitMs = minRecipientSpacingMs - elapsedSinceRecipient,
                    ) to null
                }
            }

            repeat(segments) {
                segmentTimestamps.addLast(now)
            }
            lastSentByRecipient[normalizedRecipient] = now
            return RateLimitDecision.Allowed to Reservation(
                normalizedRecipient = normalizedRecipient,
                timestampMs = now,
                segments = segments,
                previousRecipientTimestampMs = lastSent,
            )
        }
    }

    /**
     * Atomically reserves window quota for an entire 2-SMS alert pair (`firstSegments + secondSegments`)
     * under a single lock so concurrent triggers can NEVER emit SMS #1 while rate-limiting SMS #2.
     */
    suspend fun acquirePairReservationWithSpacing(
        recipient: String,
        firstSegments: Int,
        secondSegments: Int,
        delayFn: (suspend (Long) -> Unit)? = null,
    ): PairReservation? {
        if (firstSegments <= 0 || secondSegments < 0) return null
        val totalSegments = firstSegments + secondSegments
        val combined = acquireReservationWithSpacing(
            recipient = recipient,
            segments = totalSegments,
            delayFn = delayFn,
        ) ?: return null
        val firstRes = Reservation(
            normalizedRecipient = combined.normalizedRecipient,
            timestampMs = combined.timestampMs,
            segments = firstSegments,
            previousRecipientTimestampMs = combined.previousRecipientTimestampMs,
        )
        val secondRes = if (secondSegments > 0) {
            Reservation(
                normalizedRecipient = combined.normalizedRecipient,
                timestampMs = combined.timestampMs,
                segments = secondSegments,
                previousRecipientTimestampMs = combined.timestampMs,
            )
        } else {
            null
        }
        return PairReservation(first = firstRes, second = secondRes)
    }

    fun recipientSpacingMs(): Long = minRecipientSpacingMs

    /**
     * Advances per-recipient last-sent timestamp when SMS #2 actually dispatches after spacing.
     */
    fun markRecipientDispatched(normalizedRecipient: String) {
        if (normalizedRecipient.isEmpty()) return
        synchronized(lock) {
            val now = clockElapsedMs()
            pruneExpiredLocked(now)
            lastSentByRecipient[normalizedRecipient] = now
        }
    }

    /**
     * Waits for per-recipient spacing outside the lock (up to [MAX_SPACING_RETRIES] attempts),
     * returning `true` when capacity was acquired or `false` if rolling window capacity is full.
     */
    suspend fun acquireWithSpacing(
        recipient: String,
        segments: Int = 1,
        delayFn: (suspend (Long) -> Unit)? = null,
    ): Boolean = acquireReservationWithSpacing(recipient, segments, delayFn) != null

    /**
     * Same as [acquireWithSpacing], returning a [Reservation] receipt so pre-IPC send failures
     * (e.g., `SecurityException`) can roll back unconsumed quota and spacing immediately.
     */
    suspend fun acquireReservationWithSpacing(
        recipient: String,
        segments: Int = 1,
        delayFn: (suspend (Long) -> Unit)? = null,
    ): Reservation? {
        repeat(MAX_SPACING_RETRIES) {
            val (decision, reservation) = tryAcquireWithReservation(recipient = recipient, segments = segments)
            when (decision) {
                RateLimitDecision.Allowed -> return reservation
                is RateLimitDecision.RateLimited -> return null
                is RateLimitDecision.WaitRequired -> {
                    val waitMs = decision.waitMs.coerceAtLeast(1L)
                    if (delayFn != null) delayFn(waitMs) else delay(waitMs)
                }
            }
        }
        return null
    }

    fun refund(reservation: Reservation) {
        synchronized(lock) {
            var removed = 0
            val iter = segmentTimestamps.descendingIterator()
            while (iter.hasNext() && removed < reservation.segments) {
                if (iter.next() == reservation.timestampMs) {
                    iter.remove()
                    removed++
                }
            }
            if (lastSentByRecipient[reservation.normalizedRecipient] == reservation.timestampMs) {
                val prev = reservation.previousRecipientTimestampMs
                if (prev != null) {
                    lastSentByRecipient[reservation.normalizedRecipient] = prev
                } else {
                    lastSentByRecipient.remove(reservation.normalizedRecipient)
                }
            }
        }
    }

    fun usedSegmentsInCurrentWindow(): Int = synchronized(lock) {
        pruneExpiredLocked(clockElapsedMs())
        segmentTimestamps.size
    }

    private fun timestampAt(index: Int): Long {
        var i = 0
        for (ts in segmentTimestamps) {
            if (i == index) return ts
            i++
        }
        return segmentTimestamps.first()
    }

    private fun pruneExpiredLocked(now: Long) {
        val prev = lastObservedNowMs
        if (prev != null && now < prev) {
            // Clock jumped backward (non-monotonic source/test reset): clear stale future entries
            // so the rolling window cannot freeze permanently or leak map entries.
            segmentTimestamps.clear()
            lastSentByRecipient.clear()
            lastObservedNowMs = now
            return
        }
        lastObservedNowMs = now

        while (segmentTimestamps.isNotEmpty()) {
            val oldest = segmentTimestamps.first()
            if (now >= oldest && now - oldest >= windowMs) {
                segmentTimestamps.removeFirst()
            } else {
                break
            }
        }
        val recipientTtlMs = maxOf(windowMs, minRecipientSpacingMs)
        val iterator = lastSentByRecipient.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now >= entry.value && now - entry.value >= recipientTtlMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_SEGMENTS_PER_WINDOW = 6
        const val DEFAULT_WINDOW_MS = 60_000L
        const val DEFAULT_MIN_RECIPIENT_SPACING_MS = 3_500L
        const val MAX_SPACING_RETRIES = 8

        fun normalizeRecipient(recipient: String): String {
            val digitsOnly = buildString(recipient.length) {
                for (ch in recipient) {
                    if (Character.getType(ch) == Character.FORMAT.toInt()) continue
                    if (ch == '+' && isEmpty()) {
                        append('+')
                    } else if (ch in '0'..'9') {
                        append(ch)
                    }
                }
            }
            val canonical = if (digitsOnly.startsWith("00") && digitsOnly.length > 2) {
                "+" + digitsOnly.substring(2)
            } else {
                digitsOnly
            }
            return if (canonical.any { it in '0'..'9' }) canonical else ""
        }
    }
}
