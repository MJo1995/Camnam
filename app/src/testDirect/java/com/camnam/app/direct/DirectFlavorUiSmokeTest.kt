package com.camnam.app.direct

import com.camnam.app.compat.OemFamily
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.direct.navigation.DirectFlavorNavContributor
import com.camnam.app.ui.navigation.MainNavTabId
import com.camnam.app.ui.navigation.MainShellPolicy
import com.camnam.app.ui.readiness.ReadinessCheckId
import com.camnam.app.ui.readiness.ReadinessEnvironmentSnapshot
import com.camnam.app.ui.readiness.ReadinessPolicy
import com.camnam.app.ui.settings.SettingsPolicy
import com.camnam.app.ui.simulation.SafeSimulationPolicy
import com.camnam.app.widget.ShortcutPolicy
import com.camnam.app.widget.ShortcutResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct-flavor Phase 4 UI smoke test verifying full SOS, Anti-Theft, Readiness,
 * Safe Simulation, Settings, and Shortcut capabilities are wired cleanly in `direct`.
 */
class DirectFlavorUiSmokeTest {

    @Test
    fun `direct flavor exposes full SOS, Battery Alerts, Readiness, Simulation, and Shortcut set`() {
        val capabilities = DirectCapabilities()
        assertTrue(capabilities.isDirectFlavor)
        assertTrue(capabilities.supportsSms)
        assertTrue(capabilities.supportsCall)
        assertTrue(capabilities.supportsLocation)
        assertTrue(capabilities.supportsDeviceAdmin)
        assertTrue(capabilities.supportsPowerTrigger)
        assertTrue(capabilities.supportsBatteryAlerts)

        // Navigation contributor exposes S06 SOS + S09 Battery Alerts
        val navContributor = DirectFlavorNavContributor()
        assertTrue(navContributor.thirdTabIsSos)
        assertNotNull(navContributor.batteryAlertsRoute)
        assertNotNull(navContributor.sosCountdownRoute)
        assertNotNull(navContributor.sosActiveRoute)

        val tabs = MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = capabilities.isDirectFlavor)
        assertTrue(tabs.contains(MainNavTabId.SOS))

        // Settings exposes 4x Power trigger card
        assertTrue(SettingsPolicy.isPower4xCardVisible(capabilities.supportsPowerTrigger))

        // SOS shortcut opens S06 Dashboard safely (never instant pocket SOS)
        assertEquals(
            ShortcutResolution.OPEN_SOS_DASHBOARD,
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = capabilities.isDirectFlavor,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = true,
            ),
        )

        // Readiness Shield includes full direct-only checks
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
        assertTrue(allCheckIds.contains(ReadinessCheckId.LOCATION))
        assertTrue(allCheckIds.contains(ReadinessCheckId.SMS))
        assertTrue(allCheckIds.contains(ReadinessCheckId.PHONE_CALL))
        assertTrue(allCheckIds.contains(ReadinessCheckId.DEVICE_ADMIN))
        assertTrue(allCheckIds.contains(ReadinessCheckId.DISPLAY_OVER_OTHER_APPS))

        // Safe Simulation includes both shared and direct-only triggers
        val simTriggers = SafeSimulationPolicy.availableTriggers(isDirectFlavor = capabilities.isDirectFlavor)
        assertTrue(simTriggers.any { it.directOnly })
        assertTrue(simTriggers.any { !it.directOnly })
    }
}
