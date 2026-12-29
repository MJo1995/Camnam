package com.camnam.app.coordinator

/**
 * Minimal durable runtime snapshot persisted to Tink-encrypted `camnam_runtime_state.pb`
 * for process-death and reboot reconciliation (`ProcessRestartReconcile`).
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §5.2`.
 */
data class PersistedRuntimeState(
    val safetyTimerMainDeadlineEpochMs: Long? = null,
    val safetyTimerGraceDeadlineEpochMs: Long? = null,
    val chargerAlarmArmed: Boolean = false,
    val lowBatteryAlertSentLatch: Boolean = false,
    val failedUnlockCount: Int = 0,
    val activeSosTrackingEndEpochMs: Long? = null,
    val activeSosTrackingIntervalMin: Int? = null,
    val activeAntiTheftTrackingEndEpochMs: Long? = null,
    val activeAntiTheftSender: String? = null,
    val activeAntiTheftSubId: Int? = null,
)
