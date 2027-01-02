package com.camnam.app.direct.sms

import com.camnam.app.gateway.SmsDispatchResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsEngineTest {

    @Test
    fun routesRepliesToIncomingSubscriptionIdAndFallsBackOnInvalidOrDefault() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(1_000L)
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = SmsRateLimiter(clockElapsedMs = nowMs::get),
            delayFn = { nowMs.addAndGet(it) },
        )

        assertEquals(SmsDispatchResult.Sent, engine.sendSingle("+201001111111", "Reply SIM 1", preferredSubscriptionId = 1))
        assertEquals(SmsDispatchResult.Sent, engine.sendSingle("+201002222222", "Reply SIM 2", preferredSubscriptionId = 2))
        assertEquals(SmsDispatchResult.Sent, engine.sendSingle("+201003333333", "Reply null", preferredSubscriptionId = null))
        assertEquals(SmsDispatchResult.Sent, engine.sendSingle("+201004444444", "Reply neg", preferredSubscriptionId = -1))
        assertEquals(
            SmsDispatchResult.Sent,
            engine.sendSingle("+201005555555", "Reply max", preferredSubscriptionId = SmsEngine.DEFAULT_SUBSCRIPTION_ID),
        )

        assertEquals(
            listOf(
                1,
                2,
                SmsEngine.INVALID_SUBSCRIPTION_ID,
                SmsEngine.INVALID_SUBSCRIPTION_ID,
                SmsEngine.INVALID_SUBSCRIPTION_ID,
            ),
            fake.sent.map { it.subscriptionId },
        )
    }

    @Test
    fun sendAlertPairEnforces3500msSpacingAndFull6SegmentBurstCap() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(10_000L)
        val recordedDelays = mutableListOf<Long>()
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = SmsRateLimiter(clockElapsedMs = nowMs::get),
            delayFn = { waitMs ->
                recordedDelays += waitMs
                nowMs.addAndGet(waitMs)
            },
        )
        val contacts = listOf("+201001111111", "+201002222222", "+201003333333")

        for (contact in contacts) {
            val res = engine.sendAlertPair(
                recipient = contact,
                alertBody = "SOS ALERT: Emergency triggered.",
                coordinateBody = "30.044420, 31.235712 (Acc 12m)",
                preferredSubscriptionId = 7,
            )
            assertEquals(SmsDispatchResult.Sent, res)
        }

        // 3 pairs x 2 segments = 6 sent, all strictly routed to SIM 7 with 3_500ms pair spacing.
        assertEquals(6, fake.sent.size)
        assertTrue(fake.sent.all { it.subscriptionId == 7 })
        assertEquals(listOf(3_500L, 3_500L, 3_500L), recordedDelays)

        // 7th send inside the 60s rolling window must be RateLimited.
        val blocked = engine.sendSingle("+201004444444", "Seventh SMS", preferredSubscriptionId = 7)
        assertEquals(SmsDispatchResult.RateLimited, blocked)
        assertEquals(6, fake.sent.size)
    }

    @Test
    fun sendAlertPairPreChecksCombinedCapacityToAvoidOrphanAlertSms() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)
        assertTrue(limiter.tryAcquire("+201009999999", segments = 5) is RateLimitDecision.Allowed)

        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = limiter,
            delayFn = { nowMs.addAndGet(it) },
        )

        // Only 1 segment left: 2-SMS pair MUST be rejected upfront without sending orphan SMS #1.
        val res = engine.sendAlertPair(
            recipient = "+201001111111",
            alertBody = "SOS ALERT: Loc in next SMS.",
            coordinateBody = "30.044420, 31.235712 (Acc 12m)",
            preferredSubscriptionId = 1,
        )
        assertEquals(SmsDispatchResult.RateLimited, res)
        assertEquals(0, fake.sent.size)
        assertEquals(5, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun missingPermissionReturnsFailedWithoutConsumingRateLimitTokens() = runTest {
        val fake = FakePlatformSmsSender(permissionGranted = false)
        val limiter = SmsRateLimiter(clockElapsedMs = { 5_000L })
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = limiter,
            delayFn = {},
        )

        val res = engine.sendSingle("+201001111111", "Hello", preferredSubscriptionId = 1)
        assertTrue(res is SmsDispatchResult.Failed)
        assertEquals(0, fake.sent.size)
        assertEquals(0, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun securityExceptionAndIllegalStateRefundRateLimitTokensWhileCancellationPropagates() = runTest {
        val limiter = SmsRateLimiter(clockElapsedMs = { 5_000L })
        val secEngine = SmsEngine(
            platformSmsSender = FakePlatformSmsSender(throwOnSend = SecurityException("denied")),
            rateLimiter = limiter,
            delayFn = {},
        )
        assertTrue(secEngine.sendSingle("+201001111111", "Hello") is SmsDispatchResult.Failed)
        assertEquals("SecurityException must refund token", 0, limiter.usedSegmentsInCurrentWindow())

        val stateEngine = SmsEngine(
            platformSmsSender = FakePlatformSmsSender(throwOnSend = IllegalStateException("no telecom")),
            rateLimiter = limiter,
            delayFn = {},
        )
        assertTrue(stateEngine.sendSingle("+201001111111", "Hello") is SmsDispatchResult.Failed)
        assertEquals("IllegalStateException must refund token", 0, limiter.usedSegmentsInCurrentWindow())

        // Multipart pre-IPC failure MUST refund all reserved segments (ISS-15).
        val multipartStateEngine = SmsEngine(
            platformSmsSender = FakePlatformSmsSender(
                throwOnSend = IllegalStateException("multipart_ipc_fault"),
                dividePartsOverride = { _, _ -> listOf("part1", "part2") },
            ),
            rateLimiter = limiter,
            delayFn = {},
        )
        assertTrue(multipartStateEngine.sendSingle("+201001111111", "Multipart") is SmsDispatchResult.Failed)
        assertEquals("Multipart Pre-IPC error must refund all tokens", 0, limiter.usedSegmentsInCurrentWindow())

        val cancelEngine = SmsEngine(
            platformSmsSender = FakePlatformSmsSender(throwOnSend = CancellationException("cancelled")),
            rateLimiter = limiter,
            delayFn = {},
        )
        var propagated = false
        try {
            cancelEngine.sendSingle("+201001111111", "Hello")
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue("CancellationException must propagate", propagated)
        assertEquals(0, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun sentIntentTransientFailureRetriesAndDualSimFailsOverToSecondarySim() = runTest {
        val nowMs = AtomicLong(1_000L)
        val recordedDelays = mutableListOf<Long>()
        val diagnostics = mutableListOf<String>()

        // 1. Single SIM transient sentIntent error -> retries once after retryDelayMs and succeeds.
        val outcomesSingle = ArrayDeque<SmsTransportOutcome>(
            listOf(
                SmsTransportOutcome.TransientFailure(errorCode = 1, reason = "carrier_generic_failure"),
                SmsTransportOutcome.DeliveredToCarrier,
            ),
        )
        val singleFake = FakePlatformSmsSender(
            candidateSubIdsOverride = { _, _ -> listOf(10) },
            transportOutcomeProvider = { _, _ -> outcomesSingle.removeFirst() },
        )
        val singleEngine = SmsEngine(
            platformSmsSender = singleFake,
            rateLimiter = SmsRateLimiter(clockElapsedMs = nowMs::get),
            delayFn = {
                recordedDelays += it
                nowMs.addAndGet(it)
            },
            onDiagnosticError = { tag, err -> diagnostics += "$tag:${err.message}" },
        )
        assertEquals(SmsDispatchResult.Sent, singleEngine.sendSingle("+201001111111", "Retry test"))
        assertEquals(listOf(10, 10), singleFake.sent.map { it.subscriptionId })
        assertEquals(listOf(SmsEngine.RETRY_DELAY_MS), recordedDelays)
        assertEquals(1, diagnostics.size)

        // 2. Dual-SIM ("Ask every time" resolved to [10, 20]): SIM 10 fails -> immediate failover to SIM 20;
        //    SMS #2 sticks to winning SIM 20!
        val dualFake = FakePlatformSmsSender(
            candidateSubIdsOverride = { explicit, _ ->
                if (explicit != null) listOf(explicit) else listOf(10, 20)
            },
            transportOutcomeProvider = { _, subId ->
                if (subId == 10) {
                    SmsTransportOutcome.TransientFailure(errorCode = 4, reason = "carrier_no_service")
                } else {
                    SmsTransportOutcome.DeliveredToCarrier
                }
            },
        )
        val dualEngine = SmsEngine(
            platformSmsSender = dualFake,
            rateLimiter = SmsRateLimiter(clockElapsedMs = nowMs::get),
            delayFn = { nowMs.addAndGet(it) },
        )
        val pairResult = dualEngine.sendAlertPair(
            recipient = "+201002222222",
            alertBody = "SOS ALERT: Test",
            coordinateBody = "30.044420, 31.235712 (Acc 10m)",
            preferredSubscriptionId = null,
        )
        assertEquals(SmsDispatchResult.Sent, pairResult)
        assertEquals(listOf(10, 20, 20), dualFake.sent.map { it.subscriptionId })
    }

    @Test
    fun midGapSafeStopAbortsSecondSmsAndRefundsSecondSegmentQuota() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)
        var continueSecond = true
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = limiter,
            delayFn = { waitMs ->
                nowMs.addAndGet(waitMs)
                // Simulate user tapping "I'm Safe" during the 3.5s gap between SMS #1 and SMS #2.
                continueSecond = false
            },
        )

        val result = engine.sendAlertPair(
            recipient = "+201001111111",
            alertBody = "SOS ALERT: Test",
            coordinateBody = "30.044420, 31.235712 (Acc 10m)",
            preferredSubscriptionId = 1,
            shouldContinueBeforeSecond = { continueSecond },
        )
        assertEquals(SmsDispatchResult.Failed(SmsEngine.REASON_CANCELLED_BEFORE_SECOND), result)
        assertEquals("Only SMS #1 should have been transmitted", 1, fake.sent.size)
        assertEquals("SMS #2 quota must be refunded on mid-gap cancel", 1, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun deferredLocationBatchSendsImmediateSms1ToBothContactsBeforeGnssResolvesAndAppliesRemainingSpacing() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(10_000L)
        val recordedDelays = mutableListOf<Long>()
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = limiter,
            delayFn = { waitMs ->
                recordedDelays += waitMs
                nowMs.addAndGet(waitMs)
            },
        )
        var smsCountWhenGnssStarted = -1
        val outcomes = engine.sendImmediateAlertBatchWithDeferredLocation(
            recipients = listOf("+201001111111", "+201002222222"),
            alertBody = "SOS ALERT: Emergency triggered. Battery 70%. Loc in next SMS.",
            resolveLocationBody = {
                smsCountWhenGnssStarted = fake.sent.size
                // Simulate GNSS taking 1_000ms (less than 3_500ms spacing -> must wait remaining 2_500ms).
                nowMs.addAndGet(1_000L)
                "30.044420, 31.235712 (Acc 14m)"
            },
            preferredSubscriptionId = 3,
        )

        assertEquals("Both contacts must receive SMS #1 BEFORE GNSS completes", 2, smsCountWhenGnssStarted)
        assertEquals(SmsDispatchResult.Sent, outcomes["+201001111111"])
        assertEquals(SmsDispatchResult.Sent, outcomes["+201002222222"])
        assertEquals(4, fake.sent.size)
        assertEquals(listOf(2_500L), recordedDelays)
        assertEquals(4, limiter.usedSegmentsInCurrentWindow())

        // Mid-gap Safe Stop during deferred GNSS aborts SMS #2 for all pending recipients and refunds SMS #2 quota.
        nowMs.set(100_000L)
        val fake2 = FakePlatformSmsSender()
        val limiter2 = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)
        val engine2 = SmsEngine(
            platformSmsSender = fake2,
            rateLimiter = limiter2,
            delayFn = { nowMs.addAndGet(it) },
        )
        var continueFlag = true
        val cancelledOutcomes = engine2.sendImmediateAlertBatchWithDeferredLocation(
            recipients = listOf("+201001111111", "+201002222222"),
            alertBody = "SOS ALERT: Emergency triggered.",
            resolveLocationBody = {
                nowMs.addAndGet(5_000L)
                continueFlag = false // Safe Stop tapped while GNSS ran
                "30.044420, 31.235712 (Acc 14m)"
            },
            preferredSubscriptionId = 3,
            shouldContinueBeforeSecond = { continueFlag },
        )
        assertEquals(2, fake2.sent.size)
        assertEquals(SmsDispatchResult.Failed(SmsEngine.REASON_CANCELLED_BEFORE_SECOND), cancelledOutcomes["+201001111111"])
        assertEquals(SmsDispatchResult.Failed(SmsEngine.REASON_CANCELLED_BEFORE_SECOND), cancelledOutcomes["+201002222222"])
        assertEquals("SMS #2 segments for both contacts must be refunded", 2, limiter2.usedSegmentsInCurrentWindow())
    }

    @Test
    fun stripsObfuscatedUrlsNormalizesRecipientAndHandlesMultipartDivisionFailure() = runTest {
        val fake = FakePlatformSmsSender()
        val nowMs = AtomicLong(0L)
        val engine = SmsEngine(
            platformSmsSender = fake,
            rateLimiter = SmsRateLimiter(clockElapsedMs = nowMs::get),
            delayFn = { nowMs.addAndGet(it) },
        )

        val res = engine.sendAlertPair(
            recipient = "\u200E+20 100-111-1111\u200F",
            alertBody = "SOS ht\u200Dtp://phish.example/1 check",
            coordinateBody = "30.044420, 31.235712 a_www.evil.com",
            preferredSubscriptionId = 1,
        )
        assertEquals(SmsDispatchResult.Sent, res)
        assertEquals(2, fake.sent.size)
        assertEquals("+201001111111", fake.sent[0].recipient)
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(fake.sent[0].body))
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(fake.sent[1].body))

        // Invalid recipient / URL-only / invisible-only bodies fail without sending.
        assertTrue(engine.sendSingle("   ", "test") is SmsDispatchResult.Failed)
        assertTrue(engine.sendSingle("+201001111111", "https://only-url.test") is SmsDispatchResult.Failed)
        assertTrue(engine.sendSingle("+201001111111", "\u200E\u200F") is SmsDispatchResult.Failed)

        // Single-pass divideMessageParts failure on oversized body fails closed.
        val failDivide = FakePlatformSmsSender(dividePartsOverride = { _, _ -> null })
        val divideEngine = SmsEngine(
            platformSmsSender = failDivide,
            rateLimiter = SmsRateLimiter(clockElapsedMs = { 0L }),
            delayFn = {},
        )
        assertEquals(
            SmsDispatchResult.Failed("divide_message_failed"),
            divideEngine.sendSingle("+201001111111", "A".repeat(200)),
        )
    }

    private data class SentRecord(
        val recipient: String,
        val body: String,
        val subscriptionId: Int,
    )

    private class FakePlatformSmsSender(
        private val permissionGranted: Boolean = true,
        private val throwOnSend: RuntimeException? = null,
        private val dividePartsOverride: ((String, Int) -> List<String>?)? = null,
        private val candidateSubIdsOverride: ((Int?, Int?) -> List<Int>)? = null,
        private val transportOutcomeProvider: ((List<String>, Int) -> SmsTransportOutcome)? = null,
    ) : PlatformSmsSender {
        val sent = mutableListOf<SentRecord>()

        override fun hasSendSmsPermission(): Boolean = permissionGranted

        override fun divideMessageParts(body: String, subscriptionId: Int): List<String>? =
            if (dividePartsOverride != null) dividePartsOverride.invoke(body, subscriptionId) else listOf(body)

        override fun resolveCandidateSubscriptionIds(
            explicitReplySubId: Int?,
            preferredConfigSubId: Int?,
        ): List<Int> = candidateSubIdsOverride?.invoke(explicitReplySubId, preferredConfigSubId)
            ?: super.resolveCandidateSubscriptionIds(explicitReplySubId, preferredConfigSubId)

        override fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int) {
            throwOnSend?.let { throw it }
            sent += SentRecord(recipient, parts.joinToString(""), subscriptionId)
        }

        override suspend fun sendMessagePartsAwaitingStatus(
            recipient: String,
            parts: List<String>,
            subscriptionId: Int,
            timeoutMs: Long,
        ): SmsTransportOutcome {
            throwOnSend?.let { throw it }
            sent += SentRecord(recipient, parts.joinToString(""), subscriptionId)
            return transportOutcomeProvider?.invoke(parts, subscriptionId)
                ?: SmsTransportOutcome.DeliveredToCarrier
        }
    }
}
