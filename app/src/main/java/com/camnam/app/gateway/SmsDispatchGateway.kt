package com.camnam.app.gateway

sealed interface SmsDispatchResult {
    data object Sent : SmsDispatchResult
    data object Simulated : SmsDispatchResult
    data object RateLimited : SmsDispatchResult
    data object UnsupportedInFlavor : SmsDispatchResult
    data class Failed(val reason: String) : SmsDispatchResult
}

/**
 * Flavor-agnostic contract for outbound SMS dispatch following CamNam's Zero-URL 2-SMS protocol.
 * All direct implementations route through Safe Simulation interception and rate limiting.
 */
interface SmsDispatchGateway {
    suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String? = null,
        preferredSubscriptionId: Int? = null,
    ): SmsDispatchResult

    suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String? = null,
        preferredSubscriptionId: Int? = null,
        shouldContinueBeforeSecond: () -> Boolean,
    ): SmsDispatchResult = sendAlertPair(
        recipient = recipient,
        alertBody = alertBody,
        coordinateBody = coordinateBody,
        preferredSubscriptionId = preferredSubscriptionId,
    )

    suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int? = null,
    ): SmsDispatchResult
}
