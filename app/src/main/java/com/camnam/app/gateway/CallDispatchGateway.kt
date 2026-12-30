package com.camnam.app.gateway

sealed interface CallDispatchResult {
    data object Initiated : CallDispatchResult
    data object Simulated : CallDispatchResult
    data object DialerOpened : CallDispatchResult
    data object UnsupportedInFlavor : CallDispatchResult
    data class Failed(val reason: String) : CallDispatchResult
}

/**
 * Flavor-agnostic emergency call dispatch contract.
 * In direct builds, invokes CALL_PHONE (subject to Safe Simulation Mode);
 * in play builds, may open ACTION_DIAL only on explicit user tap.
 */
interface CallDispatchGateway {
    suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean = false,
    ): CallDispatchResult

    suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean = false,
        enableSpeakerphone: Boolean?,
    ): CallDispatchResult = placeEmergencyCall(
        phoneNumber = phoneNumber,
        isUserInitiatedTap = isUserInitiatedTap,
    )
}
