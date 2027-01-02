package com.camnam.app.coordinator

/**
 * Configured action for the 4x Power Button hardware trigger (`direct` flavor).
 */
enum class PowerButtonAction {
    STEALTH_RECORD,
    SOS,
    DISABLED,
}

/**
 * Runtime configuration snapshot consulted synchronously by `SafetyCoordinator`'s serialized
 * reducer without performing blocking DataStore I/O inside the reducer lock.
 */
data class SafetyCoordinatorConfig(
    val isDirectFlavor: Boolean = true,
    val powerButtonAction: PowerButtonAction = PowerButtonAction.STEALTH_RECORD,
    val sosCountdownSeconds: Int = DEFAULT_SOS_COUNTDOWN_SEC,
    val sosBypassCountdown: Boolean = false,
    val sosAutoCallEnabled: Boolean = false,
    val emergencyContactsCount: Int = 1,
    val sosTrackingIntervalMinutes: Int = DEFAULT_TRACKING_INTERVAL_MIN,
    val antiTheftTrackingIntervalMinutes: Int = DEFAULT_TRACKING_INTERVAL_MIN,
    val recordingLens: CameraLens = CameraLens.BACK,
    val recordingAudioEnabled: Boolean = true,
    val recordingTorchDefault: Boolean = false,
    val dndOverrideEnabled: Boolean = true,
    val deviceAdminActive: Boolean = true,
    val canStartRecording: Boolean = true,
    val safeChargingReassuranceEnabled: Boolean = false,
) {
    val clampedSosCountdownSeconds: Int
        get() = sosCountdownSeconds.coerceIn(MIN_SOS_COUNTDOWN_SEC, MAX_SOS_COUNTDOWN_SEC)

    companion object {
        const val MIN_SOS_COUNTDOWN_SEC = 3
        const val MAX_SOS_COUNTDOWN_SEC = 10
        const val DEFAULT_SOS_COUNTDOWN_SEC = 5
        const val DEFAULT_TRACKING_INTERVAL_MIN = 5
    }
}

/**
 * Pure-Kotlin config supplier injected into [SafetyCoordinator].
 */
fun interface SafetyConfigProvider {
    fun currentConfig(): SafetyCoordinatorConfig
}
