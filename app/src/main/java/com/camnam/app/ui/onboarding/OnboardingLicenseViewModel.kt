package com.camnam.app.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.crypto.LicenseEngine
import com.camnam.app.crypto.LicenseStatus
import com.camnam.app.crypto.LicenseVerificationResult
import com.camnam.app.di.DefaultDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * UI license badge state rendered in `S02` Offline License Activation.
 */
sealed interface LicenseUiStatus {
    data object Checking : LicenseUiStatus
    data object Unverified : LicenseUiStatus
    data class Activated(val tierCode: String) : LicenseUiStatus
    data object InvalidSignature : LicenseUiStatus
}

/**
 * Inline validation / verification error states for `S02`.
 */
enum class LicenseInputError {
    MALFORMED_FORMAT,
    SIGNATURE_MISMATCH,
    STORAGE_ERROR,
}

/**
 * Immutable state backing `S01` (already-activated skip check) and `S02` (license activation).
 */
data class OnboardingLicenseUiState(
    val isLoading: Boolean = true,
    val deviceCode: String = "",
    val licenseStatus: LicenseUiStatus = LicenseUiStatus.Checking,
    val activationInput: String = "",
    val inputError: LicenseInputError? = null,
    val isVerifying: Boolean = false,
) {
    val isAlreadyActivated: Boolean
        get() = licenseStatus is LicenseUiStatus.Activated
}

/**
 * ViewModel for `S01` Onboarding & Privacy Pledge and `S02` Offline License Activation.
 *
 * Runs device-code derivation, persisted token re-verification, and Ed25519 signature checks
 * strictly off the Main thread on [defaultDispatcher].
 */
@HiltViewModel
class OnboardingLicenseViewModel @Inject constructor(
    private val licenseEngine: LicenseEngine,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val verifyGeneration = AtomicLong(0L)

    private val _uiState = MutableStateFlow(OnboardingLicenseUiState())
    val uiState: StateFlow<OnboardingLicenseUiState> = _uiState.asStateFlow()

    init {
        refreshStatus()
    }

    /**
     * Re-verifies persisted license state off the Main thread (called on init and when `S01`
     * resumes after navigating back from `S02`).
     */
    fun refreshStatus() {
        viewModelScope.launch(defaultDispatcher) {
            try {
                when (val status = licenseEngine.verifyPersistedLicense()) {
                    is LicenseStatus.Licensed -> _uiState.update {
                        it.copy(
                            isLoading = false,
                            deviceCode = status.deviceCode,
                            licenseStatus = LicenseUiStatus.Activated(status.tierCode),
                            inputError = null,
                        )
                    }
                    is LicenseStatus.Unlicensed -> _uiState.update { current ->
                        current.copy(
                            isLoading = false,
                            deviceCode = status.deviceCode,
                            licenseStatus = if (current.licenseStatus == LicenseUiStatus.InvalidSignature) {
                                current.licenseStatus
                            } else {
                                LicenseUiStatus.Unverified
                            },
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                val fallbackCode = runCatching { licenseEngine.currentDeviceCode() }.getOrDefault("")
                _uiState.update { current ->
                    current.copy(
                        isLoading = false,
                        deviceCode = fallbackCode,
                        licenseStatus = if (current.licenseStatus is LicenseUiStatus.Activated) {
                            current.licenseStatus
                        } else {
                            LicenseUiStatus.Unverified
                        },
                    )
                }
            }
        }
    }

    fun onActivationInputChanged(raw: String) {
        if (_uiState.value.isVerifying) return
        verifyGeneration.incrementAndGet()
        _uiState.update { current ->
            current.copy(
                activationInput = raw,
                inputError = null,
                licenseStatus = if (current.licenseStatus == LicenseUiStatus.InvalidSignature) {
                    LicenseUiStatus.Unverified
                } else {
                    current.licenseStatus
                },
            )
        }
    }

    fun onPasteActivationCode(pasted: String) {
        if (_uiState.value.isVerifying) return
        onActivationInputChanged(pasted.trim())
    }

    fun verifyOffline() {
        val snapshot = _uiState.value
        if (snapshot.isVerifying || snapshot.isLoading) return
        val raw = snapshot.activationInput
        if (raw.isBlank()) return

        val parsed = ActivationCodeParser.parse(raw)
        if (parsed == null) {
            _uiState.update {
                it.copy(
                    inputError = LicenseInputError.MALFORMED_FORMAT,
                    licenseStatus = LicenseUiStatus.Unverified,
                )
            }
            return
        }

        val myGeneration = verifyGeneration.incrementAndGet()
        _uiState.update { it.copy(isVerifying = true, inputError = null) }
        viewModelScope.launch(defaultDispatcher) {
            try {
                val decoded = LicenseEngine.decodeSignature(parsed.encodedSignature)
                if (decoded == null || decoded.size != LicenseEngine.ED25519_SIGNATURE_LENGTH) {
                    if (verifyGeneration.get() != myGeneration) return@launch
                    _uiState.update {
                        it.copy(
                            isVerifying = false,
                            inputError = LicenseInputError.MALFORMED_FORMAT,
                            licenseStatus = LicenseUiStatus.Unverified,
                        )
                    }
                    return@launch
                }

                when (
                    val result = licenseEngine.activateForCurrentDevice(
                        tierCode = parsed.tierCode,
                        encodedSignature = parsed.encodedSignature,
                    )
                ) {
                    is LicenseVerificationResult.Valid -> {
                        if (verifyGeneration.get() != myGeneration) return@launch
                        _uiState.update {
                            it.copy(
                                isVerifying = false,
                                deviceCode = result.deviceCode,
                                licenseStatus = LicenseUiStatus.Activated(result.tierCode),
                                activationInput = "",
                                inputError = null,
                            )
                        }
                    }
                    is LicenseVerificationResult.Invalid -> {
                        if (verifyGeneration.get() != myGeneration) return@launch
                        _uiState.update {
                            it.copy(
                                isVerifying = false,
                                licenseStatus = LicenseUiStatus.InvalidSignature,
                                inputError = LicenseInputError.SIGNATURE_MISMATCH,
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (verifyGeneration.get() != myGeneration) return@launch
                // Do not falsely claim SIGNATURE_MISMATCH on Keystore/DataStore persistence faults.
                _uiState.update {
                    it.copy(
                        isVerifying = false,
                        licenseStatus = LicenseUiStatus.Unverified,
                        inputError = LicenseInputError.STORAGE_ERROR,
                    )
                }
            }
        }
    }
}
