package com.camnam.app.direct.widget

import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.FlushReason
import com.camnam.app.coordinator.HardwareLease
import com.camnam.app.coordinator.PostFlushAction
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Sos3TapWidgetPolicyTest {

    @Test
    fun threeSequentialTapsWithinWindowProgressZeroToOneToTwoToTrigger() {
        val t1 = 10_000L
        val d1 = Sos3TapWidgetPolicy.onTap(
            current = SosTapSequenceState(),
            activeState = SafetyState.Idle,
            nowElapsedMs = t1,
        )
        assertTrue(d1 is SosTapDecision.Advance)
        val a1 = d1 as SosTapDecision.Advance
        assertEquals(1, a1.dotCount)
        assertEquals(SosTapSequenceState(tapCount = 1, lastTapElapsedMs = t1), a1.nextState)
        assertEquals(t1 + Sos3TapWidgetPolicy.RESET_WINDOW_MS, a1.scheduleResetAtElapsedMs)

        val t2 = t1 + 800L
        val d2 = Sos3TapWidgetPolicy.onTap(
            current = a1.nextState,
            activeState = SafetyState.Idle,
            nowElapsedMs = t2,
        )
        assertTrue(d2 is SosTapDecision.Advance)
        val a2 = d2 as SosTapDecision.Advance
        assertEquals(2, a2.dotCount)
        assertEquals(SosTapSequenceState(tapCount = 2, lastTapElapsedMs = t2), a2.nextState)
        assertEquals(t2 + Sos3TapWidgetPolicy.RESET_WINDOW_MS, a2.scheduleResetAtElapsedMs)

        val t3 = t2 + 900L
        val d3 = Sos3TapWidgetPolicy.onTap(
            current = a2.nextState,
            activeState = SafetyState.Idle,
            nowElapsedMs = t3,
        )
        assertTrue(d3 is SosTapDecision.Trigger)
        val trig = d3 as SosTapDecision.Trigger
        assertEquals(
            SosTapSequenceState(tapCount = Sos3TapWidgetPolicy.REQUIRED_TAPS, lastTapElapsedMs = t3),
            trig.nextState,
        )
    }

    @Test
    fun exactTwoSecondBoundaryContinuesWhileTwoSecondsPlusOneMillisecondRestartsAtOne() {
        val t1 = 50_000L
        val s1 = SosTapSequenceState(tapCount = 1, lastTapElapsedMs = t1)

        val atExactBoundary = Sos3TapWidgetPolicy.onTap(
            current = s1,
            activeState = SafetyState.Idle,
            nowElapsedMs = t1 + Sos3TapWidgetPolicy.RESET_WINDOW_MS,
        )
        assertTrue(atExactBoundary is SosTapDecision.Advance)
        assertEquals(2, (atExactBoundary as SosTapDecision.Advance).dotCount)

        val pastBoundary = Sos3TapWidgetPolicy.onTap(
            current = s1,
            activeState = SafetyState.Idle,
            nowElapsedMs = t1 + Sos3TapWidgetPolicy.RESET_WINDOW_MS + 1L,
        )
        assertTrue(pastBoundary is SosTapDecision.Advance)
        val restarted = pastBoundary as SosTapDecision.Advance
        assertEquals(1, restarted.dotCount)
        assertEquals(t1 + Sos3TapWidgetPolicy.RESET_WINDOW_MS + 1L, restarted.nextState.lastTapElapsedMs)
    }

    @Test
    fun clockRollbackRestartsTapSequenceAtOne() {
        val previous = SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 20_000L)
        val decision = Sos3TapWidgetPolicy.onTap(
            current = previous,
            activeState = SafetyState.Idle,
            nowElapsedMs = 19_500L,
        )
        assertTrue(decision is SosTapDecision.Advance)
        val advance = decision as SosTapDecision.Advance
        assertEquals(1, advance.dotCount)
        assertEquals(SosTapSequenceState(tapCount = 1, lastTapElapsedMs = 19_500L), advance.nextState)
    }

    @Test
    fun tapAfterCompletedThreeTapSequenceRestartsAtOneInsteadOfInstantRetrigger() {
        val completed = SosTapSequenceState(tapCount = 3, lastTapElapsedMs = 30_000L)
        val decision = Sos3TapWidgetPolicy.onTap(
            current = completed,
            activeState = SafetyState.Idle,
            nowElapsedMs = 30_500L,
        )
        assertTrue(decision is SosTapDecision.Advance)
        assertEquals(1, (decision as SosTapDecision.Advance).dotCount)
    }

    @Test
    fun onResetTimeoutPreservesFreshTapAndResetsExpiredOrRolledBackState() {
        val fresh = SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 11_500L)
        // Stale alarm from tap 1 firing at 12_000ms (only 500ms after tap 2): must NOT wipe tap 2.
        assertEquals(fresh, Sos3TapWidgetPolicy.onResetTimeout(fresh, nowElapsedMs = 12_000L))
        // Just before 2_000ms boundary: still preserved.
        assertEquals(fresh, Sos3TapWidgetPolicy.onResetTimeout(fresh, nowElapsedMs = 13_499L))
        // At exact 2_000ms boundary: resets cleanly.
        assertEquals(
            SosTapSequenceState(),
            Sos3TapWidgetPolicy.onResetTimeout(fresh, nowElapsedMs = 13_500L),
        )
        // Clock rollback: resets cleanly.
        assertEquals(
            SosTapSequenceState(),
            Sos3TapWidgetPolicy.onResetTimeout(fresh, nowElapsedMs = 10_000L),
        )
    }

    @Test
    fun busyStatesIgnoreTapsAndResetProgress() {
        val inProgress = SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 10_000L)
        val busyStates = listOf(
            SafetyState.SosCountdown(
                sessionId = "s1",
                remainingSeconds = 4,
                totalSeconds = 5,
                source = TriggerSource.HOME_WIDGET,
            ),
            SafetyState.SosActive(
                sessionId = "s2",
                startedAtElapsedMs = 10_000L,
                source = TriggerSource.HOME_WIDGET,
                autoCallPlaced = false,
                notifiedContactsCount = 1,
            ),
            SafetyState.RemoteWipe(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                simulatedOnly = true,
                startedAtElapsedMs = 10_000L,
            ),
        )

        for (busy in busyStates) {
            val decision = Sos3TapWidgetPolicy.onTap(
                current = inProgress,
                activeState = busy,
                nowElapsedMs = 10_500L,
            )
            assertTrue("Expected IgnoredBusy for $busy", decision is SosTapDecision.IgnoredBusy)
            assertEquals(SosTapSequenceState(), (decision as SosTapDecision.IgnoredBusy).resetState)
        }
    }

    @Test
    fun lowerPriorityStatesAllowSosWidgetProgressionAndPreemption() {
        val nonBusyStates = listOf(
            SafetyState.Idle,
            SafetyState.StealthRecord(
                sessionId = "rec",
                startedAtElapsedMs = 1_000L,
                lensFacing = CameraLens.BACK,
                audioEnabled = true,
                torchEnabled = false,
                source = TriggerSource.UI_TAP,
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush",
                reason = FlushReason.USER_STOP,
                discardStaging = false,
                postFlushAction = PostFlushAction.ReturnToIdle,
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.AntiTheftAlarmFlash(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                startedAtElapsedMs = 2_000L,
                dndOverridden = false,
            ),
            SafetyState.ChargerAlarm(triggeredAtElapsedMs = 3_000L, dndOverridden = false),
        )
        val twoTaps = SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 5_000L)
        for (state in nonBusyStates) {
            val decision = Sos3TapWidgetPolicy.onTap(
                current = twoTaps,
                activeState = state,
                nowElapsedMs = 5_500L,
            )
            assertTrue("Expected Trigger for $state", decision is SosTapDecision.Trigger)
        }
    }

    @Test
    fun flushingMediaWithP1OrP2PostFlushAndSafetyTimerAlarmAreBusyWhileP3AndP4FlushingAllowPreemption() {
        val twoTaps = SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 5_000L)
        val busyStates = listOf(
            SafetyState.SafetyTimerAlarm(
                startedAtElapsedMs = 1_000L,
                dndOverridden = false,
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-wipe",
                reason = FlushReason.REMOTE_WIPE_ABORT,
                discardStaging = true,
                postFlushAction = PostFlushAction.EnterRemoteWipe("+201000000000", 1, simulatedOnly = true),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-sos-cd",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterSosCountdown(TriggerSource.HOME_WIDGET, 5),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-sos-active",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterSosActive(TriggerSource.HOME_WIDGET, bypassCountdown = true),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-timer-alarm",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterSafetyTimerAlarm,
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
        )
        for (state in busyStates) {
            val decision = Sos3TapWidgetPolicy.onTap(
                current = twoTaps,
                activeState = state,
                nowElapsedMs = 5_500L,
            )
            assertTrue("Expected IgnoredBusy for $state", decision is SosTapDecision.IgnoredBusy)
            assertEquals(SosTapSequenceState(), (decision as SosTapDecision.IgnoredBusy).resetState)
        }

        val preemptibleFlushes = listOf(
            SafetyState.FlushingMedia(
                sessionId = "flush-at-alarm",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterAntiTheftAlarmFlash("+201000000000", 1),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-at-lock",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterAntiTheftLockMessage(
                    "+201000000000",
                    1,
                    "+201000000001",
                ),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-at-call",
                reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                discardStaging = false,
                postFlushAction = PostFlushAction.EnterAntiTheftCallbackCall("+201000000000", 1),
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            SafetyState.FlushingMedia(
                sessionId = "flush-idle",
                reason = FlushReason.USER_STOP,
                discardStaging = false,
                postFlushAction = PostFlushAction.ReturnToIdle,
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
        )
        for (state in preemptibleFlushes) {
            val decision = Sos3TapWidgetPolicy.onTap(
                current = twoTaps,
                activeState = state,
                nowElapsedMs = 5_500L,
            )
            assertTrue("Expected Trigger for $state", decision is SosTapDecision.Trigger)
        }
    }

    @Test
    fun effectiveDotCountHandlesValidBoundaryExpiredRollbackAndClamping() {
        assertEquals(0, Sos3TapWidgetPolicy.effectiveDotCount(SosTapSequenceState(), 1_000L))
        assertEquals(
            2,
            Sos3TapWidgetPolicy.effectiveDotCount(
                SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 10_000L),
                nowElapsedMs = 12_000L,
            ),
        )
        assertEquals(
            0,
            Sos3TapWidgetPolicy.effectiveDotCount(
                SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 10_000L),
                nowElapsedMs = 12_001L,
            ),
        )
        assertEquals(
            0,
            Sos3TapWidgetPolicy.effectiveDotCount(
                SosTapSequenceState(tapCount = 2, lastTapElapsedMs = 10_000L),
                nowElapsedMs = 9_999L,
            ),
        )
        assertEquals(
            0,
            Sos3TapWidgetPolicy.effectiveDotCount(
                SosTapSequenceState(tapCount = 2, lastTapElapsedMs = -1L),
                nowElapsedMs = 10_000L,
            ),
        )
        assertEquals(
            3,
            Sos3TapWidgetPolicy.effectiveDotCount(
                SosTapSequenceState(tapCount = 9, lastTapElapsedMs = 10_000L),
                nowElapsedMs = 10_100L,
            ),
        )
    }
}
