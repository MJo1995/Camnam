package com.camnam.app.ui.vault

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.crypto.VaultDataSource
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.navigation.CamNamRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface VaultPlayerUiEvent {
    data class LaunchSafExport(
        val suggestedName: String,
        val mimeType: String,
    ) : VaultPlayerUiEvent

    data object ExportSuccess : VaultPlayerUiEvent
    data object ExportFailed : VaultPlayerUiEvent
    data object DeleteFailed : VaultPlayerUiEvent
}

data class VaultPlayerUiState(
    val isUnlocked: Boolean = false,
    val entry: VaultEntry? = null,
    val mediaFile: File? = null,
    val photoBitmap: Bitmap? = null,
    val isLoadingPhoto: Boolean = false,
    val decryptError: Boolean = false,
    val shouldCloseViewer: Boolean = false,
    val awaitingSafResult: Boolean = false,
    val isExporting: Boolean = false,
)

private data class PendingSingleExport(
    val entry: VaultEntry,
    val expectedWipeGeneration: Long,
    val expiresAtElapsedMs: Long,
)

/**
 * ViewModel backing `Route.VaultPlayer(fileId)` (`VaultMediaViewer`).
 *
 * Security invariants:
 * - Immediately hides media, releases `ExoPlayer`, cancels photo decode jobs, and sets
 *   `shouldCloseViewer = true` on lock (`ON_STOP`/2-min inactivity), real `RemoteWipe`, or delete.
 * - Keeps the route's SAF `CreateDocument` launcher alive strictly while [VaultPlayerUiState.awaitingSafResult]
 *   is `true` (never showing media while locked), uses monotonic `60s` TTL, deletes partial SAF files
 *   on abort/error, and closes immediately back to `VaultLockGate` once the result finishes.
 * - Rejects direct navigation to `INTRUDER_PHOTO` in `play` flavor.
 */
@HiltViewModel
class VaultPlayerViewModel internal constructor(
    private val fileId: String,
    private val vaultAuthGate: VaultAuthGate,
    private val vaultRepository: VaultRepository,
    val vaultDataSourceFactory: VaultDataSource.Factory,
    private val safetyCoordinator: SafetyCoordinator,
    private val capabilities: FlavorCapabilities,
    private val previewPort: VaultMediaPreviewPort,
    private val ioDispatcher: CoroutineDispatcher,
    private val elapsedClockMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        savedStateHandle: SavedStateHandle,
        vaultAuthGate: VaultAuthGate,
        vaultRepository: VaultRepository,
        vaultDataSourceFactory: VaultDataSource.Factory,
        safetyCoordinator: SafetyCoordinator,
        capabilities: FlavorCapabilities,
        previewPort: VaultMediaPreviewPort,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        fileId = resolveFileId(savedStateHandle),
        vaultAuthGate = vaultAuthGate,
        vaultRepository = vaultRepository,
        vaultDataSourceFactory = vaultDataSourceFactory,
        safetyCoordinator = safetyCoordinator,
        capabilities = capabilities,
        previewPort = previewPort,
        ioDispatcher = ioDispatcher,
        elapsedClockMs = SystemClock::elapsedRealtime,
    )

    private var initialWipeGeneration = vaultRepository.currentWipeGeneration()
    private var loadedPhotoEntryId: String? = null
    private var photoLoadJob: Job? = null
    private var pendingExport: PendingSingleExport? = null

    private val _events = Channel<VaultPlayerUiEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val _uiState = MutableStateFlow(
        VaultPlayerUiState(
            isUnlocked = vaultAuthGate.isSessionValid(),
            shouldCloseViewer = !vaultAuthGate.isSessionValid() || fileId.isBlank(),
        ),
    )
    val uiState: StateFlow<VaultPlayerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                vaultAuthGate.isUnlocked,
                vaultRepository.entries,
                safetyCoordinator.snapshot,
            ) { unlocked, entries, snapshot ->
                Triple(unlocked, entries, snapshot.state)
            }.collect { (unlocked, entries, safetyState) ->
                val isRealWipe = safetyState is SafetyState.RemoteWipe && !safetyState.simulatedOnly
                val wipedSinceOpen = vaultRepository.currentWipeGeneration() > initialWipeGeneration
                if (!unlocked || isRealWipe || wipedSinceOpen || fileId.isBlank()) {
                    photoLoadJob?.cancel()
                    photoLoadJob = null
                    previewPort.evictFullPhoto(fileId)
                    loadedPhotoEntryId = null
                    if (isRealWipe || wipedSinceOpen) {
                        previewPort.clearAll()
                        pendingExport = null
                    }
                    _uiState.update {
                        it.copy(
                            isUnlocked = unlocked,
                            entry = null,
                            mediaFile = null,
                            photoBitmap = null,
                            isLoadingPhoto = false,
                            awaitingSafResult = if (isRealWipe || wipedSinceOpen) false else it.awaitingSafResult,
                            shouldCloseViewer = true,
                        )
                    }
                    return@collect
                }

                val matched = entries.firstOrNull { it.id == fileId }
                val allowedForFlavor = matched != null && (
                    capabilities.supportsDeviceAdmin || matched.mediaType == VaultMediaType.VIDEO
                    )
                if (matched == null || !allowedForFlavor) {
                    photoLoadJob?.cancel()
                    photoLoadJob = null
                    previewPort.evict(fileId)
                    _uiState.update {
                        it.copy(
                            isUnlocked = true,
                            entry = null,
                            mediaFile = null,
                            photoBitmap = null,
                            isLoadingPhoto = false,
                            shouldCloseViewer = true,
                        )
                    }
                    return@collect
                }

                val mediaFile = runCatching {
                    vaultRepository.mediaFileFor(matched.id, matched.mediaType)
                }.getOrNull()
                if (mediaFile == null || !mediaFile.exists()) {
                    _uiState.update {
                        it.copy(
                            isUnlocked = true,
                            entry = matched,
                            mediaFile = null,
                            decryptError = true,
                            shouldCloseViewer = false,
                        )
                    }
                    return@collect
                }

                _uiState.update {
                    it.copy(
                        isUnlocked = true,
                        entry = matched,
                        mediaFile = mediaFile,
                        shouldCloseViewer = false,
                    )
                }

                if (matched.mediaType == VaultMediaType.INTRUDER_PHOTO && loadedPhotoEntryId != matched.id) {
                    loadedPhotoEntryId = matched.id
                    loadPhotoInMemory(matched)
                }
            }
        }
    }

    private fun loadPhotoInMemory(entry: VaultEntry) {
        photoLoadJob?.cancel()
        _uiState.update { it.copy(isLoadingPhoto = true, decryptError = false) }
        photoLoadJob = viewModelScope.launch(ioDispatcher) {
            when (val result = previewPort.loadFullPhoto(entry)) {
                is VaultBitmapResult.Loaded -> {
                    _uiState.update { current ->
                        if (current.isUnlocked && !current.shouldCloseViewer) {
                            current.copy(
                                isLoadingPhoto = false,
                                photoBitmap = result.bitmap,
                                decryptError = false,
                            )
                        } else {
                            current
                        }
                    }
                }
                VaultBitmapResult.Missing,
                VaultBitmapResult.DecryptError,
                -> _uiState.update {
                    it.copy(
                        isLoadingPhoto = false,
                        photoBitmap = null,
                        decryptError = true,
                    )
                }
            }
        }
    }

    fun onUserActivity() {
        vaultAuthGate.touchActivity()
    }

    fun onPlaybackError() {
        _uiState.update { it.copy(decryptError = true) }
    }

    fun deleteCurrentEntry() {
        val current = _uiState.value.entry ?: return
        if (!vaultAuthGate.touchActivity()) return
        viewModelScope.launch(ioDispatcher) {
            val deleted = runCatching { vaultRepository.deleteEntry(current.id) }.getOrDefault(false)
            if (deleted) {
                previewPort.evict(current.id)
                _uiState.update {
                    it.copy(
                        photoBitmap = null,
                        entry = null,
                        mediaFile = null,
                        shouldCloseViewer = true,
                    )
                }
            } else {
                _events.trySend(VaultPlayerUiEvent.DeleteFailed)
            }
        }
    }

    fun prepareSingleExport() {
        val current = _uiState.value.entry ?: return
        if (!vaultAuthGate.isSessionValid() || _uiState.value.shouldCloseViewer) return
        pendingExport = PendingSingleExport(
            entry = current,
            expectedWipeGeneration = vaultRepository.currentWipeGeneration(),
            expiresAtElapsedMs = elapsedClockMs() + EXPORT_TOKEN_TTL_MS,
        )
        _uiState.update { it.copy(awaitingSafResult = true) }
        _events.trySend(
            VaultPlayerUiEvent.LaunchSafExport(
                suggestedName = VaultPolicy.suggestedExportFileName(current),
                mimeType = VaultPolicy.mimeTypeFor(current),
            ),
        )
    }

    fun exportToStream(
        openOutputStream: () -> OutputStream?,
        onAborted: () -> Unit = {},
    ) {
        val request = pendingExport
        pendingExport = null
        if (request == null ||
            elapsedClockMs() > request.expiresAtElapsedMs ||
            vaultRepository.currentWipeGeneration() != request.expectedWipeGeneration
        ) {
            runCatching { onAborted() }
            _uiState.update { it.copy(awaitingSafResult = false) }
            _events.trySend(VaultPlayerUiEvent.ExportFailed)
            return
        }
        _uiState.update { it.copy(isExporting = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                if (vaultRepository.currentWipeGeneration() != request.expectedWipeGeneration) {
                    throw IllegalStateException("Vault wiped during export")
                }
                val stream = openOutputStream() ?: throw IllegalStateException("Null SAF stream")
                stream.use { output ->
                    vaultRepository.exportDecryptedToStream(request.entry, output)
                    output.flush()
                }
                _events.trySend(VaultPlayerUiEvent.ExportSuccess)
            } catch (ce: CancellationException) {
                runCatching { onAborted() }
                throw ce
            } catch (_: Exception) {
                runCatching { onAborted() }
                _events.trySend(VaultPlayerUiEvent.ExportFailed)
            } finally {
                _uiState.update { it.copy(isExporting = false, awaitingSafResult = false) }
            }
        }
    }

    fun cancelPendingExport() {
        pendingExport = null
        _uiState.update { it.copy(awaitingSafResult = false) }
    }

    fun notifyExportLaunchFailed() {
        pendingExport = null
        _uiState.update { it.copy(awaitingSafResult = false) }
        _events.trySend(VaultPlayerUiEvent.ExportFailed)
    }

    override fun onCleared() {
        photoLoadJob?.cancel()
        pendingExport = null
        if (fileId.isNotBlank()) {
            previewPort.evictFullPhoto(fileId)
        }
        _uiState.update { it.copy(photoBitmap = null) }
        super.onCleared()
    }

    companion object {
        private const val EXPORT_TOKEN_TTL_MS = 60_000L

        private fun resolveFileId(savedStateHandle: SavedStateHandle): String =
            runCatching { savedStateHandle.toRoute<CamNamRoute.VaultPlayer>().fileId }.getOrDefault("")
    }
}
