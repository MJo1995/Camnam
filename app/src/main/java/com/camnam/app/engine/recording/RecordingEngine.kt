package com.camnam.app.engine.recording

import android.content.Context
import android.os.PowerManager
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WakeLock handle returned by [RecordingWakeLockPort], enabling JVM unit verification of
 * guaranteed `release()` in `finally`.
 */
internal interface RecordingWakeLockHandle {
    fun release()
}

internal fun interface RecordingWakeLockPort {
    fun acquire(tag: String, timeoutMs: Long): RecordingWakeLockHandle?
}

/**
 * Orchestrates CamNam's headless stealth video recording pipeline (`ARCHITECTURE.md §2.3`):
 * - [RecordingCameraPort] / [Camera2SessionController] (`TEMPLATE_RECORD` + `MediaRecorder` + `FLASH_MODE_TORCH`)
 * - [ChunkSegmentManager] (2–5 minute rolling staging chunks -> encrypted thumbnail + `.cnv`)
 * - [StorageBatteryGuard] (`< 250 MB` free storage + recording-scoped `ACTION_BATTERY_CHANGED` `<= 3%`)
 * - Atomic MP4 `moov` finalization inside `withContext(NonCancellable + ioDispatcher)` holding
 *   the `camnam:recording_flush` `PARTIAL_WAKE_LOCK` (`60_000ms` cap, always released in `finally`).
 */
@Singleton
class RecordingEngine internal constructor(
    private val cameraPort: RecordingCameraPort,
    private val wakeLockPort: RecordingWakeLockPort,
    private val chunkSegmentManager: ChunkSegmentManager,
    private val storageBatteryGuard: StorageBatteryGuard,
    private val vaultRepository: VaultRepository,
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val fieldDiagnosticStore: FieldDiagnosticStore? = null,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        camera2SessionController: Camera2SessionController,
        chunkSegmentManager: ChunkSegmentManager,
        storageBatteryGuard: StorageBatteryGuard,
        vaultRepository: VaultRepository,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        cameraPort = camera2SessionController,
        wakeLockPort = AndroidRecordingWakeLockPort(context),
        chunkSegmentManager = chunkSegmentManager,
        storageBatteryGuard = storageBatteryGuard,
        vaultRepository = vaultRepository,
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
        fieldDiagnosticStore = fieldDiagnosticStore,
    )

    private val lifecycleMutex = Mutex()
    private val rollingJobsLock = Any()
    private val rollingEncryptionJobs = mutableListOf<Job>()
    private val cancelledSessionIds = ArrayDeque<String>()
    private val discardRequested = AtomicBoolean(false)

    private var acceptingRollingJobs: Boolean = false
    private var activeRollingSessionId: String? = null

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private var activeLens: CameraLens = CameraLens.BACK

    @Volatile
    private var lastEncryptedEntryId: String? = null

    /**
     * Starts a stealth recording session with [sessionId] and [config].
     *
     * Pre-checks:
     * 1. Rejects already-cancelled or superseded sessions (prevents ghost recordings on rapid stop/preemption).
     * 2. Pre-checks free storage (`>= 250 MB`) BEFORE opening Camera2.
     * 3. Pre-checks current battery (`> 3%`) BEFORE opening Camera2.
     * 4. Starts [StorageBatteryGuard] monitoring ONLY after Camera2 + `MediaRecorder` succeed.
     */
    suspend fun startRecording(
        sessionId: String,
        config: RecordingConfig,
        callbacks: RecordingCallbacks,
        isSessionStillActive: () -> Boolean = { true },
    ): Boolean = lifecycleMutex.withLock {
        if (_activeSessionId.value != null) {
            return@withLock false
        }
        if (sessionId in cancelledSessionIds || !isSessionStillActive()) {
            return@withLock false
        }

        return@withLock try {
            vaultRepository.ensureVaultStructure()
            val freeBytes = storageBatteryGuard.availableBytes()
            if (StorageBatteryGuard.isLowStorage(freeBytes)) {
                callbacks.onLowStorage(freeBytes)
                return@withLock false
            }

            val currentBatteryPct = storageBatteryGuard.currentBatteryPct()
            if (currentBatteryPct != null && StorageBatteryGuard.isEmergencyBatteryCutoff(currentBatteryPct)) {
                callbacks.onBatteryEmergencyCutoff(currentBatteryPct)
                return@withLock false
            }

            val initialChunkFile = chunkSegmentManager.prepareInitialChunk(sessionId)
            activeLens = config.lensFacing
            lastEncryptedEntryId = null
            discardRequested.set(false)
            synchronized(rollingJobsLock) {
                rollingEncryptionJobs.clear()
                activeRollingSessionId = sessionId
                acceptingRollingJobs = true
            }

            val sessionListener = object : Camera2SessionListener {
                override fun onChunkRolloverApproaching(): File? {
                    storageBatteryGuard.checkStorageNow()
                    return chunkSegmentManager.prepareNextChunk(sessionId)
                }

                override fun onNextOutputFileStarted() {
                    val completed = chunkSegmentManager.onNextChunkStarted(sessionId) ?: return
                    val lensSnapshot = activeLens
                    val job: Job? = synchronized(rollingJobsLock) {
                        if (!acceptingRollingJobs || discardRequested.get()) {
                            completed.file.delete()
                            null
                        } else {
                            val created = applicationScope.launch(
                                context = ioDispatcher,
                                start = CoroutineStart.LAZY,
                            ) {
                                runCatching {
                                    chunkSegmentManager.finalizeAndEncryptChunk(
                                        chunk = completed,
                                        lensFacing = lensSnapshot,
                                        discardStaging = false,
                                        isDiscardRequested = { discardRequested.get() },
                                    )
                                }.onSuccess { entryId ->
                                    if (entryId != null && !discardRequested.get()) {
                                        lastEncryptedEntryId = entryId
                                        callbacks.onChunkEncrypted(entryId)
                                    }
                                }.onFailure { err ->
                                    if (!discardRequested.get()) {
                                        callbacks.onHardwareError(
                                            component = "VaultCryptoEngine",
                                            message = err.message ?: "Chunk encryption failed",
                                            fatal = false,
                                        )
                                    }
                                }
                            }
                            rollingEncryptionJobs += created
                            created.invokeOnCompletion {
                                if (discardRequested.get() && completed.file.exists()) {
                                    completed.file.delete()
                                }
                                synchronized(rollingJobsLock) {
                                    rollingEncryptionJobs.remove(created)
                                }
                            }
                            created
                        }
                    }
                    job?.start()
                }

                override fun onHardwareError(component: String, message: String, fatal: Boolean) {
                    callbacks.onHardwareError(component, message, fatal)
                }
            }

            cameraPort.startSession(
                config = config,
                initialOutputFile = initialChunkFile,
                listener = sessionListener,
            )
            _activeSessionId.value = sessionId
            _isRecording.value = true
            storageBatteryGuard.startMonitoring(
                scope = applicationScope,
                onLowStorage = { bytes -> callbacks.onLowStorage(bytes) },
                onBatteryEmergencyCutoff = { pct -> callbacks.onBatteryEmergencyCutoff(pct) },
            )
            true
        } catch (ce: CancellationException) {
            cleanupFailedStart(sessionId)
            throw ce
        } catch (err: Error) {
            throw err
        } catch (t: Throwable) {
            fieldDiagnosticStore?.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = TAG_RECORDING_ENGINE,
                throwable = t,
            )
            cleanupFailedStart(sessionId)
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
        return cameraPort.setTorchEnabled(enabled)
    }

    /**
     * Atomically stops Camera2 + `MediaRecorder`, flushes the MP4 `moov` atom, closes Camera2
     * (`onClosed()` wait), drains/cancels rolling encryption jobs, encrypts the final staging
     * chunk (unless [discardStaging] is `true` or the MP4 is corrupt after a stop failure),
     * deletes `.mp4.tmp`, and releases the `camnam:recording_flush` `PARTIAL_WAKE_LOCK`.
     */
    suspend fun stopAndFinalizeAtomic(
        sessionId: String,
        discardStaging: Boolean,
    ): RecordingFlushResult {
        // Synchronously pre-signal discard BEFORE switching to ioDispatcher so any rolling
        // encryption coroutine already queued or mid-flight on ioDispatcher aborts immediately.
        if (discardStaging) {
            synchronized(rollingJobsLock) {
                if (activeRollingSessionId == sessionId) {
                    discardRequested.set(true)
                    acceptingRollingJobs = false
                }
            }
        }
        return withContext(NonCancellable + ioDispatcher) {
            lifecycleMutex.withLock {
                val activeId = _activeSessionId.value
                if (activeId == null) {
                    recordCancelledSessionLocked(sessionId)
                    // Clean up any pre-created staging chunk if startRecording never completed.
                    chunkSegmentManager.takeActiveChunkForFinalization(sessionId)?.file?.delete()
                    return@withLock RecordingFlushResult(
                        sessionId = sessionId,
                        encryptedFileId = null,
                        error = null,
                    )
                }
                if (activeId != sessionId) {
                    // Never tear down a different newer session's live camera.
                    recordCancelledSessionLocked(sessionId)
                    return@withLock RecordingFlushResult(
                        sessionId = sessionId,
                        encryptedFileId = null,
                        error = null,
                    )
                }

                val flushWakeLock = wakeLockPort.acquire(FLUSH_WAKELOCK_TAG, FLUSH_WAKELOCK_TIMEOUT_MS)

                try {
                    if (discardStaging) {
                        discardRequested.set(true)
                    }

                    // Immediately unregister recording-scoped ACTION_BATTERY_CHANGED and 30s storage job.
                    storageBatteryGuard.stopMonitoring()

                    val stopError = cameraPort.stopAndClose()

                    // Freeze and drain ALL in-flight rolling chunk encryptions before returning
                    // so P1 RemoteWipe never races against an ongoing NonCancellable vault write.
                    val pendingJobs = synchronized(rollingJobsLock) {
                        acceptingRollingJobs = false
                        val snapshot = rollingEncryptionJobs.toList()
                        rollingEncryptionJobs.clear()
                        snapshot
                    }
                    if (discardStaging) {
                        pendingJobs.forEach { job -> runCatching { job.cancelAndJoin() } }
                    } else {
                        pendingJobs.forEach { job -> runCatching { job.join() } }
                    }

                    val finalChunk = chunkSegmentManager.takeActiveChunkForFinalization(sessionId)
                    var finalEntryId: String? = if (discardStaging) null else lastEncryptedEntryId
                    var encryptionError: String? = null

                    if (finalChunk != null) {
                        val corruptOnStopError = stopError != null &&
                            !chunkSegmentManager.isPlayableStagingFile(finalChunk.file)
                        if (discardStaging || corruptOnStopError) {
                            if (finalChunk.file.exists()) {
                                finalChunk.file.delete()
                            }
                        } else {
                            try {
                                val encryptedId = chunkSegmentManager.finalizeAndEncryptChunk(
                                    chunk = finalChunk,
                                    lensFacing = activeLens,
                                    discardStaging = false,
                                    isDiscardRequested = { discardRequested.get() },
                                )
                                if (encryptedId != null) {
                                    finalEntryId = encryptedId
                                }
                            } catch (t: Throwable) {
                                encryptionError = t.message ?: "Final chunk encryption failed"
                            }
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
                    synchronized(rollingJobsLock) {
                        acceptingRollingJobs = false
                        if (activeRollingSessionId == sessionId) {
                            activeRollingSessionId = null
                        }
                    }
                    _activeSessionId.value = null
                    _isRecording.value = false
                    lastEncryptedEntryId = null
                    runCatching { flushWakeLock?.release() }
                }
            }
        }
    }

    private fun cleanupFailedStart(sessionId: String) {
        synchronized(rollingJobsLock) {
            acceptingRollingJobs = false
            if (activeRollingSessionId == sessionId) {
                activeRollingSessionId = null
            }
        }
        runCatching { storageBatteryGuard.stopMonitoring() }
        runCatching { chunkSegmentManager.takeActiveChunkForFinalization(sessionId)?.file?.delete() }
        _activeSessionId.value = null
        _isRecording.value = false
    }

    private fun recordCancelledSessionLocked(sessionId: String) {
        if (sessionId in cancelledSessionIds) return
        cancelledSessionIds.addLast(sessionId)
        while (cancelledSessionIds.size > MAX_CANCELLED_SESSION_HISTORY) {
            cancelledSessionIds.removeFirst()
        }
    }

    private class AndroidRecordingWakeLockPort(
        private val context: Context,
    ) : RecordingWakeLockPort {
        override fun acquire(tag: String, timeoutMs: Long): RecordingWakeLockHandle? {
            val powerManager = context.getSystemService(PowerManager::class.java) ?: return null
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
            }
            wakeLock.acquire(timeoutMs)
            return object : RecordingWakeLockHandle {
                override fun release() {
                    if (wakeLock.isHeld) {
                        runCatching { wakeLock.release() }
                    }
                }
            }
        }
    }

    companion object {
        const val FLUSH_WAKELOCK_TAG = "camnam:recording_flush"
        private const val TAG_RECORDING_ENGINE = "RECORDING_ENGINE"
        const val FLUSH_WAKELOCK_TIMEOUT_MS = 60_000L
        private const val MAX_CANCELLED_SESSION_HISTORY = 32
    }
}
