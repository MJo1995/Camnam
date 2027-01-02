package com.camnam.app.ui.sos

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.coordinator.TrackingSession
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.EmergencyContact
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.location.CachedLocationSnapshot
import com.camnam.app.engine.location.LocationEngine
import com.camnam.app.engine.location.LocationOutcome
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface SosFeedback {
    data object ContactAdded : SosFeedback
    data class ContactAddFailed(val error: PhoneValidationError) : SosFeedback
    data object ContactPickFailed : SosFeedback
    data object ContactRemoved : SosFeedback
    data object ControlsLocked : SosFeedback
    data object StorageError : SosFeedback
}

data class SosUiState(
    val contacts: List<EmergencyContact> = emptyList(),
    val countdownSec: Int = SosPolicy.DEFAULT_COUNTDOWN_SEC,
    val bypassCountdown: Boolean = false,
    val autoCallEnabled: Boolean = false,
    val speakerphoneEnabled: Boolean = true,
    val trackingIntervalMin: Int = SosPolicy.DEFAULT_TRACKING_INTERVAL_MIN,
    val hasSendSmsPermission: Boolean = false,
    val hasCallPhonePermission: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val safetyState: SafetyState = SafetyState.Idle,
    val safetyTimerStatus: SafetyTimerStatus = SafetyTimerStatus.Inactive,
    val lastSosTriggeredAtElapsedMs: Long? = null,
    val sosTrackingSession: TrackingSession? = null,
    val lastLocationSnapshot: CachedLocationSnapshot? = null,
    val safeSimulationEnabled: Boolean = false,
    val controlsLocked: Boolean = false,
    val isHigherPriorityBlockingSos: Boolean = false,
    val manualDialogError: PhoneValidationError? = null,
    val feedback: SosFeedback? = null,
    val closeManualDialogCounter: Int = 0,
)

/**
 * Hilt ViewModel backing `S06` (`SosDashboardScreen`, `SosCountdownScreen`, `SosActiveScreen`)
 * strictly in `src/direct`.
 *
 * Concurrency & safety invariants:
 * - Synchronously seeds initial UI state from `safetyCoordinator.snapshot.value` and
 *   `locationEngine.lastAcquiredLocation.value` so modal destinations never flash `Idle` or
 *   self-dismiss before the first async DataStore emission.
 * - Zero `while(true)` polling loops inside `init`; Compose ticks live countdown/elapsed timers
 *   from immutable monotonic timestamps via `repeatOnLifecycle(STARTED)`.
 * - Every `ConfigPreferencesRepo` mutation runs atomically inside `update { existing -> ... }`
 *   with `CancellationException` rethrown cleanly.
 * - Every hardware/SOS action routes exclusively through [SafetyCoordinator.dispatch].
 */
@HiltViewModel
class SosViewModel internal constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val locationEngine: LocationEngine,
    private val environmentProvider: SosEnvironmentProvider,
    private val ioDispatcher: CoroutineDispatcher,
    private val elapsedClockMs: () -> Long,
    private val wallClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        locationEngine: LocationEngine,
        environmentProvider: SosEnvironmentProvider,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        safetyCoordinator = safetyCoordinator,
        configPreferencesRepo = configPreferencesRepo,
        locationEngine = locationEngine,
        environmentProvider = environmentProvider,
        ioDispatcher = ioDispatcher,
        elapsedClockMs = SystemClock::elapsedRealtime,
        wallClockMs = System::currentTimeMillis,
    )

    private val _permissions = MutableStateFlow(readPermissionsSafe())
    private val _manualDialogError = MutableStateFlow<PhoneValidationError?>(null)
    private val _feedback = MutableStateFlow<SosFeedback?>(null)
    private val _closeManualDialogCounter = MutableStateFlow(0)

    private val _uiState = MutableStateFlow(
        buildInitialUiState(
            snapshot = safetyCoordinator.snapshot.value,
            cachedLoc = locationEngine.lastAcquiredLocation.value,
            perms = _permissions.value,
        ),
    )
    val uiState: StateFlow<SosUiState> = _uiState.asStateFlow()

    init {
        val safePrefs = configPreferencesRepo.data.catch {
            // Fail-closed: preserve Safe Simulation indicator on transient DataStore/Keystore read error.
            emit(ConfigPreferences(safeSimulationModeEnabled = true))
        }
        viewModelScope.launch {
            combine(
                safetyCoordinator.snapshot,
                safePrefs,
                locationEngine.lastAcquiredLocation,
                _permissions,
                _manualDialogError,
            ) { snapshot, prefs, cachedLoc, perms, dialogErr ->
                CombinedCore(snapshot, prefs, cachedLoc, perms, dialogErr)
            }.combine(
                combine(_feedback, _closeManualDialogCounter) { fb, closeCounter -> fb to closeCounter },
            ) { core, (fb, closeCounter) ->
                val state = core.snapshot.state
                val showSimulation = if (core.snapshot.revision == 0L) {
                    core.prefs.safeSimulationModeEnabled
                } else {
                    core.snapshot.telemetry.safeSimulationEnabled
                }
                SosUiState(
                    contacts = core.prefs.emergencyContacts().take(SosPolicy.MAX_CONTACTS),
                    countdownSec = SosPolicy.clampCountdownSeconds(core.prefs.sosCountdownSec),
                    bypassCountdown = core.prefs.sosBypassCountdown,
                    autoCallEnabled = core.prefs.sosAutoCallEnabled,
                    speakerphoneEnabled = core.prefs.sosSpeakerphoneEnabled,
                    trackingIntervalMin = SosPolicy.clampTrackingIntervalMinutes(
                        core.prefs.sosTrackingIntervalMin,
                    ),
                    hasSendSmsPermission = core.perms.hasSendSms,
                    hasCallPhonePermission = core.perms.hasCallPhone,
                    hasLocationPermission = core.perms.hasLocation,
                    safetyState = state,
                    safetyTimerStatus = core.snapshot.telemetry.safetyTimer,
                    lastSosTriggeredAtElapsedMs = core.snapshot.telemetry.lastSosTriggeredAtElapsedMs,
                    sosTrackingSession = core.snapshot.telemetry.sosTrackingSession,
                    lastLocationSnapshot = core.cachedLoc,
                    safeSimulationEnabled = showSimulation,
                    controlsLocked = SosPolicy.areControlsLocked(state),
                    isHigherPriorityBlockingSos = SosPolicy.isHigherPriorityBlockingSos(state),
                    manualDialogError = core.dialogErr,
                    feedback = fb,
                    closeManualDialogCounter = closeCounter,
                )
            }.collect { next ->
                _uiState.value = next
            }
        }
    }

    private data class CombinedCore(
        val snapshot: SafetySnapshot,
        val prefs: ConfigPreferences,
        val cachedLoc: CachedLocationSnapshot?,
        val perms: SosPermissionSnapshot,
        val dialogErr: PhoneValidationError?,
    )

    fun refreshPermissions() {
        _permissions.value = readPermissionsSafe()
    }

    fun clearManualDialogError() {
        _manualDialogError.value = null
    }

    fun consumeFeedback() {
        _feedback.value = null
    }

    fun currentElapsedMs(): Long = elapsedClockMs()

    fun currentWallClockMs(): Long = wallClockMs()

    /**
     * Reads last-known cached location off the main thread without registering any live GPS
     * listener (zero idle polling; safe for manual WhatsApp share preparation).
     */
    suspend fun readCachedLocationForWhatsApp(): LocationOutcome = withContext(ioDispatcher) {
        locationEngine.readLastKnownCachedFix()
    }

    fun triggerSos() {
        val current = _uiState.value
        if (current.contacts.isEmpty()) return
        if (current.controlsLocked || current.isHigherPriorityBlockingSos) return
        val now = elapsedClockMs()
        if (SosPolicy.remainingCooldownSeconds(current.lastSosTriggeredAtElapsedMs, now) > 0) return
        safetyCoordinator.dispatch(
            SafetyEvent.UiTriggerSos(
                bypassCountdown = current.bypassCountdown,
                elapsedMs = now,
            ),
        )
    }

    fun cancelSosCountdown() {
        safetyCoordinator.dispatch(SafetyEvent.UiCancelSosCountdown(elapsedClockMs()))
    }

    fun sendSosImmediately() {
        safetyCoordinator.dispatch(SafetyEvent.UiSendSosImmediately(elapsedClockMs()))
    }

    fun safeStop() {
        safetyCoordinator.dispatch(SafetyEvent.UiSafeStop(elapsedClockMs()))
    }

    fun addManualContact(rawName: String, rawPhone: String) {
        if (isLockedLive()) {
            _feedback.value = SosFeedback.ControlsLocked
            return
        }
        viewModelScope.launch {
            var validationError: PhoneValidationError? = null
            var lockedRejected = false
            val updatedOk = executePrefsUpdate { existing ->
                if (isLockedLive()) {
                    lockedRejected = true
                    return@executePrefsUpdate existing
                }
                when (
                    val check = SosPolicy.validateAddContact(
                        existing = existing.emergencyContacts(),
                        rawName = rawName,
                        rawPhone = rawPhone,
                    )
                ) {
                    is ContactValidationResult.Invalid -> {
                        validationError = check.error
                        existing
                    }
                    is ContactValidationResult.Valid -> {
                        val updated = existing.emergencyContacts() + check.contact
                        SosPolicy.applyContactsToPrefs(existing, updated)
                    }
                }
            }
            val err = validationError
            when {
                !updatedOk -> _feedback.value = SosFeedback.StorageError
                lockedRejected -> _feedback.value = SosFeedback.ControlsLocked
                err != null -> _manualDialogError.value = err
                else -> {
                    _manualDialogError.value = null
                    _closeManualDialogCounter.update { it + 1 }
                    _feedback.value = SosFeedback.ContactAdded
                }
            }
        }
    }

    fun importPickedContact(uriString: String) {
        if (isLockedLive()) {
            _feedback.value = SosFeedback.ControlsLocked
            return
        }
        viewModelScope.launch {
            when (val picked = environmentProvider.resolvePickedContact(uriString)) {
                PickedContactResult.Failed -> {
                    _feedback.value = SosFeedback.ContactPickFailed
                }
                is PickedContactResult.Success -> {
                    var validationError: PhoneValidationError? = null
                    var lockedRejected = false
                    val updatedOk = executePrefsUpdate { existing ->
                        if (isLockedLive()) {
                            lockedRejected = true
                            return@executePrefsUpdate existing
                        }
                        when (
                            val check = SosPolicy.validateAddContact(
                                existing = existing.emergencyContacts(),
                                rawName = picked.name,
                                rawPhone = picked.phone,
                            )
                        ) {
                            is ContactValidationResult.Invalid -> {
                                validationError = check.error
                                existing
                            }
                            is ContactValidationResult.Valid -> {
                                val updated = existing.emergencyContacts() + check.contact
                                SosPolicy.applyContactsToPrefs(existing, updated)
                            }
                        }
                    }
                    val err = validationError
                    when {
                        !updatedOk -> _feedback.value = SosFeedback.StorageError
                        lockedRejected -> _feedback.value = SosFeedback.ControlsLocked
                        err != null -> _feedback.value = SosFeedback.ContactAddFailed(err)
                        else -> _feedback.value = SosFeedback.ContactAdded
                    }
                }
            }
        }
    }

    fun removeContact(index: Int) {
        if (isLockedLive()) {
            _feedback.value = SosFeedback.ControlsLocked
            return
        }
        viewModelScope.launch {
            var removed = false
            var lockedRejected = false
            val updatedOk = executePrefsUpdate { existing ->
                if (isLockedLive()) {
                    lockedRejected = true
                    return@executePrefsUpdate existing
                }
                val current = existing.emergencyContacts()
                if (index !in current.indices) return@executePrefsUpdate existing
                removed = true
                val updated = current.toMutableList().apply { removeAt(index) }
                SosPolicy.applyContactsToPrefs(existing, updated)
            }
            when {
                !updatedOk -> _feedback.value = SosFeedback.StorageError
                lockedRejected -> _feedback.value = SosFeedback.ControlsLocked
                removed -> _feedback.value = SosFeedback.ContactRemoved
            }
        }
    }

    fun moveContactUp(index: Int) {
        moveContact(fromIndex = index, toIndex = index - 1)
    }

    fun moveContactDown(index: Int) {
        moveContact(fromIndex = index, toIndex = index + 1)
    }

    private fun moveContact(fromIndex: Int, toIndex: Int) {
        if (isLockedLive()) {
            _feedback.value = SosFeedback.ControlsLocked
            return
        }
        viewModelScope.launch {
            val updatedOk = executePrefsUpdate { existing ->
                if (isLockedLive()) return@executePrefsUpdate existing
                val moved = SosPolicy.moveContact(existing.emergencyContacts(), fromIndex, toIndex)
                SosPolicy.applyContactsToPrefs(existing, moved)
            }
            if (!updatedOk) {
                _feedback.value = SosFeedback.StorageError
            }
        }
    }

    fun setCountdownSeconds(seconds: Int) {
        val clamped = SosPolicy.clampCountdownSeconds(seconds)
        updateConfigIfUnlocked { it.copy(sosCountdownSec = clamped) }
    }

    fun setBypassCountdown(enabled: Boolean) {
        updateConfigIfUnlocked { it.copy(sosBypassCountdown = enabled) }
    }

    fun setAutoCallEnabled(enabled: Boolean) {
        updateConfigIfUnlocked { it.copy(sosAutoCallEnabled = enabled) }
    }

    fun setSpeakerphoneEnabled(enabled: Boolean) {
        updateConfigIfUnlocked { existing ->
            if (!existing.sosAutoCallEnabled) existing else existing.copy(sosSpeakerphoneEnabled = enabled)
        }
    }

    fun setTrackingIntervalMinutes(minutes: Int) {
        val clamped = SosPolicy.clampTrackingIntervalMinutes(minutes)
        updateConfigIfUnlocked { it.copy(sosTrackingIntervalMin = clamped) }
    }

    fun setPreferredSmsSubscriptionId(subscriptionId: Int) {
        val normalized = if (com.camnam.app.compat.SimCompat.isConcreteSubscriptionId(subscriptionId)) {
            subscriptionId
        } else {
            -1
        }
        updateConfigIfUnlocked { it.copy(preferredSmsSubscriptionId = normalized) }
    }

    private fun updateConfigIfUnlocked(transform: (ConfigPreferences) -> ConfigPreferences) {
        if (isLockedLive()) {
            _feedback.value = SosFeedback.ControlsLocked
            return
        }
        viewModelScope.launch {
            val updatedOk = executePrefsUpdate { existing ->
                if (isLockedLive()) existing else transform(existing)
            }
            if (!updatedOk) {
                _feedback.value = SosFeedback.StorageError
            }
        }
    }

    private suspend fun executePrefsUpdate(
        transform: (ConfigPreferences) -> ConfigPreferences,
    ): Boolean = try {
        configPreferencesRepo.update(transform)
        true
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        false
    }

    private fun isLockedLive(): Boolean =
        SosPolicy.areControlsLocked(safetyCoordinator.snapshot.value.state)

    private fun readPermissionsSafe(): SosPermissionSnapshot =
        runCatching { environmentProvider.readPermissions() }.getOrDefault(SosPermissionSnapshot())

    private fun buildInitialUiState(
        snapshot: SafetySnapshot,
        cachedLoc: CachedLocationSnapshot?,
        perms: SosPermissionSnapshot,
    ): SosUiState {
        val state = snapshot.state
        return SosUiState(
            hasSendSmsPermission = perms.hasSendSms,
            hasCallPhonePermission = perms.hasCallPhone,
            hasLocationPermission = perms.hasLocation,
            safetyState = state,
            safetyTimerStatus = snapshot.telemetry.safetyTimer,
            lastSosTriggeredAtElapsedMs = snapshot.telemetry.lastSosTriggeredAtElapsedMs,
            sosTrackingSession = snapshot.telemetry.sosTrackingSession,
            lastLocationSnapshot = cachedLoc,
            safeSimulationEnabled = snapshot.telemetry.safeSimulationEnabled,
            controlsLocked = SosPolicy.areControlsLocked(state),
            isHigherPriorityBlockingSos = SosPolicy.isHigherPriorityBlockingSos(state),
        )
    }
}
