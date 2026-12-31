package com.camnam.app.service

import com.camnam.app.compat.NotificationPolicy
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.FlushReason
import com.camnam.app.coordinator.PostFlushAction
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QsTilePolicyTest {

    private fun allThirteenStates(): List<SafetyState> = listOf(
        SafetyState.Idle,
        SafetyState.FlushingMedia(
            sessionId = "s-flush",
            reason = FlushReason.USER_STOP,
            discardStaging = false,
            postFlushAction = PostFlushAction.ReturnToIdle,
            previousLeases = emptySet(),
        ),
        SafetyState.StealthRecord(
            sessionId = "s-rec",
            startedAtElapsedMs = 1_000L,
            lensFacing = CameraLens.BACK,
            audioEnabled = true,
            torchEnabled = false,
            source = TriggerSource.QS_TILE,
        ),
        SafetyState.SosCountdown(
            sessionId = "s-sos-cd",
            remainingSeconds = 5,
            totalSeconds = 5,
            source = TriggerSource.HOME_WIDGET,
        ),
        SafetyState.SosActive(
            sessionId = "s-sos",
            startedAtElapsedMs = 2_000L,
            source = TriggerSource.HOME_WIDGET,
            autoCallPlaced = false,
            notifiedContactsCount = 2,
        ),
        SafetyState.SafetyTimerAlarm(
            startedAtElapsedMs = 3_000L,
            dndOverridden = false,
        ),
        SafetyState.AntiTheftAlarmFlash(
            senderNumber = "+10000000000",
            subscriptionId = 1,
            startedAtElapsedMs = 4_000L,
            dndOverridden = false,
        ),
        SafetyState.AntiTheftLockMessage(
            senderNumber = "+10000000000",
            subscriptionId = 1,
            recoveryContact = "+10000000000",
            screenLocked = true,
        ),
        SafetyState.AntiTheftCallbackCall(
            senderNumber = "+10000000000",
            subscriptionId = 1,
            startedAtElapsedMs = 5_000L,
        ),
        SafetyState.ChargerAlarm(
            triggeredAtElapsedMs = 6_000L,
            dndOverridden = false,
        ),
        SafetyState.ManualSiren(
            startedAtElapsedMs = 7_000L,
            torchEnabled = false,
            dndOverridden = false,
        ),
        SafetyState.IntruderCapture(
            failedAttemptCount = 3,
            startedAtElapsedMs = 8_000L,
        ),
        SafetyState.RemoteWipe(
            senderNumber = "+10000000000",
            subscriptionId = 1,
            simulatedOnly = true,
            startedAtElapsedMs = 9_000L,
        ),
    )

    @Test
    fun `maps all 13 SafetyStates accurately when camera permission is granted`() {
        val states = allThirteenStates()
        assertEquals(13, states.size)

        for (state in states) {
            val expectedVisual = when (state) {
                is SafetyState.StealthRecord -> QsTileVisualState.ACTIVE_RECORDING
                is SafetyState.FlushingMedia -> QsTileVisualState.UNAVAILABLE_SAVING
                is SafetyState.RemoteWipe,
                is SafetyState.SosCountdown,
                is SafetyState.SosActive,
                is SafetyState.SafetyTimerAlarm,
                is SafetyState.AntiTheftAlarmFlash,
                is SafetyState.AntiTheftLockMessage,
                is SafetyState.AntiTheftCallbackCall,
                -> QsTileVisualState.UNAVAILABLE_EMERGENCY
                SafetyState.Idle,
                is SafetyState.ChargerAlarm,
                is SafetyState.ManualSiren,
                is SafetyState.IntruderCapture,
                -> QsTileVisualState.INACTIVE_READY
            }
            val expectedClick = when (expectedVisual) {
                QsTileVisualState.INACTIVE_READY,
                QsTileVisualState.ACTIVE_RECORDING,
                -> QsTileClickAction.DISPATCH_TOGGLE
                QsTileVisualState.UNAVAILABLE_SAVING,
                QsTileVisualState.UNAVAILABLE_EMERGENCY,
                -> QsTileClickAction.IGNORE
                QsTileVisualState.UNAVAILABLE_SETUP -> QsTileClickAction.OPEN_SETUP
            }

            assertEquals("Visual mismatch for $state", expectedVisual, QsTilePolicy.resolveVisualState(state, true))
            assertEquals("Click mismatch for $state", expectedClick, QsTilePolicy.resolveClickAction(state, true))
        }
    }

    @Test
    fun `maps all 13 SafetyStates accurately when camera permission is denied`() {
        for (state in allThirteenStates()) {
            val expectedVisual = when (state) {
                is SafetyState.StealthRecord -> QsTileVisualState.ACTIVE_RECORDING
                is SafetyState.FlushingMedia -> QsTileVisualState.UNAVAILABLE_SAVING
                is SafetyState.RemoteWipe,
                is SafetyState.SosCountdown,
                is SafetyState.SosActive,
                is SafetyState.SafetyTimerAlarm,
                is SafetyState.AntiTheftAlarmFlash,
                is SafetyState.AntiTheftLockMessage,
                is SafetyState.AntiTheftCallbackCall,
                -> QsTileVisualState.UNAVAILABLE_EMERGENCY
                SafetyState.Idle,
                is SafetyState.ChargerAlarm,
                is SafetyState.ManualSiren,
                is SafetyState.IntruderCapture,
                -> QsTileVisualState.UNAVAILABLE_SETUP
            }
            val expectedClick = when (expectedVisual) {
                QsTileVisualState.ACTIVE_RECORDING -> QsTileClickAction.DISPATCH_TOGGLE
                QsTileVisualState.UNAVAILABLE_SETUP -> QsTileClickAction.OPEN_SETUP
                QsTileVisualState.UNAVAILABLE_SAVING,
                QsTileVisualState.UNAVAILABLE_EMERGENCY,
                -> QsTileClickAction.IGNORE
                QsTileVisualState.INACTIVE_READY -> QsTileClickAction.DISPATCH_TOGGLE
            }

            assertEquals("Visual mismatch for $state (no cam)", expectedVisual, QsTilePolicy.resolveVisualState(state, false))
            assertEquals("Click mismatch for $state (no cam)", expectedClick, QsTilePolicy.resolveClickAction(state, false))
        }
    }

    @Test
    fun `resolveNeutralTileLabel sanitizes blank, banned EN and AR with diacritics, and emoji surrogates`() {
        // Blank / null falls back cleanly to defaultRecordLabel
        assertEquals("Record", QsTilePolicy.resolveNeutralTileLabel(null, "Record"))
        assertEquals("Record", QsTilePolicy.resolveNeutralTileLabel("   \t\n ", "Record"))

        // Clean neutral alias preserved
        assertEquals("System Sync", QsTilePolicy.resolveNeutralTileLabel("System Sync", "Record"))
        assertEquals("مزامنة النظام", QsTilePolicy.resolveNeutralTileLabel("مزامنة النظام", "تسجيل"))

        // Banned EN terms fail closed
        assertEquals("Record", QsTilePolicy.resolveNeutralTileLabel("Stealth Cam", "Record"))
        assertEquals("Record", QsTilePolicy.resolveNeutralTileLabel("CamNam Hidden", "Record"))
        assertEquals("Record", QsTilePolicy.resolveNeutralTileLabel("SPY tool", "Record"))

        // Banned AR terms with diacritics & tatweel fail closed
        assertEquals("تسجيل", QsTilePolicy.resolveNeutralTileLabel("تَـجَـسُّـس", "تسجيل"))
        assertEquals("تسجيل", QsTilePolicy.resolveNeutralTileLabel("كاميرا مُخْفِيَة", "تسجيل"))
        assertEquals("تسجيل", QsTilePolicy.resolveNeutralTileLabel("مُراقَبَة", "تسجيل"))

        // Surrogate-safe 32 code-point clamp (never splits UTF-16 surrogate pair)
        val emojiTitle = "🔔".repeat(40)
        val clamped = QsTilePolicy.resolveNeutralTileLabel(emojiTitle, "Record")
        assertEquals(NotificationPolicy.MAX_NEUTRAL_TITLE_LENGTH, clamped.codePointCount(0, clamped.length))
        assertFalse(Character.isHighSurrogate(clamped.last()))
    }
}
