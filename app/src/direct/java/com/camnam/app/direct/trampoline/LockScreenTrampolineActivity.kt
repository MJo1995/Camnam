package com.camnam.app.direct.trampoline

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import com.camnam.app.compat.BalCompat
import com.camnam.app.direct.sos.SosTrackingService
import com.camnam.app.gateway.TrampolineLaunchResult
import com.camnam.app.service.RecordingService
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Isolated `1x1` transparent, non-touchable lock-screen trampoline (`src/direct` only).
 *
 * Security & Android 14–16 Compliance (`ARCHITECTURE.md §3.2, §6.2`):
 * - Receives ONLY an opaque single-use [EXTRA_REQUEST_TOKEN] string (zero nested `Intent` extras).
 * - Never wakes the screen (`turnScreenOn = false`), never accepts touch/focus, excluded from Recents.
 * - Supports concurrent `singleInstance` handoffs via `onNewIntent()` and keyed FGS `confirmId`s.
 * - Starts the target FGS, awaits confirmation (`<= 400ms`), completes the handoff deferred with
 *   [TrampolineLaunchResult], and calls `finishAndRemoveTask()` (falling back to `finish()`)
 *   once all in-flight handoffs finish.
 */
@AndroidEntryPoint
class LockScreenTrampolineActivity : ComponentActivity() {

    @Inject
    lateinit var tokenStore: TrampolineTokenStore

    private val initialIntentHandled = AtomicBoolean(false)
    private val activeHandoffs = AtomicInteger(0)
    private val activeRequests = ConcurrentHashMap<String, Pair<TrampolineRequest, AtomicBoolean>>()
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var initialLaunchInvalid: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(false)
        window.apply {
            setLayout(1, 1)
            setGravity(Gravity.TOP or Gravity.START)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
        }
        BalCompat.disableActivityTransitions(this)

        if (!isIntentSafe(intent)) {
            initialLaunchInvalid = true
            initialIntentHandled.set(true)
            finishSilently()
            return
        }
    }

    override fun onStart() {
        super.onStart()
        if (!initialLaunchInvalid && initialIntentHandled.compareAndSet(false, true)) {
            executeHandoffForIntent(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!initialLaunchInvalid && initialIntentHandled.compareAndSet(false, true)) {
            executeHandoffForIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!isIntentSafe(intent)) {
            if (activeHandoffs.get() <= 0) {
                finishSilently()
            }
            return
        }
        setIntent(intent)
        executeHandoffForIntent(intent)
    }

    private fun isIntentSafe(candidate: Intent?): Boolean = runCatching {
        val currentIntent = candidate ?: return@runCatching false
        BalCompat.assertNoNestedIntentExtras(currentIntent)
        true
    }.getOrDefault(false)

    private fun executeHandoffForIntent(incomingIntent: Intent?) {
        val token = runCatching { incomingIntent?.getStringExtra(EXTRA_REQUEST_TOKEN) }.getOrNull()
        val request = if (::tokenStore.isInitialized) tokenStore.consume(token) else null
        if (request == null) {
            if (activeHandoffs.get() <= 0) {
                finishSilently()
            }
            return
        }

        val startAttempted = AtomicBoolean(false)
        activeHandoffs.incrementAndGet()
        activeRequests[request.token] = request to startAttempted

        activityScope.launch {
            var outcome: TrampolineLaunchResult = TrampolineLaunchResult.FallbackNotificationPosted
            try {
                outcome = startTargetAndAwaitConfirmation(request.target, startAttempted)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                outcome = TrampolineLaunchResult.FallbackNotificationPosted
            } finally {
                request.handoffDeferred.complete(outcome)
                activeRequests.remove(request.token)
                if (activeHandoffs.decrementAndGet() <= 0) {
                    finishSilently()
                }
            }
        }
    }

    private suspend fun startTargetAndAwaitConfirmation(
        target: TrampolineTarget,
        startAttempted: AtomicBoolean,
    ): TrampolineLaunchResult =
        when (target) {
            is TrampolineTarget.StartRecording -> {
                val confirmId = TrampolineTokenStore.generateOpaqueToken()
                val confirmation = RecordingService.prepareStartConfirmation(confirmId)
                startAttempted.set(true)
                val accepted = RecordingService.start(
                    context = applicationContext,
                    sessionId = target.sessionId,
                    lensFacing = target.lensFacing,
                    audioEnabled = target.audioEnabled,
                    torchEnabled = target.torchEnabled,
                    confirmId = confirmId,
                )
                if (!accepted) {
                    RecordingService.cancelStartConfirmation(confirmId)
                    TrampolineLaunchResult.FallbackNotificationPosted
                } else {
                    when (withTimeoutOrNull(FGS_CONFIRM_TIMEOUT_MS) { confirmation.await() }) {
                        true -> TrampolineLaunchResult.Launched
                        false -> TrampolineLaunchResult.FallbackNotificationPosted
                        null -> TrampolineLaunchResult.AcceptedUnconfirmed
                    }
                }
            }

            is TrampolineTarget.StartSosTracking -> {
                val confirmId = TrampolineTokenStore.generateOpaqueToken()
                val confirmation = SosTrackingService.prepareStartConfirmation(confirmId)
                startAttempted.set(true)
                val accepted = SosTrackingService.startSosTracking(
                    context = applicationContext,
                    intervalMinutes = target.intervalMinutes,
                    endsAtEpochMs = target.endsAtEpochMs,
                    sendImmediately = target.sendImmediately,
                    confirmId = confirmId,
                )
                if (!accepted) {
                    SosTrackingService.cancelStartConfirmation(confirmId)
                    TrampolineLaunchResult.FallbackNotificationPosted
                } else {
                    when (withTimeoutOrNull(FGS_CONFIRM_TIMEOUT_MS) { confirmation.await() }) {
                        true -> TrampolineLaunchResult.Launched
                        false -> TrampolineLaunchResult.FallbackNotificationPosted
                        null -> TrampolineLaunchResult.AcceptedUnconfirmed
                    }
                }
            }

            is TrampolineTarget.StartAntiTheftTracking -> {
                val confirmId = TrampolineTokenStore.generateOpaqueToken()
                val confirmation = SosTrackingService.prepareStartConfirmation(confirmId)
                startAttempted.set(true)
                val accepted = SosTrackingService.startAntiTheftTracking(
                    context = applicationContext,
                    senderNumber = target.senderNumber,
                    subscriptionId = target.subscriptionId,
                    intervalMinutes = target.intervalMinutes,
                    endsAtEpochMs = target.endsAtEpochMs,
                    sendImmediately = target.sendImmediately,
                    confirmId = confirmId,
                )
                if (!accepted) {
                    SosTrackingService.cancelStartConfirmation(confirmId)
                    TrampolineLaunchResult.FallbackNotificationPosted
                } else {
                    when (withTimeoutOrNull(FGS_CONFIRM_TIMEOUT_MS) { confirmation.await() }) {
                        true -> TrampolineLaunchResult.Launched
                        false -> TrampolineLaunchResult.FallbackNotificationPosted
                        null -> TrampolineLaunchResult.AcceptedUnconfirmed
                    }
                }
            }

            is TrampolineTarget.GenericAction -> TrampolineLaunchResult.Launched
        }

    private fun finishSilently() {
        runOnUiThread {
            if (activeHandoffs.get() <= 0 && !isFinishing && !isDestroyed) {
                runCatching { finishAndRemoveTask() }
                    .onFailure { runCatching { finish() } }
                runCatching { BalCompat.disableActivityTransitions(this) }
            }
        }
    }

    override fun onDestroy() {
        val pendingKeys = activeRequests.keys.toList()
        for (key in pendingKeys) {
            val entry = activeRequests.remove(key) ?: continue
            val (request, startAttempted) = entry
            val fallbackResult = if (startAttempted.get()) {
                TrampolineLaunchResult.AcceptedUnconfirmed
            } else {
                TrampolineLaunchResult.FallbackNotificationPosted
            }
            request.handoffDeferred.complete(fallbackResult)
        }
        activityScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_REQUEST_TOKEN = "com.camnam.app.direct.trampoline.EXTRA_REQUEST_TOKEN"
        const val FGS_CONFIRM_TIMEOUT_MS = 400L

        fun createIntent(context: Context, requestToken: String): Intent {
            val intent = Intent(context, LockScreenTrampolineActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
                putExtra(EXTRA_REQUEST_TOKEN, requestToken)
            }
            BalCompat.assertNoNestedIntentExtras(intent)
            return intent
        }
    }
}
