package com.camnam.app.gateway

import android.content.Intent

sealed interface DeviceAdminResult {
    data object Success : DeviceAdminResult
    data object Simulated : DeviceAdminResult
    data object NotActive : DeviceAdminResult
    data object UnsupportedInFlavor : DeviceAdminResult
    data class Failed(val reason: String) : DeviceAdminResult
}

/**
 * Flavor-agnostic contract for DevicePolicyManager lock, recovery overlay,
 * activation/deactivation management, and silent single-shot intruder photo capture.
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

    /**
     * Builds an OS `ACTION_ADD_DEVICE_ADMIN` intent in flavors supporting Device Admin,
     * or returns `null` in flavors that omit Device Admin (`play`).
     */
    fun createActivateAdminIntent(explanation: String): Intent? = null

    /**
     * Deactivates CamNam as a Device Administrator in flavors supporting Device Admin,
     * or returns `false` in flavors that omit Device Admin (`play`).
     */
    fun removeAdmin(): Boolean = false
}
