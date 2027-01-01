package com.camnam.app.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.LicenseEngine
import com.camnam.app.crypto.LicenseStatus
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.FieldDiagnosticEntry
import com.camnam.app.data.FieldDiagnosticPolicy
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.settings.SettingsPolicy.BiometricToggleAction
import com.camnam.app.ui.settings.SettingsPolicy.LicenseBadgeState
import com.camnam.app.ui.settings.SettingsPolicy.NeutralTitlePreset
import com.camnam.app.ui.settings.SettingsPolicy.Power4xActionOption
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Immutable UI state for `S12` Settings & Neutral Presence.
 */
data class SettingsUiState(
    val isDirectFlavor: Boolean = false,
    val showPower4xCard: Boolean = false,
    @param:StringRes val pinSosShortcutLabelResId: Int? = null,
    val selectedPreset: NeutralTitlePreset = NeutralTitlePreset.SYSTEM_SYNC,
    val customTitleInput: String = "",
    val effectiveNeutralTitle: String = SettingsPolicy.DEFAULT_NEUTRAL_TITLE,
    val showEmptyCustomFallbackNote: Boolean = false,
    val showObviousWordWarning: Boolean = false,
    val selectedIconId: Int = SettingsPolicy.ICON_MIN_ID,
    val power4xAction: Power4xActionOption = Power4xActionOption.STEALTH_RECORD,
    val biometricEnabled: Boolean = false,
    val biometricCapability: BiometricCapability = BiometricCapability.UNAVAILABLE,
    val awaitingBiometricVerification: Boolean = false,
    val licenseBadgeState: LicenseBadgeState = LicenseBadgeState.BASIC_MODE,
    val licenseTierCode: String = "",
    val diagnosticEntries: List<FieldDiagnosticEntry> = emptyList(),
)

sealed interface SettingsFeedback {
    data object BiometricEnabled : SettingsFeedback
    data object BiometricDisabled : SettingsFeedback
    data object BiometricNoneEnrolled : SettingsFeedback
    data object BiometricUnavailable : SettingsFeedback
    data object BiometricVerificationCanceled : SettingsFeedback
    data class BiometricVerificationFailed(val detail: String) : SettingsFeedback
    data object PreferenceSaveFailed : SettingsFeedback
    data object ShortcutPinRequested : SettingsFeedback
    data object ShortcutPinUnsupported : SettingsFeedback
    data object DiagnosticsCopied : SettingsFeedback
    data object DiagnosticsCleared : SettingsFeedback
}

/**
 * ViewModel backing `S12` Settings & Neutral Presence.
 *
 * Uses an `internal` primary constructor so JVM unit tests can inject encrypted DataStore
 * repositories, deterministic capability fakes, and license verifiers without Robolectric
 * or Mockito.
 */
@HiltViewModel
class SettingsViewModel internal constructor(
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val biometricCapabilityProvider: BiometricCapabilityProvider,
    private val flavorCapabilities: FlavorCapabilities,
    private val verifyPersistedLicense: suspend () -> LicenseStatus,
    private val unitTestMode: Boolean,
    private val shortcutGateway: ShortcutGateway = NoOpShortcutGatewayForTests,
    private val fieldDiagnosticStore: FieldDiagnosticStore? = null,
) : ViewModel() {

    @Inject
    constructor(
        configPreferencesRepo: ConfigPreferencesRepo,
        securityPreferencesRepo: SecurityPreferencesRepo,
        biometricCapabilityProvider: BiometricCapabilityProvider,
        flavorCapabilities: FlavorCapabilities,
        licenseEngine: LicenseEngine,
        shortcutGateway: ShortcutGateway,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        configPreferencesRepo = configPreferencesRepo,
        securityPreferencesRepo = securityPreferencesRepo,
        biometricCapabilityProvider = biometricCapabilityProvider,
        flavorCapabilities = flavorCapabilities,
        verifyPersistedLicense = licenseEngine::verifyPersistedLicense,
        unitTestMode = false,
        shortcutGateway = shortcutGateway,
        fieldDiagnosticStore = fieldDiagnosticStore,
    )

    private var latestConfigPrefs: ConfigPreferences = ConfigPreferences()
    private var latestSecurityPrefs: SecurityPreferences = SecurityPreferences()
    private var customModeSelected: Boolean = false
    private var customDraftInput: String = ""
    private var neutralTitlePersistJob: Job? = null
    private var licenseVerifyJob: Job? = null

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            isDirectFlavor = flavorCapabilities.isDirectFlavor,
            showPower4xCard = SettingsPolicy.isPower4xCardVisible(
                supportsPowerTrigger = flavorCapabilities.supportsPowerTrigger,
            ),
            pinSosShortcutLabelResId = if (flavorCapabilities.isDirectFlavor) {
                shortcutGateway.pinSosButtonLabelResId
            } else {
                null
            },
            biometricCapability = safeCheckBiometricCapability(),
        ),
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    /**
     * Buffered channel for biometric prompt launch requests so events are never dropped
     * across transient collector restarts (e.g., rotation or language recreation).
     */
    private val _biometricPromptRequests = Channel<Unit>(Channel.BUFFERED)
    val biometricPromptRequests: Flow<Unit> = _biometricPromptRequests.receiveAsFlow()

    private val _feedback = MutableSharedFlow<SettingsFeedback>(extraBufferCapacity = 16)
    val feedback: SharedFlow<SettingsFeedback> = _feedback.asSharedFlow()

    init {
        observePreferences()
        observeDiagnostics()
    }

    private fun observeDiagnostics() {
        val store = fieldDiagnosticStore ?: return
        viewModelScope.launch {
            store.entries.collect { entries ->
                _uiState.update { current -> current.copy(diagnosticEntries = entries) }
            }
        }
    }

    private fun observePreferences() {
        viewModelScope.launch {
            val configFlow = configPreferencesRepo.data
                .retryWhen { _, attempt ->
                    if (attempt < MAX_DATASTORE_RETRIES) {
                        if (!unitTestMode) delay(RETRY_BACKOFF_MS)
                        true
                    } else {
                        false
                    }
                }
                .catch { emit(latestConfigPrefs) }

            val securityFlow = securityPreferencesRepo.data
                .retryWhen { _, attempt ->
                    if (attempt < MAX_DATASTORE_RETRIES) {
                        if (!unitTestMode) delay(RETRY_BACKOFF_MS)
                        true
                    } else {
                        false
                    }
                }
                .catch { emit(latestSecurityPrefs) }

            combine(configFlow, securityFlow) { config, security ->
                config to security
            }.collect { (config, security) ->
                val licenseChanged = latestSecurityPrefs.licenseSignatureB64 != security.licenseSignatureB64 ||
                    latestSecurityPrefs.licenseVerifiedTier != security.licenseVerifiedTier ||
                    licenseVerifyJob == null
                latestConfigPrefs = config
                latestSecurityPrefs = security
                applyPreferencesToState(config, security)
                if (licenseChanged) {
                    refreshLicenseStatus()
                }
            }
        }
    }

    private fun applyPreferencesToState(
        config: ConfigPreferences,
        security: SecurityPreferences,
    ) {
        val persistedPreset = SettingsPolicy.resolvePreset(config.neutralNotificationTitle)
        val activePreset = if (customModeSelected) {
            NeutralTitlePreset.CUSTOM
        } else {
            persistedPreset
        }

        val activeCustomInput = when {
            customModeSelected -> customDraftInput
            persistedPreset == NeutralTitlePreset.CUSTOM -> {
                val sanitized = SettingsPolicy.sanitizeCustomTitleInput(config.neutralNotificationTitle)
                customDraftInput = sanitized
                sanitized
            }
            else -> customDraftInput
        }

        val effectiveTitle = if (activePreset == NeutralTitlePreset.CUSTOM) {
            SettingsPolicy.resolveEffectiveTitle(activeCustomInput)
        } else {
            SettingsPolicy.resolveEffectiveTitle(activePreset.persistedValue.orEmpty())
        }

        _uiState.update { current ->
            current.copy(
                selectedPreset = activePreset,
                customTitleInput = activeCustomInput,
                effectiveNeutralTitle = effectiveTitle,
                showEmptyCustomFallbackNote = SettingsPolicy.shouldShowEmptyCustomFallbackNote(
                    selectedPreset = activePreset,
                    customInput = activeCustomInput,
                ),
                showObviousWordWarning = SettingsPolicy.containsObviousKeyword(effectiveTitle),
                selectedIconId = SettingsPolicy.normalizeIconId(config.neutralNotificationIconId),
                power4xAction = SettingsPolicy.normalizePower4xAction(config.power4xAction),
                biometricEnabled = security.biometricEnabled,
            )
        }
    }

    fun refreshOnResume() {
        val capability = safeCheckBiometricCapability()
        _uiState.update { it.copy(biometricCapability = capability) }
        refreshLicenseStatus()
    }

    private fun refreshLicenseStatus() {
        licenseVerifyJob?.cancel()
        licenseVerifyJob = viewModelScope.launch {
            val status = runCatching { verifyPersistedLicense() }
                .getOrElse { LicenseStatus.Unlicensed("") }
            val badgeState = SettingsPolicy.resolveLicenseBadgeState(status)
            val tier = (status as? LicenseStatus.Licensed)?.tierCode?.trim().orEmpty()
            _uiState.update { current ->
                current.copy(
                    licenseBadgeState = badgeState,
                    licenseTierCode = if (badgeState == LicenseBadgeState.VERIFIED) tier else "",
                )
            }
        }
    }

    fun selectNeutralTitlePreset(preset: NeutralTitlePreset) {
        if (preset == NeutralTitlePreset.CUSTOM) {
            customModeSelected = true
            val effective = SettingsPolicy.resolveEffectiveTitle(customDraftInput)
            _uiState.update { current ->
                current.copy(
                    selectedPreset = NeutralTitlePreset.CUSTOM,
                    customTitleInput = customDraftInput,
                    effectiveNeutralTitle = effective,
                    showEmptyCustomFallbackNote = SettingsPolicy.shouldShowEmptyCustomFallbackNote(
                        selectedPreset = NeutralTitlePreset.CUSTOM,
                        customInput = customDraftInput,
                    ),
                    showObviousWordWarning = SettingsPolicy.containsObviousKeyword(effective),
                )
            }
            persistNeutralTitle(effectiveTitle = effective, debounce = false)
            return
        }

        customModeSelected = false
        val targetTitle = preset.persistedValue ?: SettingsPolicy.DEFAULT_NEUTRAL_TITLE
        _uiState.update { current ->
            current.copy(
                selectedPreset = preset,
                effectiveNeutralTitle = targetTitle,
                showEmptyCustomFallbackNote = false,
                showObviousWordWarning = SettingsPolicy.containsObviousKeyword(targetTitle),
            )
        }
        persistNeutralTitle(effectiveTitle = targetTitle, debounce = false)
    }

    fun onCustomNeutralTitleChanged(rawInput: String) {
        customModeSelected = true
        val sanitized = SettingsPolicy.sanitizeCustomTitleInput(rawInput)
        customDraftInput = sanitized
        val effective = SettingsPolicy.resolveEffectiveTitle(sanitized)
        _uiState.update { current ->
            current.copy(
                selectedPreset = NeutralTitlePreset.CUSTOM,
                customTitleInput = sanitized,
                effectiveNeutralTitle = effective,
                showEmptyCustomFallbackNote = SettingsPolicy.shouldShowEmptyCustomFallbackNote(
                    selectedPreset = NeutralTitlePreset.CUSTOM,
                    customInput = sanitized,
                ),
                showObviousWordWarning = SettingsPolicy.containsObviousKeyword(effective),
            )
        }
        persistNeutralTitle(effectiveTitle = effective, debounce = true)
    }

    private fun persistNeutralTitle(
        effectiveTitle: String,
        debounce: Boolean,
    ) {
        neutralTitlePersistJob?.cancel()
        neutralTitlePersistJob = viewModelScope.launch {
            if (debounce && !unitTestMode) {
                delay(TITLE_PERSIST_DEBOUNCE_MS)
            }
            val saved = runCatching {
                configPreferencesRepo.update { prefs ->
                    prefs.copy(neutralNotificationTitle = effectiveTitle)
                }
            }.isSuccess
            if (!saved) {
                _feedback.tryEmit(SettingsFeedback.PreferenceSaveFailed)
            }
        }
    }

    fun selectNeutralIcon(iconId: Int) {
        val normalized = SettingsPolicy.normalizeIconId(iconId)
        _uiState.update { it.copy(selectedIconId = normalized) }
        viewModelScope.launch {
            val saved = runCatching {
                configPreferencesRepo.update { prefs ->
                    prefs.copy(neutralNotificationIconId = normalized)
                }
            }.isSuccess
            if (!saved) {
                _feedback.tryEmit(SettingsFeedback.PreferenceSaveFailed)
            }
        }
    }

    fun selectPower4xAction(option: Power4xActionOption) {
        if (!flavorCapabilities.supportsPowerTrigger) {
            return
        }
        _uiState.update { it.copy(power4xAction = option) }
        viewModelScope.launch {
            val saved = runCatching {
                configPreferencesRepo.update { prefs ->
                    prefs.copy(power4xAction = option.persistedToken)
                }
            }.isSuccess
            if (!saved) {
                _feedback.tryEmit(SettingsFeedback.PreferenceSaveFailed)
            }
        }
    }

    fun requestPinQuickRecordShortcut(context: Context) {
        val requested = runCatching {
            shortcutGateway.requestPinQuickRecordShortcut(context)
        }.getOrDefault(false)
        _feedback.tryEmit(
            if (requested) {
                SettingsFeedback.ShortcutPinRequested
            } else {
                SettingsFeedback.ShortcutPinUnsupported
            },
        )
    }

    fun requestPinSosShortcut(context: Context) {
        if (!flavorCapabilities.isDirectFlavor) return
        val requested = runCatching {
            shortcutGateway.requestPinSosShortcut(context)
        }.getOrDefault(false)
        _feedback.tryEmit(
            if (requested) {
                SettingsFeedback.ShortcutPinRequested
            } else {
                SettingsFeedback.ShortcutPinUnsupported
            },
        )
    }

    fun onBiometricToggleRequested(requestedEnabled: Boolean) {
        val capability = safeCheckBiometricCapability()
        _uiState.update { it.copy(biometricCapability = capability) }

        when (SettingsPolicy.evaluateBiometricToggle(requestedEnabled, capability)) {
            BiometricToggleAction.DISABLE_IMMEDIATELY -> {
                _uiState.update { it.copy(awaitingBiometricVerification = false) }
                viewModelScope.launch {
                    val saved = runCatching {
                        securityPreferencesRepo.setBiometricEnabled(false)
                    }.isSuccess
                    if (saved) {
                        _feedback.tryEmit(SettingsFeedback.BiometricDisabled)
                    } else {
                        _feedback.tryEmit(SettingsFeedback.PreferenceSaveFailed)
                    }
                }
            }

            BiometricToggleAction.REQUIRE_BIOMETRIC_VERIFICATION -> {
                if (_uiState.value.awaitingBiometricVerification) return
                _uiState.update { it.copy(awaitingBiometricVerification = true) }
                _biometricPromptRequests.trySend(Unit)
            }

            BiometricToggleAction.BLOCK_NONE_ENROLLED -> {
                _uiState.update { it.copy(awaitingBiometricVerification = false) }
                _feedback.tryEmit(SettingsFeedback.BiometricNoneEnrolled)
            }

            BiometricToggleAction.BLOCK_UNAVAILABLE -> {
                _uiState.update { it.copy(awaitingBiometricVerification = false) }
                _feedback.tryEmit(SettingsFeedback.BiometricUnavailable)
            }
        }
    }

    fun onBiometricVerificationResult(result: BiometricAuthResult) {
        if (!_uiState.value.awaitingBiometricVerification) return
        _uiState.update { it.copy(awaitingBiometricVerification = false) }

        when (result) {
            BiometricAuthResult.Succeeded -> {
                viewModelScope.launch {
                    val saved = runCatching {
                        securityPreferencesRepo.setBiometricEnabled(true)
                    }.isSuccess
                    if (saved) {
                        _feedback.tryEmit(SettingsFeedback.BiometricEnabled)
                    } else {
                        _feedback.tryEmit(SettingsFeedback.PreferenceSaveFailed)
                    }
                }
            }

            BiometricAuthResult.FallbackToPin -> {
                _feedback.tryEmit(SettingsFeedback.BiometricVerificationCanceled)
            }

            is BiometricAuthResult.Failed -> {
                _feedback.tryEmit(SettingsFeedback.BiometricVerificationFailed(result.message))
            }
        }
    }

    fun onBiometricPromptUnavailable() {
        if (!_uiState.value.awaitingBiometricVerification) return
        _uiState.update { it.copy(awaitingBiometricVerification = false) }
        _feedback.tryEmit(SettingsFeedback.BiometricUnavailable)
    }

    fun buildDiagnosticsReport(deviceSummary: String): String =
        FieldDiagnosticPolicy.formatShareableReport(
            entries = _uiState.value.diagnosticEntries,
            deviceSummary = deviceSummary,
        )

    fun onDiagnosticsOpened() {
        fieldDiagnosticStore?.markAllSeen()
    }

    fun onDiagnosticsCopied() {
        _feedback.tryEmit(SettingsFeedback.DiagnosticsCopied)
    }

    fun clearDiagnostics() {
        fieldDiagnosticStore?.clearAll()
        _feedback.tryEmit(SettingsFeedback.DiagnosticsCleared)
    }

    private fun safeCheckBiometricCapability(): BiometricCapability =
        runCatching { biometricCapabilityProvider.checkCapability() }
            .getOrDefault(BiometricCapability.UNAVAILABLE)

    private object NoOpShortcutGatewayForTests : ShortcutGateway {
        override fun syncDynamicShortcuts(context: Context) = Unit
        override fun isPinShortcutSupported(context: Context): Boolean = false
        override fun requestPinQuickRecordShortcut(context: Context): Boolean = false
        override fun requestPinSosShortcut(context: Context): Boolean = false
    }

    companion object {
        private const val MAX_DATASTORE_RETRIES = 3L
        private const val RETRY_BACKOFF_MS = 150L
        private const val TITLE_PERSIST_DEBOUNCE_MS = 150L
    }
}
