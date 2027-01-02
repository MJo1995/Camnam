package com.camnam.app.direct.sms

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsRateLimiterTest {

    @Test
    fun allowsFullThreeContactTwoSmsBurstThenBlocksSeventhUntilWindowExpires() = runTest {
        val nowMs = AtomicLong(10_000L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get)
        val contacts = listOf("+201001111111", "+201002222222", "+201003333333")

        // SMS #1 to all 3 contacts passes immediately.
        for (c in contacts) {
            assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire(c))
        }
        assertEquals(3, limiter.usedSegmentsInCurrentWindow())

        // Immediate SMS #2 to same contact requires exact 3_500ms spacing.
        assertEquals(RateLimitDecision.WaitRequired(3_500L), limiter.tryAcquire(contacts[0]))

        // Advance 3_500ms -> SMS #2 to all 3 contacts passes (total 6/6 in window).
        nowMs.addAndGet(3_500L)
        for (c in contacts) {
            assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire(c))
        }
        assertEquals(6, limiter.usedSegmentsInCurrentWindow())

        // 7th SMS (even to a new contact) is strictly blocked by the 6/60s rolling cap.
        val blocked = limiter.tryAcquire("+201004444444")
        assertTrue("Expected RateLimited, got $blocked", blocked is RateLimitDecision.RateLimited)
        assertEquals(56_500L, (blocked as RateLimitDecision.RateLimited).retryAfterMs)

        // Advance to just before first 3 expire (total 59_999ms since t=10_000).
        nowMs.set(69_999L)
        assertTrue(limiter.tryAcquire("+201004444444") is RateLimitDecision.RateLimited)

        // At 60_000ms after first 3 sends, 3 slots reopen cleanly.
        nowMs.set(70_000L)
        assertEquals(3, limiter.usedSegmentsInCurrentWindow())
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201004444444"))
    }

    @Test
    fun normalizesRecipientFormattingVariantsIntoSameSpacingBucket() {
        val nowMs = AtomicLong(1_000L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+20 100-123-4567"))
        val wait = limiter.tryAcquire("+20(100)123.4567")
        assertEquals(RateLimitDecision.WaitRequired(3_500L), wait)
    }

    @Test
    fun multiSegmentCheckIsAtomicAndDoesNotExceedWindowCapacity() {
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000001", segments = 5))
        // Requesting 2 segments when only 1 remains must be rejected cleanly without partial booking.
        assertTrue(limiter.tryAcquire("+201000000002", segments = 2) is RateLimitDecision.RateLimited)
        assertEquals(5, limiter.usedSegmentsInCurrentWindow())
        // 1 segment still fits.
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000002", segments = 1))
        assertEquals(6, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun rejectsZeroNegativeOrOversizedSegmentCounts() {
        val limiter = SmsRateLimiter(clockElapsedMs = { 0L })
        assertTrue(limiter.tryAcquire("+201000000001", segments = 0) is RateLimitDecision.RateLimited)
        assertTrue(limiter.tryAcquire("+201000000001", segments = -2) is RateLimitDecision.RateLimited)
        assertTrue(limiter.tryAcquire("+201000000001", segments = 7) is RateLimitDecision.RateLimited)
        assertTrue(limiter.tryAcquire("   ", segments = 1) is RateLimitDecision.RateLimited)
    }

    @Test
    fun acquireWithSpacingWaitsOnVirtualClockAndExitsCleanlyOnFrozenClock() = runTest {
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get)

        assertTrue(limiter.acquireWithSpacing("+201000000001", delayFn = { nowMs.addAndGet(it) }))
        assertTrue(limiter.acquireWithSpacing("+201000000001", delayFn = { nowMs.addAndGet(it) }))
        assertEquals(3_500L, nowMs.get())

        // Frozen clock cannot advance spacing -> must return false after bounded retries instead of looping forever.
        var delays = 0
        val frozenResult = limiter.acquireWithSpacing("+201000000001", delayFn = { delays++ })
        assertFalse(frozenResult)
        assertEquals(SmsRateLimiter.MAX_SPACING_RETRIES, delays)
    }

    @Test
    fun concurrentBurstFrom20ThreadsNeverExceedsSixSegments() {
        val limiter = SmsRateLimiter(clockElapsedMs = { 100_000L })
        val threadCount = 20
        val pool = Executors.newFixedThreadPool(threadCount)
        val ready = CountDownLatch(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val allowedCount = AtomicInteger(0)

        try {
            for (i in 0 until threadCount) {
                pool.submit {
                    ready.countDown()
                    start.await()
                    if (limiter.tryAcquire("+2010000000$i") == RateLimitDecision.Allowed) {
                        allowedCount.incrementAndGet()
                    }
                    done.countDown()
                }
            }
            ready.await()
            start.countDown()
            done.await()

            assertEquals(6, allowedCount.get())
            assertEquals(6, limiter.usedSegmentsInCurrentWindow())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun normalizesDoubleZeroPrefixAndBidiWrappedRecipientsAndRejectsNonDigitStrings() {
        val nowMs = AtomicLong(1_000L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201001234567"))
        assertEquals(RateLimitDecision.WaitRequired(3_500L), limiter.tryAcquire("00201001234567"))
        assertEquals(RateLimitDecision.WaitRequired(3_500L), limiter.tryAcquire("\u200E+20 100 123 4567\u200F"))
        assertTrue(limiter.tryAcquire("\u200E\u200F") is RateLimitDecision.RateLimited)
        assertTrue(limiter.tryAcquire("+---") is RateLimitDecision.RateLimited)
        assertEquals(1, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun multiSegmentRetryAfterMsMatchesExactTimestampUnlock() {
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000001", segments = 1))
        nowMs.set(10_000L)
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000002", segments = 5))
        nowMs.set(15_000L)

        // Need 2 slots free -> must wait until t=70_000 (55_000ms), NOT t=60_000 (45_000ms).
        val decision = limiter.tryAcquire("+201000000003", segments = 2)
        assertEquals(RateLimitDecision.RateLimited(55_000L), decision)
    }

    @Test
    fun acquirePairReservationIsAtomicAndSupportsSecondLegRefund() = runTest {
        val nowMs = AtomicLong(0L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)

        // Pre-book 5 segments -> atomic 2-segment pair must be rejected with zero orphan booking.
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000009", segments = 5))
        val rejected = limiter.acquirePairReservationWithSpacing(
            recipient = "+201000000001",
            firstSegments = 1,
            secondSegments = 1,
            delayFn = { nowMs.addAndGet(it) },
        )
        assertEquals(null, rejected)
        assertEquals(5, limiter.usedSegmentsInCurrentWindow())

        // Advance past window -> atomic pair reserves both slots and allows refunding only SMS #2.
        nowMs.set(70_000L)
        val pair = limiter.acquirePairReservationWithSpacing(
            recipient = "+201000000001",
            firstSegments = 1,
            secondSegments = 1,
            delayFn = { nowMs.addAndGet(it) },
        )
        assertTrue(pair != null)
        assertEquals(2, limiter.usedSegmentsInCurrentWindow())
        limiter.refund(pair!!.second!!)
        assertEquals(1, limiter.usedSegmentsInCurrentWindow())
    }

    @Test
    fun backwardClockJumpClearsStaleFutureWindowInsteadOfFreezingForever() {
        val nowMs = AtomicLong(100_000L)
        val limiter = SmsRateLimiter(clockElapsedMs = nowMs::get, maxSegmentsPerWindow = 6)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000001", segments = 6))
        assertTrue(limiter.tryAcquire("+201000000002") is RateLimitDecision.RateLimited)

        // Simulate backward clock discontinuity.
        nowMs.set(1_000L)
        assertEquals(0, limiter.usedSegmentsInCurrentWindow())
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("+201000000002"))
    }
}
