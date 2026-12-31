package com.camnam.app.ui

import com.camnam.app.compat.LocaleCompat
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.FlushReason
import com.camnam.app.coordinator.PostFlushAction
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TelemetryState
import com.camnam.app.coordinator.TriggerSource
import com.camnam.app.ui.navigation.MainNavTabId
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.settings.SettingsPolicy
import com.camnam.app.widget.ShortcutPolicy
import com.camnam.app.widget.ShortcutResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 Exit Gate JVM UI smoke tests (`docs/BUILD_AND_TEST_PLAN.md §1 Phase 4 Exit Gates`):
 * - Arabic RTL / English LTR locale normalization.
 * - Global Safe Simulation amber banner pinned across all 13 `SafetyState`s.
 * - Flavor-gated top-level tabs, Settings cards, and Shortcuts.
 */
class Phase4UiSmokeTest {

    @Test
    fun `arabic locale variants normalize to ar for RTL rendering and non-arabic to en`() {
        assertEquals(LocaleCompat.LANG_AR, LocaleCompat.normalizeLanguageTag("ar"))
        assertEquals(LocaleCompat.LANG_AR, LocaleCompat.normalizeLanguageTag("ar-EG"))
        assertEquals(LocaleCompat.LANG_AR, LocaleCompat.normalizeLanguageTag("AR_SA"))
        assertEquals(LocaleCompat.LANG_EN, LocaleCompat.normalizeLanguageTag("en"))
        assertEquals(LocaleCompat.LANG_EN, LocaleCompat.normalizeLanguageTag("en-US"))
        assertEquals(LocaleCompat.LANG_EN, LocaleCompat.normalizeLanguageTag(null))
        assertEquals(LocaleCompat.LANG_EN, LocaleCompat.normalizeLanguageTag(""))
    }

    @Test
    fun `global Safe Simulation amber banner remains pinned across all 13 SafetyStates`() {
        val states = listOf(
            SafetyState.Idle,
            SafetyState.FlushingMedia(
                sessionId = "s1",
                reason = FlushReason.USER_STOP,
                discardStaging = false,
                postFlushAction = PostFlushAction.ReturnToIdle,
                previousLeases = emptySet(),
            ),
            SafetyState.StealthRecord(
                sessionId = "s2",
                startedAtElapsedMs = 100L,
                lensFacing = CameraLens.BACK,
                audioEnabled = true,
                torchEnabled = false,
                source = TriggerSource.UI_TAP,
            ),
            SafetyState.SosCountdown("s3", 5, 5, TriggerSource.UI_TAP),
            SafetyState.SosActive("s4", 200L, TriggerSource.UI_TAP, false, 1),
            SafetyState.SafetyTimerAlarm(300L, false),
            SafetyState.AntiTheftAlarmFlash("+10000000000", 1, 400L, false),
            SafetyState.AntiTheftLockMessage("+10000000000", 1, "+10000000000", true),
            SafetyState.AntiTheftCallbackCall("+10000000000", 1, 500L),
            SafetyState.ChargerAlarm(600L, false),
            SafetyState.ManualSiren(700L, false, false),
            SafetyState.IntruderCapture(3, 800L),
            SafetyState.RemoteWipe("+10000000000", 1, simulatedOnly = true, startedAtElapsedMs = 900L),
        )
        assertEquals(13, states.size)

        for (state in states) {
            val snapshot = SafetySnapshot(
                state = state,
                telemetry = TelemetryState(safeSimulationEnabled = true),
                revision = 1L,
            )
            val banners = MainShellPolicy.evaluateGlobalBanners(
                snapshot = snapshot,
                persistedSimulationEnabled = true,
            )
            assertTrue("Safe Simulation banner must stay pinned during $state", banners.showSimulationBanner)
        }
    }

    @Test
    fun `flavor UI policies omit restricted tabs, settings, and shortcuts in play and include them in direct`() {
        val playTabs = MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = false)
        assertEquals(
            listOf(MainNavTabId.RECORD, MainNavTabId.VAULT, MainNavTabId.TIMER, MainNavTabId.PROTECT),
            playTabs,
        )
        assertFalse(playTabs.contains(MainNavTabId.SOS))
        assertFalse(SettingsPolicy.isPower4xCardVisible(supportsPowerTrigger = false))
        assertEquals(
            ShortcutResolution.NONE,
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = false,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = true,
            ),
        )

        val directTabs = MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = true)
        assertEquals(
            listOf(MainNavTabId.RECORD, MainNavTabId.VAULT, MainNavTabId.SOS, MainNavTabId.PROTECT),
            directTabs,
        )
        assertTrue(SettingsPolicy.isPower4xCardVisible(supportsPowerTrigger = true))
        assertEquals(
            ShortcutResolution.OPEN_SOS_DASHBOARD,
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = true,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = true,
            ),
        )
    }
}
