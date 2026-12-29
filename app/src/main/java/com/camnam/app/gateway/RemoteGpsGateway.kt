package com.camnam.app.gateway

sealed interface RemoteGpsResult {
    data object Enabled : RemoteGpsResult
    data object AlreadyEnabled : RemoteGpsResult
    data object PermissionUnavailable : RemoteGpsResult
    data object UnsupportedInFlavor : RemoteGpsResult
    data class Failed(val reason: String) : RemoteGpsResult
}

/**
 * Flavor-agnostic contract for optional Shizuku/ADB-assisted remote location enabling
 * in direct builds.
 */
interface RemoteGpsGateway {
    fun isAvailable(): Boolean
    suspend fun ensureLocationEnabled(): RemoteGpsResult
}
