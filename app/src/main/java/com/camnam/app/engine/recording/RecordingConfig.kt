package com.camnam.app.engine.recording

import android.media.CamcorderProfile
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.data.ConfigPreferences

/**
 * Supported stealth recording resolution presets clamped against device hardware
 * capabilities in `CameraCompat`.
 */
enum class RecordingResolution(
    val prefKey: String,
    val width: Int,
    val height: Int,
    val defaultBitRate: Int,
    val preferredQuality: Int,
) {
    P720(
        prefKey = "720P",
        width = 1280,
        height = 720,
        defaultBitRate = 5_000_000,
        preferredQuality = CamcorderProfile.QUALITY_720P,
    ),
    P1080(
        prefKey = "1080P",
        width = 1920,
        height = 1080,
        defaultBitRate = 10_000_000,
        preferredQuality = CamcorderProfile.QUALITY_1080P,
    ),
    P2160(
        prefKey = "4K",
        width = 3840,
        height = 2160,
        defaultBitRate = 24_000_000,
        preferredQuality = CamcorderProfile.QUALITY_2160P,
    ),
    ;

    companion object {
        fun fromPrefKey(raw: String?): RecordingResolution = when (raw?.trim()?.uppercase()) {
            "720P" -> P720
            "4K", "2160P" -> P2160
            else -> P1080
        }
    }
}

/**
 * Immutable stealth recording configuration for a single session.
 * Chunk duration is strictly clamped to 2–5 minutes (`120_000L..300_000L` ms) per `ARCHITECTURE.md §2.3`.
 */
data class RecordingConfig(
    val lensFacing: CameraLens = CameraLens.BACK,
    val resolution: RecordingResolution = RecordingResolution.P1080,
    val audioEnabled: Boolean = true,
    val torchEnabled: Boolean = false,
    val chunkDurationMs: Long = DEFAULT_CHUNK_DURATION_MS,
) {
    val clampedChunkDurationMs: Long
        get() = chunkDurationMs.coerceIn(MIN_CHUNK_DURATION_MS, MAX_CHUNK_DURATION_MS)

    companion object {
        const val MIN_CHUNK_MINUTES = 2
        const val MAX_CHUNK_MINUTES = 5
        const val MIN_CHUNK_DURATION_MS = MIN_CHUNK_MINUTES * 60_000L
        const val DEFAULT_CHUNK_DURATION_MS = 3 * 60_000L
        const val MAX_CHUNK_DURATION_MS = MAX_CHUNK_MINUTES * 60_000L

        fun fromPreferences(
            prefs: ConfigPreferences,
            lensOverride: CameraLens? = null,
            audioOverride: Boolean? = null,
            torchOverride: Boolean? = null,
        ): RecordingConfig {
            val lens = lensOverride ?: when (prefs.recLens.trim().uppercase()) {
                "FRONT" -> CameraLens.FRONT
                else -> CameraLens.BACK
            }
            val resolution = RecordingResolution.fromPrefKey(prefs.recResolution)
            val clampedMinutes = prefs.recChunkMinutes.coerceIn(MIN_CHUNK_MINUTES, MAX_CHUNK_MINUTES)
            return RecordingConfig(
                lensFacing = lens,
                resolution = resolution,
                audioEnabled = audioOverride ?: prefs.recAudioEnabled,
                torchEnabled = torchOverride ?: prefs.recTorchEnabled,
                chunkDurationMs = clampedMinutes * 60_000L,
            )
        }
    }
}

/**
 * Event sink provided by `RecordingService` to relay guard cutoffs and hardware errors
 * back into `SafetyCoordinator`.
 */
interface RecordingCallbacks {
    fun onLowStorage(freeBytes: Long)
    fun onBatteryEmergencyCutoff(batteryPct: Int)
    fun onHardwareError(component: String, message: String, fatal: Boolean)
    fun onChunkEncrypted(entryId: String) = Unit
}

/**
 * Outcome returned by [RecordingEngine.stopAndFinalizeAtomic].
 */
data class RecordingFlushResult(
    val sessionId: String,
    val encryptedFileId: String?,
    val error: String? = null,
)
