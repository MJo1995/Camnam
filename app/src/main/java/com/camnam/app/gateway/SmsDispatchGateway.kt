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

    /**
     * Decoupled Zero-URL 2-SMS dispatch (`ISS-07`): sends immediate SMS #1 to all [recipients]
     * without blocking behind GNSS acquisition, awaits [resolveLocationBody], enforces the
     * minimum SMS #1 -> SMS #2 spacing and [shouldContinueBeforeSecond], then sends SMS #2.
     */
    suspend fun sendImmediateAlertBatchWithDeferredLocation(
        recipients: List<String>,
        alertBody: String,
        resolveLocationBody: suspend () -> String?,
        preferredSubscriptionId: Int? = null,
        shouldContinueBeforeSecond: () -> Boolean = { true },
    ): Map<String, SmsDispatchResult> {
        val locationBody = resolveLocationBody()
        val results = LinkedHashMap<String, SmsDispatchResult>(recipients.size)
        for (recipient in recipients) {
            results[recipient] = sendAlertPair(
                recipient = recipient,
                alertBody = alertBody,
                coordinateBody = locationBody,
                preferredSubscriptionId = preferredSubscriptionId,
                shouldContinueBeforeSecond = shouldContinueBeforeSecond,
            )
        }
        return results
    }

    suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int? = null,
    ): SmsDispatchResult
}
