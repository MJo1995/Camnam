package com.camnam.app.direct.admin

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.recording.RecordingEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

sealed interface IntruderCaptureOutcome {
    data class Captured(val entryId: String, val encryptedFile: File) : IntruderCaptureOutcome
    data object SkippedRecordingActive : IntruderCaptureOutcome
    data class Failed(val reason: String) : IntruderCaptureOutcome
}

/**
 * Single-shot silent front-camera capture port enabling deterministic JVM verification of
 * encryption-to-vault, zero plaintext on disk, recording preemption skipping, and error cleanup.
 */
interface IntruderCameraPort {
    fun hasCameraPermission(): Boolean
    suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray
}

@Singleton
class AndroidIntruderCameraPort @Inject constructor(
    @ApplicationContext private val context: Context,
) : IntruderCameraPort {

    override fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
        if (!hasCameraPermission()) {
            throw SecurityException("CAMERA permission not granted")
        }

        val cameraManager = context.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("CameraManager unavailable")
        val cameraId = resolveFrontCameraId(cameraManager)
            ?: throw IllegalStateException("Front camera unavailable")
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val outputSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.toList()
            .orEmpty()
        val chosenSize = selectJpegSize(outputSizes.map { it.width to it.height })

        var thread: HandlerThread? = null
        var imageReader: ImageReader? = null
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        val closedDeferred = CompletableDeferred<Unit>()
        val fatalCameraError = CompletableDeferred<ByteArray>()

        try {
            val startedThread = HandlerThread(CAMERA_THREAD_NAME).apply { start() }
            thread = startedThread
            val handler = Handler(startedThread.looper)
            val executor = Executor { cmd -> handler.post(cmd) }

            val reader = ImageReader.newInstance(chosenSize.first, chosenSize.second, ImageFormat.JPEG, 2)
            imageReader = reader
            val imageBytesDeferred = CompletableDeferred<ByteArray>()

            reader.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (imageBytesDeferred.isCompleted) return@setOnImageAvailableListener
                    val plane = image.planes.firstOrNull()
                    if (plane != null) {
                        val buf = plane.buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        // Zero immediately if deferred already timed out or completed.
                        if (!imageBytesDeferred.complete(bytes)) {
                            Arrays.fill(bytes, 0)
                        }
                    } else {
                        imageBytesDeferred.completeExceptionally(IllegalStateException("Empty JPEG plane"))
                    }
                } catch (t: Throwable) {
                    imageBytesDeferred.completeExceptionally(t)
                } finally {
                    image.close()
                }
            }, handler)

            // Single overall timeout bounding open + session configure + still capture + frame read.
            return withTimeout(timeoutMs) {
                val device = openCamera(cameraManager, cameraId, handler, closedDeferred, imageBytesDeferred, fatalCameraError)
                cameraDevice = device

                val session = createStillSession(device, reader, executor, fatalCameraError)
                captureSession = session

                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                }.build()

                session.capture(request, null, handler)
                imageBytesDeferred.await()
            }
        } finally {
            // Guaranteed Camera2, ImageReader, and HandlerThread teardown even on timeout, error, or cancel.
            withContext(NonCancellable) {
                runCatching { captureSession?.stopRepeating() }
                runCatching { captureSession?.abortCaptures() }
                runCatching { captureSession?.close() }
                val device = cameraDevice
                if (device != null) {
                    runCatching { device.close() }
                    withTimeoutOrNull(CAMERA_CLOSE_TIMEOUT_MS) { closedDeferred.await() }
                }
                runCatching { imageReader?.setOnImageAvailableListener(null, null) }
                runCatching { imageReader?.close() }
                runCatching { thread?.quitSafely() }
            }
        }
    }

    private fun resolveFrontCameraId(cameraManager: CameraManager): String? {
        for (id in cameraManager.cameraIdList) {
            val facing = runCatching {
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            }.getOrNull()
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) return id
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(
        cameraManager: CameraManager,
        cameraId: String,
        handler: Handler,
        closedDeferred: CompletableDeferred<Unit>,
        imageDeferred: CompletableDeferred<ByteArray>,
        fatalCameraError: CompletableDeferred<ByteArray>,
    ): CameraDevice {
        val opened = CompletableDeferred<CameraDevice>()
        cameraManager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!opened.complete(camera)) {
                        runCatching { camera.close() }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    val ex = CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED, "Front camera disconnected")
                    opened.completeExceptionally(ex)
                    imageDeferred.completeExceptionally(ex)
                    fatalCameraError.completeExceptionally(ex)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    val ex = IllegalStateException("Front camera error code $error")
                    opened.completeExceptionally(ex)
                    imageDeferred.completeExceptionally(ex)
                    fatalCameraError.completeExceptionally(ex)
                }

                override fun onClosed(camera: CameraDevice) {
                    closedDeferred.complete(Unit)
                }
            },
            handler,
        )
        return opened.await()
    }

    private suspend fun createStillSession(
        device: CameraDevice,
        imageReader: ImageReader,
        executor: Executor,
        fatalCameraError: CompletableDeferred<ByteArray>,
    ): CameraCaptureSession {
        val sessionDeferred = CompletableDeferred<CameraCaptureSession>()
        val errorWatch = fatalCameraError.invokeOnCompletion { cause ->
            if (cause != null) {
                sessionDeferred.completeExceptionally(cause)
            }
        }
        try {
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(imageReader.surface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!sessionDeferred.complete(session)) {
                            runCatching { session.close() }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        sessionDeferred.completeExceptionally(
                            IllegalStateException("Intruder capture session configure failed"),
                        )
                    }
                },
            )
            device.createCaptureSession(config)
            return sessionDeferred.await()
        } finally {
            errorWatch.dispose()
        }
    }

    companion object {
        private const val CAMERA_THREAD_NAME = "camnam-intruder-cam"
        private const val CAMERA_CLOSE_TIMEOUT_MS = 500L
        private const val MAX_LONG_EDGE = 1280
        private const val MAX_SHORT_EDGE = 960

        fun selectJpegSize(supportedSizes: List<Pair<Int, Int>>): Pair<Int, Int> {
            if (supportedSizes.isEmpty()) return 640 to 480
            val bounded = supportedSizes.filter { (w, h) ->
                maxOf(w, h) <= MAX_LONG_EDGE && minOf(w, h) <= MAX_SHORT_EDGE
            }
            return if (bounded.isNotEmpty()) {
                bounded.maxBy { (w, h) -> w.toLong() * h.toLong() }
            } else {
                supportedSizes.minBy { (w, h) -> w.toLong() * h.toLong() }
            }
        }
    }
}

/**
 * Silent single-shot front-camera intruder capture (`src/direct` only).
 *
 * Security & hardware invariants (`ARCHITECTURE.md §3.1, §5.1`, `STATE_AND_INTERACTIONS.md §2`):
 * - Strictly skipped (zero camera open) whenever `StealthRecord` or `FlushingMedia` holds the camera.
 * - Tracks active capture `(sessionId, Job)` so [abortActiveCapture] can immediately cancel and
 *   release Camera2 on P1–P4 preemption.
 * - Captures JPEG bytes purely in RAM — NEVER writes plaintext `.jpg` files to disk or `MediaStore`.
 * - Streams directly into `filesDir/vault/media/<uuid>_intruder.cnv` via [VaultCryptoEngine] and
 *   registers `VaultMediaType.INTRUDER_PHOTO` in `vault_index.cnv`.
 * - Zeroes the in-RAM plaintext JPEG byte array unconditionally in `finally`.
 */
@Singleton
class IntruderPhotoCapture internal constructor(
    private val cameraPort: IntruderCameraPort,
    private val vaultRepository: VaultRepository,
    private val vaultCryptoEngine: VaultCryptoEngine,
    private val isStealthRecordingActive: () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val wallClockMs: () -> Long,
) {
    @Inject
    constructor(
        cameraPort: IntruderCameraPort,
        vaultRepository: VaultRepository,
        vaultCryptoEngine: VaultCryptoEngine,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        recordingEngine: RecordingEngine,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        cameraPort = cameraPort,
        vaultRepository = vaultRepository,
        vaultCryptoEngine = vaultCryptoEngine,
        isStealthRecordingActive = {
            val state = safetyCoordinatorProvider.get().snapshot.value.state
            state is SafetyState.StealthRecord ||
                state is SafetyState.FlushingMedia ||
                recordingEngine.activeSessionId.value != null
        },
        ioDispatcher = ioDispatcher,
        wallClockMs = System::currentTimeMillis,
    )

    private val captureMutex = Mutex()
    private val activeJobLock = Any()
    private var activeSessionId: String? = null
    private var activeCaptureJob: Job? = null

    fun abortActiveCapture(sessionId: String? = null) {
        val jobToCancel = synchronized(activeJobLock) {
            if (sessionId == null || activeSessionId == sessionId) {
                activeCaptureJob
            } else {
                null
            }
        }
        jobToCancel?.cancel()
    }

    /**
     * Cancels the active front-camera capture (matching [sessionId], or any active capture if `null`)
     * and awaits teardown completion up to [timeoutMs] so Camera2 `onClosed()` finishes before a
     * higher-priority mode acquires camera/torch/wipe resources.
     */
    suspend fun abortActiveCaptureAndAwait(
        sessionId: String? = null,
        timeoutMs: Long = ABORT_WAIT_TIMEOUT_MS,
    ) {
        val jobToCancel = synchronized(activeJobLock) {
            if (sessionId == null || activeSessionId == sessionId) {
                activeCaptureJob
            } else {
                null
            }
        } ?: return
        jobToCancel.cancel()
        withTimeoutOrNull(timeoutMs) {
            jobToCancel.join()
        }
    }

    suspend fun captureAndEncrypt(
        sessionId: String = UUID.randomUUID().toString(),
        timeoutMs: Long = DEFAULT_CAPTURE_TIMEOUT_MS,
    ): IntruderCaptureOutcome = withContext(ioDispatcher) {
        if (isStealthRecordingActive()) {
            return@withContext IntruderCaptureOutcome.SkippedRecordingActive
        }
        captureMutex.withLock {
            // Re-check inside lock to eliminate race with simultaneous StealthRecord start.
            if (isStealthRecordingActive()) {
                return@withLock IntruderCaptureOutcome.SkippedRecordingActive
            }
            if (!cameraPort.hasCameraPermission()) {
                return@withLock IntruderCaptureOutcome.Failed("camera_permission_missing")
            }

            val thisJob = currentCoroutineContext().job
            synchronized(activeJobLock) {
                activeSessionId = sessionId
                activeCaptureJob = thisJob
            }

            val wipeGenBeforeCapture = vaultRepository.currentWipeGeneration()
            var jpegBytes: ByteArray? = null
            val entryId = UUID.randomUUID().toString()
            try {
                val captured = cameraPort.captureFrontJpegBytes(timeoutMs)
                jpegBytes = captured
                if (captured.isEmpty()) {
                    return@withLock IntruderCaptureOutcome.Failed("empty_jpeg_payload")
                }

                // Serialize encryption + vault_index.cnv update under VaultRepository mutex
                // so a concurrent RemoteWipe can never race or regenerate KEK mid-write.
                val encryptedFile = vaultRepository.encryptStreamAndAddEntry(
                    entryId = entryId,
                    mediaType = VaultMediaType.INTRUDER_PHOTO,
                    plaintextStream = ByteArrayInputStream(captured),
                    createdAtEpochMs = wallClockMs(),
                    durationMs = 0L,
                    lensFacing = "FRONT",
                    recovered = false,
                    expectedWipeGeneration = wipeGenBeforeCapture,
                ) ?: return@withLock IntruderCaptureOutcome.Failed("aborted_by_remote_wipe")

                IntruderCaptureOutcome.Captured(entryId = entryId, encryptedFile = encryptedFile)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                IntruderCaptureOutcome.Failed(t.message ?: "intruder_capture_failed")
            } finally {
                jpegBytes?.let { Arrays.fill(it, 0) }
                synchronized(activeJobLock) {
                    if (activeCaptureJob === thisJob) {
                        activeCaptureJob = null
                        activeSessionId = null
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CAPTURE_TIMEOUT_MS = 5_000L
        const val ABORT_WAIT_TIMEOUT_MS = 1_000L
    }
}
