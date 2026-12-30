package com.camnam.app.compat

import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.engine.timer.SafetyTimerEngine
import com.camnam.app.receiver.SafetyTimerAlarmReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPolicyTest {

    @Test
    fun notificationIdsAreStrictlyUniqueAndNonColliding() {
        val ids = listOf(
            NotificationPolicy.NotificationIds.WATCHDOG,
            NotificationPolicy.NotificationIds.RECORDING,
            NotificationPolicy.NotificationIds.ALARM,
            NotificationPolicy.NotificationIds.ALARM_FALLBACK,
            NotificationPolicy.NotificationIds.SOS_TRACKING,
            NotificationPolicy.NotificationIds.SAFETY_TIMER_GRACE,
            NotificationPolicy.NotificationIds.FGS_BLOCKED,
            NotificationPolicy.NotificationIds.RECOVERY_LOCK_FSI,
            NotificationPolicy.NotificationIds.CHARGER_ALARM,
        )
        assertEquals(ids.size, ids.toSet().size)
        // Regression check for prior SosTracking(1005) vs SafetyTimerGrace(1005) collision.
        assertNotEquals(
            NotificationPolicy.NotificationIds.SOS_TRACKING,
            NotificationPolicy.NotificationIds.SAFETY_TIMER_GRACE,
        )
        assertNotEquals(
            NotificationPolicy.NotificationIds.SAFETY_TIMER_GRACE,
            NotificationPolicy.NotificationIds.FGS_BLOCKED,
        )
    }

    @Test
    fun resolveNeutralTitleFallsBackForBlankAndBannedTerms() {
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle(""),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("   "),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("Stealth Recorder"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("SPY Cam"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("Hidden Monitor"),
        )
        assertEquals(
            "Notes Backup",
            NotificationPolicy.resolveNeutralTitle("  Notes Backup  "),
        )
        assertEquals(
            "مزامنة النظام",
            NotificationPolicy.resolveNeutralTitle("مزامنة النظام"),
        )
        // Compound English & app-name terms
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("SpyCam"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("StealthMode"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("HiddenCam"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("CamNam Service"),
        )
        // Arabic banned terms (with and without diacritics)
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("تجسس"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("مخفي"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("مَخفِي"),
        )
        assertEquals(
            NotificationPolicy.DEFAULT_FALLBACK_TITLE,
            NotificationPolicy.resolveNeutralTitle("كامنام"),
        )
    }

    @Test
    fun resolveNeutralTitleClampsByCodePointsWithoutSplittingSurrogatePairs() {
        val raw = "a".repeat(31) + "\uD83D\uDEE1\uD83D\uDD12" // 31 ASCII + 2 emoji (33 code points)
        val resolved = NotificationPolicy.resolveNeutralTitle(raw)
        assertEquals(32, resolved.codePointCount(0, resolved.length))
        assertEquals("a".repeat(31) + "\uD83D\uDEE1", resolved)
        assertFalse(Character.isHighSurrogate(resolved.last()))
    }

    @Test
    fun resolveNeutralIconIdClampsToSupportedRange() {
        assertEquals(0, NotificationPolicy.resolveNeutralIconId(-1))
        assertEquals(0, NotificationPolicy.resolveNeutralIconId(0))
        assertEquals(3, NotificationPolicy.resolveNeutralIconId(3))
        assertEquals(0, NotificationPolicy.resolveNeutralIconId(4))
        assertEquals(0, NotificationPolicy.resolveNeutralIconId(99))
    }

    @Test
    fun shouldAttachChargerFullScreenIntentNeverEnablesOnPlayFlavor() {
        assertFalse(
            NotificationPolicy.shouldAttachChargerFullScreenIntent(
                isDirectFlavor = false,
                canUseFullScreenIntent = true,
            ),
        )
        assertFalse(
            NotificationPolicy.shouldAttachChargerFullScreenIntent(
                isDirectFlavor = false,
                canUseFullScreenIntent = false,
            ),
        )
        assertFalse(
            NotificationPolicy.shouldAttachChargerFullScreenIntent(
                isDirectFlavor = true,
                canUseFullScreenIntent = false,
            ),
        )
        assertTrue(
            NotificationPolicy.shouldAttachChargerFullScreenIntent(
                isDirectFlavor = true,
                canUseFullScreenIntent = true,
            ),
        )
    }

    @Test
    fun safetyTimerNotificationActionMapsToCancelEvent() {
        val event = SafetyTimerAlarmReceiver.mapActionToEvent(
            action = SafetyTimerEngine.ACTION_CANCEL_FROM_NOTIFICATION,
            elapsedMs = 42_000L,
        )
        assertEquals(SafetyEvent.UiCancelSafetyTimer(elapsedMs = 42_000L), event)
    }
}
