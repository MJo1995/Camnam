package com.camnam.app.ui.antitheft

import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.RuntimeStatePreferences
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.SimMonitorGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface AntiTheftUiEvent {
    data object SmsKeywordSaved : AntiTheftUiEvent
    data object LaunchDeviceAdminActivation : AntiTheftUiEvent
    data object DeviceAdminDeactivated : AntiTheftUiEvent
    data object DeviceAdminDeactivateFailed : AntiTheftUiEvent
    data class SimsTrusted(val count: Int) : AntiTheftUiEvent
    data object SimsNoneDetected : AntiTheftUiEvent
}

private data class AntiTheftLocalState(
    val keywordDraft: String = "",
    val keywordEdited: Boolean = false,
    val keywordVisible: Boolean = false,
    val keywordError: SmsKeywordValidationError? = null,
    val isPluggedIn: Boolean = false,
    val isDeviceAdminActive: Boolean = false,
    val isRemoteGpsAvailable: Boolean = false,
    val manualSirenWithTorch: Boolean = true,
    val isTrustingSims: Boolean = false,
    val showDisableAdminDialog: Boolean = false,
    val pendingEnableIntruderAlert: Boolean = false,
)

data class AntiTheftUiState(
    // Flavor capability gates (strictly false in play)
    val supportsSms: Boolean = false,
    val supportsDeviceAdmin: Boolean = false,
    val supportsSimMonitor: Boolean = false,
    val supportsShizuku: Boolean = false,
    val supportsBatteryAlerts: Boolean = false,
    // Section 1 — Remote SMS Control (direct only)
    val smsKeywordInput: String = "",
    val smsKeywordVisible: Boolean = false,
    val smsKeywordError: SmsKeywordValidationError? = null,
    val isSmsCommandsActive: Boolean = false,
    val hasUnsavedKeywordChanges: Boolean = false,
    // Section 2 — Autonomous Defenses (direct only)
    val intruderAlertEnabled: Boolean = false,
    val isDeviceAdminActive: Boolean = false,
    val simChangeAlertEnabled: Boolean = false,
    val trustedSims: List<TrustedSimDisplay> = emptyList(),
    val isTrustingSims: Boolean = false,
    val isRemoteGpsAvailable: Boolean = false,
    val lowBatteryAlertEnabled: Boolean = false,
    val lowBatteryThresholdPct: Int = 10,
    val safeChargingReassuranceEnabled: Boolean = false,
    val showDisableAdminDialog: Boolean = false,
    // Section 3 — Standalone Protections (direct & play shared)
    val isPluggedIn: Boolean = false,
    val isChargerAlarmArmed: Boolean = false,
    val chargerAlarmBlockReason: ChargerAlarmBlockReason = ChargerAlarmBlockReason.CONNECT_CHARGER_FIRST,
    val canInteractWithChargerAlarm: Boolean = false,
    val isManualSirenActive: Boolean = false,
    val manualSirenWithTorch: Boolean = true,
    val canToggleManualSiren: Boolean = true,
) {
    val showAutonomousDefensesSection: Boolean
        get() = supportsDeviceAdmin || supportsSimMonitor || supportsShizuku || supportsBatteryAlerts
}

/**
 * Shared Hilt ViewModel backing `S08` Anti-Theft Control Center (`src/main`, both `direct` & `play`).
 *
 * Concurrency & flavor invariants:
 * - Synchronously seeds initial UI state from `safetyCoordinator.snapshot.value` and live
 *   environment/gateway probes so frame-0 never flashes stale defaults.
 * - Zero `while(true)` loops inside `init`.
 * - Gates all `direct`-only mutations and queries behind [FlavorCapabilities] so `play` never
 *   invokes restricted actions.
 * - Routes all hardware-owning actions strictly through [SafetyCoordinator.dispatch].
 */
@HiltViewModel
class AntiTheftViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    runtimeStateRepo: RuntimeStateRepo,
    private val capabilities: FlavorCapabilities,
    private val deviceAdminGateway: DeviceAdminGateway,
    private val simMonitorGateway: SimMonitorGateway,
    private val remoteGpsGateway: RemoteGpsGateway,
    private val environmentProvider: AntiTheftEnvironmentProvider,
    private val elapsedClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        securityPreferencesRepo: SecurityPreferencesRepo,
        runtimeStateRepo: RuntimeStateRepo,
        capabilities: FlavorCapabilities,
        deviceAdminGateway: DeviceAdminGateway,
        simMonitorGateway: SimMonitorGateway,
        remoteGpsGateway: RemoteGpsGateway,
        environmentProvider: AntiTheftEnvironmentProvider,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        configPreferencesRepo = configPreferencesRepo,
        securityPreferencesRepo = securityPreferencesRepo,
        runtimeStateRepo = runtimeStateRepo,
        capabilities = capabilities,
        deviceAdminGateway = deviceAdminGateway,
        simMonitorGateway = simMonitorGateway,
        remoteGpsGateway = remoteGpsGateway,
        environmentProvider = environmentProvider,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private val _events = Channel<AntiTheftUiEvent>(capacity = Channel.BUFFERED)
    val events: Flow<AntiTheftUiEvent> = _events.receiveAsFlow()

    private val initialPluggedIn = readPluggedInSafe()
    private val initialAdminActive = readDeviceAdminActiveSafe()
    private val initialRemoteGps = readRemoteGpsAvailableSafe()
    private val initialSnapshot = safetyCoordinator.snapshot.value

    private val _localState = MutableStateFlow(
        AntiTheftLocalState(
            isPluggedIn = initialPluggedIn,
            isDeviceAdminActive = initialAdminActive,
            isRemoteGpsAvailable = initialRemoteGps,
        ),
    )

    private val _uiState = MutableStateFlow(
        buildUiState(
            safetyState = initialSnapshot.state,
            chargerAlarmArmed = initialSnapshot.telemetry.chargerAlarmArmed,
            config = ConfigPreferences(),
            security = SecurityPreferences(),
            runtime = RuntimeStatePreferences(),
            local = _localState.value,
        ),
    )
    val uiState: StateFlow<AntiTheftUiState> = _uiState.asStateFlow()

    init {
        val safeConfig = flow {
            configPreferencesRepo.data
                .catch { emit(ConfigPreferences()) }
                .collect { emit(it) }
        }
        val safeSecurity = flow {
            securityPreferencesRepo.data
                .catch { emit(SecurityPreferences()) }
                .collect { emit(it) }
        }
        val safeRuntime = flow {
            runtimeStateRepo.data
                .catch { emit(RuntimeStatePreferences()) }
                .collect { emit(it) }
        }

        viewModelScope.launch {
            combine(
                safetyCoordinator.snapshot,
                safeConfig,
                safeSecurity,
                safeRuntime,
                _localState,
            ) { snapshot, config, security, runtime, local ->
                buildUiState(
                    safetyState = snapshot.state,
                    chargerAlarmArmed = snapshot.telemetry.chargerAlarmArmed,
                    config = config,
                    security = security,
                    runtime = runtime,
                    local = local,
                )
            }.collect { next ->
                _uiState.value = next
            }
        }
    }

    fun refreshEnvironment() {
        val plugged = readPluggedInSafe()
        val adminActive = readDeviceAdminActiveSafe()
        val remoteGps = readRemoteGpsAvailableSafe()

        var shouldEnableIntruder = false
        _localState.update { current ->
            if (current.pendingEnableIntruderAlert && adminActive && capabilities.supportsDeviceAdmin) {
                shouldEnableIntruder = true
            }
            current.copy(
                isPluggedIn = plugged,
                isDeviceAdminActive = adminActive,
                isRemoteGpsAvailable = remoteGps,
                pendingEnableIntruderAlert = false,
            )
        }
        if (shouldEnableIntruder) {
            viewModelScope.launch {
                runCatching {
                    configPreferencesRepo.update { existing ->
                        existing.copy(intruderAlertEnabled = true)
                    }
                }
            }
        }
    }

    fun onPowerConnectionChanged(isPluggedIn: Boolean) {
        _localState.update { it.copy(isPluggedIn = isPluggedIn) }
    }

    // --- Section 1: Remote SMS Control (direct only) ---

    fun onSmsKeywordChanged(value: String) {
        if (!capabilities.supportsSms) return
        val error = if (value.isEmpty()) null else AntiTheftPolicy.validateSmsKeyword(value)
        _localState.update {
            it.copy(
                keywordDraft = value,
                keywordEdited = true,
                keywordError = error,
            )
        }
    }

    fun toggleSmsKeywordVisibility() {
        if (!capabilities.supportsSms) return
        _localState.update { it.copy(keywordVisible = !it.keywordVisible) }
    }

    fun saveSmsKeyword() {
        if (!capabilities.supportsSms) return
        val local = _localState.value
        val candidate = if (local.keywordEdited) local.keywordDraft else _uiState.value.smsKeywordInput
        val validationError = AntiTheftPolicy.validateSmsKeyword(candidate)
        if (validationError != null) {
            _localState.update {
                it.copy(
                    keywordDraft = candidate,
                    keywordEdited = true,
                    keywordError = validationError,
                )
            }
            return
        }
        viewModelScope.launch {
            runCatching {
                securityPreferencesRepo.setSmsSecretPin(candidate)
            }.onSuccess {
                _localState.update {
                    it.copy(
                        keywordDraft = candidate,
                        keywordEdited = false,
                        keywordError = null,
                    )
                }
                _events.trySend(AntiTheftUiEvent.SmsKeywordSaved)
            }
        }
    }

    // --- Section 2: Autonomous Defenses (direct only) ---

    fun onToggleIntruderAlert(enabled: Boolean) {
        if (!capabilities.supportsDeviceAdmin) return
        val adminActive = readDeviceAdminActiveSafe()
        _localState.update { it.copy(isDeviceAdminActive = adminActive) }

        if (enabled && !adminActive) {
            _localState.update { it.copy(pendingEnableIntruderAlert = true) }
            _events.trySend(AntiTheftUiEvent.LaunchDeviceAdminActivation)
            return
        }

        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { existing ->
                    existing.copy(intruderAlertEnabled = enabled)
                }
            }
        }
    }

    fun onToggleUninstallHardening(enabled: Boolean) {
        if (!capabilities.supportsDeviceAdmin) return
        val adminActive = readDeviceAdminActiveSafe()
        _localState.update { it.copy(isDeviceAdminActive = adminActive) }

        if (enabled) {
            if (!adminActive) {
                _events.trySend(AntiTheftUiEvent.LaunchDeviceAdminActivation)
            }
            return
        }

        if (!adminActive) return
        viewModelScope.launch {
            val intruderEnabled = _uiState.value.intruderAlertEnabled ||
                runCatching { configPreferencesRepo.current().intruderAlertEnabled }.getOrDefault(false)
            if (intruderEnabled) {
                _localState.update { it.copy(showDisableAdminDialog = true) }
            } else {
                deactivateDeviceAdminInternal()
            }
        }
    }

    fun confirmDisableDeviceAdmin() {
        if (!capabilities.supportsDeviceAdmin) return
        _localState.update { it.copy(showDisableAdminDialog = false) }
        deactivateDeviceAdminInternal()
    }

    fun dismissDisableDeviceAdminDialog() {
        _localState.update { it.copy(showDisableAdminDialog = false) }
    }

    fun createActivateAdminIntent(explanation: String): Intent? {
        if (!capabilities.supportsDeviceAdmin) return null
        return runCatching { deviceAdminGateway.createActivateAdminIntent(explanation) }.getOrNull()
    }

    fun onToggleSimChangeAlert(enabled: Boolean) {
        if (!capabilities.supportsSimMonitor) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { existing ->
                    existing.copy(simChangeAlertEnabled = enabled)
                }
            }.onSuccess {
                if (enabled) {
                    environmentProvider.startSimMonitoring()
                } else {
                    environmentProvider.stopSimMonitoring()
                }
            }
        }
    }

    fun trustCurrentSims() {
        if (!capabilities.supportsSimMonitor) return
        if (_localState.value.isTrustingSims) return
        _localState.update { it.copy(isTrustingSims = true) }
        viewModelScope.launch {
            val enrolled = runCatching { simMonitorGateway.trustCurrentSims() }
                .getOrDefault(emptyList())
            _localState.update { it.copy(isTrustingSims = false) }
            if (enrolled.isNotEmpty()) {
                _events.trySend(AntiTheftUiEvent.SimsTrusted(enrolled.size))
            } else {
                _events.trySend(AntiTheftUiEvent.SimsNoneDetected)
            }
        }
    }

    // --- Section 3: Standalone Protections (direct & play shared) ---

    fun onToggleChargerAlarm() {
        val snapshot = safetyCoordinator.snapshot.value
        val isArmed = snapshot.telemetry.chargerAlarmArmed
        val isPluggedIn = _localState.value.isPluggedIn
        if (!AntiTheftPolicy.canInteractWithChargerAlarm(snapshot.state, isArmed, isPluggedIn)) return
        if (isArmed) {
            safetyCoordinator.dispatch(SafetyEvent.UiDisarmChargerAlarm(elapsedClockMs()))
        } else {
            safetyCoordinator.dispatch(SafetyEvent.UiArmChargerAlarm(elapsedClockMs()))
        }
    }

    fun onToggleManualSirenTorch(enabled: Boolean) {
        if (safetyCoordinator.snapshot.value.state is SafetyState.ManualSiren) return
        _localState.update { it.copy(manualSirenWithTorch = enabled) }
    }

    fun onToggleManualSiren() {
        val state = safetyCoordinator.snapshot.value.state
        if (!AntiTheftPolicy.canToggleManualSiren(state)) return
        if (state is SafetyState.ManualSiren) {
            safetyCoordinator.dispatch(SafetyEvent.UiStopManualSiren(elapsedClockMs()))
        } else {
            safetyCoordinator.dispatch(
                SafetyEvent.UiStartManualSiren(
                    withTorch = _localState.value.manualSirenWithTorch,
                    elapsedMs = elapsedClockMs(),
                ),
            )
        }
    }

    private fun deactivateDeviceAdminInternal() {
        val removed = runCatching { deviceAdminGateway.removeAdmin() }.getOrDefault(false)
        val stillActive = if (removed) false else readDeviceAdminActiveSafe()
        _localState.update { it.copy(isDeviceAdminActive = stillActive) }
        if (removed || !stillActive) {
            viewModelScope.launch {
                runCatching {
                    configPreferencesRepo.update { existing ->
                        existing.copy(intruderAlertEnabled = false)
                    }
                }
            }
            _events.trySend(AntiTheftUiEvent.DeviceAdminDeactivated)
        } else {
            _events.trySend(AntiTheftUiEvent.DeviceAdminDeactivateFailed)
        }
    }

    private fun buildUiState(
        safetyState: SafetyState,
        chargerAlarmArmed: Boolean,
        config: ConfigPreferences,
        security: SecurityPreferences,
        runtime: RuntimeStatePreferences,
        local: AntiTheftLocalState,
    ): AntiTheftUiState {
        val effectiveKeywordInput = if (local.keywordEdited) local.keywordDraft else security.smsSecretPin
        val isManualSirenActive = safetyState is SafetyState.ManualSiren
        val effectiveTorch = (safetyState as? SafetyState.ManualSiren)?.torchEnabled
            ?: local.manualSirenWithTorch
        val chargerBlockReason = AntiTheftPolicy.resolveChargerAlarmBlockReason(
            safetyState = safetyState,
            isArmed = chargerAlarmArmed,
            isPluggedIn = local.isPluggedIn,
        )

        return AntiTheftUiState(
            supportsSms = capabilities.supportsSms,
            supportsDeviceAdmin = capabilities.supportsDeviceAdmin,
            supportsSimMonitor = capabilities.supportsSimMonitor,
            supportsShizuku = capabilities.supportsShizuku,
            supportsBatteryAlerts = capabilities.supportsBatteryAlerts,
            smsKeywordInput = if (capabilities.supportsSms) effectiveKeywordInput else "",
            smsKeywordVisible = capabilities.supportsSms && local.keywordVisible,
            smsKeywordError = if (capabilities.supportsSms) local.keywordError else null,
            isSmsCommandsActive = capabilities.supportsSms &&
                AntiTheftPolicy.isValidSmsKeyword(security.smsSecretPin),
            hasUnsavedKeywordChanges = capabilities.supportsSms &&
                local.keywordEdited &&
                local.keywordDraft != security.smsSecretPin,
            intruderAlertEnabled = capabilities.supportsDeviceAdmin && config.intruderAlertEnabled,
            isDeviceAdminActive = capabilities.supportsDeviceAdmin && local.isDeviceAdminActive,
            simChangeAlertEnabled = capabilities.supportsSimMonitor && config.simChangeAlertEnabled,
            trustedSims = if (capabilities.supportsSimMonitor) {
                AntiTheftPolicy.decodeTrustedSims(runtime.knownSimFingerprintsJson)
            } else {
                emptyList()
            },
            isTrustingSims = capabilities.supportsSimMonitor && local.isTrustingSims,
            isRemoteGpsAvailable = capabilities.supportsShizuku && local.isRemoteGpsAvailable,
            lowBatteryAlertEnabled = capabilities.supportsBatteryAlerts && config.lowBatteryAlertEnabled,
            lowBatteryThresholdPct = config.lowBatteryThresholdPct.coerceIn(5, 15),
            safeChargingReassuranceEnabled = capabilities.supportsBatteryAlerts &&
                config.lowBatteryAlertEnabled &&
                config.safeChargingReassuranceEnabled,
            showDisableAdminDialog = capabilities.supportsDeviceAdmin && local.showDisableAdminDialog,
            isPluggedIn = local.isPluggedIn,
            isChargerAlarmArmed = chargerAlarmArmed,
            chargerAlarmBlockReason = chargerBlockReason,
            canInteractWithChargerAlarm = chargerBlockReason == ChargerAlarmBlockReason.NONE,
            isManualSirenActive = isManualSirenActive,
            manualSirenWithTorch = effectiveTorch,
            canToggleManualSiren = AntiTheftPolicy.canToggleManualSiren(safetyState),
        )
    }

    private fun readPluggedInSafe(): Boolean =
        runCatching { environmentProvider.isDevicePluggedIn() }.getOrDefault(false)

    private fun readDeviceAdminActiveSafe(): Boolean =
        if (capabilities.supportsDeviceAdmin) {
            runCatching { deviceAdminGateway.isAdminActive() }.getOrDefault(false)
        } else {
            false
        }

    private fun readRemoteGpsAvailableSafe(): Boolean =
        if (capabilities.supportsShizuku) {
            runCatching { remoteGpsGateway.isAvailable() }.getOrDefault(false)
        } else {
            false
        }
}
