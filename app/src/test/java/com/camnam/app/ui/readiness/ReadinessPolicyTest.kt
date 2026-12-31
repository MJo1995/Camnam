package com.camnam.app.ui.readiness

import com.camnam.app.compat.OemCheckId
import com.camnam.app.compat.OemFamily
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.navigation.ReadinessBadgeLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadinessPolicyTest {

    private fun fakeCapabilities(isDirect: Boolean): FlavorCapabilities = object : FlavorCapabilities {
        override val isDirectFlavor = isDirect
        override val supportsSms = isDirect
        override val supportsCall = isDirect
        override val supportsLocation = isDirect
        override val supportsDeviceAdmin = isDirect
        override val supportsSimMonitor = isDirect
        override val supportsTrampoline = isDirect
        override val supportsPowerTrigger = isDirect
        override val supportsBatteryAlerts = isDirect
        override val supportsShizuku = isDirect
        override val runsPersistentWatchdog = isDirect
    }

    private fun allGrantedSnapshot(
        sdkInt: Int = 35,
        oem: OemFamily = OemFamily.GOOGLE_AOSP,
        manufacturer: String = "Google",
    ) = ReadinessEnvironmentSnapshot(
        sdkInt = sdkInt,
        androidVersionRelease = "15",
        manufacturer = manufacturer,
        detectedOemFamily = oem,
        hasCameraPermission = true,
        hasRecordAudioPermission = true,
        hasPostNotificationsPermission = true,
        hasFineLocationPermission = true,
        hasBackgroundLocationPermission = true,
        hasSendSmsPermission = true,
        hasReceiveSmsPermission = true,
        hasCallPhonePermission = true,
        hasReadPhoneStatePermission = true,
        isDeviceSecure = true,
        canScheduleExactAlarms = true,
        hasDndPolicyAccess = true,
        isDeviceAdminActive = true,
        canDrawOverlays = true,
        canUseFullScreenIntent = true,
    )

    private fun allOemConfirmedMask(): Long =
        OemCheckId.entries.fold(0L) { acc, id ->
            ReadinessPolicy.toggleOemCheckConfirmed(acc, id, confirmed = true)
        }

    @Test
    fun `play flavor strictly omits all direct checks, guides, and direct-only OEM steps`() {
        val state = ReadinessPolicy.evaluate(
            snapshot = allGrantedSnapshot(sdkInt = 35, oem = OemFamily.XIAOMI, manufacturer = "Xiaomi"),
            capabilities = fakeCapabilities(isDirect = false),
            config = ConfigPreferences(),
        )

        assertFalse(state.isDirectFlavor)
        assertEquals(
            listOf(ReadinessCheckId.CAMERA, ReadinessCheckId.MICROPHONE, ReadinessCheckId.NOTIFICATIONS),
            state.runtimeChecks.map { it.id },
        )
        assertEquals(
            listOf(
                ReadinessCheckId.SECURE_LOCK_SCREEN,
                ReadinessCheckId.EXACT_ALARMS,
                ReadinessCheckId.DND_OVERRIDE,
            ),
            state.specialAccessChecks.map { it.id },
        )
        assertFalse(state.showRestrictedSettingsGuide)
        assertFalse(state.locksSmsBehindRestrictedSettings)
        assertFalse(state.showPowerConflictGuide)
        assertTrue(state.oemItems.none { it.item.directPowerTriggerOnly || it.item.directOverlayOnly })
        assertEquals(3, state.oemItems.size)
    }

    @Test
    fun `API 29 through 36 filtering toggles Exact Alarms, Notifications runtime, Restricted Settings, SMS lock, and FSI`() {
        val direct = fakeCapabilities(isDirect = true)

        val api29 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 29), direct, ConfigPreferences())
        assertFalse(api29.specialAccessChecks.any { it.id == ReadinessCheckId.EXACT_ALARMS })
        assertFalse(api29.specialAccessChecks.any { it.id == ReadinessCheckId.FULL_SCREEN_INTENT })
        assertFalse(api29.requiresPostNotificationsRuntimePermission)
        assertFalse(api29.showRestrictedSettingsGuide)
        assertFalse(api29.locksSmsBehindRestrictedSettings)

        val api30 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 30), direct, ConfigPreferences())
        assertFalse(api30.specialAccessChecks.any { it.id == ReadinessCheckId.EXACT_ALARMS })

        val api31 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 31), direct, ConfigPreferences())
        assertTrue(api31.specialAccessChecks.any { it.id == ReadinessCheckId.EXACT_ALARMS })
        assertFalse(api31.requiresPostNotificationsRuntimePermission)
        assertFalse(api31.showRestrictedSettingsGuide)

        val api33 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 33), direct, ConfigPreferences())
        assertTrue(api33.requiresPostNotificationsRuntimePermission)
        assertTrue(api33.showRestrictedSettingsGuide)
        assertFalse(api33.locksSmsBehindRestrictedSettings)
        assertFalse(api33.specialAccessChecks.any { it.id == ReadinessCheckId.FULL_SCREEN_INTENT })

        val api34 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 34), direct, ConfigPreferences())
        assertTrue(api34.specialAccessChecks.any { it.id == ReadinessCheckId.FULL_SCREEN_INTENT })
        assertTrue(api34.showRestrictedSettingsGuide)
        assertFalse(api34.locksSmsBehindRestrictedSettings)

        val api35 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 35), direct, ConfigPreferences())
        assertTrue(api35.locksSmsBehindRestrictedSettings)

        val api36 = ReadinessPolicy.evaluate(allGrantedSnapshot(sdkInt = 36), direct, ConfigPreferences())
        assertTrue(api36.locksSmsBehindRestrictedSettings)
        assertTrue(api36.specialAccessChecks.any { it.id == ReadinessCheckId.FULL_SCREEN_INTENT })
    }

    @Test
    fun `two-step location progresses from NEEDS_FOREGROUND blocker to NEEDS_BACKGROUND warning to GRANTED ready`() {
        val direct = fakeCapabilities(isDirect = true)
        val cfg = ConfigPreferences(
            powerConflictGuideConfirmed = true,
            oemStepsConfirmedMask = allOemConfirmedMask(),
        )

        val noLocation = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasFineLocationPermission = false, hasBackgroundLocationPermission = false),
            direct,
            cfg,
        )
        val locRow1 = noLocation.runtimeChecks.first { it.id == ReadinessCheckId.LOCATION }
        assertEquals(LocationPermissionStep.NEEDS_FOREGROUND, locRow1.locationStep)
        assertEquals(ReadinessCheckStatus.BLOCKER, locRow1.status)
        assertEquals(ReadinessBadgeLevel.ERROR, noLocation.badgeLevel)

        val fineOnly = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasFineLocationPermission = true, hasBackgroundLocationPermission = false),
            direct,
            cfg,
        )
        val locRow2 = fineOnly.runtimeChecks.first { it.id == ReadinessCheckId.LOCATION }
        assertEquals(LocationPermissionStep.NEEDS_BACKGROUND, locRow2.locationStep)
        assertEquals(ReadinessCheckStatus.WARNING, locRow2.status)
        assertEquals(ReadinessBadgeLevel.WARNING, fineOnly.badgeLevel)

        val bothGranted = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasFineLocationPermission = true, hasBackgroundLocationPermission = true),
            direct,
            cfg,
        )
        val locRow3 = bothGranted.runtimeChecks.first { it.id == ReadinessCheckId.LOCATION }
        assertEquals(LocationPermissionStep.GRANTED, locRow3.locationStep)
        assertEquals(ReadinessCheckStatus.READY, locRow3.status)
        assertEquals(ReadinessBadgeLevel.READY, bothGranted.badgeLevel)
    }

    @Test
    fun `microphone missing is BLOCKER when recAudioEnabled is true and WARNING when false`() {
        val play = fakeCapabilities(isDirect = false)
        val baseSnap = allGrantedSnapshot().copy(hasRecordAudioPermission = false)
        val mask = allOemConfirmedMask()

        val audioOn = ReadinessPolicy.evaluate(
            baseSnap,
            play,
            ConfigPreferences(recAudioEnabled = true, oemStepsConfirmedMask = mask),
        )
        assertEquals(
            ReadinessCheckStatus.BLOCKER,
            audioOn.runtimeChecks.first { it.id == ReadinessCheckId.MICROPHONE }.status,
        )
        assertEquals(ReadinessBadgeLevel.ERROR, audioOn.badgeLevel)

        val audioOff = ReadinessPolicy.evaluate(
            baseSnap,
            play,
            ConfigPreferences(recAudioEnabled = false, oemStepsConfirmedMask = mask),
        )
        assertEquals(
            ReadinessCheckStatus.WARNING,
            audioOff.runtimeChecks.first { it.id == ReadinessCheckId.MICROPHONE }.status,
        )
        assertEquals(ReadinessBadgeLevel.WARNING, audioOff.badgeLevel)
    }

    @Test
    fun `power conflict confirmation transitions direct readiness from WARNING to READY`() {
        val direct = fakeCapabilities(isDirect = true)
        val mask = allOemConfirmedMask()

        val unconfirmed = ReadinessPolicy.evaluate(
            allGrantedSnapshot(),
            direct,
            ConfigPreferences(powerConflictGuideConfirmed = false, oemStepsConfirmedMask = mask),
        )
        assertEquals(ReadinessBadgeLevel.WARNING, unconfirmed.badgeLevel)
        assertEquals(1, unconfirmed.warningCount)
        assertEquals(unconfirmed.totalCount - 1, unconfirmed.readyCount)

        val confirmed = ReadinessPolicy.evaluate(
            allGrantedSnapshot(),
            direct,
            ConfigPreferences(powerConflictGuideConfirmed = true, oemStepsConfirmedMask = mask),
        )
        assertEquals(ReadinessBadgeLevel.READY, confirmed.badgeLevel)
        assertEquals(0, confirmed.warningCount)
        assertEquals(0, confirmed.blockerCount)
        assertEquals(confirmed.totalCount, confirmed.readyCount)
        assertEquals(1f, confirmed.progressFraction, 0.0001f)
    }

    @Test
    fun `all 25 OemCheckId entries map to unique deterministic bit indices 0 through 24`() {
        assertEquals(25, OemCheckId.entries.size)
        val indices = OemCheckId.entries.map { ReadinessPolicy.oemCheckBitIndex(it) }
        assertEquals((0..24).toSet(), indices.toSet())

        // Toggling each bit on/off never clobbers neighbors.
        var mask = 0L
        for (id in OemCheckId.entries) {
            assertFalse(ReadinessPolicy.isOemCheckConfirmed(mask, id))
            mask = ReadinessPolicy.toggleOemCheckConfirmed(mask, id, confirmed = true)
            assertTrue(ReadinessPolicy.isOemCheckConfirmed(mask, id))
        }
        val clearedOne = ReadinessPolicy.toggleOemCheckConfirmed(
            mask,
            OemCheckId.XIAOMI_AUTOSTART,
            confirmed = false,
        )
        assertFalse(ReadinessPolicy.isOemCheckConfirmed(clearedOne, OemCheckId.XIAOMI_AUTOSTART))
        assertTrue(ReadinessPolicy.isOemCheckConfirmed(clearedOne, OemCheckId.SAMSUNG_LOCK_IN_RECENTS))
        assertTrue(ReadinessPolicy.isOemCheckConfirmed(clearedOne, OemCheckId.GOOGLE_EMERGENCY_SOS_TIMING_NOTE))
    }

    @Test
    fun `all 6 OEM families evaluate cleanly in both direct and play`() {
        for (family in OemFamily.entries) {
            val directState = ReadinessPolicy.evaluate(
                snapshot = allGrantedSnapshot(oem = family),
                capabilities = fakeCapabilities(isDirect = true),
                config = ConfigPreferences(),
                selectedOemFamily = family,
            )
            val playState = ReadinessPolicy.evaluate(
                snapshot = allGrantedSnapshot(oem = family),
                capabilities = fakeCapabilities(isDirect = false),
                config = ConfigPreferences(),
                selectedOemFamily = family,
            )
            assertTrue(directState.oemItems.isNotEmpty())
            assertTrue(playState.oemItems.isNotEmpty())
            assertTrue(playState.oemItems.size <= directState.oemItems.size)
        }
    }

    @Test
    fun `formatDeviceSummary handles manufacturer and release strings cleanly`() {
        assertEquals(
            "Samsung • Android 15 (API 35)",
            ReadinessPolicy.formatDeviceSummary("samsung", "15", 35),
        )
        assertEquals(
            "Android 10 (API 29)",
            ReadinessPolicy.formatDeviceSummary("", "10", 29),
        )
        assertEquals(
            "OnePlus • API 36",
            ReadinessPolicy.formatDeviceSummary("OnePlus", "", 36),
        )
    }

    @Test
    fun `partial SMS and Phone permission grants remain BLOCKER and WARNING respectively`() {
        val direct = fakeCapabilities(isDirect = true)
        val cfg = ConfigPreferences(
            powerConflictGuideConfirmed = true,
            oemStepsConfirmedMask = allOemConfirmedMask(),
        )

        val sendOnly = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasSendSmsPermission = true, hasReceiveSmsPermission = false),
            direct,
            cfg,
        )
        assertEquals(
            ReadinessCheckStatus.BLOCKER,
            sendOnly.runtimeChecks.first { it.id == ReadinessCheckId.SMS }.status,
        )
        assertEquals(ReadinessBadgeLevel.ERROR, sendOnly.badgeLevel)

        val receiveOnly = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasSendSmsPermission = false, hasReceiveSmsPermission = true),
            direct,
            cfg,
        )
        assertEquals(
            ReadinessCheckStatus.BLOCKER,
            receiveOnly.runtimeChecks.first { it.id == ReadinessCheckId.SMS }.status,
        )

        val callOnly = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasCallPhonePermission = true, hasReadPhoneStatePermission = false),
            direct,
            cfg,
        )
        assertEquals(
            ReadinessCheckStatus.WARNING,
            callOnly.runtimeChecks.first { it.id == ReadinessCheckId.PHONE_CALL }.status,
        )
        assertEquals(ReadinessBadgeLevel.WARNING, callOnly.badgeLevel)

        val phoneStateOnly = ReadinessPolicy.evaluate(
            allGrantedSnapshot().copy(hasCallPhonePermission = false, hasReadPhoneStatePermission = true),
            direct,
            cfg,
        )
        assertEquals(
            ReadinessCheckStatus.WARNING,
            phoneStateOnly.runtimeChecks.first { it.id == ReadinessCheckId.PHONE_CALL }.status,
        )
    }

    @Test
    fun `isOemCheckAllowed blocks direct-only OEM checks in play and permits shared checks`() {
        val play = fakeCapabilities(isDirect = false)
        val direct = fakeCapabilities(isDirect = true)

        assertFalse(ReadinessPolicy.isOemCheckAllowed(OemCheckId.XIAOMI_BACKGROUND_POPUPS, play))
        assertFalse(ReadinessPolicy.isOemCheckAllowed(OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS, play))
        assertTrue(ReadinessPolicy.isOemCheckAllowed(OemCheckId.SAMSUNG_BATTERY_UNRESTRICTED, play))
        assertTrue(ReadinessPolicy.isOemCheckAllowed(OemCheckId.XIAOMI_BACKGROUND_POPUPS, direct))
        assertTrue(ReadinessPolicy.isOemCheckAllowed(OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS, direct))
    }

    @Test
    fun `resolveEffectiveOemFamily applies valid override and falls back safely`() {
        assertEquals(
            OemFamily.GOOGLE_AOSP,
            ReadinessPolicy.resolveEffectiveOemFamily(OemFamily.GOOGLE_AOSP, null),
        )
        assertEquals(
            OemFamily.GOOGLE_AOSP,
            ReadinessPolicy.resolveEffectiveOemFamily(OemFamily.GOOGLE_AOSP, "   "),
        )
        assertEquals(
            OemFamily.GOOGLE_AOSP,
            ReadinessPolicy.resolveEffectiveOemFamily(OemFamily.GOOGLE_AOSP, "UNKNOWN_SKIN"),
        )
        assertEquals(
            OemFamily.XIAOMI,
            ReadinessPolicy.resolveEffectiveOemFamily(OemFamily.GOOGLE_AOSP, "XIAOMI"),
        )

        val evaluated = ReadinessPolicy.evaluate(
            snapshot = allGrantedSnapshot().copy(detectedOemFamily = OemFamily.GOOGLE_AOSP),
            capabilities = fakeCapabilities(isDirect = true),
            config = ConfigPreferences(selectedOemFamilyOverride = "REALME"),
        )
        assertEquals(OemFamily.REALME, evaluated.selectedOemFamily)
    }

    @Test
    fun `evaluatePermissionCallback handles empty results, Back dismissal, permanent deny, and instant OS block`() {
        // Interrupted dialog -> empty map -> NONE
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.NONE,
            ReadinessPolicy.evaluatePermissionCallback(
                results = emptyMap(),
                checkId = ReadinessCheckId.CAMERA,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = emptyMap(),
                rationaleAfterRequest = emptyMap(),
                elapsedSinceLaunchMs = 50L,
            ),
        )
        // All granted -> NONE
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.NONE,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf("android.permission.CAMERA" to true),
                checkId = ReadinessCheckId.CAMERA,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = mapOf("android.permission.CAMERA" to false),
                rationaleAfterRequest = emptyMap(),
                elapsedSinceLaunchMs = 800L,
            ),
        )
        // Approximate-only Location -> LOCATION_PRECISE
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.LOCATION_PRECISE,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf(
                    "android.permission.ACCESS_COARSE_LOCATION" to true,
                    "android.permission.ACCESS_FINE_LOCATION" to false,
                ),
                checkId = ReadinessCheckId.LOCATION,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = emptyMap(),
                rationaleAfterRequest = emptyMap(),
                elapsedSinceLaunchMs = 1_200L,
            ),
        )
        // First-time Back / tap-outside dismissal on API 30-36 -> NONE
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.NONE,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf("android.permission.CAMERA" to false),
                checkId = ReadinessCheckId.CAMERA,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = mapOf("android.permission.CAMERA" to false),
                rationaleAfterRequest = mapOf("android.permission.CAMERA" to false),
                elapsedSinceLaunchMs = 1_500L,
            ),
        )
        // Second-time permanent deny -> GENERIC
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.GENERIC,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf("android.permission.CAMERA" to false),
                checkId = ReadinessCheckId.CAMERA,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = mapOf("android.permission.CAMERA" to true),
                rationaleAfterRequest = mapOf("android.permission.CAMERA" to false),
                elapsedSinceLaunchMs = 1_500L,
            ),
        )
        // Instant OS auto-denial on SMS (API 35-36 Restricted Settings) -> SMS_RESTRICTED
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.SMS_RESTRICTED,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf("android.permission.SEND_SMS" to false),
                checkId = ReadinessCheckId.SMS,
                locksSmsBehindRestrictedSettings = true,
                rationaleBeforeRequest = mapOf("android.permission.SEND_SMS" to false),
                rationaleAfterRequest = mapOf("android.permission.SEND_SMS" to false),
                elapsedSinceLaunchMs = 120L,
            ),
        )
        // Instant OS auto-denial on Camera -> GENERIC
        assertEquals(
            ReadinessPolicy.PermissionBlockedDialog.GENERIC,
            ReadinessPolicy.evaluatePermissionCallback(
                results = mapOf("android.permission.CAMERA" to false),
                checkId = ReadinessCheckId.CAMERA,
                locksSmsBehindRestrictedSettings = false,
                rationaleBeforeRequest = mapOf("android.permission.CAMERA" to false),
                rationaleAfterRequest = mapOf("android.permission.CAMERA" to false),
                elapsedSinceLaunchMs = 120L,
            ),
        )
    }
}
