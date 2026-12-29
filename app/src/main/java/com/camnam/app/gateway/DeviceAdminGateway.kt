package com.camnam.app.gateway

sealed interface DeviceAdminResult {
    data object Success : DeviceAdminResult
    data object Simulated : DeviceAdminResult
    data object NotActive : DeviceAdminResult
    data object UnsupportedInFlavor : DeviceAdminResult
    data class Failed(val reason: String) : DeviceAdminResult
}

/**
 * Flavor-agnostic contract for DevicePolicyManager lock, recovery overlay,
 * and silent single-shot intruder photo capture.
 */
interface DeviceAdminGateway {
    fun isAdminActive(): Boolean
    suspend fun lockDeviceNow(): DeviceAdminResult
    suspend fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String? = null,
    ): DeviceAdminResult
    suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult
    fun dismissRecoveryOverlay() = Unit
    suspend fun abortIntruderCapture(sessionId: String? = null) = Unit
}
