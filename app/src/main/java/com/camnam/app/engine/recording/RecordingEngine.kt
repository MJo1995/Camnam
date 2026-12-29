package com.camnam.app.engine.recording

import android.content.Context
import android.os.PowerManager
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Orchestrates CamNam's headless stealth video recording pipeline (`ARCHITECTURE.md §2.3`):
 * - [Camera2SessionController] (`TEMPLATE_RECORD` + `MediaRecorder` + `FLASH_MODE_TORCH`)
 * - [ChunkSegmentManager] (2–5 minute rolling staging chunks -> encrypted thumbnail + `.cnv`)
 * - [StorageBatteryGuard] (`< 250 MB` free storage + recording-scoped `ACTION_BATTERY_CHANGED` `<= 3%`)
 * - Atomic MP4 `moov` finalization inside `withContext(NonCancellable + ioDispatcher)` holding
 *   the `camnam:recording_flush` `PARTIAL_WAKE_LOCK` (`60_000ms` cap, always released in `finally`).
 */
@Singleton
class RecordingEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val camera2SessionController: Camera2SessionController,
    private val chunkSegmentManager: ChunkSegmentManager,
    private val storageBatteryGuard: StorageBatteryGuard,
    private val vaultRepository: VaultRepository,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val lifecycleMutex = Mutex()
    private val rollingEncryptionJobs = CopyOnWriteArrayList<Job>()

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private var activeLens: CameraLens = CameraLens.BACK
    private var lastEncryptedEntryId: String? = null

    /**
     * Starts a stealth recording session with [sessionId] and [config].
     * Pre-checks free storage (`>= 250 MB`) before opening Camera2 or starting `MediaRecorder`.
     */
    suspend fun startRecording(
        sessionId: String,
        config: RecordingConfig,
        callbacks: RecordingCallbacks,
    ): Boolean = lifecycleMutex.withLock {
        if (_activeSessionId.value != null) {
            return@withLock false
        }

        vaultRepository.ensureVaultStructure()
        val freeBytes = storageBatteryGuard.availableBytes()
        if (StorageBatteryGuard.isLowStorage(freeBytes)) {
            callbacks.onLowStorage(freeBytes)
            return@withLock false
        }

        val initialChunkFile = chunkSegmentManager.prepareInitialChunk(sessionId)
        activeLens = config.lensFacing
        lastEncryptedEntryId = null
        rollingEncryptionJobs.clear()

        storageBatteryGuard.startMonitoring(
            scope = applicationScope,
            onLowStorage = { bytes -> callbacks.onLowStorage(bytes) },
            onBatteryEmergencyCutoff = { pct -> callbacks.onBatteryEmergencyCutoff(pct) },
        )

        val sessionListener = object : Camera2SessionListener {
            override fun onChunkRolloverApproaching(): File? {
                storageBatteryGuard.checkStorageNow()
                return chunkSegmentManager.prepareNextChunk(sessionId)
            }

            override fun onNextOutputFileStarted() {
                val completed = chunkSegmentManager.onNextChunkStarted(sessionId) ?: return
                val lensSnapshot = activeLens
                val job = applicationScope.launch(ioDispatcher) {
                    runCatching {
                        chunkSegmentManager.finalizeAndEncryptChunk(
                            chunk = completed,
                            lensFacing = lensSnapshot,
                            discardStaging = false,
                        )
                    }.onSuccess { entryId ->
                        if (entryId != null) {
                            lastEncryptedEntryId = entryId
                            callbacks.onChunkEncrypted(entryId)
                        }
                    }.onFailure { err ->
                        callbacks.onHardwareError(
                            component = "VaultCryptoEngine",
                            message = err.message ?: "Chunk encryption failed",
                            fatal = false,
                        )
                    }
                }
                rollingEncryptionJobs += job
                job.invokeOnCompletion { rollingEncryptionJobs.remove(job) }
            }

            override fun onHardwareError(component: String, message: String, fatal: Boolean) {
                callbacks.onHardwareError(component, message, fatal)
            }
        }

        return@withLock try {
            camera2SessionController.startSession(
                config = config,
                initialOutputFile = initialChunkFile,
                listener = sessionListener,
            )
            _activeSessionId.value = sessionId
            _isRecording.value = true
            true
        } catch (t: Throwable) {
            storageBatteryGuard.stopMonitoring()
            chunkSegmentManager.takeActiveChunkForFinalization(sessionId)?.file?.delete()
            _activeSessionId.value = null
            _isRecording.value = false
            callbacks.onHardwareError(
                component = "RecordingEngine",
                message = t.message ?: "Failed to start Camera2 stealth recording",
                fatal = true,
            )
            false
        }
    }

    /**
     * Toggles the in-session Camera2 flashlight strictly via `CaptureRequest.FLASH_MODE_TORCH`.
     */
    fun setTorchEnabled(sessionId: String, enabled: Boolean): Boolean {
        if (_activeSessionId.value != sessionId) return false
        return camera2SessionController.setTorchEnabled(enabled)
    }

    /**
     * Atomically stops Camera2 + `MediaRecorder`, flushes the MP4 `moov` atom, closes Camera2
     * (`onClosed()` wait), encrypts the final staging chunk (unless [discardStaging] is `true`),
     * deletes `.mp4.tmp`, and releases the `camnam:recording_flush` `PARTIAL_WAKE_LOCK`.
     */
    suspend fun stopAndFinalizeAtomic(
        sessionId: String,
        discardStaging: Boolean,
    ): RecordingFlushResult = withContext(NonCancellable + ioDispatcher) {
        lifecycleMutex.withLock {
            val powerManager = context.getSystemService(PowerManager::class.java)
            val flushWakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                FLUSH_WAKELOCK_TAG,
            )?.apply {
                setReferenceCounted(false)
            }

            try {
                flushWakeLock?.acquire(FLUSH_WAKELOCK_TIMEOUT_MS)

                // Immediately unregister recording-scoped ACTION_BATTERY_CHANGED and 30s storage job.
                storageBatteryGuard.stopMonitoring()

                val stopError = camera2SessionController.stopAndClose()

                // Drain or cancel any in-flight rolling chunk encryptions.
                val pendingJobs = rollingEncryptionJobs.toList()
                rollingEncryptionJobs.clear()
                if (discardStaging) {
                    pendingJobs.forEach { it.cancel() }
                } else {
                    pendingJobs.forEach { job -> runCatching { job.join() } }
                }

                val finalChunk = chunkSegmentManager.takeActiveChunkForFinalization(sessionId)
                var finalEntryId: String? = lastEncryptedEntryId
                var encryptionError: String? = null

                if (finalChunk != null) {
                    try {
                        val encryptedId = chunkSegmentManager.finalizeAndEncryptChunk(
                            chunk = finalChunk,
                            lensFacing = activeLens,
                            discardStaging = discardStaging,
                        )
                        if (encryptedId != null) {
                            finalEntryId = encryptedId
                        }
                    } catch (t: Throwable) {
                        encryptionError = t.message ?: "Final chunk encryption failed"
                    }
                }

                val combinedError = when {
                    discardStaging -> null
                    encryptionError != null -> encryptionError
                    finalEntryId == null && stopError != null -> stopError
                    else -> null
                }

                RecordingFlushResult(
                    sessionId = sessionId,
                    encryptedFileId = if (discardStaging) null else finalEntryId,
                    error = combinedError,
                )
            } finally {
                _activeSessionId.value = null
                _isRecording.value = false
                lastEncryptedEntryId = null
                if (flushWakeLock != null && flushWakeLock.isHeld) {
                    runCatching { flushWakeLock.release() }
                }
            }
        }
    }

    companion object {
        const val FLUSH_WAKELOCK_TAG = "camnam:recording_flush"
        const val FLUSH_WAKELOCK_TIMEOUT_MS = 60_000L
    }
}
