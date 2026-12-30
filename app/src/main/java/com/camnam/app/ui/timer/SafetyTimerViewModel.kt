package com.camnam.app.ui.timer

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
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

data class SafetyTimerSelection(
    val durationMinutes: Int = SafetyTimerPolicy.DEFAULT_DURATION_MINUTES,
    val graceMinutes: Int = SafetyTimerPolicy.DEFAULT_GRACE_MINUTES,
)

data class SafetyTimerUiState(
    val mode: SafetyTimerUiMode = SafetyTimerUiMode.Inactive,
    val selectedDurationMinutes: Int = SafetyTimerPolicy.DEFAULT_DURATION_MINUTES,
    val selectedGraceMinutes: Int = SafetyTimerPolicy.DEFAULT_GRACE_MINUTES,
    val isDirectFlavor: Boolean = false,
    val emergencyContactsCount: Int = 0,
    val contactsLoaded: Boolean = false,
    val showExactAlarmWarning: Boolean = false,
    val showStaleTimerNotice: Boolean = false,
    val showMissingContactsDialog: Boolean = false,
)

/**
 * Shared Hilt ViewModel backing `S07` Automatic Safety Timer (`src/main`, both `direct` & `play`).
 *
 * Concurrency & flavor invariants:
 * - Synchronously seeds initial UI state from `safetyCoordinator.snapshot.value` and exact-alarm
 *   capability so already-armed/grace/alarm states never flash `Inactive`.
 * - Zero `while(true)` polling loops inside `init`; live countdown/elapsed timers tick strictly
 *   inside Compose via `repeatOnLifecycle(STARTED)`.
 * - Routes every state transition strictly through [SafetyCoordinator.dispatch].
 */
@HiltViewModel
class SafetyTimerViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    configPreferencesRepo: ConfigPreferencesRepo,
    private val capabilities: FlavorCapabilities,
    private val environmentProvider: SafetyTimerEnvironmentProvider,
    private val elapsedClockMs: () -> Long,
    private val wallClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        capabilities: FlavorCapabilities,
        environmentProvider: SafetyTimerEnvironmentProvider,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        configPreferencesRepo = configPreferencesRepo,
        capabilities = capabilities,
        environmentProvider = environmentProvider,
        elapsedClockMs = SystemClock::elapsedRealtime,
        wallClockMs = System::currentTimeMillis,
    )

    private val _selection = MutableStateFlow(SafetyTimerSelection())
    private val _exactAlarmCapability = MutableStateFlow(readExactAlarmSafe())
    private val _showMissingContactsDialog = MutableStateFlow(false)

    private val initialSnapshot = safetyCoordinator.snapshot.value
    private val _uiState = MutableStateFlow(
        SafetyTimerUiState(
            mode = SafetyTimerPolicy.resolveMode(
                safetyState = initialSnapshot.state,
                timerStatus = initialSnapshot.telemetry.safetyTimer,
            ),
            isDirectFlavor = capabilities.isDirectFlavor,
            showExactAlarmWarning = _exactAlarmCapability.value.showWarning,
            showStaleTimerNotice = SafetyTimerPolicy.isStaleTimerNoticeActive(
                initialSnapshot.telemetry.activeHealthNotice,
            ),
        ),
    )
    val uiState: StateFlow<SafetyTimerUiState> = _uiState.asStateFlow()

    init {
        val safePrefs = kotlinx.coroutines.flow.flow<ConfigPreferences?> {
            configPreferencesRepo.data
                .catch { emit(null) }
                .collect { emit(it) }
        }
        viewModelScope.launch {
            combine(
                safetyCoordinator.snapshot,
                safePrefs,
                _selection,
                _exactAlarmCapability,
                _showMissingContactsDialog,
            ) { snapshot, prefs, selection, exactAlarm, missingDialog ->
                val contactsLoaded = prefs != null
                val contactsCount = if (capabilities.isDirectFlavor && prefs != null) {
                    prefs.emergencyContacts().size
                } else {
                    0
                }
                SafetyTimerUiState(
                    mode = SafetyTimerPolicy.resolveMode(
                        safetyState = snapshot.state,
                        timerStatus = snapshot.telemetry.safetyTimer,
                    ),
                    selectedDurationMinutes = selection.durationMinutes,
                    selectedGraceMinutes = selection.graceMinutes,
                    isDirectFlavor = capabilities.isDirectFlavor,
                    emergencyContactsCount = contactsCount,
                    contactsLoaded = contactsLoaded,
                    showExactAlarmWarning = exactAlarm.showWarning,
                    showStaleTimerNotice = SafetyTimerPolicy.isStaleTimerNoticeActive(
                        snapshot.telemetry.activeHealthNotice,
                    ),
                    showMissingContactsDialog = missingDialog && capabilities.isDirectFlavor,
                )
            }.collect { next ->
                _uiState.value = next
            }
        }
    }

    fun selectDurationPreset(minutes: Int) {
        val clamped = SafetyTimerPolicy.clampDurationMinutes(minutes)
        _selection.update { it.copy(durationMinutes = clamped) }
    }

    fun adjustHours(deltaHours: Int) {
        _selection.update { current ->
            current.copy(durationMinutes = SafetyTimerPolicy.adjustHours(current.durationMinutes, deltaHours))
        }
    }

    fun adjustMinutes(deltaMinutes: Int) {
        _selection.update { current ->
            current.copy(durationMinutes = SafetyTimerPolicy.adjustMinutes(current.durationMinutes, deltaMinutes))
        }
    }

    fun selectGraceMinutes(minutes: Int) {
        val clamped = SafetyTimerPolicy.clampGraceMinutes(minutes)
        _selection.update { it.copy(graceMinutes = clamped) }
    }

    fun requestArmTimer() {
        val current = _uiState.value
        if (current.contactsLoaded &&
            SafetyTimerPolicy.shouldWarnMissingContacts(current.isDirectFlavor, current.emergencyContactsCount)
        ) {
            _showMissingContactsDialog.value = true
            return
        }
        dispatchArmTimer()
    }

    fun confirmArmWithoutContacts() {
        _showMissingContactsDialog.value = false
        dispatchArmTimer()
    }

    fun dismissMissingContactsDialog() {
        _showMissingContactsDialog.value = false
    }

    fun extendTimer() {
        safetyCoordinator.dispatch(
            SafetyEvent.UiExtendSafetyTimer(
                extensionMs = SafetyTimerPolicy.EXTENSION_MS,
                elapsedMs = elapsedClockMs(),
            ),
        )
    }

    fun cancelTimer() {
        safetyCoordinator.dispatch(SafetyEvent.UiCancelSafetyTimer(elapsedClockMs()))
    }

    fun stopSafetyTimerAlarm() {
        safetyCoordinator.dispatch(SafetyEvent.UiSafeStop(elapsedClockMs()))
    }

    fun dismissStaleTimerNotice() {
        safetyCoordinator.dispatch(SafetyEvent.UiDismissHealthNotice(elapsedClockMs()))
    }

    fun refreshExactAlarmCapability() {
        _exactAlarmCapability.value = readExactAlarmSafe()
    }

    fun currentElapsedMs(): Long = elapsedClockMs()

    fun currentWallClockMs(): Long = wallClockMs()

    private fun dispatchArmTimer() {
        val selection = _selection.value
        safetyCoordinator.dispatch(
            SafetyEvent.UiArmSafetyTimer(
                mainDurationMs = SafetyTimerPolicy.durationMinutesToMs(selection.durationMinutes),
                graceDurationMs = SafetyTimerPolicy.graceMinutesToMs(selection.graceMinutes),
                elapsedMs = elapsedClockMs(),
            ),
        )
    }

    private fun readExactAlarmSafe(): ExactAlarmCapability =
        runCatching { environmentProvider.readExactAlarmCapability() }
            .getOrDefault(ExactAlarmCapability())
}
