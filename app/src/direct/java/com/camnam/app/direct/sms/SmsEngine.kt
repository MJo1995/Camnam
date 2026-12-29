package com.camnam.app.direct.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.ArrayList
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Platform SMS transport port enabling deterministic JVM tests for multi-SIM routing,
 * single-pass message division, missing-permission handling, and quota rollback on failure.
 */
interface PlatformSmsSender {
    fun hasSendSmsPermission(): Boolean
    fun divideMessageParts(body: String, subscriptionId: Int): List<String>?
    fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int)
}

@Singleton
class AndroidPlatformSmsSender @Inject constructor(
    @ApplicationContext private val context: Context,
) : PlatformSmsSender {

    override fun hasSendSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    override fun divideMessageParts(body: String, subscriptionId: Int): List<String>? {
        val manager = CompatLayer.getSmsManager(context, subscriptionId)
        return runCatching { manager.divideMessage(body)?.toList() }.getOrNull()
    }

    override fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int) {
        val manager = CompatLayer.getSmsManager(context, subscriptionId)
        if (parts.size <= 1) {
            manager.sendTextMessage(recipient, null, parts.first(), null, null)
        } else {
            // Defensive safety net only; SmsMessageFormatter enforces single-segment limits.
            manager.sendMultipartTextMessage(recipient, null, ArrayList(parts), null, null)
        }
    }
}

/**
 * Multi-SIM outbound SMS engine (`src/direct` only) enforcing:
 * - Multi-SIM reply affinity via [CompatLayer.getSmsManager] (fallback to default when
 *   `INVALID_SUBSCRIPTION_ID` or `DEFAULT_SUBSCRIPTION_ID`).
 * - Global rolling `6` segments / `60_000ms` window and `1_500ms` per-recipient spacing via
 *   [SmsRateLimiter], with pre-check capacity for 2-SMS pairs and token refund on pre-IPC failures.
 * - Single-pass `divideMessageParts` so multipart counts always match quota reservation.
 * - Defense-in-depth sanitization stripping BiDi/format chars, obfuscated URLs, and empty bodies.
 * - Permission checks strictly BEFORE consuming rate-limit tokens.
 *
 * Intentionally constructed inside `DirectSmsModule` with no public `@Inject` constructor so
 * callers cannot bypass [SimulationSmsDecorator].
 */
class SmsEngine internal constructor(
    private val platformSmsSender: PlatformSmsSender,
    private val rateLimiter: SmsRateLimiter,
    private val delayFn: (suspend (Long) -> Unit)? = null,
) : SmsDispatchGateway {

    override suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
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

        val resolvedSubId = resolveSubscriptionId(preferredSubscriptionId)
        val alertParts = resolvePartsSafely(cleanAlert, resolvedSubId)
            ?: return SmsDispatchResult.Failed("divide_message_failed")
        val coordParts = if (cleanCoords.isNotEmpty()) {
            resolvePartsSafely(cleanCoords, resolvedSubId)
                ?: return SmsDispatchResult.Failed("divide_message_failed")
        } else {
            emptyList()
        }

        // Pre-check combined pair capacity so SMS #1 never orphans promising a blocked SMS #2.
        val totalSegments = alertParts.size + coordParts.size
        if (!rateLimiter.hasWindowCapacity(totalSegments)) {
            return SmsDispatchResult.RateLimited
        }

        val firstResult = dispatchParts(
            normalizedRecipient = normalizedRecipient,
            parts = alertParts,
            resolvedSubId = resolvedSubId,
        )
        if (firstResult !is SmsDispatchResult.Sent || coordParts.isEmpty()) {
            return firstResult
        }

        return dispatchParts(
            normalizedRecipient = normalizedRecipient,
            parts = coordParts,
            resolvedSubId = resolvedSubId,
        )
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

        val resolvedSubId = resolveSubscriptionId(preferredSubscriptionId)
        val parts = resolvePartsSafely(cleanBody, resolvedSubId)
            ?: return SmsDispatchResult.Failed("divide_message_failed")

        return dispatchParts(
            normalizedRecipient = normalizedRecipient,
            parts = parts,
            resolvedSubId = resolvedSubId,
        )
    }

    private suspend fun dispatchParts(
        normalizedRecipient: String,
        parts: List<String>,
        resolvedSubId: Int,
    ): SmsDispatchResult {
        val reservation = rateLimiter.acquireReservationWithSpacing(
            recipient = normalizedRecipient,
            segments = parts.size,
            delayFn = delayFn,
        ) ?: return SmsDispatchResult.RateLimited

        return try {
            platformSmsSender.sendMessageParts(
                recipient = normalizedRecipient,
                parts = parts,
                subscriptionId = resolvedSubId,
            )
            SmsDispatchResult.Sent
        } catch (ce: CancellationException) {
            rateLimiter.refund(reservation)
            throw ce
        } catch (se: SecurityException) {
            rateLimiter.refund(reservation)
            SmsDispatchResult.Failed(se.message ?: "send_sms_security_exception")
        } catch (iae: IllegalArgumentException) {
            rateLimiter.refund(reservation)
            SmsDispatchResult.Failed(iae.message ?: "send_sms_illegal_argument")
        } catch (ise: IllegalStateException) {
            rateLimiter.refund(reservation)
            SmsDispatchResult.Failed(ise.message ?: "send_sms_illegal_state")
        } catch (re: RuntimeException) {
            // Refund only if single-part call failed cleanly before IPC dispatch could partially send.
            if (parts.size <= 1) {
                rateLimiter.refund(reservation)
            }
            SmsDispatchResult.Failed(re.message ?: "send_sms_runtime_error")
        }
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
