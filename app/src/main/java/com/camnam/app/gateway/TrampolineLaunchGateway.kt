package com.camnam.app.gateway

import com.camnam.app.coordinator.CameraLens

sealed interface TrampolineLaunchResult {
    data object Launched : TrampolineLaunchResult
    data object AcceptedUnconfirmed : TrampolineLaunchResult
    data object FallbackNotificationPosted : TrampolineLaunchResult
    data object UnsupportedInFlavor : TrampolineLaunchResult
    data class Failed(val reason: String) : TrampolineLaunchResult
}

/**
 * Flavor-agnostic contract for Android 14–16 lock-screen trampoline handoff
 * used to satisfy background foreground-service start exemptions in direct builds.
 */
interface TrampolineLaunchGateway {
    suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult

    suspend fun launchRecordingFromLockScreen(
        sessionId: String,
        lensFacing: CameraLens,
        audioEnabled: Boolean,
        torchEnabled: Boolean,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor

    suspend fun launchSosTrackingFromLockScreen(
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean = true,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor

    suspend fun launchAntiTheftTrackingFromLockScreen(
        senderNumber: String,
        subscriptionId: Int,
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean = true,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor
}
