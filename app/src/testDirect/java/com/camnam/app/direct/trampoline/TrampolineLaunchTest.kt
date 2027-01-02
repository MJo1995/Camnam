package com.camnam.app.direct.trampoline

import com.camnam.app.coordinator.CameraLens
import com.camnam.app.gateway.TrampolineLaunchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrampolineLaunchTest {

    @Test
    fun tokenStoreIssuesOpaqueSingleUseTokensAndRejectsBlankReplayAndExpiredTokens() {
        var nowMs = 1_000L
        val store = TrampolineTokenStore(
            elapsedClockMs = { nowMs },
            tokenTtlMs = 5_000L,
        )

        val target = TrampolineTarget.StartRecording(
            sessionId = "s-1",
            lensFacing = CameraLens.BACK,
            audioEnabled = true,
            torchEnabled = false,
        )
        val first = store.issue(target)
        val second = store.issue(target)

        // 128-bit hex token (32 lowercase hex chars)
        assertEquals(32, first.token.length)
        assertTrue(first.token.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(first.token, second.token)
        assertEquals(2, store.activeCount())

        // Blank and forged tokens rejected
        assertNull(store.consume(null))
        assertNull(store.consume(""))
        assertNull(store.consume("   "))
        assertNull(store.consume("forged-token"))

        // Single-use consume succeeds once, replay rejected
        val consumed = store.consume(first.token)
        assertNotNull(consumed)
        assertEquals(target, consumed!!.target)
        assertNull(store.consume(first.token))

        // Expired token rejected and completed with FallbackNotificationPosted
        nowMs = 6_001L
        assertNull(store.consume(second.token))
        assertTrue(second.handoffDeferred.isCompleted)
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            second.handoffDeferred.getCompleted(),
        )
        assertEquals(0, store.activeCount())

        // cancelAndRemove cleans up unconsumed token and returns true; second call returns false
        val third = store.issue(target)
        assertTrue(store.cancelAndRemove(third.token))
        assertFalse(store.cancelAndRemove(third.token))
        assertEquals(0, store.activeCount())
        assertTrue(third.handoffDeferred.isCompleted)
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            third.handoffDeferred.getCompleted(),
        )
    }

    @Test
    fun tokenStoreEvictsOldestAtCapacityAndCompletesEvictedDeferredWithFallback() {
        var nowMs = 0L
        val store = TrampolineTokenStore(
            elapsedClockMs = { nowMs },
            tokenTtlMs = 5_000L,
        )
        val issued = (1..TrampolineTokenStore.MAX_PENDING_TOKENS).map { i ->
            nowMs += 1L
            store.issue(TrampolineTarget.GenericAction("act-$i"))
        }
        assertEquals(TrampolineTokenStore.MAX_PENDING_TOKENS, store.activeCount())

        val overflow = store.issue(TrampolineTarget.GenericAction("overflow"))
        assertEquals(TrampolineTokenStore.MAX_PENDING_TOKENS, store.activeCount())
        assertTrue(issued.first().handoffDeferred.isCompleted)
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            issued.first().handoffDeferred.getCompleted(),
        )
        assertNull(store.consume(issued.first().token))
        assertNotNull(store.consume(overflow.token))
    }

    @Test
    fun gatewayDegradesGracefullyWithoutOverlayPermissionOnSecurityExceptionAndOnTimeout() = runTest {
        val store = TrampolineTokenStore(elapsedClockMs = { 0L })
        val port = FakeTrampolinePlatformPort()
        val gateway = DirectTrampolineLaunchGateway(
            platformPort = port,
            tokenStore = store,
            handoffTimeoutMs = 50L,
        )

        // 1. Blank actionToken rejected immediately
        assertTrue(gateway.launchFromLockScreen("   ") is TrampolineLaunchResult.Failed)
        assertEquals(0, port.launchCalls)
        assertEquals(0, store.activeCount())

        // 2. Missing SYSTEM_ALERT_WINDOW degrades gracefully with zero launch & zero crash
        port.overlayGranted = false
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            gateway.launchRecordingFromLockScreen("s-1", CameraLens.BACK, true, false),
        )
        assertEquals(0, port.launchCalls)
        assertEquals(0, store.activeCount())

        // 3. SecurityException from startActivity falls back cleanly & removes token
        port.overlayGranted = true
        port.throwOnLaunch = SecurityException("BAL blocked")
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            gateway.launchRecordingFromLockScreen("s-2", CameraLens.FRONT, false, false),
        )
        assertEquals(1, port.launchCalls)
        assertEquals(0, store.activeCount())

        // 4. Unconsumed token timeout (<= 1_000ms) falls back cleanly & removes token
        port.throwOnLaunch = null
        port.onLaunch = { /* never consumed */ }
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            gateway.launchRecordingFromLockScreen("s-3", CameraLens.BACK, true, true),
        )
        assertEquals(0, store.activeCount())

        // 5. Consumed token whose confirmation times out returns AcceptedUnconfirmed (no double-start!)
        port.onLaunch = { token ->
            store.consume(token) // consumed, deferred intentionally incomplete
        }
        assertEquals(
            TrampolineLaunchResult.AcceptedUnconfirmed,
            gateway.launchRecordingFromLockScreen("s-4", CameraLens.BACK, true, true),
        )
        assertEquals(0, store.activeCount())

        // 6. Successful trampoline handoff returns Launched & leaves zero pending tokens
        port.onLaunch = { token ->
            val req = store.consume(token)
            req?.handoffDeferred?.complete(TrampolineLaunchResult.Launched)
        }
        assertEquals(
            TrampolineLaunchResult.Launched,
            gateway.launchRecordingFromLockScreen("s-5", CameraLens.BACK, true, true),
        )
        assertEquals(0, store.activeCount())
    }

    @Test
    fun api35DarkScreenLocationUsesTransientOverlayDoesNotDoubleStartOnAcceptedUnconfirmedAndCleansUp() = runTest {
        val store = TrampolineTokenStore(elapsedClockMs = { 0L })
        val port = FakeTrampolinePlatformPort(
            overlayGranted = true,
            requiresVisibleOverlay = true,
            interactive = false,
        )
        val gateway = DirectTrampolineLaunchGateway(
            platformPort = port,
            tokenStore = store,
            handoffTimeoutMs = 50L,
        )

        // Happy path: transient overlay starts location FGS without launching Activity
        port.overlayResult = TrampolineLaunchResult.Launched
        val ok = gateway.launchSosTrackingFromLockScreen(
            intervalMinutes = 5,
            endsAtEpochMs = 99_999L,
            sendImmediately = true,
        )
        assertEquals(TrampolineLaunchResult.Launched, ok)
        assertEquals(1, port.overlayAttachCount)
        assertEquals(1, port.overlayDetachCount)
        assertEquals(0, port.launchCalls)

        // AcceptedUnconfirmed from overlay MUST NOT fall through to launch Activity & double-start FGS
        port.overlayResult = TrampolineLaunchResult.AcceptedUnconfirmed
        val unconfirmed = gateway.launchSosTrackingFromLockScreen(
            intervalMinutes = 5,
            endsAtEpochMs = 99_999L,
            sendImmediately = true,
        )
        assertEquals(TrampolineLaunchResult.AcceptedUnconfirmed, unconfirmed)
        assertEquals(2, port.overlayAttachCount)
        assertEquals(2, port.overlayDetachCount)
        assertEquals(0, port.launchCalls)

        // Failure path: overlay throws, overlay is STILL detached in finally, falls back cleanly
        port.throwInOverlayBlock = IllegalStateException("FGS blocked")
        port.onLaunch = { token ->
            val req = store.consume(token)
            req?.handoffDeferred?.complete(TrampolineLaunchResult.FallbackNotificationPosted)
        }
        val fallback = gateway.launchAntiTheftTrackingFromLockScreen(
            senderNumber = "+201000000000",
            subscriptionId = 1,
            intervalMinutes = 5,
            endsAtEpochMs = 99_999L,
        )
        assertEquals(TrampolineLaunchResult.FallbackNotificationPosted, fallback)
        assertEquals(3, port.overlayAttachCount)
        assertEquals(3, port.overlayDetachCount)
        assertEquals(1, port.launchCalls)
        assertEquals(0, store.activeCount())
    }

    @Test
    fun locationTargetsAlwaysAttemptSilentOverlayFirstOnInteractiveScreenAndApi29To34() = runTest {
        val store = TrampolineTokenStore(elapsedClockMs = { 0L })
        val port = FakeTrampolinePlatformPort(
            overlayGranted = true,
            requiresVisibleOverlay = false, // API 29-34
            interactive = true, // Screen ON (e.g., 3-Tap SOS widget tap)
        )
        val gateway = DirectTrampolineLaunchGateway(
            platformPort = port,
            tokenStore = store,
            handoffTimeoutMs = 50L,
        )

        // StartSosTracking uses silent 1x1 overlay first with ZERO LockScreenTrampolineActivity launch.
        port.overlayResult = TrampolineLaunchResult.Launched
        assertEquals(
            TrampolineLaunchResult.Launched,
            gateway.launchSosTrackingFromLockScreen(
                intervalMinutes = 5,
                endsAtEpochMs = 99_999L,
                sendImmediately = true,
            ),
        )
        assertEquals(1, port.overlayAttachCount)
        assertEquals(1, port.overlayDetachCount)
        assertEquals(0, port.launchCalls)

        // StartAntiTheftTracking also uses silent 1x1 overlay first without flashing Activity.
        assertEquals(
            TrampolineLaunchResult.Launched,
            gateway.launchAntiTheftTrackingFromLockScreen(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                intervalMinutes = 5,
                endsAtEpochMs = 99_999L,
                sendImmediately = true,
            ),
        )
        assertEquals(2, port.overlayAttachCount)
        assertEquals(2, port.overlayDetachCount)
        assertEquals(0, port.launchCalls)

        // StartRecording still uses LockScreenTrampolineActivity directly (camera/mic requires Activity).
        port.onLaunch = { token ->
            store.consume(token)?.handoffDeferred?.complete(TrampolineLaunchResult.Launched)
        }
        assertEquals(
            TrampolineLaunchResult.Launched,
            gateway.launchRecordingFromLockScreen("s-rec", CameraLens.BACK, true, false),
        )
        assertEquals(2, port.overlayAttachCount)
        assertEquals(1, port.launchCalls)
    }

    @Test(expected = CancellationException::class)
    fun cancellationExceptionPropagatesFromTrampolineGateway() = runTest {
        val store = TrampolineTokenStore(elapsedClockMs = { 0L })
        val port = FakeTrampolinePlatformPort(overlayGranted = true).apply {
            throwOnLaunch = CancellationException("cancelled")
        }
        val gateway = DirectTrampolineLaunchGateway(port, store, handoffTimeoutMs = 50L)
        gateway.launchRecordingFromLockScreen("s-cancel", CameraLens.BACK, true, false)
    }

    private class FakeTrampolinePlatformPort(
        var overlayGranted: Boolean = true,
        var requiresVisibleOverlay: Boolean = false,
        var interactive: Boolean = true,
    ) : TrampolinePlatformPort {
        var launchCalls = 0
        var overlayAttachCount = 0
        var overlayDetachCount = 0
        var overlayResult: TrampolineLaunchResult = TrampolineLaunchResult.FallbackNotificationPosted
        var throwOnLaunch: Throwable? = null
        var throwInOverlayBlock: Throwable? = null
        var onLaunch: ((String) -> Unit)? = null

        override fun canDrawOverlays(): Boolean = overlayGranted
        override fun requiresVisibleOverlayForBgFgs(): Boolean = requiresVisibleOverlay
        override fun isDeviceInteractive(): Boolean = interactive

        override fun launchTrampolineActivity(requestToken: String): Boolean {
            launchCalls++
            throwOnLaunch?.let { throw it }
            onLaunch?.invoke(requestToken)
            return true
        }

        override suspend fun withTransientOverlay(
            block: suspend () -> TrampolineLaunchResult,
        ): TrampolineLaunchResult {
            overlayAttachCount++
            return try {
                block()
            } finally {
                overlayDetachCount++
            }
        }

        override suspend fun startLocationFgsWithConfirmation(
            target: TrampolineTarget,
        ): TrampolineLaunchResult {
            throwInOverlayBlock?.let { throw it }
            return overlayResult
        }
    }
}
