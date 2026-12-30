package com.camnam.app.ui.settings

import com.camnam.app.crypto.LicenseStatus
import com.camnam.app.ui.components.BiometricCapability
import java.util.Locale

/**
 * Pure Kotlin domain policy for `S12` Settings & Neutral Presence.
 *
 * Intentionally holds zero `android.*` imports so every rule (neutral title fallback,
 * 32-code-point clamp, obvious-keyword warning, icon normalization, 4x Power gating,
 * biometric toggle gating, and cryptographic license status mapping) is deterministically
 * unit-testable under pure JUnit4.
 */
object SettingsPolicy {

    const val DEFAULT_NEUTRAL_TITLE = "System Sync"
    const val PRESET_DEVICE_CARE = "Device Care"
    const val PRESET_AUDIO_SERVICE = "Audio Service"
    const val MAX_NEUTRAL_TITLE_LENGTH = 32

    const val ICON_MIN_ID = 0
    const val ICON_MAX_ID = 3

    const val POWER_4X_STEALTH_RECORD = "STEALTH_RECORD"
    const val POWER_4X_SOS = "SOS"
    const val POWER_4X_OFF = "OFF"

    val STRIPPED_INTERNET_PERMISSIONS: List<String> = listOf(
        "INTERNET",
        "ACCESS_NETWORK_STATE",
        "ACCESS_WIFI_STATE",
    )

    private val ARABIC_DIACRITICS_AND_TATWEEL = Regex("[\u0640\u064B-\u065F\u0670]")

    private val OBVIOUS_ENGLISH_KEYWORDS: List<String> = listOf(
        "spy",
        "camnam",
        "stealth",
        "hidden",
        "secret",
        "covert",
        "surveillance",
        "tracker",
        "antitheft",
        "anti-theft",
    )

    // Stored in normalized Arabic form (ة->ه, أ/إ/آ->ا, ى->ي, no diacritics/tatweel)
    private val OBVIOUS_ARABIC_KEYWORDS: List<String> = listOf(
        "تجسس",
        "مخفي",
        "سري",
        "كامنام",
        "مراقبه",
        "تتبع",
        "اخفاء",
    )

    enum class NeutralTitlePreset(val persistedValue: String?) {
        SYSTEM_SYNC(DEFAULT_NEUTRAL_TITLE),
        DEVICE_CARE(PRESET_DEVICE_CARE),
        AUDIO_SERVICE(PRESET_AUDIO_SERVICE),
        CUSTOM(null),
    }

    enum class Power4xActionOption(val persistedToken: String) {
        STEALTH_RECORD(POWER_4X_STEALTH_RECORD),
        SOS(POWER_4X_SOS),
        OFF(POWER_4X_OFF),
    }

    enum class LicenseBadgeState {
        VERIFIED,
        BASIC_MODE,
    }

    enum class BiometricToggleAction {
        DISABLE_IMMEDIATELY,
        REQUIRE_BIOMETRIC_VERIFICATION,
        BLOCK_NONE_ENROLLED,
        BLOCK_UNAVAILABLE,
    }

    /**
     * Resolves a persisted `neutralNotificationTitle` into its corresponding preset chip.
     * Blank strings map to [NeutralTitlePreset.SYSTEM_SYNC] because empty falls back to
     * `"System Sync"`.
     */
    fun resolvePreset(storedTitle: String): NeutralTitlePreset {
        val trimmed = storedTitle.trim()
        return when {
            trimmed.isEmpty() || trimmed == DEFAULT_NEUTRAL_TITLE -> NeutralTitlePreset.SYSTEM_SYNC
            trimmed == PRESET_DEVICE_CARE -> NeutralTitlePreset.DEVICE_CARE
            trimmed == PRESET_AUDIO_SERVICE -> NeutralTitlePreset.AUDIO_SERVICE
            else -> NeutralTitlePreset.CUSTOM
        }
    }

    /**
     * Counts Unicode code points (preventing UTF-16 surrogate-pair double counting for emoji).
     */
    fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

    /**
     * Sanitizes live custom title input by stripping line breaks/control characters and
     * enforcing the `32`-code-point maximum length without splitting UTF-16 surrogate pairs.
     */
    fun sanitizeCustomTitleInput(raw: String): String {
        val result = StringBuilder(minOf(raw.length, MAX_NEUTRAL_TITLE_LENGTH * 2))
        var codePoints = 0
        var i = 0
        while (i < raw.length && codePoints < MAX_NEUTRAL_TITLE_LENGTH) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == '\r'.code || cp == '\n'.code || cp == '\t'.code -> {
                    result.append(' ')
                    codePoints++
                }
                Character.isISOControl(cp) -> Unit
                else -> {
                    result.appendCodePoint(cp)
                    codePoints++
                }
            }
            i += charCount
        }
        return result.toString()
    }

    /**
     * Computes the effective notification title displayed in the live preview and persisted
     * to `ConfigPreferences`. Blank input falls back to `"System Sync"`.
     */
    fun resolveEffectiveTitle(rawTitle: String): String {
        val cleaned = sanitizeCustomTitleInput(rawTitle).trim()
        return cleaned.ifEmpty { DEFAULT_NEUTRAL_TITLE }
    }

    /**
     * Returns `true` when the user has selected the Custom preset with an empty/blank input
     * so `S12` renders the inline `"Empty custom title falls back to System Sync"` helper note.
     */
    fun shouldShowEmptyCustomFallbackNote(
        selectedPreset: NeutralTitlePreset,
        customInput: String,
    ): Boolean = selectedPreset == NeutralTitlePreset.CUSTOM && customInput.trim().isEmpty()

    /**
     * Returns `true` when [title] contains obvious surveillance/app terms in English or Arabic
     * (e.g., `spy`, `camnam`, `stealth`, `hidden`, `تجسس`, `مخفي`) that would defeat Neutral
     * Presence in the notification shade.
     */
    fun containsObviousKeyword(title: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return false
        val normalizedEn = trimmed.lowercase(Locale.ROOT)
        if (OBVIOUS_ENGLISH_KEYWORDS.any { keyword -> normalizedEn.contains(keyword) }) {
            return true
        }
        val normalizedAr = normalizeArabicForMatching(trimmed)
        return OBVIOUS_ARABIC_KEYWORDS.any { keyword -> normalizedAr.contains(keyword) }
    }

    private fun normalizeArabicForMatching(input: String): String {
        val stripped = ARABIC_DIACRITICS_AND_TATWEEL.replace(input, "")
        return buildString(stripped.length) {
            for (ch in stripped) {
                append(
                    when (ch) {
                        'أ', 'إ', 'آ' -> 'ا'
                        'ة' -> 'ه'
                        'ى' -> 'ي'
                        else -> ch
                    },
                )
            }
        }
    }

    /**
     * Clamps persisted icon IDs to the valid `0..3` monochrome icon range (`NeutralPresenceIcons`).
     */
    fun normalizeIconId(iconId: Int): Int =
        if (iconId in ICON_MIN_ID..ICON_MAX_ID) iconId else ICON_MIN_ID

    /**
     * Normalizes persisted `ConfigPreferences.power4xAction` to the exact `CoordinatorModule`
     * tokens (`"STEALTH_RECORD"`, `"SOS"`, `"OFF"`).
     */
    fun normalizePower4xAction(raw: String): Power4xActionOption {
        return when (raw.trim().uppercase(Locale.ROOT)) {
            POWER_4X_SOS -> Power4xActionOption.SOS
            POWER_4X_OFF -> Power4xActionOption.OFF
            else -> Power4xActionOption.STEALTH_RECORD
        }
    }

    /**
     * 4x Power Button Action Card is rendered strictly on flavors supporting hardware power
     * triggers (`direct` only; omitted completely in `play`).
     */
    fun isPower4xCardVisible(supportsPowerTrigger: Boolean): Boolean = supportsPowerTrigger

    /**
     * Maps cryptographically verified [LicenseStatus] from `LicenseEngine.verifyPersistedLicense()`
     * to the `S12` status badge (`Verified` vs `Basic Mode`).
     */
    fun resolveLicenseBadgeState(status: LicenseStatus): LicenseBadgeState {
        return when (status) {
            is LicenseStatus.Licensed -> LicenseBadgeState.VERIFIED
            is LicenseStatus.Unlicensed -> LicenseBadgeState.BASIC_MODE
        }
    }

    /**
     * Evaluates a user toggle of the Biometric Vault Unlock switch. Enabling ALWAYS requires
     * live biometric verification first when biometrics are available.
     */
    fun evaluateBiometricToggle(
        requestedEnabled: Boolean,
        capability: BiometricCapability,
    ): BiometricToggleAction {
        if (!requestedEnabled) {
            return BiometricToggleAction.DISABLE_IMMEDIATELY
        }
        return when (capability) {
            BiometricCapability.AVAILABLE -> BiometricToggleAction.REQUIRE_BIOMETRIC_VERIFICATION
            BiometricCapability.NONE_ENROLLED -> BiometricToggleAction.BLOCK_NONE_ENROLLED
            BiometricCapability.UNAVAILABLE -> BiometricToggleAction.BLOCK_UNAVAILABLE
        }
    }

    fun resolveFlavorLabel(isDirectFlavor: Boolean): String =
        if (isDirectFlavor) "direct" else "play"
}
