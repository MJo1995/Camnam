package com.camnam.app.engine.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FixQualityScorerTest {

    private val scorer = FixQualityScorer()
    private val nowMs = 1_000_000L
    private val nowNanos = nowMs * 1_000_000L

    @Test
    fun compositeScoreMatchesExactSpecFormula() {
        assertEquals(12.0f, scorer.score(12.0f, 0L), 0.0001f)
        assertEquals(22.0f, scorer.score(12.0f, 5_000L), 0.0001f)
        assertEquals(45.5f, scorer.score(25.5f, 10_000L), 0.0001f)
    }

    @Test
    fun liveFixesOlderThan30SecondsAreRejected() {
        val exactBoundaryFix = fixWithAge(accuracyMeters = 10f, ageMs = 30_000L)
        val staleFix = fixWithAge(accuracyMeters = 5f, ageMs = 30_001L)

        assertTrue(scorer.isAcceptableLiveFix(exactBoundaryFix, nowNanos))
        assertFalse(scorer.isAcceptableLiveFix(staleFix, nowNanos))
    }

    @Test
    fun earlyExitTriggersImmediatelyForFresh15mFix() {
        val fresh15m = fixWithAge(accuracyMeters = 15.0f, ageMs = 1_000L)
        val fresh16m = fixWithAge(accuracyMeters = 16.0f, ageMs = 1_000L)
        val stale10m = fixWithAge(accuracyMeters = 10.0f, ageMs = 10_001L)

        assertTrue(scorer.shouldEarlyExit(fresh15m, nowNanos, raceElapsedMs = 500L))
        assertFalse(scorer.shouldEarlyExit(fresh16m, nowNanos, raceElapsedMs = 500L))
        assertFalse(scorer.shouldEarlyExit(stale10m, nowNanos, raceElapsedMs = 500L))
    }

    @Test
    fun earlyExitRelaxesTo20mAfter6SecondsElapsed() {
        val fresh18m = fixWithAge(accuracyMeters = 18.0f, ageMs = 2_000L)
        val fresh20m = fixWithAge(accuracyMeters = 20.0f, ageMs = 2_000L)
        val fresh21m = fixWithAge(accuracyMeters = 21.0f, ageMs = 2_000L)

        assertFalse(scorer.shouldEarlyExit(fresh18m, nowNanos, raceElapsedMs = 5_999L))
        assertTrue(scorer.shouldEarlyExit(fresh18m, nowNanos, raceElapsedMs = 6_000L))
        assertTrue(scorer.shouldEarlyExit(fresh20m, nowNanos, raceElapsedMs = 6_000L))
        assertFalse(scorer.shouldEarlyExit(fresh21m, nowNanos, raceElapsedMs = 9_000L))
    }

    @Test
    fun selectBestChoosesLowestCompositeScoreAndEnforcesMaxAge() {
        val accurateButOld = fixWithAge(accuracyMeters = 10f, ageMs = 15_000L, provider = "gps") // score 40
        val slightlyCoarserFresh = fixWithAge(accuracyMeters = 18f, ageMs = 1_000L, provider = "fused") // score 20
        val tooOld = fixWithAge(accuracyMeters = 3f, ageMs = 601_000L, provider = "gps")

        val bestLive = scorer.selectBest(
            candidates = listOf(accurateButOld, slightlyCoarserFresh, tooOld),
            nowElapsedRealtimeNanos = nowNanos,
            maxAgeMs = FixQualityScorer.MAX_LIVE_FIX_AGE_MS,
        )
        assertNotNull(bestLive)
        assertEquals("fused", bestLive!!.fix.provider)
        assertEquals(20.0f, bestLive.score, 0.001f)

        val noRecentLastKnown = scorer.selectBest(
            candidates = listOf(tooOld),
            nowElapsedRealtimeNanos = nowNanos,
            maxAgeMs = FixQualityScorer.MAX_LAST_KNOWN_AGE_MS,
        )
        assertNull(noRecentLastKnown)
    }

    @Test
    fun cellTowerSelectorHandlesNrLteWcdmaGsmAndIgnoresUnregistered() {
        val unregisteredNr = ServingCellCandidate(
            isRegistered = false,
            radioType = "NR",
            mcc = "602",
            mnc = "01",
            lacOrTac = 111,
            cellId = 222,
            signalDbm = -70,
        )
        val registeredLte = ServingCellCandidate(
            isRegistered = true,
            radioType = "LTE",
            mcc = "602",
            mnc = "02",
            lacOrTac = 1234,
            cellId = 56789,
            signalDbm = -85,
        )
        val registeredGsm = ServingCellCandidate(
            isRegistered = true,
            radioType = "GSM",
            mcc = "602",
            mnc = "02",
            lacOrTac = 4321,
            cellId = 9876,
            signalDbm = -75,
        )

        val selected = CellTowerSelector.selectBestServingCell(
            listOf(unregisteredNr, registeredGsm, registeredLte),
        )
        assertNotNull(selected)
        assertEquals("LTE", selected!!.radioType)
        assertEquals("CELL LTE MCC:602 MNC:02 TAC:1234 CID:56789", selected.toSmsPayload())

        val wcdma = CellTowerSelector.selectBestServingCell(
            listOf(
                ServingCellCandidate(true, "WCDMA", "602", "03", 99, 888, -90),
            ),
        )
        assertEquals("CELL WCDMA MCC:602 MNC:03 LAC:99 CID:888", wcdma?.toSmsPayload())

        val gsm = CellTowerSelector.selectBestServingCell(listOf(registeredGsm))
        assertEquals("CELL GSM MCC:602 MNC:02 LAC:4321 CID:9876", gsm?.toSmsPayload())

        val nr = CellTowerSelector.selectBestServingCell(
            listOf(unregisteredNr.copy(isRegistered = true)),
        )
        assertEquals("CELL NR MCC:602 MNC:01 TAC:111 CID:222", nr?.toSmsPayload())
    }

    @Test
    fun indoor100mTierEarlyExitsAfter18sAndRejectsExtremeCoarseFixes() {
        val indoor95m = fixWithAge(accuracyMeters = 95.0f, ageMs = 5_000L)
        val tooCoarseLive = fixWithAge(accuracyMeters = 501.0f, ageMs = 1_000L)
        val tooCoarseCache = fixWithAge(accuracyMeters = 301.0f, ageMs = 60_000L)
        val usableIndoorCache = fixWithAge(accuracyMeters = 120.0f, ageMs = 60_000L)

        // Indoor 95m fix waits during first 18s for higher precision, then early-exits cleanly at 18s.
        assertTrue(scorer.isAcceptableLiveFix(indoor95m, nowNanos))
        assertFalse(scorer.shouldEarlyExit(indoor95m, nowNanos, raceElapsedMs = 17_999L))
        assertTrue(scorer.shouldEarlyExit(indoor95m, nowNanos, raceElapsedMs = 18_000L))

        // Extreme coarse fixes (> 500m live, > 300m cached) are rejected; usable 120m cache accepted.
        assertFalse(scorer.isAcceptableLiveFix(tooCoarseLive, nowNanos))
        assertFalse(scorer.isAcceptableLastKnownFix(tooCoarseCache, nowNanos))
        assertTrue(scorer.isAcceptableLastKnownFix(usableIndoorCache, nowNanos))
        assertTrue(scorer.isLowConfidenceAccuracy(200f))
        assertFalse(scorer.isLowConfidenceAccuracy(95f))
    }

    private fun fixWithAge(
        accuracyMeters: Float,
        ageMs: Long,
        provider: String = "gps",
    ): LocationFix = LocationFix(
        latitude = 30.044420,
        longitude = 31.235712,
        accuracyMeters = accuracyMeters,
        provider = provider,
        elapsedRealtimeNanos = (nowMs - ageMs) * 1_000_000L,
    )
}
