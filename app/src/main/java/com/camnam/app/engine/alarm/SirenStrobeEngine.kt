package com.camnam.app.engine.alarm

import android.app.NotificationManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Platform audio/DND/torch port isolating Android framework calls for deterministic JVM tests.
 */
internal interface SirenHardwarePort {
    fun getAlarmVolume(): Int?
    fun getMaxAlarmVolume(): Int?
    fun setAlarmVolume(volume: Int)
    fun isNotificationPolicyAccessGranted(): Boolean
    fun getInterruptionFilter(): Int?
    fun setInterruptionFilter(filter: Int)
    fun startLoopingSiren(pcmSamples: ShortArray, sampleRateHz: Int): (() -> Unit)?
    fun resolveFlashCameraId(): String?
    fun setTorchMode(cameraId: String, enabled: Boolean)
}

/**
 * Shared standalone Siren & Flashlight Strobe engine (`ARCHITECTURE.md §3.1`,
 * `BUILD_AND_TEST_PLAN.md §1 Phase 2.5`).
 *
 * - Plays a looping dual-tone emergency siren over `AudioAttributes.USAGE_ALARM` (bypassing
 *   media/ringer mute, with optional DND override when `isNotificationPolicyAccessGranted`).
 * - Tracks monotonic ownership generations so a stale `AlarmService.onDestroy()` can NEVER
 *   silence a newer alarm hosted by `WatchdogService` or a subsequent service start.
 * - Serializes all `CameraManager.setTorchMode` calls under `torchLock` and provides
 *   [stopAndAwaitTorchOff] (`cancelAndJoin()` on `strobeJob`) so Camera2 never collides with
 *   a late torch strobe toggle.
 */
@Singleton
class SirenStrobeEngine internal constructor(
    private val hardwarePort: SirenHardwarePort,
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        hardwarePort = AndroidSirenHardwarePort(context),
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
    )

    private val stateLock = Any()
    private val torchLock = Any()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    @Volatile
    private var currentGeneration: Long = 0L

    private var stopAudioHandle: (() -> Unit)? = null
    private var strobeJob: Job? = null
    private var activeTorchCameraId: String? = null
    private var savedAlarmVolume: Int? = null
    private var savedInterruptionFilter: Int? = null

    /**
     * Starts siren audio (and optional rear-LED strobe) and returns the monotonic ownership
     * generation token that service hosts pass to [stop] / [stopAndAwaitTorchOff].
     */
    fun start(
        withTorch: Boolean,
        overrideDnd: Boolean,
    ): Long {
        synchronized(stateLock) {
            val myGeneration = ++currentGeneration

            // Stop prior audio/torch without restoring volume/DND so original user baseline is preserved.
            stopAudioLocked()
            val prevJob = strobeJob
            strobeJob = null
            prevJob?.cancel()
            turnOffActiveTorchLocked()

            applyVolumeAndDndLocked(overrideDnd = overrideDnd)
            startSirenAudioLocked()
            if (withTorch) {
                startTorchStrobeLocked(myGeneration)
            }
            _isPlaying.value = true
            return myGeneration
        }
    }

    /**
     * Non-suspending stop suitable for `Service.onDestroy()`.
     * When [expectedGeneration] is provided and no longer matches the active ownership generation,
     * this call is a safe no-op so stale service teardown never kills a newer alarm.
     */
    fun stop(
        restoreVolumeAndDnd: Boolean = true,
        expectedGeneration: Long? = null,
    ): Boolean {
        synchronized(stateLock) {
            if (expectedGeneration != null && currentGeneration != expectedGeneration) {
                return false
            }
            currentGeneration++
            val prevJob = strobeJob
            strobeJob = null
            prevJob?.cancel()
            stopAudioLocked()
            turnOffActiveTorchLocked()
            if (restoreVolumeAndDnd) {
                restoreVolumeAndDndLocked()
            } else {
                savedAlarmVolume = null
                savedInterruptionFilter = null
            }
            _isPlaying.value = false
            return true
        }
    }

    /**
     * Suspending release-before-acquire stop that cancels AND awaits `strobeJob` completion
     * before turning the torch off under `torchLock`, guaranteeing zero `setTorchMode` races
     * with a subsequent Camera2 open.
     */
    suspend fun stopAndAwaitTorchOff(
        restoreVolumeAndDnd: Boolean = true,
        expectedGeneration: Long? = null,
    ): Boolean = withContext(NonCancellable) {
        val jobToJoin: Job?
        val cameraIdToTurnOff: String?
        synchronized(stateLock) {
            if (expectedGeneration != null && currentGeneration != expectedGeneration) {
                return@withContext false
            }
            currentGeneration++
            jobToJoin = strobeJob
            strobeJob = null
            cameraIdToTurnOff = activeTorchCameraId
            activeTorchCameraId = null
            stopAudioLocked()
            if (restoreVolumeAndDnd) {
                restoreVolumeAndDndLocked()
            } else {
                savedAlarmVolume = null
                savedInterruptionFilter = null
            }
            _isPlaying.value = false
        }

        if (jobToJoin != null) {
            runCatching { jobToJoin.cancelAndJoin() }
        }
        if (cameraIdToTurnOff != null) {
            synchronized(torchLock) {
                runCatching { hardwarePort.setTorchMode(cameraIdToTurnOff, false) }
            }
        }
        true
    }

    private fun applyVolumeAndDndLocked(overrideDnd: Boolean) {
        if (savedAlarmVolume == null) {
            savedAlarmVolume = runCatching { hardwarePort.getAlarmVolume() }.getOrNull()
        }
        runCatching {
            val maxVol = hardwarePort.getMaxAlarmVolume()
            if (maxVol != null) {
                hardwarePort.setAlarmVolume(maxVol)
            }
        }

        if (overrideDnd && hardwarePort.isNotificationPolicyAccessGranted()) {
            if (savedInterruptionFilter == null) {
                savedInterruptionFilter = runCatching {
                    hardwarePort.getInterruptionFilter()
                }.getOrNull()
            }
            runCatching {
                hardwarePort.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
        }
    }

    private fun restoreVolumeAndDndLocked() {
        val priorVolume = savedAlarmVolume
        savedAlarmVolume = null
        if (priorVolume != null) {
            runCatching { hardwarePort.setAlarmVolume(priorVolume) }
        }

        val priorFilter = savedInterruptionFilter
        savedInterruptionFilter = null
        if (priorFilter != null && hardwarePort.isNotificationPolicyAccessGranted()) {
            runCatching { hardwarePort.setInterruptionFilter(priorFilter) }
        }
    }

    private fun startSirenAudioLocked() {
        val pcmSamples = generateDualToneSirenPcm()
        stopAudioHandle = runCatching {
            hardwarePort.startLoopingSiren(pcmSamples, SAMPLE_RATE_HZ)
        }.getOrNull()
    }

    private fun startTorchStrobeLocked(ownerGeneration: Long) {
        val cameraId = runCatching { hardwarePort.resolveFlashCameraId() }.getOrNull() ?: return
        activeTorchCameraId = cameraId

        strobeJob = applicationScope.launch(ioDispatcher) {
            var torchOn = false
            try {
                while (isActive && currentGeneration == ownerGeneration) {
                    torchOn = !torchOn
                    synchronized(torchLock) {
                        if (currentGeneration != ownerGeneration) return@synchronized
                        runCatching { hardwarePort.setTorchMode(cameraId, torchOn) }
                    }
                    delay(STROBE_INTERVAL_MS)
                }
            } finally {
                synchronized(torchLock) {
                    runCatching { hardwarePort.setTorchMode(cameraId, false) }
                }
            }
        }
    }

    private fun stopAudioLocked() {
        val handle = stopAudioHandle
        stopAudioHandle = null
        if (handle != null) {
            runCatching { handle.invoke() }
        }
    }

    private fun turnOffActiveTorchLocked() {
        val cameraId = activeTorchCameraId
        activeTorchCameraId = null
        if (cameraId != null) {
            synchronized(torchLock) {
                runCatching { hardwarePort.setTorchMode(cameraId, false) }
            }
        }
    }

    private class AndroidSirenHardwarePort(
        private val context: Context,
    ) : SirenHardwarePort {

        override fun getAlarmVolume(): Int? =
            context.getSystemService(AudioManager::class.java)
                ?.getStreamVolume(AudioManager.STREAM_ALARM)

        override fun getMaxAlarmVolume(): Int? =
            context.getSystemService(AudioManager::class.java)
                ?.getStreamMaxVolume(AudioManager.STREAM_ALARM)

        override fun setAlarmVolume(volume: Int) {
            context.getSystemService(AudioManager::class.java)
                ?.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
        }

        override fun isNotificationPolicyAccessGranted(): Boolean =
            context.getSystemService(NotificationManager::class.java)
                ?.isNotificationPolicyAccessGranted == true

        override fun getInterruptionFilter(): Int? =
            context.getSystemService(NotificationManager::class.java)
                ?.currentInterruptionFilter

        override fun setInterruptionFilter(filter: Int) {
            context.getSystemService(NotificationManager::class.java)
                ?.setInterruptionFilter(filter)
        }

        override fun startLoopingSiren(pcmSamples: ShortArray, sampleRateHz: Int): (() -> Unit)? {
            val bufferSizeBytes = pcmSamples.size * 2
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRateHz)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSizeBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            }.getOrNull() ?: return null

            val written = runCatching {
                track.write(pcmSamples, 0, pcmSamples.size)
            }.getOrDefault(0)

            if (written <= 0) {
                runCatching { track.release() }
                return null
            }

            runCatching {
                track.setLoopPoints(0, pcmSamples.size, -1)
                track.play()
            }
            return {
                runCatching { track.pause() }
                runCatching { track.stop() }
                runCatching { track.flush() }
                runCatching { track.release() }
            }
        }

        override fun resolveFlashCameraId(): String? {
            val cameraManager = context.getSystemService(CameraManager::class.java) ?: return null
            val ids = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
            val rearWithFlash = ids.firstOrNull { id ->
                runCatching {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }.getOrDefault(false)
            }
            if (rearWithFlash != null) return rearWithFlash

            return ids.firstOrNull { id ->
                runCatching {
                    cameraManager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }.getOrDefault(false)
            }
        }

        override fun setTorchMode(cameraId: String, enabled: Boolean) {
            val cameraManager = context.getSystemService(CameraManager::class.java) ?: return
            cameraManager.setTorchMode(cameraId, enabled)
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 22_050
        const val CYCLE_DURATION_MS = 1_000
        const val STROBE_INTERVAL_MS = 250L
        private const val LOW_FREQ_HZ = 1_650.0
        private const val HIGH_FREQ_HZ = 2_450.0
        private const val PEAK_AMPLITUDE = 29_000.0

        /**
         * Pure-Kotlin PCM-16 dual-tone siren generator (zero external asset dependencies,
         * 1-second seamless loop played in `AudioTrack.MODE_STATIC`).
         */
        fun generateDualToneSirenPcm(
            sampleRateHz: Int = SAMPLE_RATE_HZ,
            durationMs: Int = CYCLE_DURATION_MS,
        ): ShortArray {
            val totalSamples = ((sampleRateHz.toLong() * durationMs.toLong()) / 1_000L)
                .toInt()
                .coerceAtLeast(1)
            val halfSamples = totalSamples / 2
            val buffer = ShortArray(totalSamples)
            var phase = 0.0
            for (i in 0 until totalSamples) {
                val freq = if (i < halfSamples) HIGH_FREQ_HZ else LOW_FREQ_HZ
                phase += (2.0 * PI * freq) / sampleRateHz.toDouble()
                buffer[i] = (sin(phase) * PEAK_AMPLITUDE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            return buffer
        }
    }
}
