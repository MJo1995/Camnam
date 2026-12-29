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
    fun sendAlertPairEnforces1500msSpacingAndFull3Contact6SegmentBurstCap() = runTest {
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

        // 3 contacts x 2 segments = 6 sent, all strictly routed to SIM 7.
        assertEquals(6, fake.sent.size)
        assertTrue(fake.sent.all { it.subscriptionId == 7 })
        assertEquals(listOf(1_500L, 1_500L, 1_500L), recordedDelays)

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
    ) : PlatformSmsSender {
        val sent = mutableListOf<SentRecord>()

        override fun hasSendSmsPermission(): Boolean = permissionGranted

        override fun divideMessageParts(body: String, subscriptionId: Int): List<String>? =
            if (dividePartsOverride != null) dividePartsOverride.invoke(body, subscriptionId) else listOf(body)

        override fun sendMessageParts(recipient: String, parts: List<String>, subscriptionId: Int) {
            throwOnSend?.let { throw it }
            sent += SentRecord(recipient, parts.joinToString(""), subscriptionId)
        }
    }
}
