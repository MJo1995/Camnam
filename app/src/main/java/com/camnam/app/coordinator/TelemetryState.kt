package com.camnam.app.coordinator

/**
 * Non-conflicting background tracking session state.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.4`.
 */
data class TrackingSession(
    val kind: TrackingKind,
    val startedAtElapsedMs: Long,
    val maxDurationMs: Long = 7_200_000L, // 2 hours hard cap (FR-02.2 / FR-04.3)
    val intervalMinutes: Int,
    val updatesSent: Int,
    val recipientNumbers: List<String>,
    val replySubscriptionId: Int?, // Non-null for SMS anti-theft multi-SIM affinity
    val endsAtEpochMs: Long? = null, // Immutable wall-clock deadline set on session creation
)

/**
 * Parallel Safety Timer lifecycle state.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.4`.
 */
sealed interface SafetyTimerStatus {
    data object Inactive : SafetyTimerStatus
    data class Armed(val mainDeadlineEpochMs: Long, val graceDurationMs: Long) : SafetyTimerStatus
    data class GracePeriod(
        val graceDeadlineEpochMs: Long,
        val graceDurationMs: Long = SafetyCoordinator.DEFAULT_GRACE_DURATION_MS,
    ) : SafetyTimerStatus
}

/**
 * Non-hardware-owning telemetry state running in parallel with exclusive `SafetyState`.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.4`.
 */
data class TelemetryState(
    val gpsActive: Boolean = false,
    val sosTrackingSession: TrackingSession? = null,
    val antiTheftTrackingSession: TrackingSession? = null,
    val safeSimulationEnabled: Boolean = false,
    val safetyTimer: SafetyTimerStatus = SafetyTimerStatus.Inactive,
    val chargerAlarmArmed: Boolean = false,
    val lowBatteryAlertSentLatch: Boolean = false,
    val lastSosTriggeredAtElapsedMs: Long? = null,
    val lastLocalTriggerAtElapsedMs: Long? = null,
    val activeHealthNotice: String? = null,
)
