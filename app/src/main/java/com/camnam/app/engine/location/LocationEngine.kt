package com.camnam.app.engine.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.camnam.app.compat.LocationCompat
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Snapshot of the most recent valid [LocationOutcome] acquired by [LocationEngine]
 * with both wall-clock and monotonic timestamps for zero-polling UI display.
 */
data class CachedLocationSnapshot(
    val outcome: LocationOutcome,
    val acquiredAtEpochMs: Long,
    val acquiredAtElapsedMs: Long,
)

/**
 * Monotonic clock abstraction for deterministic JVM unit testing of [LocationEngine].
 */
interface LocationClock {
    fun elapsedRealtimeMs(): Long
    fun elapsedRealtimeNanos(): Long
}

object SystemLocationClock : LocationClock {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

/**
 * Platform `LocationManager` abstraction enabling deterministic JVM testing and guaranteed
 * `removeUpdates()` verification without GMS / Play Services.
 */
interface PlatformLocationSource {
    fun hasLocationPermission(): Boolean
    fun availableRaceProviders(): List<String>
    fun liveLocationFlow(providers: List<String>): Flow<LocationFix>
    fun getLastKnownFixes(): List<LocationFix>
}

@Singleton
class AndroidPlatformLocationSource @Inject constructor(
    @ApplicationContext private val context: Context,
) : PlatformLocationSource {

    private val locationManager: LocationManager?
        get() = context.getSystemService(LocationManager::class.java)

    override fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    override fun availableRaceProviders(): List<String> {
        val manager = locationManager ?: return emptyList()
        return LocationCompat.availableRaceProviders(manager)
    }

    @SuppressLint("MissingPermission")
    override fun liveLocationFlow(providers: List<String>): Flow<LocationFix> = callbackFlow {
        val manager = locationManager
        if (manager == null || providers.isEmpty() || !hasLocationPermission()) {
            close()
            return@callbackFlow
        }

        val handlerThread = HandlerThread("camnam-loc").apply { start() }
        val looper = handlerThread.looper
        val listeners = mutableListOf<LocationListener>()

        try {
            for (provider in providers) {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        trySend(location.toLocationFix(provider))
                    }

                    @Deprecated("Deprecated in API 29")
                    override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) = Unit

                    override fun onProviderEnabled(p: String) = Unit
                    override fun onProviderDisabled(p: String) = Unit
                }
                try {
                    manager.requestLocationUpdates(
                        provider,
                        RACE_MIN_TIME_MS,
                        0f,
                        listener,
                        looper,
                    )
                    listeners += listener
                } catch (_: SecurityException) {
                    // Provider cannot be accessed with current permissions.
                } catch (_: IllegalArgumentException) {
                    // Provider unavailable on this device (e.g. non-GMS AOSP without fused).
                }
            }
        } catch (t: Throwable) {
            for (listener in listeners) {
                runCatching { manager.removeUpdates(listener) }
            }
            handlerThread.quitSafely()
            throw t
        }

        if (listeners.isEmpty()) {
            handlerThread.quitSafely()
            close()
            return@callbackFlow
        }

        awaitClose {
            for (listener in listeners) {
                runCatching { manager.removeUpdates(listener) }
            }
            handlerThread.quitSafely()
        }
    }

    override fun getLastKnownFixes(): List<LocationFix> {
        val manager = locationManager ?: return emptyList()
        if (!hasLocationPermission()) return emptyList()
        val enabledProviders = runCatching { manager.getProviders(true) }.getOrDefault(emptyList())
        return enabledProviders.mapNotNull { provider ->
            LocationCompat.getLastKnownLocationSafe(manager, provider)?.toLocationFix(provider)
        }
    }

    private fun Location.toLocationFix(fallbackProvider: String): LocationFix = LocationFix(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else Float.NaN,
        provider = provider ?: fallbackProvider,
        elapsedRealtimeNanos = elapsedRealtimeNanos,
    )

    companion object {
        private const val RACE_MIN_TIME_MS = 1_000L
    }
}

/**
 * Unified offline high-accuracy location engine shared by SOS, SMS locate/track, intruder alerts,
 * SIM change, and low-battery alerts (`direct` flavor; returns [LocationOutcome.Unavailable] in `play`).
 *
 * Uses strictly platform `LocationManager` + `TelephonyManager` (zero GMS / Play Services, zero network).
 * Canonical pipeline: `docs/ARCHITECTURE.md §2.2`.
 */
@Singleton
class LocationEngine internal constructor(
    private val capabilities: FlavorCapabilities,
    private val locationSource: PlatformLocationSource,
    private val cellTowerReader: CellTowerReader,
    private val scorer: FixQualityScorer,
    private val clock: LocationClock,
    private val wallClockMs: () -> Long,
) {

    @Inject
    constructor(
        capabilities: FlavorCapabilities,
        locationSource: PlatformLocationSource,
        cellTowerReader: CellTowerReader,
        scorer: FixQualityScorer,
        clock: LocationClock,
    ) : this(
        capabilities = capabilities,
        locationSource = locationSource,
        cellTowerReader = cellTowerReader,
        scorer = scorer,
        clock = clock,
        wallClockMs = System::currentTimeMillis,
    )

    private val _lastAcquiredLocation = MutableStateFlow<CachedLocationSnapshot?>(null)
    val lastAcquiredLocation: StateFlow<CachedLocationSnapshot?> = _lastAcquiredLocation.asStateFlow()

    suspend fun acquireBestFix(
        windowMs: Long = DEFAULT_WINDOW_MS,
        cellTimeoutMs: Long = CellTowerReader.DEFAULT_TIMEOUT_MS,
    ): LocationOutcome {
        if (!capabilities.supportsLocation) {
            return LocationOutcome.Unavailable("location_unsupported_in_flavor")
        }
        if (!locationSource.hasLocationPermission()) {
            return LocationOutcome.Unavailable("location_permission_missing")
        }

        val boundedWindowMs = windowMs.coerceIn(MIN_WINDOW_MS, MAX_WINDOW_MS)
        val providers = locationSource.availableRaceProviders()

        // 1. Live multi-provider race with bounded 12–15s window & early exit
        val bestLive = if (providers.isNotEmpty()) {
            runLiveRace(providers, boundedWindowMs)
        } else {
            null
        }
        if (bestLive != null) {
            val ageMs = bestLive.ageMs(clock.elapsedRealtimeNanos())
            val outcome = bestLive.toCoordinatesOutcome(ageMs = ageMs, isLastKnownFallback = false)
            recordAcquiredLocation(outcome)
            return outcome
        }

        // 2. Fallback 2: Recent last-known fix (<= 10 minutes)
        val nowNanos = clock.elapsedRealtimeNanos()
        val bestLastKnown = scorer.selectBest(
            candidates = locationSource.getLastKnownFixes(),
            nowElapsedRealtimeNanos = nowNanos,
            maxAgeMs = FixQualityScorer.MAX_LAST_KNOWN_AGE_MS,
        )
        if (bestLastKnown != null) {
            val outcome = bestLastKnown.fix.toCoordinatesOutcome(
                ageMs = bestLastKnown.ageMs,
                isLastKnownFallback = true,
            )
            recordAcquiredLocation(outcome)
            return outcome
        }

        // 3. Fallback 3: Raw serving Cell Tower snapshot (NR / LTE / WCDMA / GSM)
        val cellFallback = cellTowerReader.readServingCell(timeoutMs = cellTimeoutMs)
        if (cellFallback != null) {
            recordAcquiredLocation(cellFallback)
            return cellFallback
        }

        return LocationOutcome.Unavailable("no_fix_or_cell_available")
    }

    /**
     * Returns the best recent cached location fix without registering any live GPS listener
     * (safe to call in `IDLE`, e.g., manual WhatsApp share preparation).
     */
    fun readLastKnownCachedFix(): LocationOutcome {
        if (!capabilities.supportsLocation) {
            return LocationOutcome.Unavailable("location_unsupported_in_flavor")
        }
        if (!locationSource.hasLocationPermission()) {
            return LocationOutcome.Unavailable("location_permission_missing")
        }
        val nowNanos = clock.elapsedRealtimeNanos()
        val bestLastKnown = scorer.selectBest(
            candidates = locationSource.getLastKnownFixes(),
            nowElapsedRealtimeNanos = nowNanos,
            maxAgeMs = FixQualityScorer.MAX_LAST_KNOWN_AGE_MS,
        )
        if (bestLastKnown != null) {
            return bestLastKnown.fix.toCoordinatesOutcome(
                ageMs = bestLastKnown.ageMs,
                isLastKnownFallback = true,
            )
        }
        val snapshot = _lastAcquiredLocation.value
        if (snapshot != null) {
            val elapsedSinceMs = clock.elapsedRealtimeMs() - snapshot.acquiredAtElapsedMs
            if (elapsedSinceMs in 0L..FixQualityScorer.MAX_LAST_KNOWN_AGE_MS) {
                return when (val outcome = snapshot.outcome) {
                    is LocationOutcome.Coordinates -> {
                        val totalAgeMs = outcome.ageMs + elapsedSinceMs
                        if (totalAgeMs in 0L..FixQualityScorer.MAX_LAST_KNOWN_AGE_MS) {
                            outcome.copy(
                                ageMs = totalAgeMs,
                                isLastKnownFallback = true,
                            )
                        } else {
                            LocationOutcome.Unavailable("no_cached_fix")
                        }
                    }
                    is LocationOutcome.CellTowerFallback -> outcome
                    is LocationOutcome.Unavailable -> LocationOutcome.Unavailable("no_cached_fix")
                }
            }
        }
        return LocationOutcome.Unavailable("no_cached_fix")
    }

    private fun recordAcquiredLocation(outcome: LocationOutcome) {
        _lastAcquiredLocation.value = CachedLocationSnapshot(
            outcome = outcome,
            acquiredAtEpochMs = wallClockMs(),
            acquiredAtElapsedMs = clock.elapsedRealtimeMs(),
        )
    }

    private suspend fun runLiveRace(
        providers: List<String>,
        windowMs: Long,
    ): LocationFix? {
        val startElapsedMs = clock.elapsedRealtimeMs()
        val bestLock = Any()
        var bestFix: LocationFix? = null

        try {
            withTimeoutOrNull(windowMs) {
                coroutineScope {
                    val flowJob = launch {
                        locationSource.liveLocationFlow(providers).collect { candidate ->
                            val nowNanos = clock.elapsedRealtimeNanos()
                            if (!scorer.isAcceptableLiveFix(candidate, nowNanos)) {
                                return@collect
                            }
                            val candidateScore = scorer.score(candidate, nowNanos)
                            synchronized(bestLock) {
                                val currentBest = bestFix
                                // Dynamically rescore currentBest at nowNanos so older fixes age accurately.
                                val currentBestScore = if (currentBest != null) {
                                    scorer.score(currentBest, nowNanos)
                                } else {
                                    Float.POSITIVE_INFINITY
                                }
                                if (currentBest == null || candidateScore < currentBestScore) {
                                    bestFix = candidate
                                }
                            }
                            val raceElapsedMs = (clock.elapsedRealtimeMs() - startElapsedMs)
                                .coerceAtLeast(0L)
                            if (scorer.shouldEarlyExit(candidate, nowNanos, raceElapsedMs)) {
                                throw EarlyExitSignal()
                            }
                        }
                    }

                    // Also re-check best candidate at the 6_000ms relaxed early-exit threshold
                    val relaxedCheckJob = launch {
                        delay(FixQualityScorer.EARLY_EXIT_RELAXED_AFTER_MS)
                        val currentBest = synchronized(bestLock) { bestFix }
                        if (currentBest != null) {
                            val nowNanos = clock.elapsedRealtimeNanos()
                            val raceElapsedMs = (clock.elapsedRealtimeMs() - startElapsedMs)
                                .coerceAtLeast(FixQualityScorer.EARLY_EXIT_RELAXED_AFTER_MS)
                            if (scorer.shouldEarlyExit(currentBest, nowNanos, raceElapsedMs)) {
                                flowJob.cancel(EarlyExitSignal())
                            }
                        }
                    }

                    try {
                        flowJob.join()
                    } finally {
                        relaxedCheckJob.cancel()
                    }
                }
            }
        } catch (_: EarlyExitSignal) {
            // Expected fast-path termination; callbackFlow awaitClose has already removed updates.
        }

        return synchronized(bestLock) { bestFix }
    }

    private class EarlyExitSignal : CancellationException("Early exit threshold reached")

    companion object {
        const val MIN_WINDOW_MS = 12_000L
        const val DEFAULT_WINDOW_MS = 15_000L
        const val MAX_WINDOW_MS = 15_000L
    }
}
