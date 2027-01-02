package com.camnam.app.direct.sos

import com.camnam.app.coordinator.TrackingKind
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.direct.sms.SimulationSmsDecorator
import com.camnam.app.direct.sms.SmsMessageFormatter
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SosTrackingRunnerTest {

    private val sampleCoords = LocationOutcome.Coordinates(
        latitude = 30.044420,
        longitude = 31.235712,
        accuracyMeters = 10f,
        provider = "gps",
        ageMs = 200L,
        isLastKnownFallback = false,
    )

    @Test
    fun enforcesImmutableTwoHourCapAndNeverExtendsOnRestart() = runTest {
        val wall = AtomicLong(1_000_000L)
        val elapsed = AtomicLong(50_000L)
        val wakeLock = FakeNonRefCountedWakeLock()
        val sms = RecordingSmsGateway()
        val expiredKinds = mutableListOf<TrackingKind>()
        var allStoppedCount = 0

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = sms,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 80 },
            configProvider = {
                ConfigPreferences(
                    emergencyContact1Phone = "+201001111111",
                    emergencyContact2Phone = "+201002222222",
                    emergencyContact3Phone = "+201003333333",
                )
            },
            onSessionExpired = { expiredKinds += it },
            onAllSessionsStopped = { allStoppedCount++ },
            delayFn = { waitMs ->
                delay(waitMs)
                wall.addAndGet(waitMs)
                elapsed.addAndGet(waitMs)
            },
        )

        val originalEnd = wall.get() + SosTrackingRunner.MAX_TRACKING_DURATION_MS
        val originalElapsedEnd = elapsed.get() + SosTrackingRunner.MAX_TRACKING_DURATION_MS
        val initial = runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 30,
                endsAtEpochMs = originalEnd + 3_600_000L, // Attempt to request 3h -> MUST clamp to 2h!
            ),
        )
        assertNotNull(initial)
        assertEquals(originalEnd, initial!!.endsAtEpochMs)
        assertEquals(originalElapsedEnd, initial.endsAtElapsedMs)

        // Advance 90 minutes and try to restart with another +2h -> MUST NOT extend original 2h cap!
        advanceTimeBy(5_400_000L)
        runCurrent()
        assertFalse("WakeLock MUST be released between spaced intervals", wakeLock.isHeld.get())

        val attemptedExtend = runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 30,
                endsAtEpochMs = wall.get() + SosTrackingRunner.MAX_TRACKING_DURATION_MS,
            ),
        )
        assertNotNull(attemptedExtend)
        assertEquals(originalEnd, attemptedExtend!!.endsAtEpochMs)
        assertEquals(originalElapsedEnd, attemptedExtend.endsAtElapsedMs)

        // Advance past remaining 30 minutes -> MUST expire at original 2h mark.
        advanceTimeBy(1_800_000L + 1_000L)
        runCurrent()

        assertEquals(listOf(TrackingKind.SOS), expiredKinds)
        assertTrue(runner.activeKinds().isEmpty())
        assertFalse(wakeLock.isHeld.get())
        assertEquals(1, allStoppedCount)
    }

    @Test
    fun wallClockRollbackAttackStillStopsAtTwoHourMonotonicElapsedCeiling() = runTest {
        val wall = AtomicLong(10_000_000L)
        val elapsed = AtomicLong(100_000L)
        val wakeLock = FakeNonRefCountedWakeLock()
        val expiredKinds = mutableListOf<TrackingKind>()

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = RecordingSmsGateway(),
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 65 },
            configProvider = { ConfigPreferences(emergencyContact1Phone = "+201001111111") },
            onSessionExpired = { expiredKinds += it },
            onAllSessionsStopped = {},
            delayFn = { waitMs ->
                delay(waitMs)
                // Rewind wall clock by 5 hours every sleep while monotonic elapsed advances honestly!
                wall.addAndGet(-5 * 3_600_000L)
                elapsed.addAndGet(waitMs)
            },
        )

        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 60,
                endsAtEpochMs = wall.get() + SosTrackingRunner.MAX_TRACKING_DURATION_MS,
            ),
        )

        advanceTimeBy(SosTrackingRunner.MAX_TRACKING_DURATION_MS + 1_000L)
        runCurrent()

        assertEquals(listOf(TrackingKind.SOS), expiredKinds)
        assertTrue(runner.activeKinds().isEmpty())
        assertFalse(wakeLock.isHeld.get())
    }

    @Test
    fun rejectsBlankAntiTheftSenderAndOverflowExtremeDeadlinesAndDoesNotLeakSubId() = runTest {
        val sms = RecordingSmsGateway()
        val wall = AtomicLong(10_000L)
        val elapsed = AtomicLong(10_000L)
        val expired = mutableListOf<TrackingKind>()
        var allStopped = 0

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = sms,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = FakeNonRefCountedWakeLock(),
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 50 },
            configProvider = { ConfigPreferences() },
            onSessionExpired = { expired += it },
            onAllSessionsStopped = { allStopped++ },
            delayFn = { waitMs ->
                delay(waitMs)
                wall.addAndGet(waitMs)
                elapsed.addAndGet(waitMs)
            },
        )

        // Blank sender rejected cleanly.
        assertNull(
            runner.startOrKeepCap(
                TrackingRunRequest(
                    kind = TrackingKind.ANTI_THEFT,
                    intervalMinutes = 5,
                    endsAtEpochMs = wall.get() + 600_000L,
                    antiTheftSender = "   ",
                ),
            ),
        )
        // Stopping a non-existent kind must NOT trigger onAllSessionsStopped.
        runner.stop(TrackingKind.SOS)
        assertEquals(0, allStopped)

        // Long.MIN_VALUE expires immediately without underflow.
        assertNull(
            runner.startOrKeepCap(
                TrackingRunRequest(
                    kind = TrackingKind.SOS,
                    intervalMinutes = 5,
                    endsAtEpochMs = Long.MIN_VALUE,
                ),
            ),
        )
        assertEquals(listOf(TrackingKind.SOS), expired)

        // Changing antiTheftSender with null subId MUST clear previous sender's SIM affinity.
        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.ANTI_THEFT,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 600_000L,
                antiTheftSender = "+201001111111",
                antiTheftSubId = 2,
                sendImmediately = false,
            ),
        )
        val updated = runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.ANTI_THEFT,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 600_000L,
                antiTheftSender = "+201002222222",
                antiTheftSubId = null,
                sendImmediately = false,
            ),
        )
        assertEquals("+201002222222", updated?.antiTheftSender)
        assertNull("Sender B must NOT inherit Sender A's subId", updated?.antiTheftSubId)

        // Advance 5m -> updated sender (not stale initial) MUST be used!
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(1, sms.calls.size)
        assertEquals("+201002222222", sms.calls[0].recipient)
        assertNull(sms.calls[0].subId)
        runner.stopAll()
    }

    @Test
    fun stopAllMidLocationAcquisitionCancelsListenerAndReleasesWakeLock() = runTest {
        val wakeLock = FakeNonRefCountedWakeLock()
        val enteredLocation = CompletableDeferred<Unit>()
        var locationCancelled = false

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = {
                enteredLocation.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    locationCancelled = true
                }
            },
            smsDispatchGateway = RecordingSmsGateway(),
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = { 1_000L },
            elapsedClockMs = { 1_000L },
            batteryPctProvider = { 50 },
            configProvider = { ConfigPreferences(emergencyContact1Phone = "+201001111111") },
            onSessionExpired = {},
            onAllSessionsStopped = {},
        )

        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 5,
                endsAtEpochMs = 1_000L + SosTrackingRunner.MAX_TRACKING_DURATION_MS,
            ),
        )
        runCurrent()
        assertTrue(enteredLocation.isCompleted)
        assertTrue(wakeLock.isHeld.get())

        runner.stopAll()
        runCurrent()

        assertTrue("Active location acquisition MUST cancel on stopAll()", locationCancelled)
        assertFalse("WakeLock MUST be released on stopAll()", wakeLock.isHeld.get())
        assertTrue(runner.activeKinds().isEmpty())
    }

    @Test
    fun antiTheftTrackingRoutesZeroUrlPairToOriginatingSubIdAndRespectsSafeSimulation() = runTest {
        val realDelegate = RecordingSmsGateway()
        val simStore = SimulationLogStore()
        val simDecorator = SimulationSmsDecorator(
            delegate = realDelegate,
            simulationLogStore = simStore,
            isSimulationEnabled = { true },
        )
        val wakeLock = FakeNonRefCountedWakeLock()

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = simDecorator,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = { 1_000L },
            elapsedClockMs = { 1_000L },
            batteryPctProvider = { 42 },
            configProvider = { ConfigPreferences() },
            onSessionExpired = {},
            onAllSessionsStopped = {},
        )

        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.ANTI_THEFT,
                intervalMinutes = 5,
                endsAtEpochMs = 1_000L + 600_000L,
                antiTheftSender = "+201009998888",
                antiTheftSubId = 3,
            ),
        )
        runCurrent()

        assertEquals("Zero real SMS may fire under Safe Simulation Mode", 0, realDelegate.calls.size)
        val entries = simStore.entries.value
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.target == "+201009998888 (SUB 3)" })
        assertTrue(entries.all { !SmsMessageFormatter.hasForbiddenUrl(it.message) })
        assertFalse(wakeLock.isHeld.get())

        runner.stopAll()
        runCurrent()
        assertFalse(TrackingKind.ANTI_THEFT in runner.activeKinds())
    }

    @Test
    fun coordinatorSessionSyncTrackerNeverFalselyKillsRestartedSecondSosSession() {
        val tracker = CoordinatorSessionSyncTracker()
        // SOS #1 started at rev 1, seen active at rev 2, stopped at rev 3.
        tracker.onRunnerSessionStarted(TrackingKind.SOS, currentCoordinatorRevision = 1L)
        assertFalse(tracker.shouldStopKind(TrackingKind.SOS, coordinatorHasSession = true, coordinatorRevision = 2L, runnerHasKind = true))
        assertTrue(tracker.shouldStopKind(TrackingKind.SOS, coordinatorHasSession = false, coordinatorRevision = 3L, runnerHasKind = true))

        // SOS #2 started at rev 3 (before coordinator emits rev 4). An unrelated snapshot at rev 3
        // MUST NOT kill SOS #2!
        tracker.onRunnerSessionStarted(TrackingKind.SOS, currentCoordinatorRevision = 3L)
        assertFalse(tracker.shouldStopKind(TrackingKind.SOS, coordinatorHasSession = false, coordinatorRevision = 3L, runnerHasKind = true))
        // Once coordinator emits rev 4 with active SOS session, it stays alive.
        assertFalse(tracker.shouldStopKind(TrackingKind.SOS, coordinatorHasSession = true, coordinatorRevision = 4L, runnerHasKind = true))
        // Only stops once coordinator clears SOS at rev 5.
        assertTrue(tracker.shouldStopKind(TrackingKind.SOS, coordinatorHasSession = false, coordinatorRevision = 5L, runnerHasKind = true))
    }

    @Test
    fun capsContactsToTwoUsesDynamicWakeLockReportsRealOutcomesAndRespectsMidGapSafeStop() = runTest {
        val wall = AtomicLong(1_000L)
        val elapsed = AtomicLong(1_000L)
        val wakeLock = FakeNonRefCountedWakeLock()
        val outcomes = mutableListOf<Pair<Int, Int>>()
        val diagnostics = mutableListOf<String>()
        var active = true

        val smsGateway = object : SmsDispatchGateway {
            val recipients = mutableListOf<String>()
            var checkedMidGap = false

            override suspend fun sendAlertPair(
                recipient: String,
                alertBody: String,
                coordinateBody: String?,
                preferredSubscriptionId: Int?,
            ): SmsDispatchResult = SmsDispatchResult.Sent

            override suspend fun sendAlertPair(
                recipient: String,
                alertBody: String,
                coordinateBody: String?,
                preferredSubscriptionId: Int?,
                shouldContinueBeforeSecond: () -> Boolean,
            ): SmsDispatchResult {
                recipients += recipient
                checkedMidGap = checkedMidGap || shouldContinueBeforeSecond()
                return if (recipient == "+201001111111") {
                    SmsDispatchResult.Sent
                } else {
                    SmsDispatchResult.Failed("carrier_no_service(4)")
                }
            }

            override suspend fun sendSingle(
                recipient: String,
                body: String,
                preferredSubscriptionId: Int?,
            ): SmsDispatchResult = SmsDispatchResult.Sent
        }

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = smsGateway,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 50 },
            configProvider = {
                ConfigPreferences(
                    emergencyContact1Phone = "+201001111111",
                    emergencyContact2Phone = "+201002222222",
                    emergencyContact3Phone = "+201003333333", // Legacy 3rd slot MUST be ignored (DEC-02)
                )
            },
            onSessionExpired = {},
            onAllSessionsStopped = {},
            isKindStillActive = { active },
            onSosDeliveryOutcome = { delivered, failed -> outcomes += delivered to failed },
            onDiagnosticError = { tag, err -> diagnostics += "$tag:${err.message}" },
        )

        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 600_000L,
                sendImmediately = true,
            ),
        )
        runCurrent()

        // DEC-02: strictly 2 contacts notified even when legacy slot 3 is populated.
        assertEquals(listOf("+201001111111", "+201002222222"), smsGateway.recipients)
        assertTrue(smsGateway.checkedMidGap)
        // ISS-03: real delivery outcome reported (1 delivered, 1 failed) + failure logged to diagnostics.
        assertEquals(listOf(1 to 1), outcomes)
        assertEquals(1, diagnostics.size)
        // ISS-10: dynamic WakeLock budget covers 2-contact burst (> 45s static cap) and is released.
        val expectedBudget = com.camnam.app.direct.WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = 2)
        assertEquals(expectedBudget, wakeLock.lastAcquiredTimeoutMs)
        assertTrue(expectedBudget > SosTrackingRunner.CYCLE_WAKE_LOCK_TIMEOUT_MS)
        assertFalse(wakeLock.isHeld.get())

        active = false
        runner.stopAll()
        runCurrent()
    }

    @Test
    fun dozeSafeAlarmSchedulerSchedulesPerIntervalHonors2hCapAndCancelsOnStop() = runTest {
        val wall = AtomicLong(1_000_000L)
        val elapsed = AtomicLong(50_000L)
        val wakeLock = FakeNonRefCountedWakeLock()
        val sms = RecordingSmsGateway()
        val expiredKinds = mutableListOf<TrackingKind>()
        var allStopped = 0

        val scheduler = object : TrackingAlarmScheduler {
            val scheduled = LinkedHashMap<TrackingKind, Long>()
            val cancelCalls = mutableListOf<TrackingKind>()

            override fun scheduleNextCycle(kind: TrackingKind, triggerAtElapsedMs: Long): Boolean {
                scheduled[kind] = triggerAtElapsedMs
                return true
            }

            override fun cancel(kind: TrackingKind) {
                scheduled.remove(kind)
                cancelCalls += kind
            }
        }

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = sms,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 75 },
            configProvider = { ConfigPreferences(emergencyContact1Phone = "+201001111111") },
            onSessionExpired = { expiredKinds += it },
            onAllSessionsStopped = { allStopped++ },
            alarmScheduler = scheduler,
        )

        // Start 5-minute SOS tracking with 12-minute cap -> runs immediate cycle #1 and schedules alarm at +5m.
        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 720_000L,
                sendImmediately = true,
            ),
        )
        runCurrent()
        assertEquals(1, sms.calls.size)
        assertEquals(50_000L + 300_000L, scheduler.scheduled[TrackingKind.SOS])
        assertFalse("WakeLock must be released while waiting for Doze alarm", wakeLock.isHeld.get())

        // Simulate Deep Doze wakeup at +5m -> runs cycle #2 and schedules next alarm at +10m.
        wall.addAndGet(300_000L)
        elapsed.addAndGet(300_000L)
        runner.onAlarmTick(TrackingKind.SOS)
        runCurrent()
        assertEquals(2, sms.calls.size)
        assertEquals(350_000L + 300_000L, scheduler.scheduled[TrackingKind.SOS])

        // Simulate alarm firing past deadline -> expires cleanly with ZERO lingering alarms!
        wall.addAndGet(450_000L)
        elapsed.addAndGet(450_000L)
        runner.onAlarmTick(TrackingKind.SOS)
        runCurrent()
        assertEquals(listOf(TrackingKind.SOS), expiredKinds)
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(1, allStopped)

        // Explicit stop() cancels scheduled alarms immediately before they fire.
        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.ANTI_THEFT,
                intervalMinutes = 10,
                endsAtEpochMs = wall.get() + 3_600_000L,
                antiTheftSender = "+201009998888",
                sendImmediately = false,
            ),
        )
        runCurrent()
        assertTrue(TrackingKind.ANTI_THEFT in scheduler.scheduled)
        runner.stop(TrackingKind.ANTI_THEFT)
        assertTrue("Stopping tracking MUST leave zero scheduled alarms", scheduler.scheduled.isEmpty())
        assertTrue(TrackingKind.ANTI_THEFT in scheduler.cancelCalls)
    }

    @Test
    fun outboundTrackingSmsFollowsActiveAppLocaleDynamicallyIgnoringLegacyPref() = runTest {
        val wall = AtomicLong(1_000_000L)
        val elapsed = AtomicLong(50_000L)
        val wakeLock = FakeNonRefCountedWakeLock()
        val sms = RecordingSmsGateway()
        var arabicActive = true

        val runner = SosTrackingRunner(
            scope = backgroundScope,
            acquireLocation = { sampleCoords },
            smsDispatchGateway = sms,
            smsMessageFormatter = SmsMessageFormatter(),
            wakeLockPort = wakeLock,
            wallClockMs = wall::get,
            elapsedClockMs = elapsed::get,
            batteryPctProvider = { 72 },
            configProvider = {
                ConfigPreferences(
                    emergencyContact1Phone = "+201001111111",
                    smsArabicTemplateEnabled = false, // Legacy pref intentionally false!
                )
            },
            onSessionExpired = {},
            onAllSessionsStopped = {},
            delayFn = { waitMs ->
                delay(waitMs)
                wall.addAndGet(waitMs)
                elapsed.addAndGet(waitMs)
            },
            isArabicLocale = { arabicActive },
        )

        // 1. Arabic active app locale -> single-segment Arabic UCS-2 (<= 70 chars, zero URLs)
        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.SOS,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 600_000L,
                sendImmediately = true,
            ),
        )
        runCurrent()
        assertEquals(1, sms.calls.size)
        val arSos = sms.calls[0].alert
        assertTrue("Expected Arabic SOS alert, got: $arSos", arSos.contains("طوارئ"))
        assertTrue("Arabic SMS must be <= 70 chars", arSos.length <= SmsMessageFormatter.MAX_AR_ALERT_CHARS)
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(arSos))
        assertNotNull(sms.calls[0].coords)
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(sms.calls[0].coords!!))

        // 2. Flip active app locale to English mid-session -> next ANTI_THEFT update uses pure GSM-7 EN
        arabicActive = false
        runner.startOrKeepCap(
            TrackingRunRequest(
                kind = TrackingKind.ANTI_THEFT,
                intervalMinutes = 5,
                endsAtEpochMs = wall.get() + 600_000L,
                antiTheftSender = "+201009998888",
                antiTheftSubId = 2,
                sendImmediately = true,
            ),
        )
        runCurrent()
        assertEquals(2, sms.calls.size)
        val enTrack = sms.calls[1].alert
        assertTrue("Expected English TRACK alert, got: $enTrack", enTrack.startsWith("TRACK:"))
        assertTrue(SmsMessageFormatter.isPureGsm7Basic(enTrack))
        assertTrue(enTrack.length <= SmsMessageFormatter.MAX_EN_ALERT_CHARS)
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(enTrack))

        runner.stopAll()
    }

    private class FakeNonRefCountedWakeLock : TrackingWakeLockPort {
        val isHeld = AtomicBoolean(false)
        var lastAcquiredTimeoutMs: Long = 0L

        override fun acquireCycleWakeLock(timeoutMs: Long) {
            lastAcquiredTimeoutMs = timeoutMs
            isHeld.set(true)
        }

        override fun releaseCycleWakeLock() {
            isHeld.set(false)
        }
    }

    private class RecordingSmsGateway : SmsDispatchGateway {
        data class Call(val recipient: String, val alert: String, val coords: String?, val subId: Int?)

        val calls = mutableListOf<Call>()

        override suspend fun sendAlertPair(
            recipient: String,
            alertBody: String,
            coordinateBody: String?,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult {
            calls += Call(recipient, alertBody, coordinateBody, preferredSubscriptionId)
            return SmsDispatchResult.Sent
        }

        override suspend fun sendSingle(
            recipient: String,
            body: String,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult = SmsDispatchResult.Sent
    }
}
