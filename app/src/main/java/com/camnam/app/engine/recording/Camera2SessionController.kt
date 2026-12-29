package com.camnam.app.engine.recording

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CameraCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.coordinator.CameraLens
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Callbacks emitted by [Camera2SessionController] for chunk rollover and hardware faults.
 */
interface Camera2SessionListener {
    fun onChunkRolloverApproaching(): File?
    fun onNextOutputFileStarted()
    fun onHardwareError(component: String, message: String, fatal: Boolean)
}

/**
 * Minimal camera-session port implemented by [Camera2SessionController] so [RecordingEngine]
 * lifecycle, WakeLock, and preemption paths can be verified deterministically in JVM unit tests.
 */
interface RecordingCameraPort {
    suspend fun startSession(
        config: RecordingConfig,
        initialOutputFile: File,
        listener: Camera2SessionListener,
    )

    fun setTorchEnabled(enabled: Boolean): Boolean

    suspend fun stopAndClose(): String?
}

/**
 * Headless Camera2 + `MediaRecorder` (`TEMPLATE_RECORD`) session controller running on a
 * dedicated `HandlerThread` (`camnam-cam2`) so recording survives screen-off and Doze.
 *
 * Invariants (`ARCHITECTURE.md §2.3`):
 * - Resolution & FPS clamped via `CameraCompat` (`EncoderProfiles` API 31+ / `CamcorderProfile` API 29–30).
 * - Flashlight toggled STRICTLY via `CaptureRequest.FLASH_MODE_TORCH` on the active repeating session
 *   (never `CameraManager.setTorchMode`).
 * - `stopAndClose()` executes `stopRepeating` -> `abortCaptures` -> `mediaRecorder.stop()` ->
 *   `mediaRecorder.release()` -> `cameraDevice.close()` and awaits `CameraDevice.onClosed()` (`<= 1_000ms`)
 *   inside `withContext(NonCancellable)` with `surface.release()` and `thread.quitSafely()` in `finally`.
 */
@Singleton
class Camera2SessionController @Inject constructor(
    @ApplicationContext private val context: Context,
) : RecordingCameraPort {
    private val stateLock = Any()

    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var recordRequestBuilder: CaptureRequest.Builder? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var cameraClosedDeferred: CompletableDeferred<Unit>? = null
    private var flashAvailable: Boolean = false
    private var recorderStarted: Boolean = false

    /**
     * Opens Camera2, binds `MediaRecorder.surface` to a `TEMPLATE_RECORD` repeating capture
     * session, and starts recording into [initialOutputFile].
     */
    @SuppressLint("MissingPermission")
    override suspend fun startSession(
        config: RecordingConfig,
        initialOutputFile: File,
        listener: Camera2SessionListener,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("CAMERA permission not granted")
        }

        // Guarantee clean slate if a previous session was not torn down.
        stopAndClose()

        val cameraManager = context.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("CameraManager system service unavailable")

        val cameraId = resolveCameraId(cameraManager, config.lensFacing)
            ?: throw IllegalStateException("No compatible camera available for lens ${config.lensFacing}")

        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val streamConfigMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val supportedSizes = streamConfigMap?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()

        val profile = CameraCompat.resolveVideoProfile(
            cameraId = cameraId,
            requestedWidth = config.resolution.width,
            requestedHeight = config.resolution.height,
            defaultBitRate = config.resolution.defaultBitRate,
            preferredQuality = config.resolution.preferredQuality,
            supportedSizes = supportedSizes,
        )

        val audioPermitted = config.audioEnabled &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

        val thread = HandlerThread(CAMERA_THREAD_NAME).apply { start() }
        val handler = Handler(thread.looper)
        val handlerExecutor = Executor { command -> handler.post(command) }

        val recorder = CompatLayer.createMediaRecorder(context)
        val closedDeferred = CompletableDeferred<Unit>()

        synchronized(stateLock) {
            handlerThread = thread
            cameraHandler = handler
            mediaRecorder = recorder
            cameraClosedDeferred = closedDeferred
            flashAvailable = hasFlash
            recorderStarted = false
        }

        try {
            configureMediaRecorder(
                recorder = recorder,
                outputFile = initialOutputFile,
                profileWidth = profile.width,
                profileHeight = profile.height,
                frameRate = profile.frameRate,
                videoBitRate = profile.videoBitRate,
                videoEncoder = profile.videoEncoder,
                audioEnabled = audioPermitted,
                audioSampleRate = profile.audioSampleRate,
                audioBitRate = profile.audioBitRate,
                orientationHint = sensorOrientation,
                chunkDurationMs = config.clampedChunkDurationMs,
                listener = listener,
            )

            val surface = recorder.surface
            synchronized(stateLock) {
                recorderSurface = surface
            }

            val device = openCameraDevice(
                cameraManager = cameraManager,
                cameraId = cameraId,
                handler = handler,
                closedDeferred = closedDeferred,
                listener = listener,
            )
            synchronized(stateLock) {
                cameraDevice = device
            }

            val session = createRecordSession(
                device = device,
                surface = surface,
                executor = handlerExecutor,
            )
            synchronized(stateLock) {
                captureSession = session
            }

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(
                    CaptureRequest.FLASH_MODE,
                    if (config.torchEnabled && hasFlash) {
                        CaptureRequest.FLASH_MODE_TORCH
                    } else {
                        CaptureRequest.FLASH_MODE_OFF
                    },
                )
            }
            synchronized(stateLock) {
                recordRequestBuilder = builder
            }

            session.setRepeatingRequest(builder.build(), null, handler)
            recorder.start()
            synchronized(stateLock) {
                recorderStarted = true
            }
        } catch (t: Throwable) {
            stopAndClose()
            throw t
        }
    }

    /**
     * Toggles in-session recording flashlight strictly via `CaptureRequest.FLASH_MODE_TORCH`
     * on the active Camera2 repeating request (never `CameraManager.setTorchMode`).
     */
    override fun setTorchEnabled(enabled: Boolean): Boolean {
        val session: CameraCaptureSession
        val request: CaptureRequest
        val handler: Handler
        synchronized(stateLock) {
            if (!flashAvailable) return false
            session = captureSession ?: return false
            val builder = recordRequestBuilder ?: return false
            handler = cameraHandler ?: return false
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
            request = builder.build()
        }

        return runCatching {
            session.setRepeatingRequest(request, null, handler)
            true
        }.getOrDefault(false)
    }

    /**
     * Executes atomic hardware teardown inside `NonCancellable`:
     * `stopRepeating()` -> `abortCaptures()` -> `mediaRecorder.stop()` -> `mediaRecorder.release()` ->
     * `captureSession.close()` -> `cameraDevice.close()` + wait `onClosed()` (`<= 1_000ms`),
     * releasing `Surface` and quitting `HandlerThread` unconditionally in `finally`.
     */
    override suspend fun stopAndClose(): String? = withContext(NonCancellable) {
        val session: CameraCaptureSession?
        val device: CameraDevice?
        val recorder: MediaRecorder?
        val surface: Surface?
        val thread: HandlerThread?
        val closedDeferred: CompletableDeferred<Unit>?
        val wasStarted: Boolean

        synchronized(stateLock) {
            session = captureSession
            device = cameraDevice
            recorder = mediaRecorder
            surface = recorderSurface
            thread = handlerThread
            closedDeferred = cameraClosedDeferred
            wasStarted = recorderStarted

            captureSession = null
            cameraDevice = null
            recordRequestBuilder = null
            mediaRecorder = null
            recorderSurface = null
            cameraHandler = null
            handlerThread = null
            cameraClosedDeferred = null
            flashAvailable = false
            recorderStarted = false
        }

        var stopError: String? = null
        try {
            if (session != null) {
                runCatching { session.stopRepeating() }
                runCatching { session.abortCaptures() }
            }

            if (recorder != null) {
                if (wasStarted) {
                    try {
                        recorder.stop()
                    } catch (e: RuntimeException) {
                        stopError = e.message ?: "MediaRecorder.stop() failed"
                    }
                }
                runCatching { recorder.reset() }
                runCatching { recorder.release() }
            }

            if (session != null) {
                runCatching { session.close() }
            }

            if (device != null) {
                runCatching { device.close() }
                if (closedDeferred != null) {
                    withTimeoutOrNull(CAMERA_CLOSE_TIMEOUT_MS) {
                        closedDeferred.await()
                    }
                }
            }
        } finally {
            if (surface != null) {
                runCatching { surface.release() }
            }
            if (thread != null) {
                runCatching { thread.quitSafely() }
            }
        }

        stopError
    }

    private fun configureMediaRecorder(
        recorder: MediaRecorder,
        outputFile: File,
        profileWidth: Int,
        profileHeight: Int,
        frameRate: Int,
        videoBitRate: Int,
        videoEncoder: Int,
        audioEnabled: Boolean,
        audioSampleRate: Int,
        audioBitRate: Int,
        orientationHint: Int,
        chunkDurationMs: Long,
        listener: Camera2SessionListener,
    ) {
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        if (audioEnabled) {
            recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        }
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setOutputFile(outputFile.absolutePath)
        val totalBitsPerSec = videoBitRate.toLong() + if (audioEnabled) audioBitRate.toLong() else 0L
        val estimatedChunkBytes = ((totalBitsPerSec / 8L) * (chunkDurationMs / 1_000L))
            .coerceAtLeast(MIN_CHUNK_MAX_FILE_SIZE_BYTES)
        recorder.setMaxFileSize(estimatedChunkBytes)
        recorder.setVideoEncodingBitRate(videoBitRate)
        recorder.setVideoFrameRate(frameRate)
        recorder.setVideoSize(profileWidth, profileHeight)
        recorder.setVideoEncoder(videoEncoder)
        if (audioEnabled) {
            recorder.setAudioEncodingBitRate(audioBitRate)
            recorder.setAudioSamplingRate(audioSampleRate)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        }
        recorder.setOrientationHint(orientationHint)

        recorder.setOnInfoListener { mr, what, _ ->
            when (what) {
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> {
                    val nextFile = listener.onChunkRolloverApproaching()
                    if (nextFile != null) {
                        try {
                            mr.setNextOutputFile(nextFile)
                        } catch (e: IOException) {
                            listener.onHardwareError(
                                component = "MediaRecorder",
                                message = "setNextOutputFile failed: ${e.message}",
                                fatal = false,
                            )
                        } catch (e: IllegalStateException) {
                            listener.onHardwareError(
                                component = "MediaRecorder",
                                message = "setNextOutputFile illegal state: ${e.message}",
                                fatal = false,
                            )
                        }
                    }
                }

                MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                    listener.onNextOutputFileStarted()
                }

                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED,
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED,
                -> {
                    listener.onHardwareError(
                        component = "MediaRecorder",
                        message = "Chunk limit reached before next output file rollover (what=$what)",
                        fatal = true,
                    )
                }
            }
        }

        recorder.setOnErrorListener { _, what, extra ->
            listener.onHardwareError(
                component = "MediaRecorder",
                message = "MediaRecorder error what=$what extra=$extra",
                fatal = true,
            )
        }

        recorder.prepare()
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraDevice(
        cameraManager: CameraManager,
        cameraId: String,
        handler: Handler,
        closedDeferred: CompletableDeferred<Unit>,
        listener: Camera2SessionListener,
    ): CameraDevice {
        val opened = CompletableDeferred<CameraDevice>()
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!opened.complete(camera)) {
                    runCatching { camera.close() }
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                runCatching { camera.close() }
                if (!opened.isCompleted) {
                    opened.completeExceptionally(
                        IllegalStateException("Camera $cameraId disconnected during open"),
                    )
                } else {
                    listener.onHardwareError(
                        component = "Camera2",
                        message = "Camera $cameraId disconnected",
                        fatal = true,
                    )
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                runCatching { camera.close() }
                val message = "Camera $cameraId error code=$error"
                if (!opened.isCompleted) {
                    opened.completeExceptionally(IllegalStateException(message))
                } else {
                    listener.onHardwareError(
                        component = "Camera2",
                        message = message,
                        fatal = true,
                    )
                }
            }

            override fun onClosed(camera: CameraDevice) {
                closedDeferred.complete(Unit)
            }
        }

        try {
            cameraManager.openCamera(cameraId, callback, handler)
        } catch (e: CameraAccessException) {
            closedDeferred.complete(Unit)
            throw e
        } catch (e: SecurityException) {
            closedDeferred.complete(Unit)
            throw e
        }

        return withTimeout(CAMERA_OPEN_TIMEOUT_MS) {
            opened.await()
        }
    }

    private suspend fun createRecordSession(
        device: CameraDevice,
        surface: Surface,
        executor: Executor,
    ): CameraCaptureSession {
        val configured = CompletableDeferred<CameraCaptureSession>()
        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!configured.complete(session)) {
                    runCatching { session.close() }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                configured.completeExceptionally(
                    IllegalStateException("CameraCaptureSession configuration failed"),
                )
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(surface)),
            executor,
            sessionCallback,
        )
        device.createCaptureSession(sessionConfig)

        return withTimeout(SESSION_CONFIGURE_TIMEOUT_MS) {
            configured.await()
        }
    }

    private fun resolveCameraId(
        cameraManager: CameraManager,
        lens: CameraLens,
    ): String? {
        val targetFacing = when (lens) {
            CameraLens.BACK -> CameraCharacteristics.LENS_FACING_BACK
            CameraLens.FRONT -> CameraCharacteristics.LENS_FACING_FRONT
        }
        val ids = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
        val matched = ids.firstOrNull { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        }
        return matched ?: ids.firstOrNull()
    }

    companion object {
        const val CAMERA_THREAD_NAME = "camnam-cam2"
        const val CAMERA_OPEN_TIMEOUT_MS = 5_000L
        const val SESSION_CONFIGURE_TIMEOUT_MS = 5_000L
        const val CAMERA_CLOSE_TIMEOUT_MS = 1_000L
        const val MIN_CHUNK_MAX_FILE_SIZE_BYTES = 16L * 1024L * 1024L // 16 MiB floor
    }
}
