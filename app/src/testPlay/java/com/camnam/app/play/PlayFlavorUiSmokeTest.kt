package com.camnam.app.play

import com.camnam.app.compat.OemFamily
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.play.navigation.PlayFlavorNavContributor
import com.camnam.app.ui.navigation.MainNavTabId
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.readiness.ReadinessCheckId
import com.camnam.app.ui.readiness.ReadinessEnvironmentSnapshot
import com.camnam.app.ui.readiness.ReadinessPolicy
import com.camnam.app.ui.settings.SettingsPolicy
import com.camnam.app.ui.simulation.SafeSimulationPolicy
import com.camnam.app.widget.ShortcutPolicy
import com.camnam.app.widget.ShortcutResolution
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Play-flavor Phase 4 UI smoke test confirming zero restricted tabs, routes, shortcuts,
 * readiness checks, simulation triggers, or settings controls exist in `play`.
 */
class PlayFlavorUiSmokeTest {

    @Test
    fun `play flavor exposes zero restricted tabs, routes, shortcuts, readiness checks, or simulation triggers`() {
        val capabilities = PlayCapabilities()
        assertFalse(capabilities.isDirectFlavor)
        assertFalse(capabilities.supportsSms)
        assertFalse(capabilities.supportsCall)
        assertFalse(capabilities.supportsLocation)
        assertFalse(capabilities.supportsDeviceAdmin)
        assertFalse(capabilities.supportsPowerTrigger)
        assertFalse(capabilities.supportsBatteryAlerts)
        assertFalse(capabilities.supportsShizuku)

        // Navigation contributor omits S06 SOS and S09 Battery Alerts completely
        val navContributor = PlayFlavorNavContributor()
        assertFalse(navContributor.thirdTabIsSos)
        assertNull(navContributor.batteryAlertsRoute)
        assertNull(navContributor.sosCountdownRoute)
        assertNull(navContributor.sosActiveRoute)

        val tabs = MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = capabilities.isDirectFlavor)
        assertFalse(tabs.contains(MainNavTabId.SOS))
        assertTrue(tabs.contains(MainNavTabId.TIMER))

        // Settings omits 4x Power trigger card
        assertFalse(SettingsPolicy.isPower4xCardVisible(capabilities.supportsPowerTrigger))

        // Shortcuts ignore TARGET_SOS in play
        assertTrue(
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = capabilities.isDirectFlavor,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = true,
            ) == ShortcutResolution.NONE,
        )

        // Readiness Shield omits all direct-only permissions & special accesses
        val readiness = ReadinessPolicy.evaluate(
            snapshot = ReadinessEnvironmentSnapshot(
                sdkInt = 36,
                detectedOemFamily = OemFamily.GOOGLE_AOSP,
                hasCameraPermission = true,
                hasRecordAudioPermission = true,
                hasPostNotificationsPermission = true,
            ),
            capabilities = capabilities,
            config = ConfigPreferences(),
        )
        val allCheckIds = (readiness.runtimeChecks + readiness.specialAccessChecks).map { it.id }.toSet()
        val forbiddenPlayChecks = setOf(
            ReadinessCheckId.LOCATION,
            ReadinessCheckId.SMS,
            ReadinessCheckId.PHONE_CALL,
            ReadinessCheckId.DEVICE_ADMIN,
            ReadinessCheckId.DISPLAY_OVER_OTHER_APPS,
            ReadinessCheckId.FULL_SCREEN_INTENT,
        )
        assertTrue(
            "Play readiness checks must omit all direct-only items, found: ${allCheckIds intersect forbiddenPlayChecks}",
            (allCheckIds intersect forbiddenPlayChecks).isEmpty(),
        )

        // Safe Simulation omits all direct-only triggers
        val simTriggers = SafeSimulationPolicy.availableTriggers(isDirectFlavor = capabilities.isDirectFlavor)
        assertTrue(simTriggers.isNotEmpty())
        assertTrue(simTriggers.none { it.directOnly })
    }
}
