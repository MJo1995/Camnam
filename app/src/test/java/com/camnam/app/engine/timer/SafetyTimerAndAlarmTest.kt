package com.camnam.app.engine.timer

import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.receiver.SafetyTimerAlarmReceiver
import com.camnam.app.service.AlarmMode
import com.camnam.app.service.AlarmService
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTimerAndAlarmTest {

    @Test
    fun safetyTimerEngine_usesSetAlarmClockWhenExactAllowed() {
        val port = FakeSafetyTimerAlarmPort(exactAllowed = true)
        val engine = SafetyTimerEngine(port)

        val mainResult = engine.scheduleMainExpiry(1_700_000_060_000L)
        val graceResult = engine.scheduleGraceExpiry(1_700_000_120_000L)

        assertEquals(TimerSchedulePrecision.EXACT_ALARM_CLOCK, mainResult)
        assertEquals(TimerSchedulePrecision.EXACT_ALARM_CLOCK, graceResult)
        assertEquals(
            listOf(
                Triple(1_700_000_060_000L, SafetyTimerEngine.ACTION_MAIN_EXPIRED, SafetyTimerEngine.REQUEST_CODE_MAIN),
                Triple(1_700_000_120_000L, SafetyTimerEngine.ACTION_GRACE_EXPIRED, SafetyTimerEngine.REQUEST_CODE_GRACE),
            ),
            port.exactCalls,
        )
        assertTrue(port.inexactCalls.isEmpty())
    }

    @Test
    fun safetyTimerEngine_fallsBackToSetAndAllowWhileIdleWhenExactDeniedOrThrowsSecurityException() {
        val deniedPort = FakeSafetyTimerAlarmPort(exactAllowed = false)
        val deniedEngine = SafetyTimerEngine(deniedPort)

        assertEquals(
            TimerSchedulePrecision.INEXACT_FALLBACK,
            deniedEngine.scheduleMainExpiry(1_700_000_060_000L),
        )
        assertTrue(deniedPort.exactCalls.isEmpty())
        assertEquals(1, deniedPort.inexactCalls.size)

        val throwingPort = FakeSafetyTimerAlarmPort(exactAllowed = true, throwSecurityOnExact = true)
        val throwingEngine = SafetyTimerEngine(throwingPort)

        assertEquals(
            TimerSchedulePrecision.INEXACT_FALLBACK,
            throwingEngine.scheduleGraceExpiry(1_700_000_120_000L),
        )
        assertEquals(1, throwingPort.inexactCalls.size)
    }

    @Test
    fun safetyTimerEngine_cancelAllClearsBothStagesAndGraceNotification() {
        val port = FakeSafetyTimerAlarmPort(exactAllowed = true)
        val engine = SafetyTimerEngine(port)

        engine.postGraceCheckInNotification()
        engine.cancelAll()

        assertEquals(1, port.graceNotificationPostedCount)
        assertEquals(1, port.graceNotificationCanceledCount)
        assertEquals(
            listOf(
                SafetyTimerEngine.ACTION_MAIN_EXPIRED to SafetyTimerEngine.REQUEST_CODE_MAIN,
                SafetyTimerEngine.ACTION_GRACE_EXPIRED to SafetyTimerEngine.REQUEST_CODE_GRACE,
            ),
            port.canceledAlarms,
        )
    }

    @Test
    fun safetyTimerAlarmReceiver_mapsOnlyKnownTimerActions() {
        assertEquals(
            SafetyEvent.SafetyTimerMainExpired(elapsedMs = 42_000L),
            SafetyTimerAlarmReceiver.mapActionToEvent(
                action = SafetyTimerEngine.ACTION_MAIN_EXPIRED,
                elapsedMs = 42_000L,
            ),
        )
        assertEquals(
            SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 43_000L),
            SafetyTimerAlarmReceiver.mapActionToEvent(
                action = SafetyTimerEngine.ACTION_GRACE_EXPIRED,
                elapsedMs = 43_000L,
            ),
        )
        assertNull(SafetyTimerAlarmReceiver.mapActionToEvent("com.example.UNKNOWN", 1L))
        assertNull(SafetyTimerAlarmReceiver.mapActionToEvent(null, 1L))
    }

    @Test
    fun sirenStrobeEngine_generatesNonSilentDualTonePcmAndAlarmModeParsesCleanly() {
        val pcm = SirenStrobeEngine.generateDualToneSirenPcm()
        assertEquals(SirenStrobeEngine.SAMPLE_RATE_HZ, pcm.size)
        val maxAbs = pcm.maxOf { abs(it.toInt()) }
        assertTrue("Expected audible siren waveform peak > 20_000, got $maxAbs", maxAbs > 20_000)

        assertEquals(AlarmMode.CHARGER_ALARM, AlarmService.parseMode("CHARGER_ALARM"))
        assertEquals(AlarmMode.SAFETY_TIMER_ALARM, AlarmService.parseMode("SAFETY_TIMER_ALARM"))
        assertEquals(AlarmMode.ANTI_THEFT_ALARM_FLASH, AlarmService.parseMode("ANTI_THEFT_ALARM_FLASH"))
        assertEquals(AlarmMode.MANUAL_SIREN, AlarmService.parseMode("MANUAL_SIREN"))
        assertEquals(AlarmMode.MANUAL_SIREN, AlarmService.parseMode(null))
    }

    private class FakeSafetyTimerAlarmPort(
        private val exactAllowed: Boolean,
        private val throwSecurityOnExact: Boolean = false,
    ) : SafetyTimerAlarmPort {
        val exactCalls = mutableListOf<Triple<Long, String, Int>>()
        val inexactCalls = mutableListOf<Triple<Long, String, Int>>()
        val canceledAlarms = mutableListOf<Pair<String, Int>>()
        var graceNotificationPostedCount = 0
        var graceNotificationCanceledCount = 0

        override fun canScheduleExactAlarms(): Boolean = exactAllowed

        override fun scheduleExactAlarmClock(
            triggerAtEpochMs: Long,
            action: String,
            requestCode: Int,
        ) {
            if (throwSecurityOnExact) {
                throw SecurityException("SCHEDULE_EXACT_ALARM revoked")
            }
            exactCalls += Triple(triggerAtEpochMs, action, requestCode)
        }

        override fun scheduleInexactAllowWhileIdle(
            triggerAtEpochMs: Long,
            action: String,
            requestCode: Int,
        ) {
            inexactCalls += Triple(triggerAtEpochMs, action, requestCode)
        }

        override fun cancelAlarm(action: String, requestCode: Int) {
            canceledAlarms += action to requestCode
        }

        override fun postGraceCheckInNotification() {
            graceNotificationPostedCount++
        }

        override fun cancelGraceCheckInNotification() {
            graceNotificationCanceledCount++
        }
    }
}
