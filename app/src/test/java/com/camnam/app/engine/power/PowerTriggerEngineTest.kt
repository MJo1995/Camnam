package com.camnam.app.engine.power

import com.camnam.app.engine.power.PowerTriggerEngine.TriggerResult
import org.junit.Assert.assertEquals
import org.junit.Test

class PowerTriggerEngineTest {

    @Test
    fun fourPressesWithin5000msAndMaxGap1800msEmitsTriggered() {
        var now = 0L
        val engine = PowerTriggerEngine(clockElapsedMs = { now })

        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())

        now = 1_200L
        assertEquals(TriggerResult.PressRecorded(2, 4), engine.onScreenToggle())

        now = 2_800L
        assertEquals(TriggerResult.PressRecorded(3, 4), engine.onScreenToggle())

        now = 4_600L // gap = 1_800ms (exact boundary), span = 4_600ms <= 5_000ms
        assertEquals(TriggerResult.Triggered(4_600L), engine.onScreenToggle())
    }

    @Test
    fun pressGapGreaterThan1800msResetsSequenceToCountOne() {
        var now = 1_000L
        val engine = PowerTriggerEngine(clockElapsedMs = { now })

        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())

        now = 2_000L
        assertEquals(TriggerResult.PressRecorded(2, 4), engine.onScreenToggle())

        now = 3_801L // gap = 1_801ms > 1_800ms
        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())

        now = 4_500L
        assertEquals(TriggerResult.PressRecorded(2, 4), engine.onScreenToggle())
    }

    @Test
    fun duplicateEventWithin180msEmitsIgnoredDuplicate() {
        var now = 5_000L
        val engine = PowerTriggerEngine(clockElapsedMs = { now })

        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())

        now = 5_100L // 100ms < 180ms
        assertEquals(TriggerResult.IgnoredDuplicate, engine.onScreenToggle())

        now = 5_179L // 179ms < 180ms
        assertEquals(TriggerResult.IgnoredDuplicate, engine.onScreenToggle())

        now = 5_180L // exact 180ms boundary -> accepted
        assertEquals(TriggerResult.PressRecorded(2, 4), engine.onScreenToggle())
    }

    @Test
    fun eventsWithin4000msAfterTriggeredEmitIgnoredCooldownAndResumeAt4000ms() {
        var now = 10_000L
        val engine = PowerTriggerEngine(clockElapsedMs = { now })

        engine.onScreenToggle()
        now = 10_500L
        engine.onScreenToggle()
        now = 11_000L
        engine.onScreenToggle()
        now = 11_500L
        assertEquals(TriggerResult.Triggered(11_500L), engine.onScreenToggle())

        now = 11_600L
        assertEquals(TriggerResult.IgnoredCooldown, engine.onScreenToggle())

        now = 15_499L // 3_999ms < 4_000ms
        assertEquals(TriggerResult.IgnoredCooldown, engine.onScreenToggle())

        now = 15_500L // exact 4_000ms -> cooldown cleared, not debounced by ignored event at 15_499
        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())
    }

    @Test
    fun totalSpanExceeding5000msPrunesOldestTimestampsAccurately() {
        var now = 0L
        val engine = PowerTriggerEngine(clockElapsedMs = { now })

        // Press 1 at t=0
        assertEquals(TriggerResult.PressRecorded(1, 4), engine.onScreenToggle())

        // Press 2 at t=1_800 (gap 1_800)
        now = 1_800L
        assertEquals(TriggerResult.PressRecorded(2, 4), engine.onScreenToggle())

        // Press 3 at t=3_600 (gap 1_800)
        now = 3_600L
        assertEquals(TriggerResult.PressRecorded(3, 4), engine.onScreenToggle())

        // Press 4 at t=5_100 (gap 1_500 <= 1_800, but 5_100 - 0 = 5_100 > 5_000 -> prunes t=0)
        now = 5_100L
        assertEquals(TriggerResult.PressRecorded(3, 4), engine.onScreenToggle())

        // Press 5 at t=6_800 (gap 1_700 <= 1_800, span 6_800 - 1_800 = 5_000 <= 5_000 -> Triggered!)
        now = 6_800L
        assertEquals(TriggerResult.Triggered(6_800L), engine.onScreenToggle())
    }
}
