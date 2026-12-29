package com.camnam.app.engine.location

/**
 * Pure-Kotlin quality scorer and early-exit evaluator for offline location fixes.
 * Zero `android.*` imports — all timestamps use monotonic nanoseconds.
 *
 * Canonical scoring formula (`docs/ARCHITECTURE.md §2.2`):
 * `score = accuracyMeters + (ageMs / 1000f) * 2.0f` (lower is better).
 */
class FixQualityScorer {

    fun score(accuracyMeters: Float, ageMs: Long): Float {
        val nonNegativeAgeMs = ageMs.coerceAtLeast(0L)
        return accuracyMeters + (nonNegativeAgeMs / 1000f) * AGE_PENALTY_PER_SECOND
    }

    fun score(fix: LocationFix, nowElapsedRealtimeNanos: Long): Float =
        score(fix.accuracyMeters, fix.ageMs(nowElapsedRealtimeNanos))

    fun isValidGeometry(fix: LocationFix): Boolean {
        if (!fix.latitude.isFinite() || !fix.longitude.isFinite()) return false
        if (fix.latitude < -90.0 || fix.latitude > 90.0) return false
        if (fix.longitude < -180.0 || fix.longitude > 180.0) return false
        if (!fix.accuracyMeters.isFinite() || fix.accuracyMeters < 0f) return false
        return true
    }

    fun isAcceptableLiveFix(
        fix: LocationFix,
        nowElapsedRealtimeNanos: Long,
    ): Boolean {
        if (!isValidGeometry(fix)) return false
        return fix.ageMs(nowElapsedRealtimeNanos) <= MAX_LIVE_FIX_AGE_MS
    }

    fun isAcceptableLastKnownFix(
        fix: LocationFix,
        nowElapsedRealtimeNanos: Long,
    ): Boolean {
        if (!isValidGeometry(fix)) return false
        return fix.ageMs(nowElapsedRealtimeNanos) <= MAX_LAST_KNOWN_AGE_MS
    }

    /**
     * Early-exit policy (`docs/ARCHITECTURE.md §2.2`):
     * Exit immediately when a fresh fix (`ageMs <= 10_000ms`) achieves `accuracyMeters <= 15.0f`,
     * OR `accuracyMeters <= 20.0f` once `6_000ms` of the race window have elapsed.
     */
    fun shouldEarlyExit(
        fix: LocationFix,
        nowElapsedRealtimeNanos: Long,
        raceElapsedMs: Long,
    ): Boolean {
        if (!isValidGeometry(fix)) return false
        val ageMs = fix.ageMs(nowElapsedRealtimeNanos)
        if (ageMs > EARLY_EXIT_MAX_AGE_MS) return false
        if (fix.accuracyMeters <= EARLY_EXIT_IMMEDIATE_ACCURACY_METERS) return true
        return raceElapsedMs >= EARLY_EXIT_RELAXED_AFTER_MS &&
            fix.accuracyMeters <= EARLY_EXIT_RELAXED_ACCURACY_METERS
    }

    fun selectBest(
        candidates: Iterable<LocationFix>,
        nowElapsedRealtimeNanos: Long,
        maxAgeMs: Long,
    ): ScoredFix? {
        var best: ScoredFix? = null
        for (candidate in candidates) {
            if (!isValidGeometry(candidate)) continue
            val ageMs = candidate.ageMs(nowElapsedRealtimeNanos)
            if (ageMs > maxAgeMs) continue
            val candidateScore = score(candidate.accuracyMeters, ageMs)
            val currentBest = best
            if (currentBest == null || candidateScore < currentBest.score) {
                best = ScoredFix(candidate, ageMs, candidateScore)
            }
        }
        return best
    }

    data class ScoredFix(
        val fix: LocationFix,
        val ageMs: Long,
        val score: Float,
    )

    companion object {
        const val AGE_PENALTY_PER_SECOND = 2.0f
        const val MAX_LIVE_FIX_AGE_MS = 30_000L
        const val MAX_LAST_KNOWN_AGE_MS = 600_000L
        const val EARLY_EXIT_MAX_AGE_MS = 10_000L
        const val EARLY_EXIT_IMMEDIATE_ACCURACY_METERS = 15.0f
        const val EARLY_EXIT_RELAXED_ACCURACY_METERS = 20.0f
        const val EARLY_EXIT_RELAXED_AFTER_MS = 6_000L
    }
}
