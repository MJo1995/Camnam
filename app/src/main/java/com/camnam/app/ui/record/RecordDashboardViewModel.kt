package com.camnam.app.ui.record

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.engine.recording.StorageBatteryGuard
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
 * Immutable UI state backing `S04` Home / Stealth Record Dashboard.
 */
data class RecordDashboardUiState(
    val environmentLoaded: Boolean = false,
    val heroMode: RecordHeroMode = RecordHeroMode.MissingPermission(false, false),
    val healthNotice: RecordHealthNoticeUi? = null,
    val selectedLens: CameraLens = CameraLens.BACK,
    val selectedResolution: RecordingResolution = RecordingResolution.P1080,
    val supportedResolutions: Set<RecordingResolution> = setOf(
        RecordingResolution.P720,
        RecordingResolution.P1080,
    ),
    val audioEnabled: Boolean = true,
    val chunkMinutes: Int = 3,
    val settingsLocked: Boolean = false,
    val availableStorageBytes: Long = 0L,
    val isLowStorage: Boolean = false,
    val batteryPct: Int? = null,
    val isLowBattery: Boolean = false,
    val showPower4xHint: Boolean = false,
    val power4xAction: String = "STEALTH_RECORD",
)

/**
 * ViewModel backing `S04` — Home / Stealth Record Dashboard (`docs/UI_UX_SPEC.md §3 S04`).
 *
 * Strictly routes every hardware action through [SafetyCoordinator.dispatch] and never
 * touches `RecordingService` or `RecordingEngine` directly.
 */
@HiltViewModel
class RecordDashboardViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val capabilities: FlavorCapabilities,
    private val environmentProvider: RecordEnvironmentProvider,
    private val elapsedClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        capabilities: FlavorCapabilities,
        environmentProvider: RecordEnvironmentProvider,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        configPreferencesRepo = configPreferencesRepo,
        capabilities = capabilities,
        environmentProvider = environmentProvider,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private val _environment = MutableStateFlow(RecordEnvironmentSnapshot())
    private val _environmentLoaded = MutableStateFlow(false)

    private val _uiState = MutableStateFlow(
        RecordDashboardUiState(
            showPower4xHint = capabilities.supportsPowerTrigger,
        ),
    )
    val uiState: StateFlow<RecordDashboardUiState> = _uiState.asStateFlow()

    init {
        val safePrefs = configPreferencesRepo.data.catch { emit(ConfigPreferences()) }
        viewModelScope.launch {
            combine(
                safetyCoordinator.snapshot,
                safePrefs,
                _environment,
                _environmentLoaded,
            ) { snapshot, prefs, env, envLoaded ->
                val lens = RecordDashboardPolicy.parseLensPref(prefs.recLens)
                val caps = env.capabilitiesFor(lens)
                val rawRes = RecordingResolution.fromPrefKey(prefs.recResolution)
                val clampedRes = RecordDashboardPolicy.clampResolution(rawRes, caps.supportedResolutions)
                val state = snapshot.state
                val settingsLocked = state is SafetyState.StealthRecord || state is SafetyState.FlushingMedia
                val heroMode = RecordDashboardPolicy.resolveHeroMode(
                    state = state,
                    environment = env,
                    environmentLoaded = envLoaded,
                    audioEnabled = prefs.recAudioEnabled,
                )
                RecordDashboardUiState(
                    environmentLoaded = envLoaded,
                    heroMode = heroMode,
                    healthNotice = RecordDashboardPolicy.parseHealthNotice(
                        rawNotice = snapshot.telemetry.activeHealthNotice,
                        isDirectFlavor = capabilities.isDirectFlavor,
                    ),
                    selectedLens = lens,
                    selectedResolution = clampedRes,
                    supportedResolutions = caps.supportedResolutions,
                    audioEnabled = prefs.recAudioEnabled,
                    chunkMinutes = RecordDashboardPolicy.clampChunkMinutes(prefs.recChunkMinutes),
                    settingsLocked = settingsLocked,
                    availableStorageBytes = env.availableStorageBytes,
                    isLowStorage = envLoaded && StorageBatteryGuard.isLowStorage(env.availableStorageBytes),
                    batteryPct = env.batteryPct,
                    isLowBattery = env.batteryPct?.let {
                        StorageBatteryGuard.isEmergencyBatteryCutoff(it)
                    } == true,
                    showPower4xHint = capabilities.supportsPowerTrigger,
                    power4xAction = if (capabilities.supportsPowerTrigger) prefs.power4xAction else "",
                )
            }.collect { nextState ->
                _uiState.value = nextState
            }
        }
        refreshEnvironment()
    }

    fun refreshEnvironment() {
        viewModelScope.launch {
            val latest = runCatching { environmentProvider.readEnvironment() }.getOrNull()
            if (latest != null) {
                _environment.value = latest
            }
            // Mark loaded even on failure so fail-closed defaults show instead of an infinite spinner.
            _environmentLoaded.value = true
        }
    }

    fun startStealthRecord() {
        if (_uiState.value.heroMode !is RecordHeroMode.Ready) return
        safetyCoordinator.dispatch(SafetyEvent.UiStartStealthRecord(elapsedClockMs()))
    }

    fun stopStealthRecord() {
        if (_uiState.value.heroMode !is RecordHeroMode.Recording) return
        safetyCoordinator.dispatch(SafetyEvent.UiStopStealthRecord(elapsedClockMs()))
    }

    fun toggleRecordingTorch(enabled: Boolean) {
        val recording = _uiState.value.heroMode as? RecordHeroMode.Recording ?: return
        if (!recording.torchToggleSupported) return
        safetyCoordinator.dispatch(SafetyEvent.UiToggleRecordingTorch(enabled, elapsedClockMs()))
    }

    fun dismissHealthNotice() {
        safetyCoordinator.dispatch(SafetyEvent.UiDismissHealthNotice(elapsedClockMs()))
    }

    fun selectLens(lens: CameraLens) {
        if (isSettingsLockedLive()) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    if (isSettingsLockedLive()) return@update prefs
                    val clampedResKey = if (_environmentLoaded.value) {
                        val caps = _environment.value.capabilitiesFor(lens)
                        val currentRes = RecordingResolution.fromPrefKey(prefs.recResolution)
                        RecordDashboardPolicy.clampResolution(currentRes, caps.supportedResolutions).prefKey
                    } else {
                        prefs.recResolution
                    }
                    prefs.copy(
                        recLens = lens.name,
                        recResolution = clampedResKey,
                        recTorchEnabled = if (lens == CameraLens.FRONT) false else prefs.recTorchEnabled,
                    )
                }
            }
        }
    }

    fun selectResolution(resolution: RecordingResolution) {
        if (isSettingsLockedLive()) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    if (isSettingsLockedLive()) return@update prefs
                    val liveLens = RecordDashboardPolicy.parseLensPref(prefs.recLens)
                    val supported = _environment.value.capabilitiesFor(liveLens).supportedResolutions
                    if (resolution !in supported) return@update prefs
                    prefs.copy(recResolution = resolution.prefKey)
                }
            }
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        if (isSettingsLockedLive()) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    if (isSettingsLockedLive()) return@update prefs
                    prefs.copy(recAudioEnabled = enabled)
                }
            }
        }
    }

    fun selectChunkMinutes(minutes: Int) {
        if (isSettingsLockedLive()) return
        if (minutes !in RecordDashboardPolicy.ALLOWED_CHUNK_MINUTES) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    if (isSettingsLockedLive()) return@update prefs
                    prefs.copy(recChunkMinutes = minutes)
                }
            }
        }
    }

    private fun isSettingsLockedLive(): Boolean {
        val state = safetyCoordinator.snapshot.value.state
        return state is SafetyState.StealthRecord || state is SafetyState.FlushingMedia
    }

    fun currentElapsedMs(): Long = elapsedClockMs()
}
