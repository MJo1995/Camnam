package com.camnam.app.ui.record

import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.engine.recording.StorageBatteryGuard
import java.util.Locale

/**
 * Exclusive visual state of the `S04` Hero Stealth Record card (`docs/UI_UX_SPEC.md §3 S04`).
 */
sealed interface RecordHeroMode {
    data object Ready : RecordHeroMode
    data class Recording(
        val startedAtElapsedMs: Long,
        val lensFacing: CameraLens,
        val torchEnabled: Boolean,
        val torchToggleSupported: Boolean,
    ) : RecordHeroMode

    data object FlushingMedia : RecordHeroMode
    data class MissingPermission(
        val missingCamera: Boolean,
        val missingMicrophone: Boolean,
    ) : RecordHeroMode

    data class GuardrailBlocked(
        val lowStorage: Boolean,
        val lowBattery: Boolean,
    ) : RecordHeroMode

    data object HigherPriorityBlocked : RecordHeroMode
}

/**
 * Typed, flavor-aware health notices rendered on `S04`.
 * Never leaks overlay / `SYSTEM_ALERT_WINDOW` copy into `play`.
 */
sealed interface RecordHealthNoticeUi {
    data object BatteryEmergency3Pct : RecordHealthNoticeUi
    data object LowStorageCutoff : RecordHealthNoticeUi
    data object StaleSafetyTimerMissed : RecordHealthNoticeUi
    data object RecordingPreconditionsFailed : RecordHealthNoticeUi
    data class FgsBlocked(
        val rawDetail: String,
        val isDirectFlavor: Boolean,
    ) : RecordHealthNoticeUi

    data class Generic(val rawDetail: String) : RecordHealthNoticeUi

    val showsFixCta: Boolean
        get() = when (this) {
            RecordingPreconditionsFailed -> true
            is FgsBlocked -> isDirectFlavor
            BatteryEmergency3Pct,
            LowStorageCutoff,
            StaleSafetyTimerMissed,
            is Generic,
            -> false
        }

    val isErrorSeverity: Boolean
        get() = when (this) {
            LowStorageCutoff,
            RecordingPreconditionsFailed,
            is FgsBlocked,
            -> true
            BatteryEmergency3Pct,
            StaleSafetyTimerMissed,
            is Generic,
            -> false
        }
}

/**
 * Pure-Kotlin rules and formatters backing `S04` Home / Stealth Record Dashboard (zero `android.*` imports).
 */
object RecordDashboardPolicy {

    val ALLOWED_CHUNK_MINUTES = listOf(2, 3, 5)

    fun resolveHeroMode(
        state: SafetyState,
        environment: RecordEnvironmentSnapshot,
        environmentLoaded: Boolean,
        audioEnabled: Boolean,
    ): RecordHeroMode {
        return when (state) {
            is SafetyState.FlushingMedia -> RecordHeroMode.FlushingMedia
            is SafetyState.StealthRecord -> RecordHeroMode.Recording(
                startedAtElapsedMs = state.startedAtElapsedMs,
                lensFacing = state.lensFacing,
                torchEnabled = state.torchEnabled,
                torchToggleSupported = state.lensFacing == CameraLens.BACK &&
                    environment.backCapabilities.hasFlash,
            )
            else -> {
                if (!ModePriority.P4_STEALTH_RECORD.dominates(state.priority)) {
                    return RecordHeroMode.HigherPriorityBlocked
                }
                if (!environmentLoaded) {
                    return RecordHeroMode.MissingPermission(
                        missingCamera = false,
                        missingMicrophone = false,
                    )
                }
                val missingCamera = !environment.hasCameraPermission
                val missingMic = audioEnabled && !environment.hasRecordAudioPermission
                if (missingCamera || missingMic) {
                    return RecordHeroMode.MissingPermission(
                        missingCamera = missingCamera,
                        missingMicrophone = missingMic,
                    )
                }
                val lowStorage = StorageBatteryGuard.isLowStorage(environment.availableStorageBytes)
                val lowBattery = environment.batteryPct?.let {
                    StorageBatteryGuard.isEmergencyBatteryCutoff(it)
                } == true
                if (lowStorage || lowBattery) {
                    return RecordHeroMode.GuardrailBlocked(
                        lowStorage = lowStorage,
                        lowBattery = lowBattery,
                    )
                }
                RecordHeroMode.Ready
            }
        }
    }

    fun parseHealthNotice(
        rawNotice: String?,
        isDirectFlavor: Boolean,
    ): RecordHealthNoticeUi? {
        val trimmed = rawNotice?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed == SafetyCoordinator.NOTICE_BATTERY_EMERGENCY_3PCT ->
                RecordHealthNoticeUi.BatteryEmergency3Pct
            trimmed == SafetyCoordinator.NOTICE_LOW_STORAGE_CUTOFF ->
                RecordHealthNoticeUi.LowStorageCutoff
            trimmed == SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED ->
                RecordHealthNoticeUi.StaleSafetyTimerMissed
            trimmed == SafetyCoordinator.NOTICE_RECORDING_PRECONDITIONS_FAILED ->
                RecordHealthNoticeUi.RecordingPreconditionsFailed
            trimmed.startsWith("RecordingService:", ignoreCase = true) ->
                RecordHealthNoticeUi.FgsBlocked(
                    rawDetail = trimmed,
                    isDirectFlavor = isDirectFlavor,
                )
            else -> RecordHealthNoticeUi.Generic(trimmed)
        }
    }

    /**
     * Clamps [requested] to a resolution supported by [supportedResolutions], preferring
     * `1080P` then `720P` then any available preset.
     */
    fun clampResolution(
        requested: RecordingResolution,
        supportedResolutions: Set<RecordingResolution>,
    ): RecordingResolution {
        if (requested in supportedResolutions) return requested
        return when {
            RecordingResolution.P1080 in supportedResolutions -> RecordingResolution.P1080
            RecordingResolution.P720 in supportedResolutions -> RecordingResolution.P720
            else -> supportedResolutions.firstOrNull() ?: RecordingResolution.P1080
        }
    }

    /**
     * Formats byte count with ASCII digits (`Locale.US`) for explicit LTR display.
     */
    fun formatStorageSize(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        val mb = safeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.1f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%d MB", mb.toLong())
        }
    }

    fun formatBatteryPercent(batteryPct: Int?): String =
        if (batteryPct == null) "--" else String.format(Locale.US, "%d%%", batteryPct.coerceIn(0, 100))

    fun parseLensPref(raw: String): CameraLens =
        if (raw.trim().equals("FRONT", ignoreCase = true)) CameraLens.FRONT else CameraLens.BACK

    fun clampChunkMinutes(minutes: Int): Int =
        minutes.coerceIn(ALLOWED_CHUNK_MINUTES.first(), ALLOWED_CHUNK_MINUTES.last())
}
