package com.camnam.app.coordinator

/**
 * Camera lens selection for stealth recording.
 */
enum class CameraLens {
    BACK,
    FRONT,
}

/**
 * Reason for entering the transitional `SafetyState.FlushingMedia` state.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.2`.
 */
enum class FlushReason {
    USER_STOP,
    PREEMPTED_BY_HIGHER_PRIORITY,
    BATTERY_EMERGENCY_3PCT,
    LOW_STORAGE_CUTOFF,
    REMOTE_WIPE_ABORT,
    HARDWARE_ERROR,
}

/**
 * Action executed once `RecordingEngine` finishes atomic MP4 `moov` finalization and
 * releases Camera2/Mic leases.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.2`.
 */
sealed interface PostFlushAction {
    data object ReturnToIdle : PostFlushAction
    data class EnterSosCountdown(val source: TriggerSource, val durationSec: Int) : PostFlushAction
    data class EnterSosActive(val source: TriggerSource, val bypassCountdown: Boolean) : PostFlushAction
    data object EnterSafetyTimerAlarm : PostFlushAction // Play-flavor P2 local alarm escalation
    data class EnterAntiTheftAlarmFlash(val senderNumber: String, val subscriptionId: Int) : PostFlushAction
    data class EnterAntiTheftLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
    ) : PostFlushAction
    data class EnterAntiTheftCallbackCall(val senderNumber: String, val subscriptionId: Int) : PostFlushAction
    data class EnterRemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        val simulatedOnly: Boolean = false,
    ) : PostFlushAction
}

/**
 * Sealed exclusive hardware-owning state hierarchy for `SafetyCoordinator`.
 * Only one `SafetyState` may be active at any instant.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.2`.
 */
sealed interface SafetyState {
    val priority: ModePriority
    val requiredLeases: Set<HardwareLease>

    data object Idle : SafetyState {
        override val priority = ModePriority.IDLE
        override val requiredLeases = emptySet<HardwareLease>()
    }

    /**
     * Transitional state active while RecordingEngine executes NonCancellable + Dispatchers.IO
     * MP4 moov atom finalization, encryption (unless discardStaging == true), and WakeLock release.
     */
    data class FlushingMedia(
        val sessionId: String,
        val reason: FlushReason,
        val discardStaging: Boolean,
        val postFlushAction: PostFlushAction,
        val previousLeases: Set<HardwareLease>,
    ) : SafetyState {
        override val priority: ModePriority = when (postFlushAction) {
            is PostFlushAction.EnterRemoteWipe -> ModePriority.P1_WIPE_OR_SAFE_STOP
            is PostFlushAction.EnterSosCountdown,
            is PostFlushAction.EnterSosActive,
            PostFlushAction.EnterSafetyTimerAlarm,
            -> ModePriority.P2_SOS

            is PostFlushAction.EnterAntiTheftAlarmFlash,
            is PostFlushAction.EnterAntiTheftLockMessage,
            is PostFlushAction.EnterAntiTheftCallbackCall,
            -> ModePriority.P3_ANTI_THEFT

            PostFlushAction.ReturnToIdle -> ModePriority.P4_STEALTH_RECORD
        }
        override val requiredLeases: Set<HardwareLease> = previousLeases
    }

    data class StealthRecord(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val lensFacing: CameraLens,
        val audioEnabled: Boolean,
        val torchEnabled: Boolean,
        val source: TriggerSource,
    ) : SafetyState {
        override val priority = ModePriority.P4_STEALTH_RECORD
        override val requiredLeases: Set<HardwareLease> = buildSet {
            add(if (lensFacing == CameraLens.BACK) HardwareLease.CAMERA_BACK else HardwareLease.CAMERA_FRONT)
            if (audioEnabled) add(HardwareLease.MICROPHONE)
            if (torchEnabled) add(HardwareLease.CAMERA2_TORCH)
        }
    }

    data class SosCountdown(
        val sessionId: String,
        val remainingSeconds: Int,
        val totalSeconds: Int,
        val source: TriggerSource,
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases = emptySet<HardwareLease>()
    }

    data class SosActive(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val source: TriggerSource,
        val autoCallPlaced: Boolean,
        val notifiedContactsCount: Int,
        val failedContactsCount: Int = 0,
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases: Set<HardwareLease> =
            if (autoCallPlaced) setOf(HardwareLease.TELEPHONY_VOICE_CALL) else emptySet()
    }

    /**
     * Play-flavor P2 escalation when SafetyTimer grace period expires without check-in
     * (local max-volume USAGE_ALARM siren + high-priority manual share prompt).
     */
    data class SafetyTimerAlarm(
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean,
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases = setOf(HardwareLease.ALARM_AUDIO_STREAM)
    }

    data class AntiTheftAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean,
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = setOf(
            HardwareLease.ALARM_AUDIO_STREAM,
            HardwareLease.STANDALONE_TORCH,
        )
    }

    data class AntiTheftLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
        val screenLocked: Boolean,
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = emptySet<HardwareLease>()
    }

    data class AntiTheftCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long,
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = setOf(HardwareLease.TELEPHONY_VOICE_CALL)
    }

    data class ChargerAlarm(
        val triggeredAtElapsedMs: Long,
        val dndOverridden: Boolean,
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases = setOf(HardwareLease.ALARM_AUDIO_STREAM)
    }

    data class ManualSiren(
        val startedAtElapsedMs: Long,
        val torchEnabled: Boolean,
        val dndOverridden: Boolean,
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases: Set<HardwareLease> = buildSet {
            add(HardwareLease.ALARM_AUDIO_STREAM)
            if (torchEnabled) add(HardwareLease.STANDALONE_TORCH)
        }
    }

    data class IntruderCapture(
        val failedAttemptCount: Int,
        val startedAtElapsedMs: Long,
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases = setOf(HardwareLease.CAMERA_FRONT)
    }

    data class RemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        val simulatedOnly: Boolean,
        val startedAtElapsedMs: Long,
    ) : SafetyState {
        override val priority = ModePriority.P1_WIPE_OR_SAFE_STOP
        override val requiredLeases = emptySet<HardwareLease>()
    }
}
