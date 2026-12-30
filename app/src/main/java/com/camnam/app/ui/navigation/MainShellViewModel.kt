package com.camnam.app.ui.navigation

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * First-launch destination resolution gate latched once resolved so mid-session preference
 * writes never reset the active `NavHost` back stack.
 */
sealed interface StartGateState {
    data object Loading : StartGateState
    data class Ready(val startRoute: CamNamRoute) : StartGateState
}

/**
 * Immutable UI state consumed by `MainShell`.
 */
data class MainShellUiState(
    val startGate: StartGateState = StartGateState.Loading,
    val banners: GlobalBannersState = GlobalBannersState(),
    val neutralAppTitle: String = "",
    val readinessLevel: ReadinessBadgeLevel = ReadinessBadgeLevel.WARNING,
    val isDirectFlavor: Boolean = false,
    val activeSosCountdownSessionId: String? = null,
    val activeSosActiveSessionId: String? = null,
    val activeChargerAlarmTriggeredAtElapsedMs: Long? = null,
)

/**
 * Shared ViewModel backing `MainShell`:
 * - Resolves and latches the persisted start-destination gate (`onboardingCompleted` + `hasVaultPin`).
 * - Projects `SafetyCoordinator.snapshot` + persisted Safe Simulation flag into global banners.
 * - Routes all global banner actions strictly through `SafetyCoordinator.dispatch(...)`.
 */
@HiltViewModel
class MainShellViewModel internal constructor(
    configPreferencesRepo: ConfigPreferencesRepo,
    securityPreferencesRepo: SecurityPreferencesRepo,
    private val safetyCoordinator: SafetyCoordinator,
    capabilities: FlavorCapabilities,
    val flavorNavContributor: FlavorNavContributor,
    private val readinessSummaryProvider: ReadinessSummaryProvider,
    private val elapsedClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        configPreferencesRepo: ConfigPreferencesRepo,
        securityPreferencesRepo: SecurityPreferencesRepo,
        safetyCoordinator: SafetyCoordinator,
        capabilities: FlavorCapabilities,
        flavorNavContributor: FlavorNavContributor,
        readinessSummaryProvider: ReadinessSummaryProvider,
    ) : this(
        configPreferencesRepo = configPreferencesRepo,
        securityPreferencesRepo = securityPreferencesRepo,
        safetyCoordinator = safetyCoordinator,
        capabilities = capabilities,
        flavorNavContributor = flavorNavContributor,
        readinessSummaryProvider = readinessSummaryProvider,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    @Volatile
    private var latestConfigPrefs: ConfigPreferences = ConfigPreferences()

    private val _uiState = MutableStateFlow(
        MainShellUiState(
            readinessLevel = runCatching { readinessSummaryProvider.evaluateBaselineReadiness() }
                .getOrDefault(ReadinessBadgeLevel.WARNING),
            isDirectFlavor = capabilities.isDirectFlavor,
        ),
    )
    val uiState: StateFlow<MainShellUiState> = _uiState.asStateFlow()

    init {
        val safeConfigFlow = configPreferencesRepo.data.catch {
            // Fail-closed: preserve Safe Simulation indicator on transient DataStore/Keystore read error.
            emit(ConfigPreferences(safeSimulationModeEnabled = true))
        }
        val safeSecurityFlow = securityPreferencesRepo.data.catch { emit(SecurityPreferences()) }
        viewModelScope.launch {
            combine(
                safeConfigFlow,
                safeSecurityFlow,
                safetyCoordinator.snapshot,
            ) { configPrefs, securityPrefs, snapshot ->
                Triple(configPrefs, securityPrefs, snapshot)
            }.collect { (configPrefs, securityPrefs, snapshot: SafetySnapshot) ->
                latestConfigPrefs = configPrefs
                val state = snapshot.state
                val readinessLevel = runCatching {
                    readinessSummaryProvider.evaluateReadiness(configPrefs)
                }.getOrDefault(ReadinessBadgeLevel.WARNING)
                _uiState.update { current ->
                    val latchedStartGate = when (current.startGate) {
                        StartGateState.Loading -> StartGateState.Ready(
                            startRoute = MainShellPolicy.resolveStartDestination(
                                onboardingCompleted = configPrefs.onboardingCompleted,
                                hasVaultPin = securityPrefs.hasVaultPin,
                            ),
                        )
                        is StartGateState.Ready -> current.startGate
                    }
                    current.copy(
                        startGate = latchedStartGate,
                        banners = MainShellPolicy.evaluateGlobalBanners(
                            snapshot = snapshot,
                            persistedSimulationEnabled = configPrefs.safeSimulationModeEnabled,
                        ),
                        neutralAppTitle = configPrefs.neutralNotificationTitle.trim(),
                        readinessLevel = readinessLevel,
                        activeSosCountdownSessionId = (state as? com.camnam.app.coordinator.SafetyState.SosCountdown)?.sessionId,
                        activeSosActiveSessionId = (state as? com.camnam.app.coordinator.SafetyState.SosActive)?.sessionId,
                        activeChargerAlarmTriggeredAtElapsedMs = (state as? com.camnam.app.coordinator.SafetyState.ChargerAlarm)?.triggeredAtElapsedMs,
                    )
                }
            }
        }
    }

    fun refreshReadiness() {
        val level = runCatching { readinessSummaryProvider.evaluateReadiness(latestConfigPrefs) }
            .getOrDefault(ReadinessBadgeLevel.WARNING)
        _uiState.update { it.copy(readinessLevel = level) }
    }

    fun stopStealthRecording() {
        safetyCoordinator.dispatch(SafetyEvent.UiStopStealthRecord(elapsedClockMs()))
    }

    fun cancelSosCountdown() {
        safetyCoordinator.dispatch(SafetyEvent.UiCancelSosCountdown(elapsedClockMs()))
    }

    fun triggerSafeStop() {
        safetyCoordinator.dispatch(SafetyEvent.UiSafeStop(elapsedClockMs()))
    }

    fun stopManualSiren() {
        safetyCoordinator.dispatch(SafetyEvent.UiStopManualSiren(elapsedClockMs()))
    }

    fun confirmSafetyTimerSafe() {
        safetyCoordinator.dispatch(SafetyEvent.UiCancelSafetyTimer(elapsedClockMs()))
    }

    fun dismissHealthNotice() {
        safetyCoordinator.dispatch(SafetyEvent.UiDismissHealthNotice(elapsedClockMs()))
    }

    fun currentElapsedMs(): Long = elapsedClockMs()
}
