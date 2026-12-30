package com.camnam.app.ui.vault

import android.os.SystemClock
import com.camnam.app.data.SecurityPreferencesRepo
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class VaultLockoutState(
    val failedAttempts: Int = 0,
    val lockoutUntilEpochMs: Long = 0L,
    val remainingSeconds: Int = 0,
) {
    val isLockedOut: Boolean get() = remainingSeconds > 0
}

/**
 * Pure-Kotlin singleton enforcing the `S05` 5-fail / 30-second Vault PIN lockout
 * using BOTH:
 * - Monotonic `elapsedRealtime()` deadline while process stays alive (immune to wall-clock jumps), AND
 * - Persisted `vaultPinFailedAttempts` / `vaultPinLockoutUntilEpochMs` in encrypted `SecurityPreferences`
 *   (survives process death & force-stop, clamped to `<= 30s`).
 *
 * **Never** wipes vault data (only authenticated `SmsRemoteWipe` erases the vault).
 */
@Singleton
class VaultPinLockoutTracker internal constructor(
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val wallClockMs: () -> Long,
    private val elapsedClockMs: () -> Long = wallClockMs,
) {
    @Inject
    constructor(
        securityPreferencesRepo: SecurityPreferencesRepo,
    ) : this(
        securityPreferencesRepo = securityPreferencesRepo,
        wallClockMs = System::currentTimeMillis,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private val mutex = Mutex()

    @Volatile
    private var cachedFailedAttempts = 0

    @Volatile
    private var cachedLockoutUntilEpochMs = 0L

    @Volatile
    private var cachedLockoutUntilElapsedMs = 0L

    suspend fun currentState(nowEpochMs: Long = wallClockMs()): VaultLockoutState = mutex.withLock {
        val nowElapsed = elapsedClockMs()
        val prefs = runCatching { securityPreferencesRepo.current() }.getOrNull()
        if (prefs != null) {
            cachedFailedAttempts = prefs.vaultPinFailedAttempts.coerceIn(0, MAX_FAILED_ATTEMPTS)
            cachedLockoutUntilEpochMs = clampDeadline(prefs.vaultPinLockoutUntilEpochMs, nowEpochMs)
        } else {
            cachedLockoutUntilEpochMs = clampDeadline(cachedLockoutUntilEpochMs, nowEpochMs)
        }
        val remainingElapsed = computeRemainingSeconds(
            clampDeadline(cachedLockoutUntilElapsedMs, nowElapsed),
            nowElapsed,
        )
        val remainingWall = computeRemainingSeconds(cachedLockoutUntilEpochMs, nowEpochMs)
        val remaining = maxOf(remainingElapsed, remainingWall)
        if (remaining == 0) {
            cachedLockoutUntilEpochMs = 0L
            cachedLockoutUntilElapsedMs = 0L
        }
        VaultLockoutState(
            failedAttempts = cachedFailedAttempts,
            lockoutUntilEpochMs = cachedLockoutUntilEpochMs,
            remainingSeconds = remaining,
        )
    }

    /**
     * Reads in-memory remaining lockout countdown without performing DataStore I/O.
     */
    fun peekRemainingSeconds(nowEpochMs: Long = wallClockMs()): Int {
        val nowElapsed = elapsedClockMs()
        val remElapsed = computeRemainingSeconds(
            clampDeadline(cachedLockoutUntilElapsedMs, nowElapsed),
            nowElapsed,
        )
        val remWall = computeRemainingSeconds(
            clampDeadline(cachedLockoutUntilEpochMs, nowEpochMs),
            nowEpochMs,
        )
        return maxOf(remElapsed, remWall)
    }

    suspend fun recordFailure(nowEpochMs: Long = wallClockMs()): VaultLockoutState = mutex.withLock {
        val nowElapsed = elapsedClockMs()
        val prefs = runCatching { securityPreferencesRepo.current() }.getOrNull()
        val baseAttempts = prefs?.vaultPinFailedAttempts?.coerceAtLeast(0) ?: cachedFailedAttempts
        val activeElapsedDeadline = clampDeadline(cachedLockoutUntilElapsedMs, nowElapsed)
        val activeWallDeadline = clampDeadline(
            prefs?.vaultPinLockoutUntilEpochMs ?: cachedLockoutUntilEpochMs,
            nowEpochMs,
        )
        val activeRemaining = maxOf(
            computeRemainingSeconds(activeElapsedDeadline, nowElapsed),
            computeRemainingSeconds(activeWallDeadline, nowEpochMs),
        )
        if (activeRemaining > 0) {
            return@withLock VaultLockoutState(
                failedAttempts = baseAttempts,
                lockoutUntilEpochMs = activeWallDeadline,
                remainingSeconds = activeRemaining,
            )
        }

        val nextAttempts = baseAttempts + 1
        return@withLock if (nextAttempts >= MAX_FAILED_ATTEMPTS) {
            val wallDeadline = nowEpochMs + LOCKOUT_DURATION_MS
            val elapsedDeadline = nowElapsed + LOCKOUT_DURATION_MS
            cachedFailedAttempts = 0
            cachedLockoutUntilEpochMs = wallDeadline
            cachedLockoutUntilElapsedMs = elapsedDeadline
            runCatching {
                securityPreferencesRepo.update { existing ->
                    existing.copy(
                        vaultPinFailedAttempts = 0,
                        vaultPinLockoutUntilEpochMs = wallDeadline,
                    )
                }
            }
            VaultLockoutState(
                failedAttempts = 0,
                lockoutUntilEpochMs = wallDeadline,
                remainingSeconds = computeRemainingSeconds(elapsedDeadline, nowElapsed),
            )
        } else {
            cachedFailedAttempts = nextAttempts
            cachedLockoutUntilEpochMs = 0L
            cachedLockoutUntilElapsedMs = 0L
            runCatching {
                securityPreferencesRepo.update { existing ->
                    existing.copy(
                        vaultPinFailedAttempts = nextAttempts,
                        vaultPinLockoutUntilEpochMs = 0L,
                    )
                }
            }
            VaultLockoutState(
                failedAttempts = nextAttempts,
                lockoutUntilEpochMs = 0L,
                remainingSeconds = 0,
            )
        }
    }

    suspend fun recordSuccess() = mutex.withLock {
        cachedFailedAttempts = 0
        cachedLockoutUntilEpochMs = 0L
        cachedLockoutUntilElapsedMs = 0L
        runCatching {
            securityPreferencesRepo.update { existing ->
                existing.copy(
                    vaultPinFailedAttempts = 0,
                    vaultPinLockoutUntilEpochMs = 0L,
                )
            }
        }
    }

    private fun clampDeadline(deadlineMs: Long, nowMs: Long): Long {
        if (deadlineMs <= nowMs) return 0L
        return minOf(deadlineMs, nowMs + LOCKOUT_DURATION_MS)
    }

    private fun computeRemainingSeconds(deadlineMs: Long, nowMs: Long): Int {
        val remainingMs = (deadlineMs - nowMs).coerceIn(0L, LOCKOUT_DURATION_MS)
        if (remainingMs == 0L) return 0
        return ((remainingMs + 999L) / 1_000L).toInt()
    }

    companion object {
        const val MAX_FAILED_ATTEMPTS = 5
        const val LOCKOUT_DURATION_MS = 30_000L
    }
}
