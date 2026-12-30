package com.camnam.app.ui.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.engine.recording.StorageBatteryGuard
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Hardware capability summary queried once per lens for `S04` resolution chips and torch gating.
 */
data class LensHardwareCapabilities(
    val supportedResolutions: Set<RecordingResolution> = setOf(
        RecordingResolution.P720,
        RecordingResolution.P1080,
    ),
    val hasFlash: Boolean = false,
)

/**
 * Point-in-time pre-flight environment snapshot read on `ON_RESUME` / init.
 * Uses a one-shot sticky battery read — ZERO persistent `ACTION_BATTERY_CHANGED` registration in IDLE.
 */
data class RecordEnvironmentSnapshot(
    val hasCameraPermission: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val availableStorageBytes: Long = 0L,
    val batteryPct: Int? = null,
    val backCapabilities: LensHardwareCapabilities = LensHardwareCapabilities(hasFlash = false),
    val frontCapabilities: LensHardwareCapabilities = LensHardwareCapabilities(hasFlash = false),
) {
    fun capabilitiesFor(lens: CameraLens): LensHardwareCapabilities = when (lens) {
        CameraLens.BACK -> backCapabilities
        CameraLens.FRONT -> frontCapabilities
    }
}

interface RecordEnvironmentProvider {
    suspend fun readEnvironment(): RecordEnvironmentSnapshot
}

@Singleton
class AndroidRecordEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val storageBatteryGuard: StorageBatteryGuard,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RecordEnvironmentProvider {

    private val cachedHardwareCaps =
        AtomicReference<Pair<LensHardwareCapabilities, LensHardwareCapabilities>?>(null)

    override suspend fun readEnvironment(): RecordEnvironmentSnapshot = withContext(ioDispatcher) {
        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val availableBytes = runCatching { storageBatteryGuard.availableBytes() }.getOrDefault(0L)
        val batteryPct = runCatching { storageBatteryGuard.currentBatteryPct() }.getOrNull()

        val (backCaps, frontCaps) = cachedHardwareCaps.get() ?: queryLensCapabilities().also {
            cachedHardwareCaps.compareAndSet(null, it)
        }

        RecordEnvironmentSnapshot(
            hasCameraPermission = hasCamera,
            hasRecordAudioPermission = hasMic,
            availableStorageBytes = availableBytes,
            batteryPct = batteryPct,
            backCapabilities = backCaps,
            frontCapabilities = frontCaps,
        )
    }

    private fun queryLensCapabilities(): Pair<LensHardwareCapabilities, LensHardwareCapabilities> {
        val fallbackBack = LensHardwareCapabilities(
            supportedResolutions = setOf(RecordingResolution.P720, RecordingResolution.P1080),
            hasFlash = false,
        )
        val fallbackFront = LensHardwareCapabilities(
            supportedResolutions = setOf(RecordingResolution.P720, RecordingResolution.P1080),
            hasFlash = false,
        )
        val cameraManager = runCatching {
            context.getSystemService(CameraManager::class.java)
        }.getOrNull() ?: return fallbackBack to fallbackFront

        var backCaps: LensHardwareCapabilities? = null
        var frontCaps: LensHardwareCapabilities? = null

        val ids = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
        for (id in ids) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            val caps = buildCapabilities(chars)
            when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> if (backCaps == null) backCaps = caps
                CameraCharacteristics.LENS_FACING_FRONT -> if (frontCaps == null) frontCaps = caps
            }
        }
        return (backCaps ?: fallbackBack) to (frontCaps ?: fallbackFront)
    }

    private fun buildCapabilities(chars: CameraCharacteristics): LensHardwareCapabilities {
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val outputSizes = runCatching {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)
                ?.toList()
                .orEmpty()
        }.getOrDefault(emptyList())

        val supported = if (outputSizes.isEmpty()) {
            setOf(RecordingResolution.P720, RecordingResolution.P1080)
        } else {
            val exactOrLarger = buildSet {
                for (preset in RecordingResolution.entries) {
                    val fits = outputSizes.any { size ->
                        val longEdge = maxOf(size.width, size.height)
                        val shortEdge = minOf(size.width, size.height)
                        longEdge == preset.width && shortEdge == preset.height
                    }
                    if (fits) add(preset)
                }
            }
            exactOrLarger.ifEmpty {
                setOf(RecordingResolution.P720)
            }
        }
        return LensHardwareCapabilities(
            supportedResolutions = supported,
            hasFlash = hasFlash,
        )
    }
}
