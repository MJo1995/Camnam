package com.camnam.app.ui.onboarding

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.PinHasher
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.di.DefaultDispatcher
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.navigation.CamNamRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Arrays
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Multi-step flow states for `S03` Vault PIN & Biometric Setup.
 */
enum class VaultPinSetupStep {
    VERIFY_CURRENT,
    CREATE_PIN,
    CONFIRM_PIN,
    BIOMETRIC_ENROLLMENT,
}

/**
 * Typed validation / auth / persistence errors rendered in EN/AR by `VaultPinSetupScreen`.
 */
enum class VaultPinError {
    CURRENT_PIN_INCORRECT,
    CURRENT_PIN_LOCKED_OUT,
    PIN_TOO_PREDICTABLE,
    CONFIRMATION_MISMATCH,
    BIOMETRIC_FAILED,
    STORAGE_ERROR,
}

/**
 * Immutable UI state for `S03`. Intentionally never exposes raw PIN characters.
 */
data class VaultPinSetupUiState(
    val isChangeFlow: Boolean = false,
    val isInitializing: Boolean = true,
    val initFailed: Boolean = false,
    val step: VaultPinSetupStep = VaultPinSetupStep.CREATE_PIN,
    val enteredLength: Int = 0,
    val error: VaultPinError? = null,
    val shakeTrigger: Int = 0,
    val biometricCapability: BiometricCapability = BiometricCapability.UNAVAILABLE,
    val canVerifyCurrentWithBiometric: Boolean = false,
    val biometricEnabled: Boolean = false,
    val isBusy: Boolean = false,
    val isCompleted: Boolean = false,
    val verifyLockoutRemainingSec: Int = 0,
)

/**
 * ViewModel for `S03` — Vault PIN & Biometric Setup (`docs/UI_UX_SPEC.md §3 S03`).
 *
 * Security invariants:
 * - Never exposes raw PIN digits in [uiState] and never converts PINs to JVM `String` objects.
 * - Fails closed on DataStore/Keystore read faults (`initFailed = true`, never bypasses `VERIFY_CURRENT`).
 * - Always requires `VERIFY_CURRENT` whenever an encrypted Vault PIN already exists (even if
 *   route args defaulted to `isChangeFlow = false`).
 * - Persists 5-fail / 30s lockout state in encrypted `SecurityPreferences` so navigating back,
 *   process death, or force-stop cannot reset brute-force throttling.
 * - Rejects all-identical 6-digit PINs (`000000`–`999999`).
 * - Compares confirmation PIN via constant-time [PinHasher.constantTimeEquals] on `CharArray`.
 * - Runs PBKDF2-HMAC-SHA256 hashing and verification strictly off the Main thread.
 * - Requires live `BiometricPrompt` verification (`BiometricAuthResult.Succeeded`) in this session
 *   before setting `biometricEnabled = true`.
 */
@HiltViewModel
class VaultPinSetupViewModel internal constructor(
    private val isChangeFlow: Boolean,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val pinHasher: PinHasher,
    private val biometricCapabilityProvider: BiometricCapabilityProvider,
    private val defaultDispatcher: CoroutineDispatcher,
    private val wallClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        savedStateHandle: SavedStateHandle,
        securityPreferencesRepo: SecurityPreferencesRepo,
        configPreferencesRepo: ConfigPreferencesRepo,
        pinHasher: PinHasher,
        biometricCapabilityProvider: BiometricCapabilityProvider,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ) : this(
        isChangeFlow = resolveIsChangeFlow(savedStateHandle),
        securityPreferencesRepo = securityPreferencesRepo,
        configPreferencesRepo = configPreferencesRepo,
        pinHasher = pinHasher,
        biometricCapabilityProvider = biometricCapabilityProvider,
        defaultDispatcher = defaultDispatcher,
        wallClockMs = System::currentTimeMillis,
    )

    private val currentInput = CharArray(PIN_LENGTH)
    private var currentLength = 0
    private var firstPinChars: CharArray? = null
    private var confirmedPinChars: CharArray? = null
    private var hasExistingPin = false
    private var existingBiometricEnabled = false
    private var biometricVerifiedThisSession = false
    private var failedCurrentAttempts = 0
    private var verifyLockoutUntilEpochMs = 0L
    private var lockoutJob: Job? = null

    private val _uiState = MutableStateFlow(
        VaultPinSetupUiState(
            isChangeFlow = isChangeFlow,
            isInitializing = true,
            step = if (isChangeFlow) VaultPinSetupStep.VERIFY_CURRENT else VaultPinSetupStep.CREATE_PIN,
        ),
    )
    val uiState: StateFlow<VaultPinSetupUiState> = _uiState.asStateFlow()

    init {
        loadInitialState()
    }

    fun retryInitialization() {
        if (_uiState.value.isBusy || _uiState.value.isCompleted) return
        loadInitialState()
    }

    private fun loadInitialState() {
        _uiState.update { it.copy(isInitializing = true, initFailed = false, error = null) }
        viewModelScope.launch(defaultDispatcher) {
            try {
                val capability = runCatching { biometricCapabilityProvider.checkCapability() }
                    .getOrDefault(BiometricCapability.UNAVAILABLE)
                // Fail closed: propagate read/Keystore exceptions so an existing PIN is never bypassed.
                val prefs = securityPreferencesRepo.current()
                hasExistingPin = prefs.hasVaultPin
                existingBiometricEnabled = prefs.biometricEnabled
                failedCurrentAttempts = prefs.vaultPinFailedAttempts.coerceIn(0, MAX_VERIFY_FAILURES)
                val now = wallClockMs()
                val clampedDeadline = clampLockoutDeadline(prefs.vaultPinLockoutUntilEpochMs, now)
                val remainingSec = remainingLockoutSeconds(clampedDeadline, now)
                val needsCurrentVerification = prefs.hasVaultPin

                _uiState.update { current ->
                    current.copy(
                        isChangeFlow = isChangeFlow || prefs.hasVaultPin,
                        isInitializing = false,
                        initFailed = false,
                        step = if (needsCurrentVerification) {
                            VaultPinSetupStep.VERIFY_CURRENT
                        } else {
                            VaultPinSetupStep.CREATE_PIN
                        },
                        biometricCapability = capability,
                        canVerifyCurrentWithBiometric = needsCurrentVerification &&
                            existingBiometricEnabled &&
                            capability == BiometricCapability.AVAILABLE,
                        verifyLockoutRemainingSec = if (needsCurrentVerification) remainingSec else 0,
                        error = if (needsCurrentVerification && remainingSec > 0) {
                            VaultPinError.CURRENT_PIN_LOCKED_OUT
                        } else {
                            null
                        },
                    )
                }

                if (needsCurrentVerification && remainingSec > 0) {
                    verifyLockoutUntilEpochMs = clampedDeadline
                    launchLockoutTicker()
                } else {
                    verifyLockoutUntilEpochMs = 0L
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Fail closed: keep keypad/save disabled until encrypted prefs can be read.
                _uiState.update {
                    it.copy(
                        isInitializing = false,
                        initFailed = true,
                        step = VaultPinSetupStep.VERIFY_CURRENT,
                        canVerifyCurrentWithBiometric = false,
                        error = VaultPinError.STORAGE_ERROR,
                    )
                }
            }
        }
    }

    /**
     * Refreshes biometric hardware/enrollment status off Main thread when returning from Settings.
     */
    fun refreshBiometricCapability() {
        viewModelScope.launch(defaultDispatcher) {
            val capability = runCatching { biometricCapabilityProvider.checkCapability() }
                .getOrDefault(BiometricCapability.UNAVAILABLE)
            _uiState.update { current ->
                current.copy(
                    biometricCapability = capability,
                    canVerifyCurrentWithBiometric = !current.initFailed &&
                        current.step == VaultPinSetupStep.VERIFY_CURRENT &&
                        existingBiometricEnabled &&
                        capability == BiometricCapability.AVAILABLE,
                    biometricEnabled = if (capability == BiometricCapability.AVAILABLE) {
                        current.biometricEnabled
                    } else {
                        false
                    },
                )
            }
        }
    }

    fun onDigitEntered(digit: Char) {
        if (digit !in '0'..'9') return
        val state = _uiState.value
        if (state.isInitializing || state.initFailed || state.isBusy || state.isCompleted) return
        if (state.step == VaultPinSetupStep.BIOMETRIC_ENROLLMENT) return
        if (state.step == VaultPinSetupStep.VERIFY_CURRENT && state.verifyLockoutRemainingSec > 0) return
        if (currentLength >= PIN_LENGTH) return

        currentInput[currentLength] = digit
        currentLength += 1
        _uiState.update { it.copy(enteredLength = currentLength, error = null) }

        if (currentLength == PIN_LENGTH) {
            val snapshotChars = currentInput.copyOf(PIN_LENGTH)
            when (state.step) {
                VaultPinSetupStep.VERIFY_CURRENT -> verifyCurrentPin(snapshotChars)
                VaultPinSetupStep.CREATE_PIN -> handleCreatePinCompleted(snapshotChars)
                VaultPinSetupStep.CONFIRM_PIN -> handleConfirmPinCompleted(snapshotChars)
                VaultPinSetupStep.BIOMETRIC_ENROLLMENT -> Arrays.fill(snapshotChars, '\u0000')
            }
        }
    }

    fun onBackspace() {
        val state = _uiState.value
        if (state.isInitializing || state.initFailed || state.isBusy || state.isCompleted) return
        if (state.step == VaultPinSetupStep.BIOMETRIC_ENROLLMENT) return
        if (currentLength <= 0) return

        currentLength -= 1
        currentInput[currentLength] = '\u0000'
        _uiState.update { it.copy(enteredLength = currentLength, error = null) }
    }

    fun onCurrentBiometricVerified(result: BiometricAuthResult) {
        val state = _uiState.value
        if (state.isInitializing ||
            state.initFailed ||
            state.step != VaultPinSetupStep.VERIFY_CURRENT ||
            !state.canVerifyCurrentWithBiometric ||
            state.isBusy ||
            state.isCompleted ||
            state.verifyLockoutRemainingSec > 0
        ) {
            return
        }
        when (result) {
            BiometricAuthResult.Succeeded -> {
                _uiState.update { it.copy(isBusy = true, error = null) }
                viewModelScope.launch(defaultDispatcher) {
                    val capability = runCatching { biometricCapabilityProvider.checkCapability() }
                        .getOrDefault(BiometricCapability.UNAVAILABLE)
                    if (capability != BiometricCapability.AVAILABLE) {
                        _uiState.update {
                            it.copy(
                                isBusy = false,
                                biometricCapability = capability,
                                canVerifyCurrentWithBiometric = false,
                                error = VaultPinError.BIOMETRIC_FAILED,
                            )
                        }
                        return@launch
                    }
                    runCatching {
                        securityPreferencesRepo.update { prefs ->
                            prefs.copy(
                                vaultPinFailedAttempts = 0,
                                vaultPinLockoutUntilEpochMs = 0L,
                            )
                        }
                    }
                    clearCurrentInput()
                    cancelLockout()
                    failedCurrentAttempts = 0
                    biometricVerifiedThisSession = true
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            step = VaultPinSetupStep.CREATE_PIN,
                            enteredLength = 0,
                            error = null,
                            verifyLockoutRemainingSec = 0,
                        )
                    }
                }
            }
            BiometricAuthResult.FallbackToPin -> Unit
            is BiometricAuthResult.Failed -> {
                _uiState.update { it.copy(error = VaultPinError.BIOMETRIC_FAILED) }
            }
        }
    }

    /**
     * Disables biometric unlock immediately when [wantEnabled] is `false`.
     * Enabling (`true`) is intentionally ignored here — the UI must invoke live `BiometricPrompt`
     * and pass its outcome through [onBiometricEnrollmentResult].
     */
    fun onBiometricToggleChanged(wantEnabled: Boolean) {
        if (!wantEnabled) {
            biometricVerifiedThisSession = false
            _uiState.update { it.copy(biometricEnabled = false, error = null) }
        }
    }

    fun onBiometricEnrollmentResult(result: BiometricAuthResult) {
        val state = _uiState.value
        if (state.isInitializing ||
            state.initFailed ||
            state.step != VaultPinSetupStep.BIOMETRIC_ENROLLMENT ||
            state.isBusy ||
            state.isCompleted
        ) {
            return
        }
        viewModelScope.launch(defaultDispatcher) {
            val capability = runCatching { biometricCapabilityProvider.checkCapability() }
                .getOrDefault(BiometricCapability.UNAVAILABLE)
            when (result) {
                BiometricAuthResult.Succeeded -> {
                    val allowed = capability == BiometricCapability.AVAILABLE
                    biometricVerifiedThisSession = allowed
                    _uiState.update {
                        it.copy(
                            biometricCapability = capability,
                            biometricEnabled = allowed,
                            error = null,
                        )
                    }
                }
                BiometricAuthResult.FallbackToPin -> {
                    biometricVerifiedThisSession = false
                    _uiState.update {
                        it.copy(
                            biometricCapability = capability,
                            biometricEnabled = false,
                            error = null,
                        )
                    }
                }
                is BiometricAuthResult.Failed -> {
                    biometricVerifiedThisSession = false
                    _uiState.update {
                        it.copy(
                            biometricCapability = capability,
                            biometricEnabled = false,
                            error = VaultPinError.BIOMETRIC_FAILED,
                        )
                    }
                }
            }
        }
    }

    /**
     * Steps back from `CONFIRM_PIN` or `BIOMETRIC_ENROLLMENT` to `CREATE_PIN` without losing
     * prior `VERIFY_CURRENT` authorization.
     */
    fun stepBackFromConfirmOrBiometric(): Boolean {
        val state = _uiState.value
        if (state.isBusy || state.isCompleted) return false
        return when (state.step) {
            VaultPinSetupStep.CONFIRM_PIN,
            VaultPinSetupStep.BIOMETRIC_ENROLLMENT,
            -> {
                clearCurrentInput()
                clearFirstPin()
                clearConfirmedPin()
                biometricVerifiedThisSession = false
                _uiState.update {
                    it.copy(
                        step = VaultPinSetupStep.CREATE_PIN,
                        enteredLength = 0,
                        error = null,
                        biometricEnabled = false,
                    )
                }
                true
            }
            VaultPinSetupStep.VERIFY_CURRENT,
            VaultPinSetupStep.CREATE_PIN,
            -> false
        }
    }

    fun saveAndFinish() {
        val state = _uiState.value
        if (state.isInitializing ||
            state.initFailed ||
            state.isBusy ||
            state.isCompleted ||
            state.step != VaultPinSetupStep.BIOMETRIC_ENROLLMENT
        ) {
            return
        }
        val pinToHash = confirmedPinChars?.copyOf() ?: return
        if (pinToHash.size != PIN_LENGTH) {
            Arrays.fill(pinToHash, '\u0000')
            return
        }

        val wantBiometric = state.biometricEnabled && biometricVerifiedThisSession
        val effectiveChangeFlow = isChangeFlow || hasExistingPin

        _uiState.update { it.copy(isBusy = true, error = null) }
        val job = viewModelScope.launch(defaultDispatcher) {
            try {
                val liveCapability = runCatching { biometricCapabilityProvider.checkCapability() }
                    .getOrDefault(BiometricCapability.UNAVAILABLE)
                val saveBiometric = wantBiometric && liveCapability == BiometricCapability.AVAILABLE
                val hashed = pinHasher.hash(pinToHash)
                securityPreferencesRepo.update { prefs ->
                    prefs.copy(
                        vaultPinHashB64 = hashed.hashBase64,
                        vaultPinSaltB64 = hashed.saltBase64,
                        vaultPinIterations = hashed.iterations,
                        biometricEnabled = saveBiometric,
                        vaultPinFailedAttempts = 0,
                        vaultPinLockoutUntilEpochMs = 0L,
                    )
                }
                if (!effectiveChangeFlow) {
                    configPreferencesRepo.update { prefs ->
                        prefs.copy(onboardingCompleted = true)
                    }
                }
                clearAllSensitiveBuffers()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        isCompleted = true,
                        biometricCapability = liveCapability,
                        biometricEnabled = saveBiometric,
                        error = null,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        error = VaultPinError.STORAGE_ERROR,
                    )
                }
            } finally {
                Arrays.fill(pinToHash, '\u0000')
            }
        }
        job.invokeOnCompletion { Arrays.fill(pinToHash, '\u0000') }
    }

    private fun handleCreatePinCompleted(candidate: CharArray) {
        clearCurrentInput()
        if (isAllIdenticalDigits(candidate)) {
            Arrays.fill(candidate, '\u0000')
            _uiState.update {
                it.copy(
                    enteredLength = 0,
                    error = VaultPinError.PIN_TOO_PREDICTABLE,
                    shakeTrigger = it.shakeTrigger + 1,
                )
            }
            return
        }
        clearFirstPin()
        firstPinChars = candidate
        _uiState.update {
            it.copy(
                step = VaultPinSetupStep.CONFIRM_PIN,
                enteredLength = 0,
                error = null,
            )
        }
    }

    private fun handleConfirmPinCompleted(candidate: CharArray) {
        clearCurrentInput()
        val expected = firstPinChars
        val matches = try {
            expected != null && pinHasher.constantTimeEquals(expected, candidate)
        } finally {
            Arrays.fill(candidate, '\u0000')
        }

        if (!matches) {
            _uiState.update {
                it.copy(
                    enteredLength = 0,
                    error = VaultPinError.CONFIRMATION_MISMATCH,
                    shakeTrigger = it.shakeTrigger + 1,
                )
            }
            return
        }

        clearConfirmedPin()
        confirmedPinChars = expected
        firstPinChars = null
        biometricVerifiedThisSession = false
        _uiState.update {
            it.copy(
                step = VaultPinSetupStep.BIOMETRIC_ENROLLMENT,
                enteredLength = 0,
                error = null,
                // Always require live BiometricPrompt verification in this session before enabling.
                biometricEnabled = false,
            )
        }
        refreshBiometricCapability()
    }

    private fun verifyCurrentPin(candidate: CharArray) {
        clearCurrentInput()
        _uiState.update { it.copy(enteredLength = 0, isBusy = true, error = null) }
        val job = viewModelScope.launch(defaultDispatcher) {
            try {
                val prefs = securityPreferencesRepo.current()
                val now = wallClockMs()
                val activeDeadline = clampLockoutDeadline(prefs.vaultPinLockoutUntilEpochMs, now)
                if (activeDeadline > now) {
                    verifyLockoutUntilEpochMs = activeDeadline
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            error = VaultPinError.CURRENT_PIN_LOCKED_OUT,
                            verifyLockoutRemainingSec = remainingLockoutSeconds(activeDeadline, now),
                        )
                    }
                    launchLockoutTicker()
                    return@launch
                }

                val matches = if (prefs.hasVaultPin) {
                    pinHasher.verify(
                        candidatePinChars = candidate,
                        expectedHashBase64 = prefs.vaultPinHashB64,
                        saltBase64 = prefs.vaultPinSaltB64,
                        iterations = prefs.vaultPinIterations,
                    )
                } else {
                    false
                }

                if (matches) {
                    failedCurrentAttempts = 0
                    cancelLockout()
                    runCatching {
                        securityPreferencesRepo.update { existing ->
                            existing.copy(
                                vaultPinFailedAttempts = 0,
                                vaultPinLockoutUntilEpochMs = 0L,
                            )
                        }
                    }
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            step = VaultPinSetupStep.CREATE_PIN,
                            error = null,
                            verifyLockoutRemainingSec = 0,
                        )
                    }
                } else {
                    failedCurrentAttempts = (prefs.vaultPinFailedAttempts.coerceAtLeast(0)) + 1
                    if (failedCurrentAttempts >= MAX_VERIFY_FAILURES) {
                        val deadline = wallClockMs() + VERIFY_LOCKOUT_MS
                        failedCurrentAttempts = 0
                        runCatching {
                            securityPreferencesRepo.update { existing ->
                                existing.copy(
                                    vaultPinFailedAttempts = 0,
                                    vaultPinLockoutUntilEpochMs = deadline,
                                )
                            }
                        }
                        startVerifyLockout(deadline)
                    } else {
                        val count = failedCurrentAttempts
                        runCatching {
                            securityPreferencesRepo.update { existing ->
                                existing.copy(
                                    vaultPinFailedAttempts = count,
                                    vaultPinLockoutUntilEpochMs = 0L,
                                )
                            }
                        }
                        _uiState.update {
                            it.copy(
                                isBusy = false,
                                error = VaultPinError.CURRENT_PIN_INCORRECT,
                                shakeTrigger = it.shakeTrigger + 1,
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        error = VaultPinError.STORAGE_ERROR,
                    )
                }
            } finally {
                Arrays.fill(candidate, '\u0000')
            }
        }
        job.invokeOnCompletion { Arrays.fill(candidate, '\u0000') }
    }

    private fun startVerifyLockout(deadlineEpochMs: Long) {
        cancelLockout()
        verifyLockoutUntilEpochMs = deadlineEpochMs
        val initialSec = remainingLockoutSeconds(deadlineEpochMs, wallClockMs())
        _uiState.update {
            it.copy(
                isBusy = false,
                error = VaultPinError.CURRENT_PIN_LOCKED_OUT,
                shakeTrigger = it.shakeTrigger + 1,
                verifyLockoutRemainingSec = initialSec,
            )
        }
        launchLockoutTicker()
    }

    private fun launchLockoutTicker() {
        lockoutJob?.cancel()
        lockoutJob = viewModelScope.launch(defaultDispatcher) {
            while (true) {
                delay(LOCKOUT_TICK_MS)
                val remaining = remainingLockoutSeconds(verifyLockoutUntilEpochMs, wallClockMs())
                if (remaining <= 0) {
                    verifyLockoutUntilEpochMs = 0L
                    _uiState.update {
                        it.copy(
                            verifyLockoutRemainingSec = 0,
                            error = if (it.error == VaultPinError.CURRENT_PIN_LOCKED_OUT) null else it.error,
                        )
                    }
                    break
                } else {
                    _uiState.update { it.copy(verifyLockoutRemainingSec = remaining) }
                }
            }
        }
    }

    private fun clampLockoutDeadline(persistedDeadlineEpochMs: Long, nowEpochMs: Long): Long {
        if (persistedDeadlineEpochMs <= nowEpochMs) return 0L
        return minOf(persistedDeadlineEpochMs, nowEpochMs + VERIFY_LOCKOUT_MS)
    }

    private fun remainingLockoutSeconds(deadlineEpochMs: Long, nowEpochMs: Long): Int {
        val remainingMs = (deadlineEpochMs - nowEpochMs).coerceIn(0L, VERIFY_LOCKOUT_MS)
        if (remainingMs == 0L) return 0
        return ((remainingMs + 999L) / 1_000L).toInt()
    }

    private fun cancelLockout() {
        lockoutJob?.cancel()
        lockoutJob = null
        verifyLockoutUntilEpochMs = 0L
    }

    private fun clearCurrentInput() {
        Arrays.fill(currentInput, '\u0000')
        currentLength = 0
    }

    private fun clearFirstPin() {
        firstPinChars?.let { Arrays.fill(it, '\u0000') }
        firstPinChars = null
    }

    private fun clearConfirmedPin() {
        confirmedPinChars?.let { Arrays.fill(it, '\u0000') }
        confirmedPinChars = null
    }

    private fun clearAllSensitiveBuffers() {
        clearCurrentInput()
        clearFirstPin()
        clearConfirmedPin()
    }

    override fun onCleared() {
        cancelLockout()
        clearAllSensitiveBuffers()
        super.onCleared()
    }

    companion object {
        const val PIN_LENGTH = VaultAuthGate.REQUIRED_PIN_LENGTH
        const val MAX_VERIFY_FAILURES = 5
        const val VERIFY_LOCKOUT_MS = 30_000L
        private const val LOCKOUT_TICK_MS = 250L

        internal fun isAllIdenticalDigits(chars: CharArray): Boolean {
            if (chars.isEmpty()) return true
            val first = chars[0]
            return chars.all { it == first }
        }

        private fun resolveIsChangeFlow(savedStateHandle: SavedStateHandle): Boolean =
            runCatching { savedStateHandle.toRoute<CamNamRoute.VaultPinSetup>().isChangeFlow }
                .getOrDefault(false)
    }
}
