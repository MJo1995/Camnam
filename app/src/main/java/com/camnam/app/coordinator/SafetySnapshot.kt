package com.camnam.app.coordinator

/**
 * Immutable snapshot emitted on `SafetyCoordinator.snapshot: StateFlow<SafetySnapshot>`.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.4`.
 */
data class SafetySnapshot(
    val state: SafetyState = SafetyState.Idle,
    val telemetry: TelemetryState = TelemetryState(),
    val activeLeases: Set<HardwareLease> = emptySet(),
    val recentsExcluded: Boolean = false,
    val revision: Long = 0L,
)
