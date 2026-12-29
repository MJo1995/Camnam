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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Shared standalone Siren & Flashlight Strobe engine (`ARCHITECTURE.md §3.1`,
 * `BUILD_AND_TEST_PLAN.md §1 Phase 2.5`).
 *
 * - Plays a looping dual-tone emergency siren over `AudioAttributes.USAGE_ALARM` (bypassing
 *   media/ringer mute, with optional DND override when `isNotificationPolicyAccessGranted`).
 * - Drives standalone rear-LED torch strobe via `CameraManager.setTorchMode` ONLY when
 *   `SafetyCoordinator` has already guaranteed Camera2 is closed.
 * - Can be hosted by either [com.camnam.app.service.AlarmService] (`mediaPlayback` FGS) or
 *   [com.camnam.app.service.WatchdogService] fallback when API 31+ blocks background `mediaPlayback` FGS.
 */
@Singleton
class SirenStrobeEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val lock = Any()
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private var audioTrack: AudioTrack? = null
    private var strobeJob: Job? = null
    private var activeTorchCameraId: String? = null
    private var savedAlarmVolume: Int? = null
    private var savedInterruptionFilter: Int? = null

    fun start(
        withTorch: Boolean,
        overrideDnd: Boolean,
    ) {
        synchronized(lock) {
            // Stop any prior playback without restoring volume yet so we retain original snapshot.
            stopAudioAndTorchLocked()

            applyVolumeAndDndLocked(overrideDnd = overrideDnd)
            startSirenAudioLocked()
            if (withTorch) {
                startTorchStrobeLocked()
            }
            _isPlaying.value = true
        }
    }

    fun stop(restoreVolumeAndDnd: Boolean = true) {
        synchronized(lock) {
            stopAudioAndTorchLocked()
            if (restoreVolumeAndDnd) {
                restoreVolumeAndDndLocked()
            } else {
                savedAlarmVolume = null
                savedInterruptionFilter = null
            }
            _isPlaying.value = false
        }
    }

    private fun applyVolumeAndDndLocked(overrideDnd: Boolean) {
        val audioManager = context.getSystemService(AudioManager::class.java)
        if (audioManager != null) {
            if (savedAlarmVolume == null) {
                savedAlarmVolume = runCatching {
                    audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
                }.getOrNull()
            }
            runCatching {
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
            }
        }

        if (overrideDnd) {
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            if (notificationManager != null && notificationManager.isNotificationPolicyAccessGranted) {
                if (savedInterruptionFilter == null) {
                    savedInterruptionFilter = notificationManager.currentInterruptionFilter
                }
                runCatching {
                    notificationManager.setInterruptionFilter(
                        NotificationManager.INTERRUPTION_FILTER_ALL,
                    )
                }
            }
        }
    }

    private fun restoreVolumeAndDndLocked() {
        val priorVolume = savedAlarmVolume
        savedAlarmVolume = null
        if (priorVolume != null) {
            val audioManager = context.getSystemService(AudioManager::class.java)
            if (audioManager != null) {
                runCatching {
                    audioManager.setStreamVolume(AudioManager.STREAM_ALARM, priorVolume, 0)
                }
            }
        }

        val priorFilter = savedInterruptionFilter
        savedInterruptionFilter = null
        if (priorFilter != null) {
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            if (notificationManager != null && notificationManager.isNotificationPolicyAccessGranted) {
                runCatching {
                    notificationManager.setInterruptionFilter(priorFilter)
                }
            }
        }
    }

    private fun startSirenAudioLocked() {
        val pcmSamples = generateDualToneSirenPcm()
        val bufferSizeBytes = pcmSamples.size * 2

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return

        val written = runCatching {
            track.write(pcmSamples, 0, pcmSamples.size)
        }.getOrDefault(0)

        if (written > 0) {
            runCatching {
                track.setLoopPoints(0, pcmSamples.size, -1)
                track.play()
            }
            audioTrack = track
        } else {
            runCatching { track.release() }
        }
    }

    private fun startTorchStrobeLocked() {
        val cameraManager = context.getSystemService(CameraManager::class.java) ?: return
        val cameraId = resolveFlashCameraId(cameraManager) ?: return
        activeTorchCameraId = cameraId

        strobeJob = applicationScope.launch(ioDispatcher) {
            var torchOn = false
            try {
                while (isActive) {
                    torchOn = !torchOn
                    runCatching { cameraManager.setTorchMode(cameraId, torchOn) }
                    delay(STROBE_INTERVAL_MS)
                }
            } finally {
                runCatching { cameraManager.setTorchMode(cameraId, false) }
            }
        }
    }

    private fun stopAudioAndTorchLocked() {
        strobeJob?.cancel()
        strobeJob = null

        val cameraId = activeTorchCameraId
        activeTorchCameraId = null
        if (cameraId != null) {
            val cameraManager = context.getSystemService(CameraManager::class.java)
            if (cameraManager != null) {
                runCatching { cameraManager.setTorchMode(cameraId, false) }
            }
        }

        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.stop() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }

    private fun resolveFlashCameraId(cameraManager: CameraManager): String? {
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
