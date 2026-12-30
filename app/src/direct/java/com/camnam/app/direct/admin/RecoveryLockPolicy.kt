package com.camnam.app.direct.admin

import com.camnam.app.coordinator.SafetyState

/**
 * Pure-Kotlin security & lifecycle policy for [RecoveryLockActivity] and
 * [AndroidRecoveryLockLauncher] (`src/direct` ONLY, zero `android.*` imports).
 */
object RecoveryLockPolicy {

    private val ALLOWED_PHONE_CHARS = Regex("[^0-9+]")

    /**
     * Sanitizes a recovery contact number for single-contact calling.
     * Strictly rejects USSD / MMI control sequences containing `*` or `#`.
     */
    fun sanitizeRecoveryContact(rawContact: String?): String {
        val trimmed = rawContact?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.contains('*') || trimmed.contains('#')) {
            return ""
        }
        val cleaned = trimmed.replace(ALLOWED_PHONE_CHARS, "")
        val digitsOnly = cleaned.filter { it.isDigit() }
        if (digitsOnly.length < 3) return ""
        return if (cleaned.startsWith("+")) {
            "+$digitsOnly"
        } else {
            digitsOnly
        }
    }

    fun canPlaceRecoveryCall(recoveryContact: String?): Boolean =
        sanitizeRecoveryContact(recoveryContact).isNotEmpty()

    /**
     * Resolves the recovery contact shown on the lock-screen overlay, preferring the active
     * [SafetyState.AntiTheftLockMessage.recoveryContact] when present.
     */
    fun resolveDisplayedContact(
        intentContact: String?,
        state: SafetyState,
    ): String {
        val fromState = (state as? SafetyState.AntiTheftLockMessage)?.recoveryContact?.trim().orEmpty()
        if (fromState.isNotEmpty() && !fromState.contains('*') && !fromState.contains('#')) {
            return fromState
        }
        val fromIntent = intentContact?.trim().orEmpty()
        return if (fromIntent.contains('*') || fromIntent.contains('#')) "" else fromIntent
    }

    /**
     * Auto-dismisses [RecoveryLockActivity] whenever [SafetyCoordinator] leaves
     * [SafetyState.AntiTheftLockMessage] (via `SmsStopAll`, `SmsCallbackCall`, `SmsRemoteWipe`,
     * P2 SOS, or `UiSafeStop`).
     */
    fun shouldDismissForState(state: SafetyState): Boolean =
        state !is SafetyState.AntiTheftLockMessage

    /**
     * Dispatches `SafetyEvent.UiSafeStop` upon `ACTION_USER_PRESENT` ONLY when the coordinator
     * is still in [SafetyState.AntiTheftLockMessage].
     */
    fun shouldDispatchSafeStopOnUnlock(state: SafetyState): Boolean =
        state is SafetyState.AntiTheftLockMessage
}
