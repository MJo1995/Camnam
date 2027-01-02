package com.camnam.app.direct.sms

import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Mandatory Safe Simulation Mode interceptor wrapping [SmsEngine] and direct outbound calls
 * (`ARCHITECTURE.md §2.5`).
 *
 * Fail-safe guarantee: checks **both** persisted encrypted `ConfigPreferencesRepo` AND live
 * `SafetyCoordinator` telemetry (OR-combined), defaulting to `true` (simulated) on any
 * non-cancellation read error so neither a cold-start receiver nor a transient Keystore glitch
 * can ever leak a real SMS or phone call when Safe Simulation Mode is ON.
 */
@Singleton
class SimulationSmsDecorator internal constructor(
    private val delegate: SmsDispatchGateway,
    private val simulationLogStore: SimulationLogStore,
    private val isSimulationEnabled: suspend () -> Boolean,
) : SmsDispatchGateway {

    override suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult = sendAlertPair(
        recipient = recipient,
        alertBody = alertBody,
        coordinateBody = coordinateBody,
        preferredSubscriptionId = preferredSubscriptionId,
        shouldContinueBeforeSecond = { true },
    )

    override suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
        shouldContinueBeforeSecond: () -> Boolean,
    ): SmsDispatchResult {
        if (isSimulationEnabled()) {
            val normalizedRecipient = SmsRateLimiter.normalizeRecipient(recipient)
            if (normalizedRecipient.isEmpty()) {
                return SmsDispatchResult.Failed("invalid_recipient")
            }
            val cleanAlert = SmsEngine.sanitizeOutboundBody(alertBody)
            val cleanCoords = coordinateBody?.let(SmsEngine::sanitizeOutboundBody).orEmpty()
            if (cleanAlert.isEmpty() && cleanCoords.isEmpty()) {
                return SmsDispatchResult.Failed("empty_sms_body")
            }
            val target = formatSmsTarget(recipient, preferredSubscriptionId)
            if (cleanAlert.isNotEmpty()) {
                simulationLogStore.append(
                    category = SimulationCategory.SMS,
                    target = target,
                    message = cleanAlert,
                )
            }
            if (cleanCoords.isNotEmpty()) {
                if (!shouldContinueBeforeSecond()) {
                    return SmsDispatchResult.Failed(SmsEngine.REASON_CANCELLED_BEFORE_SECOND)
                }
                simulationLogStore.append(
                    category = SimulationCategory.SMS,
                    target = target,
                    message = cleanCoords,
                )
            }
            return SmsDispatchResult.Simulated
        }
        return delegate.sendAlertPair(
            recipient = recipient,
            alertBody = alertBody,
            coordinateBody = coordinateBody,
            preferredSubscriptionId = preferredSubscriptionId,
            shouldContinueBeforeSecond = shouldContinueBeforeSecond,
        )
    }

    override suspend fun sendImmediateAlertBatchWithDeferredLocation(
        recipients: List<String>,
        alertBody: String,
        resolveLocationBody: suspend () -> String?,
        preferredSubscriptionId: Int?,
        shouldContinueBeforeSecond: () -> Boolean,
    ): Map<String, SmsDispatchResult> {
        if (isSimulationEnabled()) {
            val results = LinkedHashMap<String, SmsDispatchResult>(recipients.size)
            val cleanAlert = SmsEngine.sanitizeOutboundBody(alertBody)
            if (cleanAlert.isEmpty()) {
                for (r in recipients) results[r] = SmsDispatchResult.Failed("empty_sms_body")
                return results
            }
            val validTargets = mutableListOf<Pair<String, String>>()
            for (recipient in recipients) {
                val normalized = SmsRateLimiter.normalizeRecipient(recipient)
                if (normalized.isEmpty()) {
                    results[recipient] = SmsDispatchResult.Failed("invalid_recipient")
                } else {
                    val target = formatSmsTarget(recipient, preferredSubscriptionId)
                    simulationLogStore.append(
                        category = SimulationCategory.SMS,
                        target = target,
                        message = cleanAlert,
                    )
                    validTargets += recipient to target
                    results[recipient] = SmsDispatchResult.Simulated
                }
            }
            if (validTargets.isEmpty()) return results
            val cleanCoords = resolveLocationBody()?.let(SmsEngine::sanitizeOutboundBody).orEmpty()
            if (cleanCoords.isNotEmpty()) {
                if (!shouldContinueBeforeSecond()) {
                    for ((recipient, _) in validTargets) {
                        results[recipient] = SmsDispatchResult.Failed(SmsEngine.REASON_CANCELLED_BEFORE_SECOND)
                    }
                    return results
                }
                for ((_, target) in validTargets) {
                    simulationLogStore.append(
                        category = SimulationCategory.SMS,
                        target = target,
                        message = cleanCoords,
                    )
                }
            }
            return results
        }
        return delegate.sendImmediateAlertBatchWithDeferredLocation(
            recipients = recipients,
            alertBody = alertBody,
            resolveLocationBody = resolveLocationBody,
            preferredSubscriptionId = preferredSubscriptionId,
            shouldContinueBeforeSecond = shouldContinueBeforeSecond,
        )
    }

    override suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult {
        if (isSimulationEnabled()) {
            val normalizedRecipient = SmsRateLimiter.normalizeRecipient(recipient)
            if (normalizedRecipient.isEmpty()) {
                return SmsDispatchResult.Failed("invalid_recipient")
            }
            val cleanBody = SmsEngine.sanitizeOutboundBody(body)
            if (cleanBody.isEmpty()) {
                return SmsDispatchResult.Failed("empty_sms_body")
            }
            simulationLogStore.append(
                category = SimulationCategory.SMS,
                target = formatSmsTarget(recipient, preferredSubscriptionId),
                message = cleanBody,
            )
            return SmsDispatchResult.Simulated
        }
        return delegate.sendSingle(
            recipient = recipient,
            body = body,
            preferredSubscriptionId = preferredSubscriptionId,
        )
    }

    /**
     * Reusable Safe Simulation interceptor for outbound emergency/callback calls so 100% of
     * telephony dispatch routes through one auditable gate.
     */
    suspend fun executeOrSimulateCall(
        phoneNumber: String,
        speakerphoneEnabled: Boolean,
        onRealCall: suspend () -> CallDispatchResult,
    ): CallDispatchResult {
        if (isSimulationEnabled()) {
            val normalized = SmsRateLimiter.normalizeRecipient(phoneNumber)
            if (normalized.isEmpty()) {
                return CallDispatchResult.Failed("invalid_phone_number")
            }
            val speakerLabel = if (speakerphoneEnabled) "ON" else "OFF"
            simulationLogStore.append(
                category = SimulationCategory.CALL,
                target = phoneNumber.trim(),
                message = "Emergency call (speakerphone=$speakerLabel)",
            )
            return CallDispatchResult.Simulated
        }
        return onRealCall()
    }

    private fun formatSmsTarget(recipient: String, preferredSubscriptionId: Int?): String {
        val cleanRecipient = recipient.trim()
        val resolvedSubId = SmsEngine.resolveSubscriptionId(preferredSubscriptionId)
        return if (resolvedSubId >= 0) {
            "$cleanRecipient (SUB $resolvedSubId)"
        } else {
            cleanRecipient
        }
    }

    companion object {
        /**
         * Exposed internally so JVM unit tests verify exact `live || persisted` and fail-closed
         * DataStore error semantics directly.
         */
        internal fun buildFailSafePredicate(
            readLiveFlag: () -> Boolean,
            readPersistedFlag: suspend () -> Boolean,
        ): suspend () -> Boolean = {
            val liveFlag = readLiveFlag()
            val persistedFlag = try {
                readPersistedFlag()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                true // Fail-safe: never send real SMS/calls if simulation preference cannot be read.
            }
            liveFlag || persistedFlag
        }
    }
}
