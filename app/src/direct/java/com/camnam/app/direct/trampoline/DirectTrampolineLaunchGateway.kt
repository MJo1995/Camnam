package com.camnam.app.direct.trampoline

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.camnam.app.compat.BalCompat
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CompatLayer
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.direct.sos.SosTrackingService
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Narrow platform port enabling pure-JVM testing of [DirectTrampolineLaunchGateway].
 */
interface TrampolinePlatformPort {
    fun canDrawOverlays(): Boolean
    fun requiresVisibleOverlayForBgFgs(): Boolean
    fun isDeviceInteractive(): Boolean
    fun launchTrampolineActivity(requestToken: String): Boolean
    suspend fun withTransientOverlay(block: suspend () -> TrampolineLaunchResult): TrampolineLaunchResult
    suspend fun startLocationFgsWithConfirmation(target: TrampolineTarget): TrampolineLaunchResult
}

@Singleton
class AndroidTrampolinePlatformPort @Inject constructor(
    @ApplicationContext private val appContext: Context,
) : TrampolinePlatformPort {

    override fun canDrawOverlays(): Boolean = CompatLayer.canDrawOverlays(appContext)

    override fun requiresVisibleOverlayForBgFgs(): Boolean =
        CompatLayer.requiresVisibleOverlayForBgFgs()

    override fun isDeviceInteractive(): Boolean =
        !CompatLayer.isDeviceLockedOrScreenOff(appContext)

    override fun launchTrampolineActivity(requestToken: String): Boolean {
        return try {
            val intent = LockScreenTrampolineActivity.createIntent(appContext, requestToken)
            BalCompat.assertNoNestedIntentExtras(intent)
            val options = BalCompat.createActivityLaunchOptionsBundle(BalStartMode.ALLOWED)
            appContext.startActivity(intent, options)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun withTransientOverlay(
        block: suspend () -> TrampolineLaunchResult,
    ): TrampolineLaunchResult {
        val windowManager = appContext.getSystemService(WindowManager::class.java)
            ?: return TrampolineLaunchResult.FallbackNotificationPosted
        var overlayView: View? = null
        val attached = withContext(Dispatchers.Main.immediate) {
            try {
                val view = View(appContext).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                }
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                windowManager.addView(view, params)
                overlayView = view
                true
            } catch (_: Throwable) {
                false
            }
        }
        if (!attached) return TrampolineLaunchResult.FallbackNotificationPosted

        return try {
            block()
        } finally {
            val viewToRemove = overlayView
            if (viewToRemove != null) {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    runCatching { windowManager.removeViewImmediate(viewToRemove) }
                }
            }
        }
    }

    override suspend fun startLocationFgsWithConfirmation(
        target: TrampolineTarget,
    ): TrampolineLaunchResult {
        val confirmId = TrampolineTokenStore.generateOpaqueToken()
        val confirmation = SosTrackingService.prepareStartConfirmation(confirmId)
        val accepted = when (target) {
            is TrampolineTarget.StartSosTracking -> SosTrackingService.startSosTracking(
                context = appContext,
                intervalMinutes = target.intervalMinutes,
                endsAtEpochMs = target.endsAtEpochMs,
                sendImmediately = target.sendImmediately,
                confirmId = confirmId,
            )

            is TrampolineTarget.StartAntiTheftTracking -> SosTrackingService.startAntiTheftTracking(
                context = appContext,
                senderNumber = target.senderNumber,
                subscriptionId = target.subscriptionId,
                intervalMinutes = target.intervalMinutes,
                endsAtEpochMs = target.endsAtEpochMs,
                sendImmediately = target.sendImmediately,
                confirmId = confirmId,
            )

            else -> {
                SosTrackingService.cancelStartConfirmation(confirmId)
                return TrampolineLaunchResult.FallbackNotificationPosted
            }
        }
        if (!accepted) {
            SosTrackingService.cancelStartConfirmation(confirmId)
            return TrampolineLaunchResult.FallbackNotificationPosted
        }
        return when (withTimeoutOrNull(LockScreenTrampolineActivity.FGS_CONFIRM_TIMEOUT_MS) {
            confirmation.await()
        }) {
            true -> TrampolineLaunchResult.Launched
            false -> TrampolineLaunchResult.FallbackNotificationPosted
            null -> TrampolineLaunchResult.AcceptedUnconfirmed
        }
    }
}

/**
 * Direct-flavor lock-screen trampoline launcher (`src/direct` only).
 *
 * - Degrades cleanly to [TrampolineLaunchResult.FallbackNotificationPosted] with zero crash
 *   whenever `SYSTEM_ALERT_WINDOW` is ungranted, launch is blocked, or unconsumed token times out.
 * - Returns [TrampolineLaunchResult.AcceptedUnconfirmed] when `startForegroundService()` was
 *   accepted (or the trampoline already consumed the token) and only confirmation timed out,
 *   preventing callers from double-starting FGS or firing duplicate SOS/TRACK SMS.
 * - On Android 15+ dark-screen location FGS starts, attempts a transient `1x1`
 *   `TYPE_APPLICATION_OVERLAY` removed unconditionally in `finally` before falling back to
 *   [LockScreenTrampolineActivity].
 * - Always bounds handoff wait to `<= 1_000ms` (default `950ms`).
 */
@Singleton
class DirectTrampolineLaunchGateway internal constructor(
    private val platformPort: TrampolinePlatformPort,
    private val tokenStore: TrampolineTokenStore,
    private val handoffTimeoutMs: Long = DEFAULT_HANDOFF_TIMEOUT_MS,
) : TrampolineLaunchGateway {

    @Inject
    constructor(
        platformPort: TrampolinePlatformPort,
        tokenStore: TrampolineTokenStore,
    ) : this(
        platformPort = platformPort,
        tokenStore = tokenStore,
        handoffTimeoutMs = DEFAULT_HANDOFF_TIMEOUT_MS,
    )

    override suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult {
        if (actionToken.isBlank()) {
            return TrampolineLaunchResult.Failed("Blank trampoline action token")
        }
        return executeTarget(TrampolineTarget.GenericAction(actionToken = actionToken))
    }

    override suspend fun launchRecordingFromLockScreen(
        sessionId: String,
        lensFacing: CameraLens,
        audioEnabled: Boolean,
        torchEnabled: Boolean,
    ): TrampolineLaunchResult = executeTarget(
        TrampolineTarget.StartRecording(
            sessionId = sessionId,
            lensFacing = lensFacing,
            audioEnabled = audioEnabled,
            torchEnabled = torchEnabled,
        ),
    )

    override suspend fun launchSosTrackingFromLockScreen(
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): TrampolineLaunchResult = executeTarget(
        TrampolineTarget.StartSosTracking(
            intervalMinutes = intervalMinutes,
            endsAtEpochMs = endsAtEpochMs,
            sendImmediately = sendImmediately,
        ),
    )

    override suspend fun launchAntiTheftTrackingFromLockScreen(
        senderNumber: String,
        subscriptionId: Int,
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): TrampolineLaunchResult = executeTarget(
        TrampolineTarget.StartAntiTheftTracking(
            senderNumber = senderNumber,
            subscriptionId = subscriptionId,
            intervalMinutes = intervalMinutes,
            endsAtEpochMs = endsAtEpochMs,
            sendImmediately = sendImmediately,
        ),
    )

    private suspend fun executeTarget(target: TrampolineTarget): TrampolineLaunchResult {
        if (!platformPort.canDrawOverlays()) {
            return TrampolineLaunchResult.FallbackNotificationPosted
        }

        val isLocationTarget = target is TrampolineTarget.StartSosTracking ||
            target is TrampolineTarget.StartAntiTheftTracking
        if (isLocationTarget) {
            // Silent background SOS UX (`ISS-12`): whenever SYSTEM_ALERT_WINDOW is granted,
            // attempt the silent 1x1 transient overlay handoff FIRST (API 29-36, screen on or off)
            // to avoid unnecessary LockScreenTrampolineActivity UI flashes.
            val overlayResult = try {
                platformPort.withTransientOverlay {
                    platformPort.startLocationFgsWithConfirmation(target)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                TrampolineLaunchResult.FallbackNotificationPosted
            }
            if (overlayResult == TrampolineLaunchResult.Launched ||
                overlayResult == TrampolineLaunchResult.AcceptedUnconfirmed
            ) {
                return overlayResult
            }
        }

        val boundedTimeoutMs = handoffTimeoutMs.coerceIn(1L, MAX_HANDOFF_TIMEOUT_MS)
        val request = tokenStore.issue(target)
        return try {
            val activityLaunched = try {
                platformPort.launchTrampolineActivity(request.token)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (!activityLaunched) {
                return TrampolineLaunchResult.FallbackNotificationPosted
            }
            val result = withTimeoutOrNull(boundedTimeoutMs) {
                request.handoffDeferred.await()
            }
            if (result != null) {
                result
            } else {
                val removedUnconsumed = tokenStore.cancelAndRemove(request.token)
                if (removedUnconsumed) {
                    TrampolineLaunchResult.FallbackNotificationPosted
                } else {
                    TrampolineLaunchResult.AcceptedUnconfirmed
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            TrampolineLaunchResult.FallbackNotificationPosted
        } finally {
            tokenStore.cancelAndRemove(request.token)
        }
    }

    companion object {
        const val DEFAULT_HANDOFF_TIMEOUT_MS = 950L
        const val MAX_HANDOFF_TIMEOUT_MS = 1_000L
    }
}
