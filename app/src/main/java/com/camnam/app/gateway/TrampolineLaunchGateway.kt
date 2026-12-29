package com.camnam.app.gateway

sealed interface TrampolineLaunchResult {
    data object Launched : TrampolineLaunchResult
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
}
