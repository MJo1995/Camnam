package com.camnam.app.engine.location

import com.camnam.app.gateway.FlavorCapabilities
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocationEngineTest {

    @Test
    fun earlyExitTriggersImmediatelyOnFresh15mFixAndRemovesUpdates() = runTest {
        val source = FakePlatformLocationSource(
            emitScript = { emit ->
                delay(1_000L)
                emit(fix(accuracy = 45f, ageMs = 0L, provider = "fused"))
                delay(1_000L)
                emit(fix(accuracy = 12f, ageMs = 500L, provider = "gps"))
                delay(20_000L) // Should never wait this long
            },
        )
        val engine = createEngine(source)

        val outcome = engine.acquireBestFix(windowMs = 15_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertEquals(12f, coords.accuracyMeters, 0.01f)
        assertEquals("gps", coords.provider)
        assertFalse(coords.isLastKnownFallback)
        assertEquals(2_000L, currentTime)
        assertEquals(1, source.registeredCount)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun earlyExitTriggersAt6SecondsForPreviouslyReceived20mFix() = runTest {
        val source = FakePlatformLocationSource(
            emitScript = { emit ->
                delay(2_000L)
                emit(fix(accuracy = 19.5f, ageMs = 0L, provider = "fused"))
                delay(20_000L)
            },
        )
        val engine = createEngine(source)

        val outcome = engine.acquireBestFix(windowMs = 15_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertEquals(19.5f, coords.accuracyMeters, 0.01f)
        assertEquals(6_000L, currentTime)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun rejectsStaleLiveFixesOlderThan30SecondsAndFallsBackToRecentLastKnown() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(1_000L)
                emit(fix(accuracy = 5f, ageMs = 35_000L, provider = "gps")) // Rejected (> 30s)
                delay(20_000L)
            },
            lastKnownProvider = { nowNanos ->
                listOf(
                    LocationFix(
                        latitude = 30.050000,
                        longitude = 31.240000,
                        accuracyMeters = 35f,
                        provider = "network",
                        elapsedRealtimeNanos = nowNanos - 120_000L * 1_000_000L, // 2 min old (<= 10 min)
                    ),
                )
            },
        )
        val engine = createEngine(source, clock = clock)

        val outcome = engine.acquireBestFix(windowMs = 12_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertTrue(coords.isLastKnownFallback)
        assertEquals("network", coords.provider)
        assertEquals(35f, coords.accuracyMeters, 0.01f)
        assertEquals(120_000L, coords.ageMs)
        assertEquals(12_000L, currentTime)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun selectsBestCompositeScoreOnWindowTimeoutAndRemovesUpdates() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(1_000L)
                emit(fix(accuracy = 30f, ageMs = 0L, provider = "fused")) // at t=1s, score=30
                delay(4_000L)
                emit(fix(accuracy = 24f, ageMs = 0L, provider = "gps")) // at t=5s, score=24
                delay(20_000L)
            },
        )
        val engine = createEngine(source, clock = clock)

        val outcome = engine.acquireBestFix(windowMs = 12_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertEquals("gps", coords.provider)
        assertEquals(24f, coords.accuracyMeters, 0.01f)
        assertFalse(coords.isLastKnownFallback)
        assertEquals(12_000L, currentTime)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun fallsBackToCellTowerWhenLiveAndLastKnownUnavailableOrStale() = runTest {
        val clock = TestLocationClock(this)
        val expectedCells = listOf(
            LocationOutcome.CellTowerFallback("NR", "602", "01", 1001, 550001L, -82),
            LocationOutcome.CellTowerFallback("LTE", "602", "02", 2002, 660002L, -91),
            LocationOutcome.CellTowerFallback("WCDMA", "602", "03", 3003, 770003L, -95),
            LocationOutcome.CellTowerFallback("GSM", "602", "01", 4004, 880004L, -99),
        )

        for (cell in expectedCells) {
            val source = FakePlatformLocationSource(
                clock = clock,
                emitScript = { delay(20_000L) },
                lastKnownProvider = { nowNanos ->
                    listOf(
                        LocationFix(
                            latitude = 30.0,
                            longitude = 31.0,
                            accuracyMeters = 10f,
                            provider = "gps",
                            elapsedRealtimeNanos = nowNanos - 600_001L * 1_000_000L, // > 10 min stale
                        ),
                    )
                },
            )
            val engine = createEngine(
                source = source,
                cellReader = FakeCellTowerReader(cell),
                clock = clock,
            )

            val outcome = engine.acquireBestFix(windowMs = 12_000L)

            assertEquals(cell, outcome)
            assertEquals(1, source.removedCount)
        }
    }

    @Test
    fun playFlavorReturnsUnavailableWithoutRegisteringListeners() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(clock = clock, emitScript = { delay(5_000L) })
        val engine = createEngine(
            source = source,
            supportsLocation = false,
            clock = clock,
        )

        val outcome = engine.acquireBestFix()

        assertTrue(outcome is LocationOutcome.Unavailable)
        assertEquals(0, source.registeredCount)
        assertEquals(0, source.removedCount)
    }

    @Test
    fun dynamicallyRescoresBestFixSoFresherCandidateBeatsAgedEarlierFix() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(1_000L)
                // At t=1s: score = 25.0; at t=10s its age is 9s -> true score = 25 + 18 = 43.0
                emit(fix(accuracy = 25f, ageMs = 0L, provider = "fused"))
                delay(9_000L)
                // At t=10s: fresh fix with accuracy 28m -> score = 28.0 < 43.0, MUST win!
                emit(fix(accuracy = 28f, ageMs = 0L, provider = "gps"))
                delay(20_000L)
            },
        )
        val engine = createEngine(source, clock = clock)

        val outcome = engine.acquireBestFix(windowMs = 12_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertEquals("gps", coords.provider)
        assertEquals(28f, coords.accuracyMeters, 0.01f)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun callerCancellationMidRaceAlwaysRemovesLocationUpdates() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { delay(30_000L) },
        )
        val engine = createEngine(source, clock = clock)

        val job = launch {
            engine.acquireBestFix(windowMs = 15_000L)
        }
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1, source.registeredCount)
        assertEquals(0, source.removedCount)

        job.cancel()
        job.join()
        assertEquals("removeUpdates() must run on caller cancellation", 1, source.removedCount)
    }

    @Test
    fun rejectsNanInfinityNegativeAccuracyAndInvalidCoordinates() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(500L)
                emit(fix(accuracy = Float.NaN, ageMs = 0L, provider = "gps"))
                emit(fix(accuracy = Float.POSITIVE_INFINITY, ageMs = 0L, provider = "gps"))
                emit(fix(accuracy = -5f, ageMs = 0L, provider = "gps"))
                emit(
                    LocationFix(
                        latitude = 95.0,
                        longitude = 31.0,
                        accuracyMeters = 5f,
                        provider = "gps",
                        elapsedRealtimeNanos = clock.elapsedRealtimeNanos(),
                    ),
                )
                delay(20_000L)
            },
        )
        val engine = createEngine(source, clock = clock)

        val outcome = engine.acquireBestFix(windowMs = 12_000L)

        assertTrue(outcome is LocationOutcome.Unavailable)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun relaxed6sEarlyExitSkipsCandidateThatHasAgedPast10Seconds() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                // Emitted at t=0s already 5s old -> by t=6s its age is 11s (> 10s EARLY_EXIT_MAX_AGE_MS).
                emit(fix(accuracy = 18f, ageMs = 5_000L, provider = "fused"))
                delay(20_000L)
            },
        )
        val engine = createEngine(source, clock = clock)

        val outcome = engine.acquireBestFix(windowMs = 12_000L)

        assertTrue(outcome is LocationOutcome.Coordinates)
        assertEquals("Must wait full window when candidate aged past 10s", 12_000L, currentTime)
        assertEquals(1, source.removedCount)
    }

    @Test
    fun readLastKnownCachedFixNeverRegistersLiveListenersAndCachesAcquiredOutcome() = runTest {
        val clock = TestLocationClock(this)
        var nowWallMs = 1_700_000_000_000L
        val cell = LocationOutcome.CellTowerFallback("LTE", "602", "01", 1234, 56789L, -85)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { delay(20_000L) },
        )
        val engine = createEngine(
            source = source,
            cellReader = FakeCellTowerReader(cell),
            clock = clock,
            wallClockMs = { nowWallMs },
        )

        val beforeAcquire = engine.readLastKnownCachedFix()
        assertTrue(beforeAcquire is LocationOutcome.Unavailable)
        assertEquals(0, source.registeredCount)

        val acquired = engine.acquireBestFix(windowMs = 12_000L)
        assertEquals(cell, acquired)
        assertEquals(1, source.registeredCount)
        assertEquals(cell, engine.lastAcquiredLocation.value?.outcome)
        assertEquals(nowWallMs, engine.lastAcquiredLocation.value?.acquiredAtEpochMs)

        // Cached cell fallback returned without starting live GPS
        advanceTimeBy(60_000L)
        val cachedCell = engine.readLastKnownCachedFix()
        assertEquals(cell, cachedCell)
        assertEquals(1, source.registeredCount)

        // Beyond 10-min TTL, cached fallback expires cleanly
        advanceTimeBy(FixQualityScorer.MAX_LAST_KNOWN_AGE_MS + 1_000L)
        val expired = engine.readLastKnownCachedFix()
        assertTrue(expired is LocationOutcome.Unavailable)
        assertEquals(1, source.registeredCount)
    }

    @Test
    fun readLastKnownCachedFixReturnsRecentPlatformLastKnownAndPlayFlavorUnavailable() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            lastKnownProvider = { nowNanos ->
                listOf(
                    LocationFix(
                        latitude = 30.044420,
                        longitude = 31.235712,
                        accuracyMeters = 18f,
                        provider = "gps",
                        elapsedRealtimeNanos = nowNanos - 45_000L * 1_000_000L,
                    ),
                )
            },
        )
        val directEngine = createEngine(source = source, clock = clock, supportsLocation = true)
        val outcome = directEngine.readLastKnownCachedFix()
        assertTrue(outcome is LocationOutcome.Coordinates)
        assertTrue((outcome as LocationOutcome.Coordinates).isLastKnownFallback)
        assertEquals(0, source.registeredCount)

        val playEngine = createEngine(source = source, clock = clock, supportsLocation = false)
        assertTrue(playEngine.readLastKnownCachedFix() is LocationOutcome.Unavailable)
        assertEquals(0, source.registeredCount)
    }

    @Test
    fun readLastKnownCachedFixEnforcesTotalAgeIncludingInitialFixAgeAndMarksFallback() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(1_000L)
                // Emitted live fix is 25s old at acquisition time
                emit(fix(accuracy = 14f, ageMs = 25_000L, provider = "gps"))
                delay(20_000L)
            },
        )
        val engine = createEngine(source = source, clock = clock)

        val live = engine.acquireBestFix(windowMs = 12_000L) as LocationOutcome.Coordinates
        assertFalse(live.isLastKnownFallback)
        assertEquals(36_000L, live.ageMs) // 25s old at t=1s + 11s until window closed at t=12s

        // 10s later: totalAge = 46s (<= 10m) -> returned with isLastKnownFallback = true
        advanceTimeBy(10_000L)
        val cached = engine.readLastKnownCachedFix() as LocationOutcome.Coordinates
        assertTrue(cached.isLastKnownFallback)
        assertEquals(46_000L, cached.ageMs)

        // 560s later: elapsedSince=570s (<= 10m!), BUT totalAge = 36s + 570s = 606s (> 10m) -> Unavailable
        advanceTimeBy(560_000L)
        val overflowed = engine.readLastKnownCachedFix()
        assertTrue(overflowed is LocationOutcome.Unavailable)
        assertEquals(1, source.registeredCount)
    }

    @Test
    fun countdownWarmUpSeedsImmediateHighPrecisionAcquireAndCleansUpOnCancel() = runTest {
        val clock = TestLocationClock(this)
        val source = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(1_000L)
                emit(fix(accuracy = 11f, ageMs = 0L, provider = "gps"))
                delay(20_000L)
            },
        )
        val engine = createEngine(source, clock = clock)

        // 1. Countdown warm-up receives 11m lock -> acquireBestFix exits immediately at 0 additional race time!
        engine.startWarmUp(scope = backgroundScope, maxDurationMs = 10_000L)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(1, source.registeredCount)

        val timeBeforeAcquire = currentTime
        val outcome = engine.acquireBestFix(windowMs = 25_000L)
        runCurrent()
        assertTrue(outcome is LocationOutcome.Coordinates)
        val coords = outcome as LocationOutcome.Coordinates
        assertEquals(11f, coords.accuracyMeters, 0.01f)
        assertFalse(coords.isLastKnownFallback)
        assertEquals("Warm-up 11m fix should exit immediately without re-waiting", timeBeforeAcquire, currentTime)
        assertEquals("Warm-up listener must be unregistered cleanly", source.registeredCount, source.removedCount)

        // 2. Cancelled countdown stops warm-up with zero leaked listeners.
        engine.startWarmUp(scope = backgroundScope, maxDurationMs = 10_000L)
        runCurrent()
        engine.stopWarmUp()
        runCurrent()
        assertEquals(source.registeredCount, source.removedCount)
    }

    @Test
    fun indoor95mFixEarlyExitsAt18sWithin25sWindowAndCoarseCacheFallsBackToCell() = runTest {
        val clock = TestLocationClock(this)
        // 1. Indoor ~95m fix arrives at 4s inside 25s window -> waits until 18s for better lock, then returns 95m (beats Cell ID!).
        val indoorSource = FakePlatformLocationSource(
            clock = clock,
            emitScript = { emit ->
                delay(4_000L)
                emit(fix(accuracy = 95f, ageMs = 0L, provider = "fused"))
                delay(30_000L)
            },
        )
        val cell = LocationOutcome.CellTowerFallback("LTE", "602", "02", 1234, 56789L, -88)
        val indoorEngine = createEngine(indoorSource, cellReader = FakeCellTowerReader(cell), clock = clock)

        val indoorOutcome = indoorEngine.acquireBestFix() // default 25_000L window
        assertTrue(indoorOutcome is LocationOutcome.Coordinates)
        assertEquals(95f, (indoorOutcome as LocationOutcome.Coordinates).accuracyMeters, 0.01f)
        assertFalse(indoorOutcome.isLastKnownFallback)
        assertEquals(18_000L, currentTime)
        assertEquals(1, indoorSource.removedCount)

        // 2. Extreme coarse >300m cached fix is rejected in favor of serving Cell Tower fallback.
        val coarseCacheSource = FakePlatformLocationSource(
            clock = clock,
            emitScript = { delay(30_000L) },
            lastKnownProvider = { nowNanos ->
                listOf(
                    LocationFix(
                        latitude = 30.04,
                        longitude = 31.23,
                        accuracyMeters = 450f,
                        provider = "network",
                        elapsedRealtimeNanos = nowNanos - 30_000L * 1_000_000L,
                    ),
                )
            },
        )
        val cellEngine = createEngine(coarseCacheSource, cellReader = FakeCellTowerReader(cell), clock = clock)
        val fallbackOutcome = cellEngine.acquireBestFix(windowMs = 12_000L)
        assertEquals(cell, fallbackOutcome)
    }

    private fun TestScope.createEngine(
        source: FakePlatformLocationSource,
        cellReader: CellTowerReader = FakeCellTowerReader(null),
        supportsLocation: Boolean = true,
        clock: LocationClock = TestLocationClock(this),
        wallClockMs: () -> Long = { 1_700_000_000_000L },
    ): LocationEngine = LocationEngine(
        capabilities = FakeCapabilities(supportsLocation = supportsLocation),
        locationSource = source,
        cellTowerReader = cellReader,
        scorer = FixQualityScorer(),
        clock = clock,
        wallClockMs = wallClockMs,
    )

    private fun TestScope.fix(
        accuracy: Float,
        ageMs: Long,
        provider: String,
    ): LocationFix = LocationFix(
        latitude = 30.044420,
        longitude = 31.235712,
        accuracyMeters = accuracy,
        provider = provider,
        elapsedRealtimeNanos = ((BASE_ELAPSED_MS + currentTime) - ageMs) * 1_000_000L,
    )

    private class TestLocationClock(private val scope: TestScope) : LocationClock {
        override fun elapsedRealtimeMs(): Long = BASE_ELAPSED_MS + scope.currentTime
        override fun elapsedRealtimeNanos(): Long = elapsedRealtimeMs() * 1_000_000L
    }

    private class FakeCellTowerReader(
        private val result: LocationOutcome.CellTowerFallback?,
    ) : CellTowerReader {
        override suspend fun readServingCell(timeoutMs: Long): LocationOutcome.CellTowerFallback? = result
    }

    private class FakePlatformLocationSource(
        private val clock: LocationClock? = null,
        private val hasPermission: Boolean = true,
        private val providers: List<String> = listOf("fused", "gps"),
        private val emitScript: suspend (emit: (LocationFix) -> Unit) -> Unit = {},
        private val lastKnownProvider: (nowNanos: Long) -> List<LocationFix> = { emptyList() },
    ) : PlatformLocationSource {

        var registeredCount = 0
        var removedCount = 0

        override fun hasLocationPermission(): Boolean = hasPermission

        override fun availableRaceProviders(): List<String> = providers

        override fun liveLocationFlow(providers: List<String>): Flow<LocationFix> = callbackFlow {
            registeredCount++
            val producer = launch {
                emitScript { fix -> trySend(fix) }
            }
            awaitClose {
                producer.cancel()
                removedCount++
            }
        }

        override fun getLastKnownFixes(): List<LocationFix> =
            lastKnownProvider(clock?.elapsedRealtimeNanos() ?: (BASE_ELAPSED_MS * 1_000_000L))
    }

    private class FakeCapabilities(override val supportsLocation: Boolean) : FlavorCapabilities {
        override val isDirectFlavor: Boolean = supportsLocation
        override val supportsSms: Boolean = supportsLocation
        override val supportsCall: Boolean = supportsLocation
        override val supportsDeviceAdmin: Boolean = supportsLocation
        override val supportsSimMonitor: Boolean = supportsLocation
        override val supportsTrampoline: Boolean = supportsLocation
        override val supportsPowerTrigger: Boolean = supportsLocation
        override val supportsBatteryAlerts: Boolean = supportsLocation
        override val supportsShizuku: Boolean = supportsLocation
        override val runsPersistentWatchdog: Boolean = supportsLocation
    }

    companion object {
        private const val BASE_ELAPSED_MS = 10_000_000L
    }
}
