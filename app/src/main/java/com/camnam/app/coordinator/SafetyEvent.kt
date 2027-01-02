package com.camnam.app.coordinator

enum class TrackingKind {
    SOS,
    ANTI_THEFT,
}

/**
 * Strongly typed event hierarchy dispatched into `SafetyCoordinator.dispatch(event)`.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.3`.
 */
sealed interface SafetyEvent {
    val elapsedMs: Long

    // --- UI & Quick-Trigger Controls ---
    data class UiStartStealthRecord(override val elapsedMs: Long) : SafetyEvent
    data class UiStopStealthRecord(override val elapsedMs: Long) : SafetyEvent
    data class UiToggleRecordingTorch(val enabled: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiTriggerSos(val bypassCountdown: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiCancelSosCountdown(override val elapsedMs: Long) : SafetyEvent
    data class UiSendSosImmediately(override val elapsedMs: Long) : SafetyEvent
    data class UiSafeStop(override val elapsedMs: Long) : SafetyEvent
    data class UiStartManualSiren(val withTorch: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiStopManualSiren(override val elapsedMs: Long) : SafetyEvent
    data class UiArmChargerAlarm(override val elapsedMs: Long) : SafetyEvent
    data class UiDisarmChargerAlarm(override val elapsedMs: Long) : SafetyEvent
    data class UiDismissChargerAlarmAuthenticated(override val elapsedMs: Long) : SafetyEvent
    data class UiArmSafetyTimer(
        val mainDurationMs: Long,
        val graceDurationMs: Long,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class UiExtendSafetyTimer(val extensionMs: Long, override val elapsedMs: Long) : SafetyEvent
    data class UiCancelSafetyTimer(override val elapsedMs: Long) : SafetyEvent
    data class UiDismissHealthNotice(override val elapsedMs: Long) : SafetyEvent
    data class UiSetSafeSimulationMode(val enabled: Boolean, override val elapsedMs: Long) : SafetyEvent

    // --- Hardware, Widget & Quick Settings Triggers ---
    data class PowerButton4xTriggered(override val elapsedMs: Long) : SafetyEvent
    data class WidgetQuickRecordToggle(override val elapsedMs: Long) : SafetyEvent
    data class WidgetSos3TapTriggered(override val elapsedMs: Long) : SafetyEvent
    data class QsTileRecordToggle(override val elapsedMs: Long) : SafetyEvent

    // --- Authenticated Incoming SMS Commands (src/direct) ---
    data class SmsLocate(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsTrackStart(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsRemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsStatus(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SmsStopAll(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent

    // --- Alarms, Countdowns & Session Timeouts ---
    data class SosCountdownTick(
        val sessionId: String,
        val remainingSeconds: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SosCountdownElapsed(
        val sessionId: String,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SafetyTimerMainExpired(override val elapsedMs: Long) : SafetyEvent
    data class SafetyTimerGraceExpired(override val elapsedMs: Long) : SafetyEvent
    data class TrackingSessionExpired(
        val kind: TrackingKind,
        override val elapsedMs: Long,
    ) : SafetyEvent

    // --- Autonomous Security & Device Admin Broadcasts ---
    data class PasswordFailed(
        val consecutiveCount: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class PasswordSucceeded(override val elapsedMs: Long) : SafetyEvent
    data class SimChangeDetected(
        val newSubscriptionId: Int,
        val fingerprintSummary: String,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class ChargerDisconnected(override val elapsedMs: Long) : SafetyEvent
    data class BatteryLowThresholdReached(
        val batteryPct: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class PowerConnected(override val elapsedMs: Long) : SafetyEvent

    // --- Recording Guards & Internal Async Completions ---
    data class BatteryEmergencyCutoff3Pct(
        val batteryPct: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class LowStorageDetected(
        val freeBytes: Long,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class MediaFlushCompleted(
        val sessionId: String,
        val encryptedFileId: String?,
        val error: String?,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class IntruderCaptureCompleted(
        val photoFileId: String?,
        val error: String?,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class RemoteWipeCompleted(
        val success: Boolean,
        val filesDeleted: Int,
        val simulatedOnly: Boolean,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class SosDeliveryOutcomeUpdated(
        val sessionId: String,
        val deliveredContactsCount: Int,
        val failedContactsCount: Int,
        override val elapsedMs: Long,
    ) : SafetyEvent

    // --- Hardware / OS Exceptions & Process Recovery ---
    data class FgsStartNotAllowed(
        val targetService: String,
        val reason: String,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class HardwareError(
        val component: String,
        val message: String,
        val fatalToActiveMode: Boolean,
        override val elapsedMs: Long,
    ) : SafetyEvent
    data class ProcessRestartReconcile(
        val persisted: PersistedRuntimeState,
        val isDevicePluggedIn: Boolean,
        override val elapsedMs: Long,
        val safeSimulationEnabled: Boolean = false,
    ) : SafetyEvent
}
