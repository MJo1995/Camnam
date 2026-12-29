package com.camnam.app.direct.trampoline

import com.camnam.app.coordinator.CameraLens
import com.camnam.app.gateway.TrampolineLaunchResult
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred

/**
 * Strongly typed lock-screen trampoline launch target.
 * Held strictly in-process so `LockScreenTrampolineActivity` receives ONLY an opaque
 * short-lived `requestToken` (never nested `Intent` extras — Android 16 compliance).
 */
sealed interface TrampolineTarget {
    data class StartRecording(
        val sessionId: String,
        val lensFacing: CameraLens,
        val audioEnabled: Boolean,
        val torchEnabled: Boolean,
    ) : TrampolineTarget

    data class StartSosTracking(
        val intervalMinutes: Int,
        val endsAtEpochMs: Long,
        val sendImmediately: Boolean,
    ) : TrampolineTarget

    data class StartAntiTheftTracking(
        val senderNumber: String,
        val subscriptionId: Int,
        val intervalMinutes: Int,
        val endsAtEpochMs: Long,
        val sendImmediately: Boolean,
    ) : TrampolineTarget

    data class GenericAction(
        val actionToken: String,
    ) : TrampolineTarget
}

data class TrampolineRequest(
    val token: String,
    val target: TrampolineTarget,
    val issuedAtElapsedMs: Long,
    val handoffDeferred: CompletableDeferred<TrampolineLaunchResult>,
)

/**
 * Pure-Kotlin single-use opaque token store for `LockScreenTrampolineActivity` handoffs.
 *
 * Security invariants:
 * - Zero `android.*` imports (deterministic JVM unit testing via injected clock).
 * - 128-bit `SecureRandom` hex tokens (`32` chars).
 * - Single-use atomic [consume] rejects blank, unknown, replayed, and expired tokens.
 * - Bounded capacity (`MAX_PENDING_TOKENS = 16`), completing evicted deferreds with
 *   [TrampolineLaunchResult.FallbackNotificationPosted].
 */
@Singleton
class TrampolineTokenStore internal constructor(
    private val elapsedClockMs: () -> Long,
    private val tokenTtlMs: Long = DEFAULT_TOKEN_TTL_MS,
    private val tokenGenerator: () -> String = ::generateOpaqueToken,
) {
    @Inject
    constructor() : this(
        elapsedClockMs = { System.nanoTime() / 1_000_000L },
        tokenTtlMs = DEFAULT_TOKEN_TTL_MS,
        tokenGenerator = ::generateOpaqueToken,
    )

    private val lock = Any()
    private val pending = LinkedHashMap<String, TrampolineRequest>()

    fun issue(target: TrampolineTarget): TrampolineRequest {
        val now = elapsedClockMs()
        val toFail = mutableListOf<CompletableDeferred<TrampolineLaunchResult>>()
        val request = synchronized(lock) {
            pruneExpiredLocked(now, toFail)
            while (pending.size >= MAX_PENDING_TOKENS) {
                val oldest = pending.entries.iterator()
                if (!oldest.hasNext()) break
                val evicted = oldest.next().value
                oldest.remove()
                toFail += evicted.handoffDeferred
            }
            var token = tokenGenerator()
            while (token.isBlank() || pending.containsKey(token)) {
                token = tokenGenerator()
            }
            val created = TrampolineRequest(
                token = token,
                target = target,
                issuedAtElapsedMs = now,
                handoffDeferred = CompletableDeferred(),
            )
            pending[token] = created
            created
        }
        toFail.forEach { it.complete(TrampolineLaunchResult.FallbackNotificationPosted) }
        return request
    }

    fun consume(token: String?): TrampolineRequest? {
        if (token.isNullOrBlank()) return null
        val now = elapsedClockMs()
        val toFail = mutableListOf<CompletableDeferred<TrampolineLaunchResult>>()
        val result = synchronized(lock) {
            pruneExpiredLocked(now, toFail)
            val entry = pending.remove(token) ?: return@synchronized null
            if (isExpired(entry, now)) {
                toFail += entry.handoffDeferred
                null
            } else {
                entry
            }
        }
        toFail.forEach { it.complete(TrampolineLaunchResult.FallbackNotificationPosted) }
        return result
    }

    /**
     * Cancels and removes [token] if still unconsumed.
     * Returns `true` if the token was removed before being consumed, or `false` if the
     * trampoline activity already consumed it (meaning `startForegroundService()` may have run).
     */
    fun cancelAndRemove(token: String): Boolean {
        val removed = synchronized(lock) {
            pending.remove(token)
        }
        removed?.handoffDeferred?.complete(TrampolineLaunchResult.FallbackNotificationPosted)
        return removed != null
    }

    internal fun activeCount(): Int = synchronized(lock) { pending.size }

    private fun pruneExpiredLocked(
        nowElapsedMs: Long,
        toFail: MutableList<CompletableDeferred<TrampolineLaunchResult>>,
    ) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (isExpired(entry, nowElapsedMs)) {
                iterator.remove()
                toFail += entry.handoffDeferred
            }
        }
    }

    private fun isExpired(entry: TrampolineRequest, nowElapsedMs: Long): Boolean {
        val ageMs = nowElapsedMs - entry.issuedAtElapsedMs
        return ageMs < 0L || ageMs > tokenTtlMs
    }

    companion object {
        const val DEFAULT_TOKEN_TTL_MS = 5_000L
        const val MAX_PENDING_TOKENS = 16
        private const val TOKEN_BYTES = 16
        private val secureRandom = SecureRandom()
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun generateOpaqueToken(): String {
            val bytes = ByteArray(TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            val chars = CharArray(TOKEN_BYTES * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }
    }
}
