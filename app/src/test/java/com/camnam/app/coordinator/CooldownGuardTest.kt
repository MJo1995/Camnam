package com.camnam.app.coordinator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CooldownGuardTest {

    @Test
    fun `local SOS trigger within 3000ms is dropped and allowed at 3000ms when global cooldown cleared`() {
        val guard = CooldownGuard()

        assertEquals(CooldownDecision.Allowed, guard.tryAcquireLocalTrigger(10_000L))

        val rejected = guard.tryAcquireSosTrigger(TriggerSource.POWER_BUTTON_4X, 12_999L)
        assertTrue(rejected is CooldownDecision.RejectedLocalDebounce)
        assertEquals(1L, (rejected as CooldownDecision.RejectedLocalDebounce).remainingMs)

        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.POWER_BUTTON_4X, 13_000L),
        )
    }

    @Test
    fun `global SOS re-trigger within 60000ms is dropped and allowed at 60000ms`() {
        val guard = CooldownGuard()

        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.UI_TAP, 50_000L),
        )

        // Past 3s local debounce, still within 60s global SOS cooldown
        val rejected = guard.tryAcquireSosTrigger(TriggerSource.HOME_WIDGET, 109_999L)
        assertTrue(rejected is CooldownDecision.RejectedGlobalSosCooldown)
        assertEquals(1L, (rejected as CooldownDecision.RejectedGlobalSosCooldown).remainingMs)

        // Exactly 60_000ms later -> allowed
        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.HOME_WIDGET, 110_000L),
        )
    }

    @Test
    fun `SafetyTimerGraceExpired bypasses both 3s local debounce and 60s manual SOS cooldown`() {
        val guard = CooldownGuard()

        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.UI_TAP, 100_000L),
        )

        // 500ms later, SafetyTimer grace expiry MUST NOT be blocked by manual cooldowns
        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.SAFETY_TIMER, 100_500L),
        )
    }

    @Test
    fun `monotonic elapsedRealtime evaluation is immune to arbitrary wall-clock offsets`() {
        val guard = CooldownGuard()
        var virtualElapsedMs = 5_000L

        assertEquals(
            CooldownDecision.Allowed,
            guard.tryAcquireSosTrigger(TriggerSource.POWER_BUTTON_4X, virtualElapsedMs),
        )

        // Advance monotonic clock by 10 seconds only (even if wall clock jumped +2 hours)
        virtualElapsedMs += 10_000L
        val stillInCooldown = guard.evaluateSosTrigger(
            source = TriggerSource.UI_TAP,
            nowElapsedMs = virtualElapsedMs,
        )
        assertTrue(stillInCooldown is CooldownDecision.RejectedGlobalSosCooldown)
        assertEquals(
            50_000L,
            (stillInCooldown as CooldownDecision.RejectedGlobalSosCooldown).remainingMs,
        )

        // Advance another 50 seconds -> total 60s elapsed monotonically
        virtualElapsedMs += 50_000L
        assertEquals(
            CooldownDecision.Allowed,
            guard.evaluateSosTrigger(
                source = TriggerSource.UI_TAP,
                nowElapsedMs = virtualElapsedMs,
            ),
        )
    }

    @Test
    fun `SafetyState FlushingMedia derives priority from PostFlushAction and holds previousLeases`() {
        val leases = setOf(HardwareLease.CAMERA_BACK, HardwareLease.MICROPHONE)
        val wipeFlush = SafetyState.FlushingMedia(
            sessionId = "s1",
            reason = FlushReason.REMOTE_WIPE_ABORT,
            discardStaging = true,
            postFlushAction = PostFlushAction.EnterRemoteWipe("+201000000000", 1),
            previousLeases = leases,
        )
        val playTimerFlush = wipeFlush.copy(
            reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
            discardStaging = false,
            postFlushAction = PostFlushAction.EnterSafetyTimerAlarm,
        )
        val idleFlush = wipeFlush.copy(
            reason = FlushReason.USER_STOP,
            discardStaging = false,
            postFlushAction = PostFlushAction.ReturnToIdle,
        )

        assertEquals(ModePriority.P1_WIPE_OR_SAFE_STOP, wipeFlush.priority)
        assertEquals(ModePriority.P2_SOS, playTimerFlush.priority)
        assertEquals(ModePriority.P4_STEALTH_RECORD, idleFlush.priority)
        assertEquals(leases, wipeFlush.requiredLeases)
        assertEquals(setOf(HardwareLease.ALARM_AUDIO_STREAM), SafetyState.SafetyTimerAlarm(1L, true).requiredLeases)
    }
}
