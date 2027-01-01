package com.camnam.app.ui.navigation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.FieldDiagnosticEntry
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.widget.ShortcutPolicy
import com.camnam.app.widget.ShortcutResolution
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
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
 * One-shot navigation events emitted to `MainShell` (e.g., from launcher pinned/dynamic shortcuts).
 */
sealed interface MainShellOneShotEvent {
    data object OpenRecordDashboard : MainShellOneShotEvent
    data object OpenSosDashboard : MainShellOneShotEvent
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
 * - Routes all global banner & shortcut actions strictly through `SafetyCoordinator.dispatch(...)`.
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
    private val hasCameraPermission: () -> Boolean = { false },
    private val awaitReconciled: suspend () -> Unit = {},
    private val fieldDiagnosticStore: FieldDiagnosticStore? = null,
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        configPreferencesRepo: ConfigPreferencesRepo,
        securityPreferencesRepo: SecurityPreferencesRepo,
        safetyCoordinator: SafetyCoordinator,
        capabilities: FlavorCapabilities,
        flavorNavContributor: FlavorNavContributor,
        readinessSummaryProvider: ReadinessSummaryProvider,
        bootReconcileOrchestrator: BootReconcileOrchestrator,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        configPreferencesRepo = configPreferencesRepo,
        securityPreferencesRepo = securityPreferencesRepo,
        safetyCoordinator = safetyCoordinator,
        capabilities = capabilities,
        flavorNavContributor = flavorNavContributor,
        readinessSummaryProvider = readinessSummaryProvider,
        elapsedClockMs = SystemClock::elapsedRealtime,
        hasCameraPermission = { checkCameraPermission(appContext) },
        awaitReconciled = {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Bounded best-effort reconciliation before shortcut dispatch.
            }
        },
        fieldDiagnosticStore = fieldDiagnosticStore,
    )

    @Volatile
    private var latestConfigPrefs: ConfigPreferences = ConfigPreferences()

    @Volatile
    private var latestSecurityPrefs: SecurityPreferences = SecurityPreferences()

    @Volatile
    private var prefsLoaded: Boolean = false

    private var pendingShortcutTarget: String? = null

    private val _uiState = MutableStateFlow(
        MainShellUiState(
            readinessLevel = runCatching { readinessSummaryProvider.evaluateBaselineReadiness() }
                .getOrDefault(ReadinessBadgeLevel.WARNING),
            isDirectFlavor = capabilities.isDirectFlavor,
        ),
    )
    val uiState: StateFlow<MainShellUiState> = _uiState.asStateFlow()

    private val _oneShotEvents = Channel<MainShellOneShotEvent>(Channel.BUFFERED)
    val oneShotEvents: Flow<MainShellOneShotEvent> = _oneShotEvents.receiveAsFlow()

    init {
        val safeConfigFlow = configPreferencesRepo.data.catch {
            // Fail-closed: preserve Safe Simulation indicator on transient DataStore/Keystore read error.
            emit(ConfigPreferences(safeSimulationModeEnabled = true))
        }
        val safeSecurityFlow = securityPreferencesRepo.data.catch { emit(SecurityPreferences()) }
        val diagnosticBannerFlow: Flow<FieldDiagnosticEntry?> =
            fieldDiagnosticStore?.latestUnseenBannerEntry?.catch { emit(null) } ?: flowOf(null)
        viewModelScope.launch {
            combine(
                safeConfigFlow,
                safeSecurityFlow,
                safetyCoordinator.snapshot,
                diagnosticBannerFlow,
            ) { configPrefs, securityPrefs, snapshot, unseenDiagnostic ->
                ShellInputs(configPrefs, securityPrefs, snapshot, unseenDiagnostic)
            }.collect { (configPrefs, securityPrefs, snapshot, unseenDiagnostic) ->
                latestConfigPrefs = configPrefs
                latestSecurityPrefs = securityPrefs
                prefsLoaded = true
                val state = snapshot.state
                val readinessLevel = runCatching {
                    readinessSummaryProvider.evaluateReadiness(configPrefs)
                }.getOrDefault(ReadinessBadgeLevel.WARNING)
                val baseBanners = MainShellPolicy.evaluateGlobalBanners(
                    snapshot = snapshot,
                    persistedSimulationEnabled = configPrefs.safeSimulationModeEnabled,
                )
                val resolvedBanners = if (baseBanners.healthNotice == null && unseenDiagnostic != null) {
                    baseBanners.copy(
                        healthNotice = HealthNoticeBanner.DiagnosticAlert(
                            tag = unseenDiagnostic.tag,
                            exceptionClass = unseenDiagnostic.exceptionClass,
                        ),
                    )
                } else {
                    baseBanners
                }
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
                        banners = resolvedBanners,
                        neutralAppTitle = configPrefs.neutralNotificationTitle.trim(),
                        readinessLevel = readinessLevel,
                        activeSosCountdownSessionId = (state as? com.camnam.app.coordinator.SafetyState.SosCountdown)?.sessionId,
                        activeSosActiveSessionId = (state as? com.camnam.app.coordinator.SafetyState.SosActive)?.sessionId,
                        activeChargerAlarmTriggeredAtElapsedMs = (state as? com.camnam.app.coordinator.SafetyState.ChargerAlarm)?.triggeredAtElapsedMs,
                    )
                }
                tryConsumePendingShortcut()
            }
        }
    }

    fun onShortcutTargetReceived(target: String?) {
        val cleaned = target?.trim()?.takeIf { it.isNotEmpty() } ?: return
        pendingShortcutTarget = cleaned
        tryConsumePendingShortcut()
    }

    private fun tryConsumePendingShortcut() {
        if (!prefsLoaded || _uiState.value.startGate !is StartGateState.Ready) return
        val target = pendingShortcutTarget ?: return
        // Clear immediately so configuration changes or subsequent emissions never replay.
        pendingShortcutTarget = null

        val resolution = ShortcutPolicy.resolveTarget(
            target = target,
            isDirectFlavor = _uiState.value.isDirectFlavor,
            onboardingCompleted = latestConfigPrefs.onboardingCompleted,
            hasVaultPin = latestSecurityPrefs.hasVaultPin,
            hasCameraPermission = runCatching { hasCameraPermission() }.getOrDefault(false),
        )
        when (resolution) {
            ShortcutResolution.NONE -> Unit

            ShortcutResolution.DISPATCH_QUICK_RECORD -> {
                val elapsedMs = elapsedClockMs()
                _oneShotEvents.trySend(MainShellOneShotEvent.OpenRecordDashboard)
                viewModelScope.launch {
                    awaitReconciled()
                    safetyCoordinator.dispatch(SafetyEvent.WidgetQuickRecordToggle(elapsedMs))
                }
            }

            ShortcutResolution.OPEN_RECORD_SETUP -> {
                _oneShotEvents.trySend(MainShellOneShotEvent.OpenRecordDashboard)
            }

            ShortcutResolution.OPEN_SOS_DASHBOARD -> {
                _oneShotEvents.trySend(MainShellOneShotEvent.OpenSosDashboard)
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
        if (_uiState.value.banners.healthNotice is HealthNoticeBanner.DiagnosticAlert) {
            fieldDiagnosticStore?.markAllSeen()
        }
        safetyCoordinator.dispatch(SafetyEvent.UiDismissHealthNotice(elapsedClockMs()))
    }

    fun currentElapsedMs(): Long = elapsedClockMs()

    private data class ShellInputs(
        val configPrefs: ConfigPreferences,
        val securityPrefs: SecurityPreferences,
        val snapshot: SafetySnapshot,
        val unseenDiagnostic: FieldDiagnosticEntry?,
    )

    companion object {
        private fun checkCameraPermission(appContext: Context): Boolean = kotlin.runCatching {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
