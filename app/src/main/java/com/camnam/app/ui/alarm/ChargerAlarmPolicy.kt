package com.camnam.app.ui.alarm

import com.camnam.app.coordinator.SafetyState
import com.camnam.app.ui.components.BiometricCapability

enum class ChargerAlarmError {
    NONE,
    INCORRECT_PIN,
    LOCKED_OUT,
    BIOMETRIC_FAILED,
    PIN_NOT_CONFIGURED,
}

data class ChargerAlarmUiState(
    val isAlarmActive: Boolean = true,
    val shouldFinish: Boolean = false,
    val enteredPinLength: Int = 0,
    val showPinPad: Boolean = false,
    val canUseBiometric: Boolean = false,
    val hasVaultPin: Boolean = false,
    val isVerifying: Boolean = false,
    val lockoutRemainingSeconds: Int = 0,
    val error: ChargerAlarmError = ChargerAlarmError.NONE,
    val shakeTrigger: Int = 0,
    val dndOverridden: Boolean = false,
) {
    val isLockedOut: Boolean get() = lockoutRemainingSeconds > 0
}

/**
 * Pure-Kotlin policy for [ChargerAlarmActivity] and [ChargerAlarmViewModel]
 * (zero `android.*` imports).
 */
object ChargerAlarmPolicy {

    const val PIN_LENGTH = 6

    fun isChargerAlarmActive(state: SafetyState): Boolean = state is SafetyState.ChargerAlarm

    fun shouldShowBiometricCta(
        biometricEnabled: Boolean,
        capability: BiometricCapability,
    ): Boolean = biometricEnabled && capability == BiometricCapability.AVAILABLE

    fun canAcceptPinDigit(
        digit: Char,
        enteredLength: Int,
        isVerifying: Boolean,
        lockoutRemainingSeconds: Int,
        hasVaultPin: Boolean,
    ): Boolean =
        digit in '0'..'9' &&
            enteredLength < PIN_LENGTH &&
            !isVerifying &&
            lockoutRemainingSeconds <= 0 &&
            hasVaultPin
}
