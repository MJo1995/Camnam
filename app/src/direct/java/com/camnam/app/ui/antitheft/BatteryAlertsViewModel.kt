package com.camnam.app.ui.antitheft

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.RuntimeStatePreferences
import com.camnam.app.data.RuntimeStateRepo
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private data class BatteryAlertsLocalState(
    val hasSendSmsPermission: Boolean = true,
    val sliderPreviewPct: Int? = null,
)

data class BatteryAlertsUiState(
    val lowBatteryAlertEnabled: Boolean = false,
    val thresholdPct: Int = BatteryAlertsPolicy.DEFAULT_THRESHOLD_PCT,
    val safeChargingReassuranceEnabled: Boolean = false,
    val safeChargingSwitchEnabled: Boolean = false,
    val lowBatteryAlertSentLatch: Boolean = false,
    val emergencyContactsCount: Int = 0,
    val contactsLoaded: Boolean = false,
    val showZeroContactsWarning: Boolean = false,
    val hasSendSmsPermission: Boolean = true,
)

/**
 * Direct-flavor Hilt ViewModel backing `S09` Battery & Safe-Charging Alerts (`src/direct` only).
 *
 * Concurrency & battery invariants:
 * - Synchronously seeds initial UI state from `safetyCoordinator.snapshot.value` and live
 *   `SEND_SMS` permission check so frame-0 never flashes stale defaults.
 * - Guards `showZeroContactsWarning` behind `contactsLoaded` so cold-open never falsely flashes.
 * - Performs all `ConfigPreferencesRepo` mutations atomically inside `.update { existing -> ... }`.
 * - Serializes `onToggleLowBatteryAlert` persistence + `BatteryAlertGateway.register()` /
 *   `unregister()` via [toggleMutex] so rapid toggles can never desynchronize receiver state
 *   from DataStore.
 */
@HiltViewModel
class BatteryAlertsViewModel @Inject constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    runtimeStateRepo: RuntimeStateRepo,
    private val environmentProvider: BatteryAlertsEnvironmentProvider,
) : ViewModel() {

    private val initialSnapshot = safetyCoordinator.snapshot.value
    private val initialHasSendSms = readSendSmsSafe()
    private val toggleMutex = Mutex()

    private val _localState = MutableStateFlow(
        BatteryAlertsLocalState(hasSendSmsPermission = initialHasSendSms),
    )

    private val _uiState = MutableStateFlow(
        BatteryAlertsUiState(
            lowBatteryAlertSentLatch = initialSnapshot.telemetry.lowBatteryAlertSentLatch,
            hasSendSmsPermission = initialHasSendSms,
        ),
    )
    val uiState: StateFlow<BatteryAlertsUiState> = _uiState.asStateFlow()

    init {
        val safeConfig = flow<ConfigPreferences?> {
            var lastKnown: ConfigPreferences? = null
            configPreferencesRepo.data
                .catch { emit(lastKnown) }
                .collect { value ->
                    lastKnown = value
                    emit(value)
                }
        }
        val safeRuntime = flow {
            var lastKnown = RuntimeStatePreferences()
            runtimeStateRepo.data
                .catch { emit(lastKnown) }
                .collect { value ->
                    lastKnown = value
                    emit(value)
                }
        }

        viewModelScope.launch {
            combine(
                safetyCoordinator.snapshot,
                safeConfig,
                safeRuntime,
                _localState,
            ) { snapshot, config, runtime, local ->
                val contactsLoaded = config != null
                val contactsCount = config?.emergencyContacts()?.size ?: 0
                val lowBatteryEnabled = config?.lowBatteryAlertEnabled ?: false
                val persistedThreshold = BatteryAlertsPolicy.clampThresholdPct(
                    config?.lowBatteryThresholdPct ?: BatteryAlertsPolicy.DEFAULT_THRESHOLD_PCT,
                )
                val displayThreshold = local.sliderPreviewPct ?: persistedThreshold
                val safeChargingEffective = BatteryAlertsPolicy.effectiveSafeChargingChecked(
                    lowBatteryAlertEnabled = lowBatteryEnabled,
                    safeChargingReassuranceEnabled = config?.safeChargingReassuranceEnabled ?: false,
                )
                val latchActive = BatteryAlertsPolicy.resolveLowBatteryLatch(
                    coordinatorRevision = snapshot.revision,
                    coordinatorLatch = snapshot.telemetry.lowBatteryAlertSentLatch,
                    persistedLatch = runtime.lowBatteryAlertSentLatch,
                )

                BatteryAlertsUiState(
                    lowBatteryAlertEnabled = lowBatteryEnabled,
                    thresholdPct = displayThreshold,
                    safeChargingReassuranceEnabled = safeChargingEffective,
                    safeChargingSwitchEnabled = BatteryAlertsPolicy.isSafeChargingSwitchEnabled(
                        lowBatteryEnabled,
                    ),
                    lowBatteryAlertSentLatch = latchActive,
                    emergencyContactsCount = contactsCount,
                    contactsLoaded = contactsLoaded,
                    showZeroContactsWarning = BatteryAlertsPolicy.shouldShowZeroContactsWarning(
                        contactsLoaded = contactsLoaded,
                        emergencyContactsCount = contactsCount,
                    ),
                    hasSendSmsPermission = local.hasSendSmsPermission,
                )
            }.collect { next ->
                _uiState.value = next
            }
        }
    }

    fun refreshPermissions() {
        val granted = readSendSmsSafe()
        _localState.update { it.copy(hasSendSmsPermission = granted) }
    }

    fun onToggleLowBatteryAlert(enabled: Boolean) {
        viewModelScope.launch {
            toggleMutex.withLock {
                runCatching {
                    configPreferencesRepo.update { existing ->
                        existing.copy(lowBatteryAlertEnabled = enabled)
                    }
                }.onSuccess {
                    if (enabled) {
                        environmentProvider.registerBatteryAlerts()
                    } else {
                        environmentProvider.unregisterBatteryAlerts()
                    }
                }
            }
        }
    }

    fun onThresholdPreview(rawPct: Int) {
        val clamped = BatteryAlertsPolicy.clampThresholdPct(rawPct)
        _localState.update { it.copy(sliderPreviewPct = clamped) }
    }

    /**
     * Persists the selected low-battery threshold. Passing `null` commits the latest previewed
     * slider value from `_localState`, preventing stale-composition commits when `onValueChange`
     * and `onValueChangeFinished` fire in the same UI frame. Always clears `sliderPreviewPct` on
     * both success and failure (unless a newer preview superseded it) so a failed write never
     * leaves a phantom threshold stuck in the UI.
     */
    fun onThresholdCommitted(rawPct: Int? = null) {
        val target = rawPct ?: _localState.value.sliderPreviewPct ?: return
        val clamped = BatteryAlertsPolicy.clampThresholdPct(target)
        _localState.update { it.copy(sliderPreviewPct = clamped) }
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { existing ->
                    existing.copy(lowBatteryThresholdPct = clamped)
                }
            }.also {
                _localState.update { current ->
                    if (current.sliderPreviewPct == clamped) {
                        current.copy(sliderPreviewPct = null)
                    } else {
                        current
                    }
                }
            }
        }
    }

    fun onToggleSafeChargingReassurance(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { existing ->
                    if (!existing.lowBatteryAlertEnabled) {
                        existing
                    } else {
                        existing.copy(safeChargingReassuranceEnabled = enabled)
                    }
                }
            }
        }
    }

    private fun readSendSmsSafe(): Boolean =
        runCatching { environmentProvider.hasSendSmsPermission() }.getOrDefault(false)
}
