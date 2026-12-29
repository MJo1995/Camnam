package com.camnam.app.coordinator

/**
 * Non-blocking side effects emitted by [SafetyCoordinator]'s serialized reducer and executed
 * outside the reducer mutex on an injected IO/effect dispatcher.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §2–§5`.
 */
sealed interface SafetyEffect {

    // --- Stealth Recording (P4) ---
    data class StartRecording(
        val sessionId: String,
        val lensFacing: CameraLens,
        val audioEnabled: Boolean,
        val torchEnabled: Boolean,
        val source: TriggerSource,
    ) : SafetyEffect

    data class ToggleRecordingTorch(
        val sessionId: String,
        val enabled: Boolean,
    ) : SafetyEffect

    data class FlushRecording(
        val sessionId: String,
        val reason: FlushReason,
        val discardStaging: Boolean,
    ) : SafetyEffect

    // --- Emergency SOS & Play Safety Timer Alarm (P2) ---
    data class StartSosCountdown(
        val sessionId: String,
        val durationSeconds: Int,
        val source: TriggerSource,
    ) : SafetyEffect

    data class CancelSosCountdown(val sessionId: String) : SafetyEffect

    data class StartSosActive(
        val sessionId: String,
        val source: TriggerSource,
        val autoCallEnabled: Boolean,
        val trackingIntervalMinutes: Int,
        val safeSimulationEnabled: Boolean,
        val audioSettleDelayMs: Long = 0L,
    ) : SafetyEffect

    data class StopSosActive(
        val sendReassuranceSms: Boolean,
        val notifiedContactsCount: Int,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class StartSafetyTimerAlarm(
        val dndOverridden: Boolean,
    ) : SafetyEffect

    // --- Anti-Theft Commands (P3) ---
    data class StartAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        val dndOverridden: Boolean,
    ) : SafetyEffect

    data class StartLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
    ) : SafetyEffect

    data object DismissLockMessageOverlay : SafetyEffect

    data class StartCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        val audioSettleDelayMs: Long,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class StopAlarmAndTorch(
        val restoreVolumeAndDnd: Boolean = true,
    ) : SafetyEffect

    // --- Standalone Modes (P5) ---
    data class StartManualSiren(
        val withTorch: Boolean,
        val dndOverridden: Boolean,
    ) : SafetyEffect

    data class StartChargerAlarm(
        val isDirectFlavor: Boolean,
        val dndOverridden: Boolean,
    ) : SafetyEffect

    data class StartIntruderCapture(
        val failedAttemptCount: Int,
    ) : SafetyEffect

    data object AbortIntruderCapture : SafetyEffect

    data class EncryptIntruderPhoto(
        val photoFileId: String,
    ) : SafetyEffect

    // --- Remote Wipe (P1) ---
    data class ExecuteRemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        val simulatedOnly: Boolean,
    ) : SafetyEffect

    data class SendRemoteWipeConfirmation(
        val senderNumber: String,
        val subscriptionId: Int,
        val success: Boolean,
        val filesDeleted: Int,
        val simulatedOnly: Boolean,
    ) : SafetyEffect

    // --- Parallel Telemetry & SMS Replies ---
    data class ReplySmsAck(
        val senderNumber: String,
        val subscriptionId: Int,
        val command: String,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class DispatchParallelIntruderSms(
        val failedAttemptCount: Int,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class DispatchParallelLocate(
        val senderNumber: String,
        val subscriptionId: Int,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class DispatchParallelStatus(
        val senderNumber: String,
        val subscriptionId: Int,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class DispatchParallelSimChangeAlert(
        val newSubscriptionId: Int,
        val fingerprintSummary: String,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class DispatchParallelLowBatteryAlert(
        val batteryPct: Int,
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class SendSafeChargingReassuranceSms(
        val safeSimulationEnabled: Boolean,
    ) : SafetyEffect

    data class StartAntiTheftTracking(
        val senderNumber: String,
        val subscriptionId: Int,
        val intervalMinutes: Int,
        val maxDurationMs: Long,
        val safeSimulationEnabled: Boolean = false,
    ) : SafetyEffect

    data class StopTracking(
        val kind: TrackingKind?,
    ) : SafetyEffect

    // --- Timers, Watchdog & Persistence ---
    data class ScheduleSafetyTimer(
        val mainDeadlineEpochMs: Long,
        val graceDurationMs: Long,
    ) : SafetyEffect

    data class ScheduleSafetyTimerGrace(
        val graceDeadlineEpochMs: Long,
    ) : SafetyEffect

    data object CancelSafetyTimerAlarms : SafetyEffect

    data object NotifySafetyTimerGraceCheckIn : SafetyEffect

    data class UpdateChargerAlarmMonitoring(
        val armed: Boolean,
    ) : SafetyEffect

    data object SweepOrphanedStagingFiles : SafetyEffect

    data object VerifyActiveSimsPostBoot : SafetyEffect

    data class PersistRuntimeState(
        val persisted: PersistedRuntimeState,
    ) : SafetyEffect

    data class PostFgsBlockedNotice(
        val targetService: String,
        val reason: String,
        val isEmergency: Boolean,
    ) : SafetyEffect
}

/**
 * Side-effect execution port invoked asynchronously outside `SafetyCoordinator`'s reducer mutex.
 * Phase 1 binds a clean no-op executor; Phases 2 and 3 wire concrete hardware/service adapters.
 */
fun interface SafetyEffectExecutor {
    suspend fun execute(effect: SafetyEffect)
}
