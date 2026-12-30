package com.camnam.app.ui.settings

import com.camnam.app.crypto.LicenseStatus
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.settings.SettingsPolicy.BiometricToggleAction
import com.camnam.app.ui.settings.SettingsPolicy.LicenseBadgeState
import com.camnam.app.ui.settings.SettingsPolicy.NeutralTitlePreset
import com.camnam.app.ui.settings.SettingsPolicy.Power4xActionOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPolicyTest {

    @Test
    fun resolvePreset_mapsBlankAndPresetsCorrectly() {
        assertEquals(NeutralTitlePreset.SYSTEM_SYNC, SettingsPolicy.resolvePreset(""))
        assertEquals(NeutralTitlePreset.SYSTEM_SYNC, SettingsPolicy.resolvePreset("   "))
        assertEquals(NeutralTitlePreset.SYSTEM_SYNC, SettingsPolicy.resolvePreset("System Sync"))
        assertEquals(NeutralTitlePreset.DEVICE_CARE, SettingsPolicy.resolvePreset("Device Care"))
        assertEquals(NeutralTitlePreset.AUDIO_SERVICE, SettingsPolicy.resolvePreset("Audio Service"))
        assertEquals(NeutralTitlePreset.CUSTOM, SettingsPolicy.resolvePreset("Calendar Sync"))
        assertEquals(NeutralTitlePreset.CUSTOM, SettingsPolicy.resolvePreset("system sync"))
    }

    @Test
    fun sanitizeCustomTitleInput_clampsTo32CodePointsWithoutSplittingSurrogatePairs() {
        val raw = "Alpha\nBeta\r\tGamma123456789012345678901234567890"
        val sanitized = SettingsPolicy.sanitizeCustomTitleInput(raw)
        assertEquals(SettingsPolicy.MAX_NEUTRAL_TITLE_LENGTH, SettingsPolicy.codePointLength(sanitized))
        assertFalse(sanitized.contains('\n'))
        assertFalse(sanitized.contains('\r'))
        assertFalse(sanitized.contains('\t'))

        // 31 ASCII chars + 2-char UTF-16 emoji = 32 code points (33 UTF-16 chars) without dangling surrogate
        val emojiBoundary = "A".repeat(31) + "\uD83D\uDD12" + "Z"
        val clampedEmoji = SettingsPolicy.sanitizeCustomTitleInput(emojiBoundary)
        assertEquals(32, SettingsPolicy.codePointLength(clampedEmoji))
        assertTrue(clampedEmoji.endsWith("\uD83D\uDD12"))
        assertFalse(Character.isHighSurrogate(clampedEmoji.last()))
    }

    @Test
    fun resolveEffectiveTitle_fallsBackToSystemSyncWhenBlank() {
        assertEquals(SettingsPolicy.DEFAULT_NEUTRAL_TITLE, SettingsPolicy.resolveEffectiveTitle(""))
        assertEquals(SettingsPolicy.DEFAULT_NEUTRAL_TITLE, SettingsPolicy.resolveEffectiveTitle("   \n\t "))
        assertEquals("Clock Service", SettingsPolicy.resolveEffectiveTitle("  Clock Service  "))
    }

    @Test
    fun shouldShowEmptyCustomFallbackNote_onlyTrueWhenCustomAndBlank() {
        assertTrue(SettingsPolicy.shouldShowEmptyCustomFallbackNote(NeutralTitlePreset.CUSTOM, ""))
        assertTrue(SettingsPolicy.shouldShowEmptyCustomFallbackNote(NeutralTitlePreset.CUSTOM, "   "))
        assertFalse(SettingsPolicy.shouldShowEmptyCustomFallbackNote(NeutralTitlePreset.CUSTOM, "Notes"))
        assertFalse(SettingsPolicy.shouldShowEmptyCustomFallbackNote(NeutralTitlePreset.SYSTEM_SYNC, ""))
    }

    @Test
    fun containsObviousKeyword_detectsEnglishAndArabicVariants() {
        assertTrue(SettingsPolicy.containsObviousKeyword("Spy Service"))
        assertTrue(SettingsPolicy.containsObviousKeyword("CamNam Active"))
        assertTrue(SettingsPolicy.containsObviousKeyword("STEALTH mode"))
        assertTrue(SettingsPolicy.containsObviousKeyword("Hidden Recorder"))
        assertTrue(SettingsPolicy.containsObviousKeyword("خدمة تجسس"))
        assertTrue(SettingsPolicy.containsObviousKeyword("تطبيق مخفي"))
        assertTrue(SettingsPolicy.containsObviousKeyword("تَجَسُّس"))
        assertTrue(SettingsPolicy.containsObviousKeyword("مـخـفـي"))
        assertTrue(SettingsPolicy.containsObviousKeyword("مراقبه"))
        assertTrue(SettingsPolicy.containsObviousKeyword("إخفاء التطبيق"))

        assertFalse(SettingsPolicy.containsObviousKeyword("System Sync"))
        assertFalse(SettingsPolicy.containsObviousKeyword("Device Care"))
        assertFalse(SettingsPolicy.containsObviousKeyword("Audio Service"))
        assertFalse(SettingsPolicy.containsObviousKeyword("مزامنة النظام"))
        assertFalse(SettingsPolicy.containsObviousKeyword(""))
    }

    @Test
    fun normalizeIconId_clampsOutOfRangeToZero() {
        assertEquals(0, SettingsPolicy.normalizeIconId(0))
        assertEquals(1, SettingsPolicy.normalizeIconId(1))
        assertEquals(2, SettingsPolicy.normalizeIconId(2))
        assertEquals(3, SettingsPolicy.normalizeIconId(3))
        assertEquals(0, SettingsPolicy.normalizeIconId(-1))
        assertEquals(0, SettingsPolicy.normalizeIconId(4))
        assertEquals(0, SettingsPolicy.normalizeIconId(99))
    }

    @Test
    fun normalizePower4xAction_mapsExactCoordinatorTokens() {
        assertEquals(Power4xActionOption.STEALTH_RECORD, SettingsPolicy.normalizePower4xAction("STEALTH_RECORD"))
        assertEquals(Power4xActionOption.SOS, SettingsPolicy.normalizePower4xAction("sos"))
        assertEquals(Power4xActionOption.OFF, SettingsPolicy.normalizePower4xAction(" OFF "))
        assertEquals(Power4xActionOption.STEALTH_RECORD, SettingsPolicy.normalizePower4xAction("UNKNOWN"))
        assertEquals(Power4xActionOption.STEALTH_RECORD, SettingsPolicy.normalizePower4xAction(""))
    }

    @Test
    fun isPower4xCardVisible_matchesSupportsPowerTrigger() {
        assertTrue(SettingsPolicy.isPower4xCardVisible(supportsPowerTrigger = true))
        assertFalse(SettingsPolicy.isPower4xCardVisible(supportsPowerTrigger = false))
    }

    @Test
    fun resolveLicenseBadgeState_mapsCryptographicLicenseStatus() {
        assertEquals(
            LicenseBadgeState.VERIFIED,
            SettingsPolicy.resolveLicenseBadgeState(
                LicenseStatus.Licensed(deviceCode = "ABCD-EFGH-JKLM-NPQR", tierCode = "PRO"),
            ),
        )
        assertEquals(
            LicenseBadgeState.BASIC_MODE,
            SettingsPolicy.resolveLicenseBadgeState(
                LicenseStatus.Unlicensed(deviceCode = "ABCD-EFGH-JKLM-NPQR"),
            ),
        )
    }

    @Test
    fun evaluateBiometricToggle_gatesEnableByCapabilityAndAllowsImmediateDisable() {
        assertEquals(
            BiometricToggleAction.DISABLE_IMMEDIATELY,
            SettingsPolicy.evaluateBiometricToggle(false, BiometricCapability.AVAILABLE),
        )
        assertEquals(
            BiometricToggleAction.DISABLE_IMMEDIATELY,
            SettingsPolicy.evaluateBiometricToggle(false, BiometricCapability.UNAVAILABLE),
        )
        assertEquals(
            BiometricToggleAction.REQUIRE_BIOMETRIC_VERIFICATION,
            SettingsPolicy.evaluateBiometricToggle(true, BiometricCapability.AVAILABLE),
        )
        assertEquals(
            BiometricToggleAction.BLOCK_NONE_ENROLLED,
            SettingsPolicy.evaluateBiometricToggle(true, BiometricCapability.NONE_ENROLLED),
        )
        assertEquals(
            BiometricToggleAction.BLOCK_UNAVAILABLE,
            SettingsPolicy.evaluateBiometricToggle(true, BiometricCapability.UNAVAILABLE),
        )
    }

    @Test
    fun strippedInternetPermissionsAndFlavorLabel_matchSpec() {
        assertEquals(
            listOf("INTERNET", "ACCESS_NETWORK_STATE", "ACCESS_WIFI_STATE"),
            SettingsPolicy.STRIPPED_INTERNET_PERMISSIONS,
        )
        assertEquals("direct", SettingsPolicy.resolveFlavorLabel(true))
        assertEquals("play", SettingsPolicy.resolveFlavorLabel(false))
    }
}
