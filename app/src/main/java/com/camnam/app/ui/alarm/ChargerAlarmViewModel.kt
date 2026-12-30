package com.camnam.app.ui.alarm

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.PinHasher
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.di.DefaultDispatcher
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.vault.VaultPinLockoutTracker
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Arrays
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel for [ChargerAlarmActivity] (`UI_UX_SPEC.md §4.2`).
 *
 * - Never stores raw PIN digits in [uiState]; keeps digits in an internal `CharArray` zeroed
 *   immediately on verification, clear, and `onCleared()`.
 * - Verifies 6-digit Vault PIN using constant-time [PinHasher] and enforces the shared 5-attempt
 *   30-second lockout via [VaultPinLockoutTracker].
 * - Silences the alarm ONLY upon authenticated Biometric or Vault PIN verification by dispatching
 *   [SafetyEvent.UiDismissChargerAlarmAuthenticated].
 * - Observes [SafetyCoordinator.snapshot] so leaving [SafetyState.ChargerAlarm] (due to
 *   authenticated dismissal OR P1–P4 preemption) immediately sets `shouldFinish = true`.
 */
@HiltViewModel
class ChargerAlarmViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val pinHasher: PinHasher,
    private val lockoutTracker: VaultPinLockoutTracker,
    private val biometricCapabilityProvider: BiometricCapabilityProvider,
    private val defaultDispatcher: CoroutineDispatcher,
    private val elapsedClockMs: () -> Long,
    private val delayMs: suspend (Long) -> Unit,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        securityPreferencesRepo: SecurityPreferencesRepo,
        pinHasher: PinHasher,
        lockoutTracker: VaultPinLockoutTracker,
        biometricCapabilityProvider: BiometricCapabilityProvider,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        securityPreferencesRepo = securityPreferencesRepo,
        pinHasher = pinHasher,
        lockoutTracker = lockoutTracker,
        biometricCapabilityProvider = biometricCapabilityProvider,
        defaultDispatcher = defaultDispatcher,
        elapsedClockMs = SystemClock::elapsedRealtime,
        delayMs = { delay(it) },
    )

    private val enteredPinChars = CharArray(ChargerAlarmPolicy.PIN_LENGTH)
    private var enteredPinCount = 0
    private var lockoutTickerJob: Job? = null

    private val _uiState = MutableStateFlow(
        initialStateFor(safetyCoordinator.snapshot.value.state),
    )
    val uiState: StateFlow<ChargerAlarmUiState> = _uiState.asStateFlow()

    init {
        observeCoordinator()
        loadAuthCapabilitiesAndLockout()
    }

    private fun initialStateFor(state: SafetyState): ChargerAlarmUiState {
        val active = state as? SafetyState.ChargerAlarm
        return ChargerAlarmUiState(
            isAlarmActive = active != null,
            shouldFinish = active == null,
            dndOverridden = active?.dndOverridden == true,
        )
    }

    private fun observeCoordinator() {
        viewModelScope.launch {
            safetyCoordinator.snapshot.collect { snapshot ->
                val active = snapshot.state as? SafetyState.ChargerAlarm
                if (active == null) {
                    clearPinBufferLocked()
                    lockoutTickerJob?.cancel()
                    _uiState.update {
                        it.copy(
                            isAlarmActive = false,
                            shouldFinish = true,
                            enteredPinLength = 0,
                            isVerifying = false,
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isAlarmActive = true,
                            shouldFinish = false,
                            dndOverridden = active.dndOverridden,
                        )
                    }
                }
            }
        }
    }

    private fun loadAuthCapabilitiesAndLockout() {
        viewModelScope.launch {
            val prefs = runCatching { securityPreferencesRepo.current() }.getOrNull()
            val capability = runCatching { biometricCapabilityProvider.checkCapability() }
                .getOrDefault(com.camnam.app.ui.components.BiometricCapability.UNAVAILABLE)
            val lockout = lockoutTracker.currentState()
            val canUseBio = ChargerAlarmPolicy.shouldShowBiometricCta(
                biometricEnabled = prefs?.biometricEnabled == true,
                capability = capability,
            )
            val hasPin = prefs?.hasVaultPin == true

            _uiState.update { current ->
                current.copy(
                    canUseBiometric = canUseBio,
                    hasVaultPin = hasPin,
                    showPinPad = current.showPinPad || !canUseBio,
                    lockoutRemainingSeconds = lockout.remainingSeconds,
                    error = when {
                        lockout.isLockedOut -> ChargerAlarmError.LOCKED_OUT
                        !hasPin && !canUseBio -> ChargerAlarmError.PIN_NOT_CONFIGURED
                        else -> current.error
                    },
                )
            }
            if (lockout.isLockedOut) {
                startLockoutCountdown()
            }
        }
    }

    fun showInlinePinPad() {
        _uiState.update {
            it.copy(
                showPinPad = true,
                error = when {
                    it.isLockedOut -> ChargerAlarmError.LOCKED_OUT
                    !it.hasVaultPin -> ChargerAlarmError.PIN_NOT_CONFIGURED
                    else -> ChargerAlarmError.NONE
                },
            )
        }
    }

    fun onBiometricResult(result: BiometricAuthResult) {
        when (result) {
            BiometricAuthResult.Succeeded -> {
                viewModelScope.launch {
                    clearPinBufferLocked()
                    lockoutTracker.recordSuccess()
                    safetyCoordinator.dispatch(
                        SafetyEvent.UiDismissChargerAlarmAuthenticated(
                            elapsedMs = elapsedClockMs(),
                        ),
                    )
                }
            }

            BiometricAuthResult.FallbackToPin -> {
                _uiState.update {
                    it.copy(
                        showPinPad = true,
                        error = if (it.isLockedOut) ChargerAlarmError.LOCKED_OUT else ChargerAlarmError.NONE,
                    )
                }
            }

            is BiometricAuthResult.Failed -> {
                _uiState.update {
                    it.copy(
                        showPinPad = true,
                        error = if (it.isLockedOut) ChargerAlarmError.LOCKED_OUT else ChargerAlarmError.BIOMETRIC_FAILED,
                    )
                }
            }
        }
    }

    fun onPinDigit(digit: Char) {
        val current = _uiState.value
        if (!ChargerAlarmPolicy.canAcceptPinDigit(
                digit = digit,
                enteredLength = enteredPinCount,
                isVerifying = current.isVerifying,
                lockoutRemainingSeconds = current.lockoutRemainingSeconds,
                hasVaultPin = current.hasVaultPin,
            )
        ) {
            return
        }

        enteredPinChars[enteredPinCount] = digit
        enteredPinCount++
        _uiState.update {
            it.copy(
                enteredPinLength = enteredPinCount,
                error = ChargerAlarmError.NONE,
            )
        }

        if (enteredPinCount == ChargerAlarmPolicy.PIN_LENGTH) {
            verifyEnteredPin()
        }
    }

    fun onPinBackspace() {
        val current = _uiState.value
        if (current.isVerifying || current.isLockedOut || enteredPinCount <= 0) return
        enteredPinCount--
        enteredPinChars[enteredPinCount] = '\u0000'
        _uiState.update {
            it.copy(
                enteredPinLength = enteredPinCount,
                error = ChargerAlarmError.NONE,
            )
        }
    }

    private fun verifyEnteredPin() {
        val candidate = enteredPinChars.copyOf(ChargerAlarmPolicy.PIN_LENGTH)
        clearPinBufferLocked()
        _uiState.update { it.copy(isVerifying = true) }

        viewModelScope.launch {
            try {
                val lockoutNow = lockoutTracker.currentState()
                if (lockoutNow.isLockedOut) {
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            enteredPinLength = 0,
                            lockoutRemainingSeconds = lockoutNow.remainingSeconds,
                            error = ChargerAlarmError.LOCKED_OUT,
                            shakeTrigger = it.shakeTrigger + 1,
                        )
                    }
                    startLockoutCountdown()
                    return@launch
                }

                val prefs = runCatching { securityPreferencesRepo.current() }.getOrNull()
                if (prefs == null || !prefs.hasVaultPin) {
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            enteredPinLength = 0,
                            hasVaultPin = false,
                            error = ChargerAlarmError.PIN_NOT_CONFIGURED,
                        )
                    }
                    return@launch
                }

                val valid = withContext(defaultDispatcher) {
                    pinHasher.verify(
                        candidatePinChars = candidate,
                        expectedHashBase64 = prefs.vaultPinHashB64,
                        saltBase64 = prefs.vaultPinSaltB64,
                        iterations = prefs.vaultPinIterations,
                    )
                }

                if (valid) {
                    lockoutTracker.recordSuccess()
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            enteredPinLength = 0,
                            error = ChargerAlarmError.NONE,
                        )
                    }
                    safetyCoordinator.dispatch(
                        SafetyEvent.UiDismissChargerAlarmAuthenticated(
                            elapsedMs = elapsedClockMs(),
                        ),
                    )
                } else {
                    val lockout = lockoutTracker.recordFailure()
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            enteredPinLength = 0,
                            lockoutRemainingSeconds = lockout.remainingSeconds,
                            error = if (lockout.isLockedOut) {
                                ChargerAlarmError.LOCKED_OUT
                            } else {
                                ChargerAlarmError.INCORRECT_PIN
                            },
                            shakeTrigger = it.shakeTrigger + 1,
                        )
                    }
                    if (lockout.isLockedOut) {
                        startLockoutCountdown()
                    }
                }
            } finally {
                Arrays.fill(candidate, '\u0000')
            }
        }
    }

    private fun startLockoutCountdown() {
        lockoutTickerJob?.cancel()
        lockoutTickerJob = viewModelScope.launch {
            while (true) {
                val remaining = lockoutTracker.peekRemainingSeconds()
                if (remaining <= 0) {
                    _uiState.update {
                        it.copy(
                            lockoutRemainingSeconds = 0,
                            error = if (it.error == ChargerAlarmError.LOCKED_OUT) {
                                ChargerAlarmError.NONE
                            } else {
                                it.error
                            },
                        )
                    }
                    break
                }
                _uiState.update {
                    it.copy(
                        lockoutRemainingSeconds = remaining,
                        error = ChargerAlarmError.LOCKED_OUT,
                    )
                }
                delayMs(1_000L)
            }
        }
    }

    private fun clearPinBufferLocked() {
        Arrays.fill(enteredPinChars, '\u0000')
        enteredPinCount = 0
    }

    override fun onCleared() {
        clearPinBufferLocked()
        lockoutTickerJob?.cancel()
        super.onCleared()
    }
}
