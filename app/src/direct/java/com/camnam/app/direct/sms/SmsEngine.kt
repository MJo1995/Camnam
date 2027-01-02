package com.camnam.app.direct.sms

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.SimCompat
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real carrier send-status outcome observed from `SmsManager`'s `sentIntent` (`ISS-01`, `ISS-04`).
 */
sealed interface SmsTransportOutcome {
    data object DeliveredToCarrier : SmsTransportOutcome
    data class TransientFailure(val errorCode: Int, val reason: String) : SmsTransportOutcome
    data class PermanentFailure(val errorCode: Int, val reason: String) : SmsTransportOutcome
    data object Timeout : SmsTransportOutcome
}

/**
 * Platform SMS transport port enabling deterministic JVM tests for `sentIntent` status callbacks,
 * Dual-SIM resolution & failover, single-pass message division, and quota rollback on failure.
 */
interface PlatformSmsSender {
    fun hasSendSmsPermission(): Boolean
    fun divideMessageParts(body: String, subscriptionId: Int): List<String>?
    fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int) = Unit

    fun resolveCandidateSubscriptionIds(
        explicitReplySubId: Int?,
        preferredConfigSubId: Int? = null,
    ): List<Int> = listOf(SmsEngine.resolveSubscriptionId(explicitReplySubId ?: preferredConfigSubId))

    suspend fun sendMessagePartsAwaitingStatus(
        recipient: String,
        parts: List<String>,
        subscriptionId: Int,
        timeoutMs: Long = SmsEngine.SENT_INTENT_TIMEOUT_MS,
    ): SmsTransportOutcome {
        sendMessageParts(recipient, parts, subscriptionId)
        return SmsTransportOutcome.DeliveredToCarrier
    }
}

@Singleton
class AndroidPlatformSmsSender @Inject constructor(
    @ApplicationContext private val context: Context,
) : PlatformSmsSender {

    private val requestSequence = AtomicLong(0L)

    override fun hasSendSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    override fun divideMessageParts(body: String, subscriptionId: Int): List<String>? {
        val manager = CompatLayer.getSmsManager(context, subscriptionId)
        return runCatching { manager.divideMessage(body)?.toList() }.getOrNull()
    }

    override fun resolveCandidateSubscriptionIds(
        explicitReplySubId: Int?,
        preferredConfigSubId: Int?,
    ): List<Int> = SimCompat.readOutboundSmsSubscriptionIds(
        context = context,
        explicitReplySubId = explicitReplySubId,
        preferredConfigSubId = preferredConfigSubId,
    )

    override fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int) {
        val manager = CompatLayer.getSmsManager(context, subscriptionId)
        if (parts.size <= 1) {
            manager.sendTextMessage(recipient, null, parts.first(), null, null)
        } else {
            manager.sendMultipartTextMessage(recipient, null, ArrayList(parts), null, null)
        }
    }

    override suspend fun sendMessagePartsAwaitingStatus(
        recipient: String,
        parts: List<String>,
        subscriptionId: Int,
        timeoutMs: Long,
    ): SmsTransportOutcome {
        val manager = CompatLayer.getSmsManager(context, subscriptionId)
        val totalParts = parts.size.coerceAtLeast(1)
        val token = requestSequence.incrementAndGet()
        val action = "$ACTION_SMS_SENT_PREFIX.$token"
        val remaining = AtomicInteger(totalParts)
        val firstFailure = java.util.concurrent.atomic.AtomicReference<SmsTransportOutcome?>(null)
        val completion = CompletableDeferred<SmsTransportOutcome>()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val outcome = classifyResultCode(resultCode)
                if (outcome !is SmsTransportOutcome.DeliveredToCarrier) {
                    firstFailure.compareAndSet(null, outcome)
                }
                if (remaining.decrementAndGet() <= 0) {
                    completion.complete(firstFailure.get() ?: SmsTransportOutcome.DeliveredToCarrier)
                }
            }
        }

        val appContext = context.applicationContext ?: context
        CompatLayer.registerDynamicReceiver(
            context = appContext,
            receiver = receiver,
            filter = IntentFilter(action),
            exported = false,
        )
        return try {
            val baseRequestCode = ((token * 31L) and 0x3FFFFFFFL).toInt()
            if (totalParts == 1) {
                val sentPendingIntent = buildSentPendingIntent(appContext, action, baseRequestCode)
                manager.sendTextMessage(recipient, null, parts.first(), sentPendingIntent, null)
            } else {
                val sentIntents = ArrayList<PendingIntent>(totalParts)
                for (index in 0 until totalParts) {
                    sentIntents += buildSentPendingIntent(appContext, action, baseRequestCode + index)
                }
                manager.sendMultipartTextMessage(recipient, null, ArrayList(parts), sentIntents, null)
            }
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L)) {
                completion.await()
            } ?: (firstFailure.get() ?: SmsTransportOutcome.Timeout)
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    private fun buildSentPendingIntent(
        appContext: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(action).setPackage(appContext.packageName)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val ACTION_SMS_SENT_PREFIX = "com.camnam.app.sms.ACTION_SENT"

        fun classifyResultCode(resultCode: Int): SmsTransportOutcome = when (resultCode) {
            Activity.RESULT_OK -> SmsTransportOutcome.DeliveredToCarrier
            SmsManager.RESULT_ERROR_GENERIC_FAILURE ->
                SmsTransportOutcome.TransientFailure(resultCode, "carrier_generic_failure")
            SmsManager.RESULT_ERROR_NO_SERVICE ->
                SmsTransportOutcome.TransientFailure(resultCode, "carrier_no_service")
            SmsManager.RESULT_ERROR_RADIO_OFF ->
                SmsTransportOutcome.TransientFailure(resultCode, "carrier_radio_off")
            SmsManager.RESULT_ERROR_NULL_PDU ->
                SmsTransportOutcome.TransientFailure(resultCode, "carrier_null_pdu")
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED ->
                SmsTransportOutcome.TransientFailure(resultCode, "carrier_limit_exceeded")
            SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED,
            -> SmsTransportOutcome.PermanentFailure(resultCode, "carrier_short_code_blocked")
            else -> SmsTransportOutcome.TransientFailure(resultCode, "carrier_error_$resultCode")
        }
    }
}

/**
 * Multi-SIM outbound SMS engine (`src/direct` only) enforcing:
 * - Real OS `sentIntent` status monitoring with bounded retry & Dual-SIM automatic failover
 *   (including Dual-SIM "Ask every time" resolution via [SimCompat.readOutboundSmsSubscriptionIds]).
 * - Strict multi-SIM reply affinity when an explicit incoming `preferredSubscriptionId` is supplied.
 * - Atomic 2-SMS alert-pair quota reservation (`ISS-02`), widened `3_500ms` SMS #1→#2 spacing
 *   (`ISS-01`), mid-gap session cancellation check (`shouldContinueBeforeSecond`), and pre-IPC
 *   quota refund even on multipart failures (`ISS-15`).
 * - Defense-in-depth sanitization stripping BiDi/format chars, obfuscated URLs, and empty bodies.
 * - Permission checks strictly BEFORE consuming rate-limit tokens.
 */
class SmsEngine internal constructor(
    private val platformSmsSender: PlatformSmsSender,
    private val rateLimiter: SmsRateLimiter,
    private val delayFn: (suspend (Long) -> Unit)? = null,
    private val preferredOutboundSubIdProvider: suspend () -> Int? = { null },
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
    private val sentIntentTimeoutMs: Long = SENT_INTENT_TIMEOUT_MS,
    private val retryDelayMs: Long = RETRY_DELAY_MS,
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
        val normalizedRecipient = SmsRateLimiter.normalizeRecipient(recipient)
        if (normalizedRecipient.isEmpty()) {
            return SmsDispatchResult.Failed("invalid_recipient")
        }

        val cleanAlert = sanitizeOutboundBody(alertBody)
        val cleanCoords = coordinateBody?.let(::sanitizeOutboundBody).orEmpty()
        if (cleanAlert.isEmpty()) {
            return if (cleanCoords.isNotEmpty()) {
                sendPreparedSingle(normalizedRecipient, cleanCoords, preferredSubscriptionId)
            } else {
                SmsDispatchResult.Failed("empty_sms_body")
            }
        }

        if (!platformSmsSender.hasSendSmsPermission()) {
            return SmsDispatchResult.Failed("send_sms_permission_missing")
        }

        val candidateSubIds = resolveCandidateSubscriptions(preferredSubscriptionId)
        val primarySubId = candidateSubIds.first()
        val alertParts = resolvePartsSafely(cleanAlert, primarySubId)
            ?: return SmsDispatchResult.Failed("divide_message_failed")
        val coordParts = if (cleanCoords.isNotEmpty()) {
            resolvePartsSafely(cleanCoords, primarySubId)
                ?: return SmsDispatchResult.Failed("divide_message_failed")
        } else {
            emptyList()
        }

        // Atomically reserve the full SMS #1 + SMS #2 pair under a single rate-limiter lock.
        val pairReservation = rateLimiter.acquirePairReservationWithSpacing(
            recipient = normalizedRecipient,
            firstSegments = alertParts.size,
            secondSegments = coordParts.size,
            delayFn = delayFn,
        ) ?: return SmsDispatchResult.RateLimited

        val (firstResult, winningSubId) = try {
            dispatchReservedPartsWithResilience(
                normalizedRecipient = normalizedRecipient,
                parts = alertParts,
                candidateSubIds = candidateSubIds,
                reservation = pairReservation.first,
                stageLabel = "sms1",
            )
        } catch (ce: CancellationException) {
            pairReservation.second?.let { rateLimiter.refund(it) }
            throw ce
        }
        if (firstResult !is SmsDispatchResult.Sent) {
            pairReservation.second?.let { rateLimiter.refund(it) }
            return firstResult
        }
        val secondRes = pairReservation.second ?: return SmsDispatchResult.Sent

        // Widen SMS #1 -> SMS #2 spacing to prevent modem TX ACK collisions and carrier spam drops.
        val spacingMs = rateLimiter.recipientSpacingMs()
        if (spacingMs > 0L) {
            try {
                sleepMs(spacingMs)
            } catch (ce: CancellationException) {
                rateLimiter.refund(secondRes)
                throw ce
            }
        }

        // Re-check active session immediately before dispatching SMS #2 ("Safe Stop" abort).
        if (!shouldContinueBeforeSecond()) {
            rateLimiter.refund(secondRes)
            return SmsDispatchResult.Failed(REASON_CANCELLED_BEFORE_SECOND)
        }

        rateLimiter.markRecipientDispatched(normalizedRecipient)
        val orderedForSecond = buildList(candidateSubIds.size) {
            add(winningSubId)
            for (subId in candidateSubIds) {
                if (subId != winningSubId) add(subId)
            }
        }
        val (secondResult, _) = dispatchReservedPartsWithResilience(
            normalizedRecipient = normalizedRecipient,
            parts = coordParts,
            candidateSubIds = orderedForSecond,
            reservation = secondRes,
            stageLabel = "sms2",
        )
        return secondResult
    }

    private data class DeferredSecondPending(
        val rawRecipient: String,
        val normalizedRecipient: String,
        val sentAtElapsedMs: Long,
        val winningSubId: Int,
        val secondReservation: SmsRateLimiter.Reservation,
    )

    override suspend fun sendImmediateAlertBatchWithDeferredLocation(
        recipients: List<String>,
        alertBody: String,
        resolveLocationBody: suspend () -> String?,
        preferredSubscriptionId: Int?,
        shouldContinueBeforeSecond: () -> Boolean,
    ): Map<String, SmsDispatchResult> {
        val results = LinkedHashMap<String, SmsDispatchResult>(recipients.size)
        if (recipients.isEmpty()) return results

        val cleanAlert = sanitizeOutboundBody(alertBody)
        if (cleanAlert.isEmpty()) {
            for (r in recipients) results[r] = SmsDispatchResult.Failed("empty_sms_body")
            return results
        }
        if (!platformSmsSender.hasSendSmsPermission()) {
            for (r in recipients) results[r] = SmsDispatchResult.Failed("send_sms_permission_missing")
            return results
        }

        val candidateSubIds = resolveCandidateSubscriptions(preferredSubscriptionId)
        val primarySubId = candidateSubIds.first()
        val alertParts = resolvePartsSafely(cleanAlert, primarySubId)
        if (alertParts == null) {
            for (r in recipients) results[r] = SmsDispatchResult.Failed("divide_message_failed")
            return results
        }

        // Phase 1: Atomically reserve SMS #1 + SMS #2 per valid recipient upfront so no concurrent
        // trigger can starve SMS #2 during the accuracy-first GNSS window (`ISS-02` + `ISS-07`).
        val reservedTargets = ArrayList<Triple<String, String, SmsRateLimiter.PairReservation>>(recipients.size)
        for (rawRecipient in recipients) {
            val normalized = SmsRateLimiter.normalizeRecipient(rawRecipient)
            if (normalized.isEmpty()) {
                results[rawRecipient] = SmsDispatchResult.Failed("invalid_recipient")
                continue
            }
            val pairRes = try {
                rateLimiter.acquirePairReservationWithSpacing(
                    recipient = normalized,
                    firstSegments = alertParts.size,
                    secondSegments = 1,
                    delayFn = delayFn,
                )
            } catch (ce: CancellationException) {
                for ((_, _, prevRes) in reservedTargets) {
                    rateLimiter.refund(prevRes.first)
                    prevRes.second?.let { rateLimiter.refund(it) }
                }
                throw ce
            }
            if (pairRes == null) {
                results[rawRecipient] = SmsDispatchResult.RateLimited
            } else {
                reservedTargets += Triple(rawRecipient, normalized, pairRes)
            }
        }

        if (reservedTargets.isEmpty()) return results

        // Phase 2: Send SMS #1 IMMEDIATELY to every reserved recipient (zero GNSS blocking!).
        val pendingSecond = ArrayList<DeferredSecondPending>(reservedTargets.size)
        fun refundAllPendingSecond(fromIndex: Int = 0) {
            for (i in fromIndex until pendingSecond.size) {
                rateLimiter.refund(pendingSecond[i].secondReservation)
            }
        }

        for ((index, target) in reservedTargets.withIndex()) {
            val (rawRecipient, normalized, pairRes) = target
            val (firstResult, winningSubId) = try {
                dispatchReservedPartsWithResilience(
                    normalizedRecipient = normalized,
                    parts = alertParts,
                    candidateSubIds = candidateSubIds,
                    reservation = pairRes.first,
                    stageLabel = "sms1_immediate",
                )
            } catch (ce: CancellationException) {
                pairRes.second?.let { rateLimiter.refund(it) }
                for (rem in index + 1 until reservedTargets.size) {
                    rateLimiter.refund(reservedTargets[rem].third.first)
                    reservedTargets[rem].third.second?.let { rateLimiter.refund(it) }
                }
                refundAllPendingSecond()
                throw ce
            }
            if (firstResult is SmsDispatchResult.Sent && pairRes.second != null) {
                results[rawRecipient] = SmsDispatchResult.Sent
                pendingSecond += DeferredSecondPending(
                    rawRecipient = rawRecipient,
                    normalizedRecipient = normalized,
                    sentAtElapsedMs = rateLimiter.currentClockElapsedMs(),
                    winningSubId = winningSubId,
                    secondReservation = pairRes.second,
                )
            } else {
                pairRes.second?.let { rateLimiter.refund(it) }
                results[rawRecipient] = firstResult
            }
        }

        if (pendingSecond.isEmpty()) return results

        // Phase 3: Await accuracy-first GNSS / Cell resolution concurrently started by caller.
        val rawLocationBody = try {
            resolveLocationBody()
        } catch (ce: CancellationException) {
            refundAllPendingSecond()
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SMS_ENGINE, t)
            null
        }

        val cleanCoords = rawLocationBody?.let(::sanitizeOutboundBody).orEmpty()
        if (cleanCoords.isEmpty()) {
            refundAllPendingSecond()
            return results
        }

        val spacingMs = rateLimiter.recipientSpacingMs()
        for ((index, entry) in pendingSecond.withIndex()) {
            val elapsedSinceFirst = (rateLimiter.currentClockElapsedMs() - entry.sentAtElapsedMs).coerceAtLeast(0L)
            val remainingSpacing = (spacingMs - elapsedSinceFirst).coerceAtLeast(0L)
            if (remainingSpacing > 0L) {
                try {
                    sleepMs(remainingSpacing)
                } catch (ce: CancellationException) {
                    refundAllPendingSecond(index)
                    throw ce
                }
            }
            if (!shouldContinueBeforeSecond()) {
                refundAllPendingSecond(index)
                for (rem in index until pendingSecond.size) {
                    results[pendingSecond[rem].rawRecipient] =
                        SmsDispatchResult.Failed(REASON_CANCELLED_BEFORE_SECOND)
                }
                return results
            }
            val orderedForSecond = buildList(candidateSubIds.size) {
                add(entry.winningSubId)
                for (subId in candidateSubIds) {
                    if (subId != entry.winningSubId) add(subId)
                }
            }
            val coordParts = resolvePartsSafely(cleanCoords, entry.winningSubId)
            if (coordParts == null) {
                rateLimiter.refund(entry.secondReservation)
                results[entry.rawRecipient] = SmsDispatchResult.Failed("divide_message_failed")
                continue
            }
            rateLimiter.markRecipientDispatched(entry.normalizedRecipient)
            val (secondResult, _) = try {
                dispatchReservedPartsWithResilience(
                    normalizedRecipient = entry.normalizedRecipient,
                    parts = coordParts,
                    candidateSubIds = orderedForSecond,
                    reservation = entry.secondReservation,
                    stageLabel = "sms2_deferred",
                )
            } catch (ce: CancellationException) {
                refundAllPendingSecond(index + 1)
                throw ce
            }
            results[entry.rawRecipient] = secondResult
        }

        return results
    }

    override suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult {
        val normalizedRecipient = SmsRateLimiter.normalizeRecipient(recipient)
        if (normalizedRecipient.isEmpty()) {
            return SmsDispatchResult.Failed("invalid_recipient")
        }

        val cleanBody = sanitizeOutboundBody(body)
        if (cleanBody.isEmpty()) {
            return SmsDispatchResult.Failed("empty_sms_body")
        }

        return sendPreparedSingle(normalizedRecipient, cleanBody, preferredSubscriptionId)
    }

    private suspend fun sendPreparedSingle(
        normalizedRecipient: String,
        cleanBody: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult {
        // Check permission strictly BEFORE acquiring rate-limit tokens.
        if (!platformSmsSender.hasSendSmsPermission()) {
            return SmsDispatchResult.Failed("send_sms_permission_missing")
        }

        val candidateSubIds = resolveCandidateSubscriptions(preferredSubscriptionId)
        val parts = resolvePartsSafely(cleanBody, candidateSubIds.first())
            ?: return SmsDispatchResult.Failed("divide_message_failed")

        val reservation = rateLimiter.acquireReservationWithSpacing(
            recipient = normalizedRecipient,
            segments = parts.size,
            delayFn = delayFn,
        ) ?: return SmsDispatchResult.RateLimited

        return dispatchReservedPartsWithResilience(
            normalizedRecipient = normalizedRecipient,
            parts = parts,
            candidateSubIds = candidateSubIds,
            reservation = reservation,
            stageLabel = "single",
        ).first
    }

    private suspend fun resolveCandidateSubscriptions(explicitReplySubId: Int?): List<Int> {
        val preferredConfigSubId = if (isConcreteSubscriptionId(explicitReplySubId)) {
            null
        } else {
            try {
                preferredOutboundSubIdProvider()?.takeIf(::isConcreteSubscriptionId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_SMS_ENGINE, t)
                null
            }
        }
        val candidates = runCatching {
            platformSmsSender.resolveCandidateSubscriptionIds(
                explicitReplySubId = explicitReplySubId,
                preferredConfigSubId = preferredConfigSubId,
            )
        }.getOrElse { t ->
            onDiagnosticError(TAG_SMS_ENGINE, t)
            listOf(resolveSubscriptionId(explicitReplySubId ?: preferredConfigSubId))
        }
        return if (candidates.isEmpty()) {
            listOf(resolveSubscriptionId(explicitReplySubId ?: preferredConfigSubId))
        } else {
            candidates
        }
    }

    private suspend fun dispatchReservedPartsWithResilience(
        normalizedRecipient: String,
        parts: List<String>,
        candidateSubIds: List<Int>,
        reservation: SmsRateLimiter.Reservation,
        stageLabel: String,
    ): Pair<SmsDispatchResult, Int> {
        val primarySubId = candidateSubIds.first()
        val firstAttempt = try {
            invokeTransportAttempt(normalizedRecipient, parts, primarySubId)
        } catch (ce: CancellationException) {
            rateLimiter.refund(reservation)
            throw ce
        }
        when (firstAttempt) {
            is AttemptOutcome.Success -> return SmsDispatchResult.Sent to primarySubId
            is AttemptOutcome.PreIpcError -> {
                recordSmsError(stageLabel, primarySubId, firstAttempt.reason, firstAttempt.cause)
                val secondarySubId = if (firstAttempt.cause !is SecurityException) {
                    candidateSubIds.getOrNull(1)
                } else {
                    null
                }
                if (secondarySubId != null) {
                    val failoverAttempt = try {
                        invokeTransportAttempt(normalizedRecipient, parts, secondarySubId)
                    } catch (ce: CancellationException) {
                        rateLimiter.refund(reservation)
                        throw ce
                    }
                    return when (failoverAttempt) {
                        is AttemptOutcome.Success -> SmsDispatchResult.Sent to secondarySubId
                        is AttemptOutcome.PreIpcError -> {
                            rateLimiter.refund(reservation)
                            recordSmsError("${stageLabel}_failover", secondarySubId, failoverAttempt.reason, failoverAttempt.cause)
                            SmsDispatchResult.Failed(failoverAttempt.reason) to secondarySubId
                        }
                        is AttemptOutcome.CarrierError -> {
                            recordSmsError("${stageLabel}_failover", secondarySubId, failoverAttempt.reason, null)
                            SmsDispatchResult.Failed(failoverAttempt.reason) to secondarySubId
                        }
                    }
                }
                // Refund full quota on ANY pre-IPC error (including multipart — ISS-15).
                rateLimiter.refund(reservation)
                return SmsDispatchResult.Failed(firstAttempt.reason) to primarySubId
            }
            is AttemptOutcome.CarrierError -> {
                recordSmsError(stageLabel, primarySubId, firstAttempt.reason, null)
                if (!firstAttempt.retryable) {
                    return SmsDispatchResult.Failed(firstAttempt.reason) to primarySubId
                }
                // Dual-SIM automatic failover when a secondary active SIM exists (non-reply),
                // otherwise perform one bounded retry on the same SIM after retryDelayMs.
                val secondarySubId = candidateSubIds.getOrNull(1)
                val retrySubId = secondarySubId ?: primarySubId
                if (secondarySubId == null && retryDelayMs > 0L) {
                    sleepMs(retryDelayMs)
                }
                return when (val retryAttempt = invokeTransportAttempt(normalizedRecipient, parts, retrySubId)) {
                    is AttemptOutcome.Success -> SmsDispatchResult.Sent to retrySubId
                    is AttemptOutcome.PreIpcError -> {
                        recordSmsError("${stageLabel}_retry", retrySubId, retryAttempt.reason, retryAttempt.cause)
                        SmsDispatchResult.Failed(retryAttempt.reason) to retrySubId
                    }
                    is AttemptOutcome.CarrierError -> {
                        recordSmsError("${stageLabel}_retry", retrySubId, retryAttempt.reason, null)
                        SmsDispatchResult.Failed(retryAttempt.reason) to retrySubId
                    }
                }
            }
        }
    }

    private sealed interface AttemptOutcome {
        data object Success : AttemptOutcome
        data class PreIpcError(val reason: String, val cause: Throwable) : AttemptOutcome
        data class CarrierError(val reason: String, val retryable: Boolean) : AttemptOutcome
    }

    private suspend fun invokeTransportAttempt(
        normalizedRecipient: String,
        parts: List<String>,
        subscriptionId: Int,
    ): AttemptOutcome = try {
        when (val outcome = platformSmsSender.sendMessagePartsAwaitingStatus(
            recipient = normalizedRecipient,
            parts = parts,
            subscriptionId = subscriptionId,
            timeoutMs = sentIntentTimeoutMs,
        )) {
            SmsTransportOutcome.DeliveredToCarrier -> AttemptOutcome.Success
            is SmsTransportOutcome.TransientFailure ->
                AttemptOutcome.CarrierError("${outcome.reason}(${outcome.errorCode})", retryable = true)
            is SmsTransportOutcome.PermanentFailure ->
                AttemptOutcome.CarrierError("${outcome.reason}(${outcome.errorCode})", retryable = false)
            SmsTransportOutcome.Timeout ->
                AttemptOutcome.CarrierError("sent_intent_timeout", retryable = true)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (se: SecurityException) {
        AttemptOutcome.PreIpcError(se.message ?: "send_sms_security_exception", se)
    } catch (iae: IllegalArgumentException) {
        AttemptOutcome.PreIpcError(iae.message ?: "send_sms_illegal_argument", iae)
    } catch (ise: IllegalStateException) {
        AttemptOutcome.PreIpcError(ise.message ?: "send_sms_illegal_state", ise)
    } catch (re: RuntimeException) {
        AttemptOutcome.PreIpcError(re.message ?: "send_sms_runtime_error", re)
    }

    private fun recordSmsError(stage: String, subId: Int, reason: String, cause: Throwable?) {
        val message = "sms_${stage}_failed:sub=$subId:$reason"
        val throwable = if (cause != null) {
            IllegalStateException(message, cause)
        } else {
            IllegalStateException(message)
        }
        onDiagnosticError(TAG_SMS_ENGINE, throwable)
    }

    private suspend fun sleepMs(ms: Long) {
        if (ms <= 0L) return
        if (delayFn != null) delayFn(ms) else delay(ms)
    }

    private fun resolvePartsSafely(body: String, subscriptionId: Int): List<String>? {
        val divided = runCatching {
            platformSmsSender.divideMessageParts(body, subscriptionId)
        }.getOrNull()
        if (!divided.isNullOrEmpty()) return divided

        // Fail closed if divideMessage failed on a body that might exceed a single segment.
        val isPureGsm = SmsMessageFormatter.isPureGsm7Basic(body)
        val safeSingleLimit = if (isPureGsm) SmsMessageFormatter.MAX_EN_ALERT_CHARS else SmsMessageFormatter.MAX_AR_ALERT_CHARS
        return if (body.length <= safeSingleLimit) listOf(body) else null
    }

    companion object {
        const val INVALID_SUBSCRIPTION_ID = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        const val DEFAULT_SUBSCRIPTION_ID = SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
        const val SENT_INTENT_TIMEOUT_MS = 12_000L
        const val RETRY_DELAY_MS = 2_000L
        const val REASON_CANCELLED_BEFORE_SECOND = "cancelled_before_second"
        const val TAG_SMS_ENGINE = "SMS_ENGINE"

        fun isConcreteSubscriptionId(subscriptionId: Int?): Boolean =
            subscriptionId != null && subscriptionId >= 0 && subscriptionId != DEFAULT_SUBSCRIPTION_ID

        fun resolveSubscriptionId(preferredSubscriptionId: Int?): Int =
            if (isConcreteSubscriptionId(preferredSubscriptionId)) {
                preferredSubscriptionId!!
            } else {
                INVALID_SUBSCRIPTION_ID
            }

        /**
         * Defense-in-depth sanitizer defeating obfuscated URLs (`ht\u200Dtp://...`, `https:||...`)
         * and rejecting invisible-only payloads regardless of caller.
         */
        fun sanitizeOutboundBody(raw: String): String {
            val cleaned = buildString(raw.length) {
                for (ch in raw) {
                    if (Character.getType(ch) == Character.FORMAT.toInt()) continue
                    if (ch == '\uFE0F' || ch == '\u200D') continue
                    if (ch.isISOControl() && ch != '\n' && ch != '\r' && ch != '\t') continue
                    append(ch)
                }
            }
            val stripped = SmsMessageFormatter.stripForbiddenUrls(cleaned).trim()
            return if (stripped.any { !it.isWhitespace() }) stripped else ""
        }
    }
}
