package com.camnam.app.ui.vault

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.DefaultDispatcher
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.OutputStream
import java.util.Arrays
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface VaultUiEvent {
    data object VaultWiped : VaultUiEvent
    data class LaunchSafExport(
        val entry: VaultEntry,
        val suggestedName: String,
        val mimeType: String,
    ) : VaultUiEvent

    data class ExportSuccess(val count: Int) : VaultUiEvent
    data object ExportFailed : VaultUiEvent
    data object DeleteFailed : VaultUiEvent
}

data class VaultUiState(
    val isUnlocked: Boolean = false,
    val isLoadingIndex: Boolean = false,
    val indexLoadError: Boolean = false,
    val availableFilters: List<VaultMediaFilter> = listOf(VaultMediaFilter.ALL, VaultMediaFilter.VIDEOS),
    val selectedFilter: VaultMediaFilter = VaultMediaFilter.ALL,
    val allVisibleEntries: List<VaultEntry> = emptyList(),
    val filteredEntries: List<VaultEntry> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val corruptedEntryIds: Set<String> = emptySet(),
    val enteredPinLength: Int = 0,
    val isVerifyingPin: Boolean = false,
    val pinErrorIncorrect: Boolean = false,
    val pinErrorLockedOut: Boolean = false,
    val biometricError: Boolean = false,
    val lockoutRemainingSec: Int = 0,
    val shakeTrigger: Int = 0,
    val canUseBiometricUnlock: Boolean = false,
    val supportsDeviceAdmin: Boolean = false,
    val isExporting: Boolean = false,
    val isWipeActive: Boolean = false,
)

private data class PendingExportBatch(
    val queue: List<VaultEntry>,
    val expectedWipeGeneration: Long,
    val expiresAtElapsedMs: Long,
    val exportedCount: Int = 0,
)

/**
 * ViewModel backing `S05` — Encrypted Private Vault & `VaultLockGate` (`docs/UI_UX_SPEC.md §3 S05`).
 *
 * Security invariants:
 * - Auto-locks immediately when `@Singleton` [VaultAuthGate.isUnlocked] transitions to `false`
 *   (app `ON_STOP` or 2-minute inactivity), clearing RAM thumbnail cache, selection, and PIN buffer.
 * - Survives rotation / Android 16 resizability without falsely locking or losing lockout state.
 * - 5 consecutive failed PIN attempts lock the keypad for `30s` (monotonic + persisted via
 *   [VaultPinLockoutTracker]) — **never** wipes vault data.
 * - Real `RemoteWipe` (`simulatedOnly = false`) resets list/cache to empty and emits
 *   [VaultUiEvent.VaultWiped]; simulated `RemoteWipe` preserves vault items.
 * - High-friction SAF export (`ACTION_CREATE_DOCUMENT`) requires an active authenticated session
 *   to stage, uses a single-use monotonic-TTL token consumed before I/O, never relaunches DocumentsUI
 *   for batch items #2..N while locked, and streams decryption strictly on [ioDispatcher].
 */
@HiltViewModel
class VaultViewModel internal constructor(
    val vaultAuthGate: VaultAuthGate,
    private val vaultRepository: VaultRepository,
    private val safetyCoordinator: SafetyCoordinator,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    private val capabilities: FlavorCapabilities,
    private val biometricCapabilityProvider: BiometricCapabilityProvider,
    private val lockoutTracker: VaultPinLockoutTracker,
    private val previewPort: VaultMediaPreviewPort,
    private val ioDispatcher: CoroutineDispatcher,
    private val defaultDispatcher: CoroutineDispatcher,
    private val wallClockMs: () -> Long,
    private val elapsedClockMs: () -> Long = wallClockMs,
) : ViewModel() {

    @Inject
    constructor(
        vaultAuthGate: VaultAuthGate,
        vaultRepository: VaultRepository,
        safetyCoordinator: SafetyCoordinator,
        securityPreferencesRepo: SecurityPreferencesRepo,
        capabilities: FlavorCapabilities,
        biometricCapabilityProvider: BiometricCapabilityProvider,
        lockoutTracker: VaultPinLockoutTracker,
        previewPort: VaultMediaPreviewPort,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
    ) : this(
        vaultAuthGate = vaultAuthGate,
        vaultRepository = vaultRepository,
        safetyCoordinator = safetyCoordinator,
        securityPreferencesRepo = securityPreferencesRepo,
        capabilities = capabilities,
        biometricCapabilityProvider = biometricCapabilityProvider,
        lockoutTracker = lockoutTracker,
        previewPort = previewPort,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        wallClockMs = System::currentTimeMillis,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private val supportsDeviceAdmin = capabilities.supportsDeviceAdmin
    private val pinBuffer = CharArray(VaultAuthGate.REQUIRED_PIN_LENGTH)
    private var pinLength = 0
    private var lockoutTickerJob: Job? = null
    private var loadIndexJob: Job? = null
    private var realWipeActivePreviously = false
    private var lastObservedWipeGeneration = vaultRepository.currentWipeGeneration()
    private var pendingExport: PendingExportBatch? = null

    private val _selectedFilter = MutableStateFlow(VaultMediaFilter.ALL)
    private val _biometricAvailable = MutableStateFlow(false)

    private val _events = Channel<VaultUiEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val _uiState = MutableStateFlow(
        VaultUiState(
            isUnlocked = vaultAuthGate.isSessionValid(),
            availableFilters = VaultPolicy.availableFilters(supportsDeviceAdmin),
            supportsDeviceAdmin = supportsDeviceAdmin,
        ),
    )
    val uiState: StateFlow<VaultUiState> = _uiState.asStateFlow()

    init {
        refreshBiometricAndLockout()

        val safeSecPrefs = securityPreferencesRepo.data.catch { emit(SecurityPreferences()) }
        viewModelScope.launch {
            combine(
                vaultAuthGate.isUnlocked,
                vaultRepository.entries,
                safetyCoordinator.snapshot,
                safeSecPrefs,
                _selectedFilter,
            ) { unlocked, entries, snapshot, secPrefs, filter ->
                VaultCombinedInput(unlocked, entries, snapshot.state, secPrefs, filter)
            }.collect { input ->
                val isRealWipeActive = input.safetyState is SafetyState.RemoteWipe &&
                    !input.safetyState.simulatedOnly
                val currentWipeGen = vaultRepository.currentWipeGeneration()
                val wipeCompletedNow = (realWipeActivePreviously && !isRealWipeActive) ||
                    (currentWipeGen > lastObservedWipeGeneration)

                if (isRealWipeActive) {
                    realWipeActivePreviously = true
                    clearSensitiveUiState(clearPendingExport = true)
                }
                if (wipeCompletedNow) {
                    realWipeActivePreviously = false
                    lastObservedWipeGeneration = currentWipeGen
                    clearSensitiveUiState(clearPendingExport = true)
                    _events.trySend(VaultUiEvent.VaultWiped)
                }

                val clampedFilter = VaultPolicy.clampFilter(input.filter, supportsDeviceAdmin)
                val visibleBase = if (input.unlocked && !isRealWipeActive) {
                    VaultPolicy.filterEntries(input.entries, VaultMediaFilter.ALL, supportsDeviceAdmin)
                } else {
                    emptyList()
                }
                val filtered = if (input.unlocked && !isRealWipeActive) {
                    VaultPolicy.filterEntries(input.entries, clampedFilter, supportsDeviceAdmin)
                } else {
                    emptyList()
                }

                val wasUnlocked = _uiState.value.isUnlocked
                if (!input.unlocked) {
                    if (wasUnlocked) {
                        previewPort.clearAll()
                        _uiState.update { current ->
                            current.copy(
                                selectedIds = emptySet(),
                                corruptedEntryIds = emptySet(),
                            )
                        }
                        refreshLockoutOnly()
                    }
                } else if (!wasUnlocked) {
                    loadVaultIndex()
                }

                val validIds = filtered.mapTo(mutableSetOf()) { it.id }
                _uiState.update { current ->
                    current.copy(
                        isUnlocked = input.unlocked,
                        selectedFilter = clampedFilter,
                        allVisibleEntries = visibleBase,
                        filteredEntries = filtered,
                        selectedIds = if (input.unlocked) current.selectedIds.intersect(validIds) else emptySet(),
                        corruptedEntryIds = if (input.unlocked && !isRealWipeActive) {
                            current.corruptedEntryIds.intersect(visibleBase.mapTo(mutableSetOf()) { it.id })
                        } else {
                            emptySet()
                        },
                        canUseBiometricUnlock = input.secPrefs.biometricEnabled && _biometricAvailable.value,
                        isWipeActive = isRealWipeActive,
                    )
                }
            }
        }

        if (vaultAuthGate.isSessionValid()) {
            loadVaultIndex()
        }
    }

    fun onStop() {
        // Clear any half-entered PIN digits whenever the screen leaves foreground.
        clearPinBuffer()
        _uiState.update { it.copy(enteredPinLength = 0) }
    }

    fun onResume() {
        val valid = vaultAuthGate.isSessionValid()
        _uiState.update { it.copy(isUnlocked = valid) }
        refreshBiometricAndLockout()
        if (valid) {
            vaultAuthGate.touchActivity()
            loadVaultIndex()
        }
    }

    fun onUserActivity() {
        vaultAuthGate.touchActivity()
    }

    fun refreshBiometricAndLockout() {
        viewModelScope.launch(defaultDispatcher) {
            val bioOk = runCatching { biometricCapabilityProvider.checkCapability() }
                .getOrDefault(BiometricCapability.UNAVAILABLE) == BiometricCapability.AVAILABLE
            _biometricAvailable.value = bioOk
            val prefs = runCatching { securityPreferencesRepo.current() }.getOrNull()
            _uiState.update {
                it.copy(canUseBiometricUnlock = prefs?.biometricEnabled == true && bioOk)
            }
            refreshLockoutStateInternal()
        }
    }

    private fun refreshLockoutOnly() {
        viewModelScope.launch(defaultDispatcher) {
            refreshLockoutStateInternal()
        }
    }

    private suspend fun refreshLockoutStateInternal() {
        val state = lockoutTracker.currentState(wallClockMs())
        _uiState.update { current ->
            current.copy(
                lockoutRemainingSec = state.remainingSeconds,
                pinErrorLockedOut = state.isLockedOut,
                pinErrorIncorrect = if (state.isLockedOut) false else current.pinErrorIncorrect,
            )
        }
        if (state.isLockedOut) {
            startLockoutTicker()
        } else {
            lockoutTickerJob?.cancel()
            lockoutTickerJob = null
        }
    }

    fun loadVaultIndex() {
        if (!vaultAuthGate.isSessionValid()) return
        if (loadIndexJob?.isActive == true) return
        _uiState.update { it.copy(isLoadingIndex = true, indexLoadError = false) }
        loadIndexJob = viewModelScope.launch(ioDispatcher) {
            try {
                vaultRepository.loadIndex()
                _uiState.update { it.copy(isLoadingIndex = false, indexLoadError = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update { it.copy(isLoadingIndex = false, indexLoadError = true) }
            }
        }
    }

    fun onPinDigit(digit: Char) {
        if (digit !in '0'..'9') return
        val state = _uiState.value
        if (state.isUnlocked || state.isVerifyingPin || state.isWipeActive || state.lockoutRemainingSec > 0) return
        if (pinLength >= VaultAuthGate.REQUIRED_PIN_LENGTH) return

        pinBuffer[pinLength] = digit
        pinLength += 1
        _uiState.update {
            it.copy(
                enteredPinLength = pinLength,
                pinErrorIncorrect = false,
                biometricError = false,
            )
        }

        if (pinLength == VaultAuthGate.REQUIRED_PIN_LENGTH) {
            val candidate = pinBuffer.copyOf(VaultAuthGate.REQUIRED_PIN_LENGTH)
            clearPinBuffer()
            verifyPinAndUnlock(candidate)
        }
    }

    fun onPinBackspace() {
        val state = _uiState.value
        if (state.isUnlocked || state.isVerifyingPin || state.isWipeActive || pinLength <= 0) return
        pinLength -= 1
        pinBuffer[pinLength] = '\u0000'
        _uiState.update { it.copy(enteredPinLength = pinLength, pinErrorIncorrect = false) }
    }

    private fun verifyPinAndUnlock(candidate: CharArray) {
        _uiState.update { it.copy(enteredPinLength = 0, isVerifyingPin = true, pinErrorIncorrect = false) }
        val job = viewModelScope.launch(defaultDispatcher) {
            try {
                val activeLockout = lockoutTracker.currentState(wallClockMs())
                if (activeLockout.isLockedOut) {
                    _uiState.update {
                        it.copy(
                            isVerifyingPin = false,
                            pinErrorLockedOut = true,
                            pinErrorIncorrect = false,
                            lockoutRemainingSec = activeLockout.remainingSeconds,
                        )
                    }
                    startLockoutTicker()
                    return@launch
                }

                val matched = vaultAuthGate.verifyPinAndUnlock(candidate)
                if (matched && !_uiState.value.isWipeActive && vaultAuthGate.isSessionValid()) {
                    lockoutTracker.recordSuccess()
                    lockoutTickerJob?.cancel()
                    lockoutTickerJob = null
                    _uiState.update {
                        it.copy(
                            isVerifyingPin = false,
                            isUnlocked = true,
                            pinErrorIncorrect = false,
                            pinErrorLockedOut = false,
                            biometricError = false,
                            lockoutRemainingSec = 0,
                        )
                    }
                    loadVaultIndex()
                } else if (matched) {
                    // ON_STOP or RemoteWipe intervened during PBKDF2; remain locked.
                    _uiState.update {
                        it.copy(
                            isVerifyingPin = false,
                            isUnlocked = false,
                        )
                    }
                } else {
                    val failure = lockoutTracker.recordFailure(wallClockMs())
                    if (failure.isLockedOut) {
                        _uiState.update {
                            it.copy(
                                isVerifyingPin = false,
                                pinErrorIncorrect = false,
                                pinErrorLockedOut = true,
                                lockoutRemainingSec = failure.remainingSeconds,
                                shakeTrigger = it.shakeTrigger + 1,
                            )
                        }
                        startLockoutTicker()
                    } else {
                        _uiState.update {
                            it.copy(
                                isVerifyingPin = false,
                                pinErrorIncorrect = true,
                                pinErrorLockedOut = false,
                                shakeTrigger = it.shakeTrigger + 1,
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        isVerifyingPin = false,
                        pinErrorIncorrect = true,
                        shakeTrigger = it.shakeTrigger + 1,
                    )
                }
            } finally {
                Arrays.fill(candidate, '\u0000')
            }
        }
        job.invokeOnCompletion { Arrays.fill(candidate, '\u0000') }
    }

    fun onBiometricAuthResult(result: BiometricAuthResult) {
        when (result) {
            BiometricAuthResult.Succeeded -> {
                if (_uiState.value.isWipeActive || !vaultAuthGate.isSessionValid()) {
                    _uiState.update { it.copy(isUnlocked = false) }
                    return
                }
                viewModelScope.launch(defaultDispatcher) {
                    lockoutTracker.recordSuccess()
                }
                lockoutTickerJob?.cancel()
                lockoutTickerJob = null
                clearPinBuffer()
                _uiState.update {
                    it.copy(
                        isUnlocked = true,
                        enteredPinLength = 0,
                        pinErrorIncorrect = false,
                        pinErrorLockedOut = false,
                        biometricError = false,
                        lockoutRemainingSec = 0,
                    )
                }
                loadVaultIndex()
            }
            BiometricAuthResult.FallbackToPin -> {
                _uiState.update { it.copy(biometricError = false) }
            }
            is BiometricAuthResult.Failed -> {
                _uiState.update { it.copy(biometricError = true) }
            }
        }
    }

    fun selectFilter(filter: VaultMediaFilter) {
        if (!vaultAuthGate.touchActivity()) return
        _selectedFilter.value = VaultPolicy.clampFilter(filter, supportsDeviceAdmin)
        _uiState.update { it.copy(selectedIds = emptySet()) }
    }

    fun enterMultiSelect(entryId: String) {
        if (!vaultAuthGate.touchActivity()) return
        _uiState.update { current ->
            current.copy(selectedIds = current.selectedIds + entryId)
        }
    }

    fun toggleSelection(entryId: String) {
        if (!vaultAuthGate.touchActivity()) return
        _uiState.update { current ->
            val next = if (entryId in current.selectedIds) {
                current.selectedIds - entryId
            } else {
                current.selectedIds + entryId
            }
            current.copy(selectedIds = next)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedIds = emptySet()) }
    }

    suspend fun loadThumbnail(entry: VaultEntry): VaultBitmapResult {
        if (!vaultAuthGate.isSessionValid()) return VaultBitmapResult.Missing
        val result = previewPort.loadThumbnail(entry)
        if (result is VaultBitmapResult.DecryptError && vaultAuthGate.isSessionValid()) {
            markEntryCorrupted(entry.id)
        }
        return result
    }

    fun markEntryCorrupted(entryId: String) {
        _uiState.update { current ->
            current.copy(corruptedEntryIds = current.corruptedEntryIds + entryId)
        }
    }

    fun deleteEntries(ids: Set<String>) {
        if (ids.isEmpty() || !vaultAuthGate.touchActivity()) return
        viewModelScope.launch(ioDispatcher) {
            var anyFailed = false
            for (id in ids) {
                val ok = runCatching { vaultRepository.deleteEntry(id) }.getOrDefault(false)
                if (ok) {
                    previewPort.evict(id)
                } else {
                    anyFailed = true
                }
            }
            _uiState.update { current ->
                current.copy(
                    selectedIds = current.selectedIds - ids,
                    corruptedEntryIds = current.corruptedEntryIds - ids,
                )
            }
            if (anyFailed) {
                _events.trySend(VaultUiEvent.DeleteFailed)
            }
        }
    }

    /**
     * Stages an authenticated, single-use SAF export batch (`ACTION_CREATE_DOCUMENT`).
     * Requires an active unlocked session right when the user confirms the high-friction dialog.
     */
    fun prepareExport(entries: List<VaultEntry>) {
        if (entries.isEmpty()) return
        if (!vaultAuthGate.isSessionValid() || _uiState.value.isWipeActive) return
        val first = entries.first()
        pendingExport = PendingExportBatch(
            queue = entries,
            expectedWipeGeneration = vaultRepository.currentWipeGeneration(),
            expiresAtElapsedMs = elapsedClockMs() + EXPORT_TOKEN_TTL_MS,
            exportedCount = 0,
        )
        _events.trySend(
            VaultUiEvent.LaunchSafExport(
                entry = first,
                suggestedName = VaultPolicy.suggestedExportFileName(first),
                mimeType = VaultPolicy.mimeTypeFor(first),
            ),
        )
    }

    /**
     * Streams decryption of the single pre-confirmed head of [pendingExport] straight into the
     * user-granted SAF [OutputStream] on [ioDispatcher] (zero temp files).
     * Consumes the pending token immediately before I/O, never relaunches DocumentsUI for batch
     * items #2..N while locked, and invokes [onAborted] to delete partial/0-byte SAF documents.
     */
    fun exportCurrentToStream(
        openOutputStream: () -> OutputStream?,
        onAborted: () -> Unit = {},
    ) {
        val batch = pendingExport
        // Consume token immediately so re-entrant or duplicate callbacks cannot reuse it.
        pendingExport = null
        if (batch == null) {
            runCatching { onAborted() }
            return
        }

        val nowElapsed = elapsedClockMs()
        if (batch.queue.isEmpty() ||
            _uiState.value.isWipeActive ||
            nowElapsed > batch.expiresAtElapsedMs ||
            vaultRepository.currentWipeGeneration() != batch.expectedWipeGeneration
        ) {
            runCatching { onAborted() }
            _events.trySend(VaultUiEvent.ExportFailed)
            return
        }

        val currentEntry = batch.queue.first()
        val remaining = batch.queue.drop(1)
        _uiState.update { it.copy(isExporting = true) }

        viewModelScope.launch(ioDispatcher) {
            var succeeded = false
            try {
                if (_uiState.value.isWipeActive ||
                    vaultRepository.currentWipeGeneration() != batch.expectedWipeGeneration
                ) {
                    throw IllegalStateException("Vault wiped during export")
                }
                val stream = openOutputStream()
                    ?: throw IllegalStateException("Unable to open SAF output stream")
                stream.use { output ->
                    vaultRepository.exportDecryptedToStream(currentEntry, output)
                    output.flush()
                }
                succeeded = true
            } catch (ce: CancellationException) {
                runCatching { onAborted() }
                throw ce
            } catch (_: Exception) {
                runCatching { onAborted() }
                succeeded = false
            } finally {
                _uiState.update { it.copy(isExporting = false) }
            }

            if (!succeeded) {
                _events.trySend(VaultUiEvent.ExportFailed)
                return@launch
            }

            val totalExported = batch.exportedCount + 1
            // Never auto-relaunch DocumentsUI for files #2..N if vault auto-locked or wiped.
            if (remaining.isNotEmpty() &&
                vaultAuthGate.isSessionValid() &&
                !_uiState.value.isWipeActive &&
                elapsedClockMs() <= batch.expiresAtElapsedMs &&
                vaultRepository.currentWipeGeneration() == batch.expectedWipeGeneration
            ) {
                val next = remaining.first()
                pendingExport = batch.copy(
                    queue = remaining,
                    exportedCount = totalExported,
                )
                _events.trySend(
                    VaultUiEvent.LaunchSafExport(
                        entry = next,
                        suggestedName = VaultPolicy.suggestedExportFileName(next),
                        mimeType = VaultPolicy.mimeTypeFor(next),
                    ),
                )
            } else if (remaining.isNotEmpty()) {
                _uiState.update { it.copy(selectedIds = emptySet()) }
                _events.trySend(VaultUiEvent.ExportFailed)
            } else {
                _uiState.update { it.copy(selectedIds = emptySet()) }
                _events.trySend(VaultUiEvent.ExportSuccess(totalExported))
            }
        }
    }

    fun cancelPendingExport() {
        val batch = pendingExport
        pendingExport = null
        if (batch != null && batch.exportedCount > 0) {
            _events.trySend(VaultUiEvent.ExportSuccess(batch.exportedCount))
        }
    }

    fun notifyExportLaunchFailed() {
        pendingExport = null
        _events.trySend(VaultUiEvent.ExportFailed)
    }

    private fun startLockoutTicker() {
        lockoutTickerJob?.cancel()
        lockoutTickerJob = viewModelScope.launch(defaultDispatcher) {
            while (true) {
                delay(LOCKOUT_TICK_MS)
                val remaining = lockoutTracker.peekRemainingSeconds(wallClockMs())
                if (remaining <= 0) {
                    _uiState.update {
                        it.copy(
                            lockoutRemainingSec = 0,
                            pinErrorLockedOut = false,
                        )
                    }
                    break
                } else {
                    _uiState.update {
                        it.copy(
                            lockoutRemainingSec = remaining,
                            pinErrorLockedOut = true,
                        )
                    }
                }
            }
        }
    }

    private fun clearSensitiveUiState(clearPendingExport: Boolean) {
        previewPort.clearAll()
        clearPinBuffer()
        if (clearPendingExport) {
            pendingExport = null
        }
        _uiState.update {
            it.copy(
                selectedIds = emptySet(),
                corruptedEntryIds = emptySet(),
                enteredPinLength = 0,
            )
        }
    }

    private fun clearPinBuffer() {
        Arrays.fill(pinBuffer, '\u0000')
        pinLength = 0
    }

    override fun onCleared() {
        lockoutTickerJob?.cancel()
        loadIndexJob?.cancel()
        clearPinBuffer()
        pendingExport = null
        previewPort.clearAll()
        super.onCleared()
    }

    private data class VaultCombinedInput(
        val unlocked: Boolean,
        val entries: List<VaultEntry>,
        val safetyState: SafetyState,
        val secPrefs: SecurityPreferences,
        val filter: VaultMediaFilter,
    )

    companion object {
        private const val LOCKOUT_TICK_MS = 250L
        private const val EXPORT_TOKEN_TTL_MS = 60_000L
    }
}
