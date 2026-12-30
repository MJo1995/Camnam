package com.camnam.app.ui.simulation

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SimulationLogEntry
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SafeSimulationUiState(
    val isDirectFlavor: Boolean = false,
    val isSimulationActive: Boolean = false,
    val isToggleBusy: Boolean = false,
    val triggers: List<SimulationTriggerId> = emptyList(),
    val logEntries: List<SimulationLogEntry> = emptyList(),
    val showSmsPickerSheet: Boolean = false,
)

/**
 * ViewModel for `S11` Safe Simulation Mode & Event Log (`docs/UI_UX_SPEC.md §3 S11`).
 *
 * Enforces strict fail-closed synchronization between `ConfigPreferencesRepo` (persisted
 * encrypted DataStore checked by SMS/Call/DeviceAdmin decorators) and `SafetyCoordinator`
 * (in-memory telemetry state).
 */
@HiltViewModel
class SafeSimulationViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val simulationLogStore: SimulationLogStore,
    private val capabilities: FlavorCapabilities,
    private val deviceAdminGateway: DeviceAdminGateway,
    private val elapsedClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        simulationLogStore: SimulationLogStore,
        capabilities: FlavorCapabilities,
        deviceAdminGateway: DeviceAdminGateway,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        configPreferencesRepo = configPreferencesRepo,
        simulationLogStore = simulationLogStore,
        capabilities = capabilities,
        deviceAdminGateway = deviceAdminGateway,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private val toggleMutex = Mutex()
    private val isToggleBusy = MutableStateFlow(false)
    private val showSmsPickerSheet = MutableStateFlow(false)
    private var latestPrefs: ConfigPreferences = ConfigPreferences()
    private var autoArmedChargerForSimulation: Boolean = false

    private val _uiState = MutableStateFlow(
        SafeSimulationUiState(
            isDirectFlavor = capabilities.isDirectFlavor,
            triggers = SafeSimulationPolicy.availableTriggers(capabilities.isDirectFlavor),
        ),
    )
    val uiState: StateFlow<SafeSimulationUiState> = _uiState.asStateFlow()

    private val _feedback = MutableSharedFlow<SimulationFeedback>(extraBufferCapacity = 8)
    val feedback: SharedFlow<SimulationFeedback> = _feedback.asSharedFlow()

    init {
        viewModelScope.launch {
            val resilientPrefsFlow = configPreferencesRepo.data
                .retryWhen { _, attempt ->
                    _feedback.tryEmit(SimulationFeedback.PersistenceFailed)
                    if (attempt < MAX_DATASTORE_READ_RETRIES) {
                        delay(minOf(250L * (attempt + 1), 2_000L))
                        true
                    } else {
                        false
                    }
                }
                .catch { emit(latestPrefs) }

            combine(
                safetyCoordinator.snapshot,
                resilientPrefsFlow,
                simulationLogStore.entries,
                isToggleBusy,
                showSmsPickerSheet,
            ) { snapshot, prefs, entries, busy, sheetVisible ->
                latestPrefs = prefs
                val fullyActive = SafeSimulationPolicy.isSimulationFullyActive(
                    coordinatorEnabled = snapshot.telemetry.safeSimulationEnabled,
                    persistedEnabled = prefs.safeSimulationModeEnabled,
                )
                if (!fullyActive && sheetVisible) {
                    showSmsPickerSheet.value = false
                }
                SafeSimulationUiState(
                    isDirectFlavor = capabilities.isDirectFlavor,
                    isSimulationActive = fullyActive,
                    isToggleBusy = busy,
                    triggers = SafeSimulationPolicy.availableTriggers(capabilities.isDirectFlavor),
                    logEntries = entries,
                    showSmsPickerSheet = fullyActive && sheetVisible,
                )
            }.collect { state ->
                _uiState.value = state
            }
        }
    }

    /**
     * Fail-closed Safe Simulation Mode toggle:
     * - Turning ON: persists `safeSimulationModeEnabled = true` in encrypted DataStore FIRST,
     *   then dispatches `UiSetSafeSimulationMode(true)` to `SafetyCoordinator`.
     * - Turning OFF: persists `safeSimulationModeEnabled = false` FIRST (preventing split-brain
     *   where UI/coordinator report OFF while decorators remain ON), then dispatches
     *   `UiSetSafeSimulationMode(false)` and cleans up any test-only auto-armed charger alarm.
     */
    fun setSafeSimulationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            toggleMutex.withLock {
                isToggleBusy.value = true
                try {
                    if (enabled) {
                        val persisted = try {
                            configPreferencesRepo.setSafeSimulationMode(true)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            _feedback.tryEmit(SimulationFeedback.PersistenceFailed)
                            return@withLock
                        }
                        latestPrefs = persisted
                        safetyCoordinator.dispatch(
                            SafetyEvent.UiSetSafeSimulationMode(
                                enabled = true,
                                elapsedMs = elapsedClockMs(),
                            ),
                        )
                    } else {
                        showSmsPickerSheet.value = false
                        val persisted = try {
                            configPreferencesRepo.setSafeSimulationMode(false)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            _feedback.tryEmit(SimulationFeedback.PersistenceFailed)
                            return@withLock
                        }
                        latestPrefs = persisted
                        val now = elapsedClockMs()
                        safetyCoordinator.dispatch(
                            SafetyEvent.UiSetSafeSimulationMode(
                                enabled = false,
                                elapsedMs = now,
                            ),
                        )
                        val currentSnap = safetyCoordinator.snapshot.value
                        if (autoArmedChargerForSimulation) {
                            autoArmedChargerForSimulation = false
                            if (currentSnap.telemetry.chargerAlarmArmed &&
                                currentSnap.state !is SafetyState.ChargerAlarm
                            ) {
                                safetyCoordinator.dispatch(
                                    SafetyEvent.UiDisarmChargerAlarm(elapsedMs = now),
                                )
                            }
                        }
                    }
                } finally {
                    isToggleBusy.value = false
                }
            }
        }
    }

    fun onTriggerClicked(triggerId: SimulationTriggerId) {
        val snapshot = safetyCoordinator.snapshot.value
        val plan = SafeSimulationPolicy.planTrigger(
            triggerId = triggerId,
            isDirectFlavor = capabilities.isDirectFlavor,
            snapshot = snapshot,
            persistedSimulationEnabled = latestPrefs.safeSimulationModeEnabled,
            power4xAction = latestPrefs.power4xAction,
            lowBatteryThresholdPct = latestPrefs.lowBatteryThresholdPct,
            isDeviceAdminActive = capabilities.supportsDeviceAdmin && deviceAdminGateway.isAdminActive(),
            nowElapsedMs = elapsedClockMs(),
        )
        if (triggerId == SimulationTriggerId.CHARGER_UNPLUG_ALARM &&
            plan is TriggerDispatchPlan.Dispatch &&
            plan.events.any { it is SafetyEvent.UiArmChargerAlarm }
        ) {
            autoArmedChargerForSimulation = true
        }
        executePlan(plan)
    }

    fun onSmsCommandSelected(command: SimulatedSmsCommand) {
        showSmsPickerSheet.value = false
        val snapshot = safetyCoordinator.snapshot.value
        val plan = SafeSimulationPolicy.planSmsCommand(
            command = command,
            isDirectFlavor = capabilities.isDirectFlavor,
            snapshot = snapshot,
            persistedSimulationEnabled = latestPrefs.safeSimulationModeEnabled,
            nowElapsedMs = elapsedClockMs(),
        )
        executePlan(plan)
    }

    fun dismissSmsPickerSheet() {
        showSmsPickerSheet.value = false
    }

    fun clearLog() {
        simulationLogStore.clear()
        _feedback.tryEmit(SimulationFeedback.LogCleared)
    }

    private fun executePlan(plan: TriggerDispatchPlan) {
        when (plan) {
            is TriggerDispatchPlan.Dispatch -> {
                for (event in plan.events) {
                    safetyCoordinator.dispatch(event)
                }
                _feedback.tryEmit(plan.feedback)
            }

            TriggerDispatchPlan.OpenSmsCommandPicker -> {
                showSmsPickerSheet.value = true
            }

            is TriggerDispatchPlan.Blocked -> {
                _feedback.tryEmit(plan.feedback)
            }
        }
    }

    companion object {
        private const val MAX_DATASTORE_READ_RETRIES = 5L
    }
}
