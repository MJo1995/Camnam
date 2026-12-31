package com.camnam.app.ui.readiness

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.compat.OemCheckId
import com.camnam.app.compat.OemFamily
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * ViewModel backing `S10` Readiness Shield (`docs/UI_UX_SPEC.md §3 S10`).
 *
 * Evaluates permissions and special OS access strictly on demand (`init`, `ON_RESUME`, `"Re-check"`)
 * with zero polling loops, zero persistent receivers, and encrypted DataStore persistence for
 * 4x Power conflict confirmation and OEM checklist bitmask toggles.
 */
@HiltViewModel
class ReadinessViewModel internal constructor(
    private val configPreferencesRepo: ConfigPreferencesRepo,
    private val capabilities: FlavorCapabilities,
    private val environmentProvider: ReadinessEnvironmentProvider,
    private val deviceAdminGateway: DeviceAdminGateway,
    @Suppress("UNUSED_PARAMETER") testMarker: Boolean,
) : ViewModel() {

    @Inject
    constructor(
        configPreferencesRepo: ConfigPreferencesRepo,
        capabilities: FlavorCapabilities,
        environmentProvider: ReadinessEnvironmentProvider,
        deviceAdminGateway: DeviceAdminGateway,
    ) : this(
        configPreferencesRepo = configPreferencesRepo,
        capabilities = capabilities,
        environmentProvider = environmentProvider,
        deviceAdminGateway = deviceAdminGateway,
        testMarker = false,
    )

    private val initialSnapshot: ReadinessEnvironmentSnapshot = runCatching {
        environmentProvider.captureSnapshot()
    }.getOrDefault(ReadinessEnvironmentSnapshot(sdkInt = 29))

    private val _environmentSnapshot = MutableStateFlow(initialSnapshot)
    private val _pendingOemFamily = MutableStateFlow<OemFamily?>(null)

    private val _uiState = MutableStateFlow(
        ReadinessPolicy.evaluate(
            snapshot = initialSnapshot,
            capabilities = capabilities,
            config = ConfigPreferences(),
            selectedOemFamily = initialSnapshot.detectedOemFamily,
        ),
    )
    val uiState: StateFlow<ReadinessUiState> = _uiState.asStateFlow()

    init {
        val safeConfigFlow = configPreferencesRepo.data.catch { emit(ConfigPreferences()) }
        viewModelScope.launch {
            combine(
                safeConfigFlow,
                _environmentSnapshot,
                _pendingOemFamily,
            ) { configPrefs, snapshot, pendingOem ->
                val effectiveOem = pendingOem ?: ReadinessPolicy.resolveEffectiveOemFamily(
                    detectedFamily = snapshot.detectedOemFamily,
                    overrideName = configPrefs.selectedOemFamilyOverride,
                )
                ReadinessPolicy.evaluate(
                    snapshot = snapshot,
                    capabilities = capabilities,
                    config = configPrefs,
                    selectedOemFamily = effectiveOem,
                )
            }.collect { evaluated ->
                _uiState.value = evaluated
            }
        }
    }

    /** Re-reads OS permissions & special access synchronously on demand (`ON_RESUME` / `"Re-check"`). */
    fun refresh() {
        val latest = runCatching { environmentProvider.captureSnapshot() }.getOrNull() ?: return
        _environmentSnapshot.value = latest
    }

    /** Switches and persists the OEM persistence profile override (e.g. for sub-brands). */
    fun selectOemFamily(family: OemFamily) {
        _pendingOemFamily.value = family
        val persistedOverride = if (family == _environmentSnapshot.value.detectedOemFamily) {
            null
        } else {
            family.name
        }
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    prefs.copy(selectedOemFamilyOverride = persistedOverride)
                }
            }
        }
    }

    /** Persists the `direct`-only 4x Power gesture conflict manual confirmation checkbox. */
    fun setPowerConflictGuideConfirmed(confirmed: Boolean) {
        if (!capabilities.supportsPowerTrigger) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    prefs.copy(powerConflictGuideConfirmed = confirmed)
                }
            }
        }
    }

    /** Persists an individual OEM checklist step inside `oemStepsConfirmedMask` (explicit bit `0..24`). */
    fun setOemStepConfirmed(checkId: OemCheckId, confirmed: Boolean) {
        if (!ReadinessPolicy.isOemCheckAllowed(checkId, capabilities)) return
        viewModelScope.launch {
            runCatching {
                configPreferencesRepo.update { prefs ->
                    val updatedMask = ReadinessPolicy.toggleOemCheckConfirmed(
                        mask = prefs.oemStepsConfirmedMask,
                        id = checkId,
                        confirmed = confirmed,
                    )
                    prefs.copy(oemStepsConfirmedMask = updatedMask)
                }
            }
        }
    }

    /** Builds the Device Admin activation intent in `direct`, returning `null` in `play`. */
    fun createActivateAdminIntent(explanation: String): Intent? {
        if (!capabilities.supportsDeviceAdmin) return null
        return runCatching { deviceAdminGateway.createActivateAdminIntent(explanation) }.getOrNull()
    }
}
