package com.camnam.app.direct.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import com.camnam.app.R
import com.camnam.app.compat.HapticCompat
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Direct-only internal (`android:exported="false"`) broadcast receiver handling 3-Tap SOS widget
 * tap and reset-window actions (`ISS-06`, `ISS-12`).
 *
 * Isolates [Sos3TapWidgetProvider.ACTION_SOS_TAP] and [Sos3TapWidgetProvider.ACTION_SOS_RESET]
 * from the exported [Sos3TapWidgetProvider] so `android:intentMatchingFlags="enforceIntentFilter"`
 * passes cleanly on Android 16/17 while blocking external spoofing.
 */
@AndroidEntryPoint
class Sos3TapWidgetActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Sos3TapWidgetProvider.ACTION_SOS_TAP -> handleSosTap(context.applicationContext)
            Sos3TapWidgetProvider.ACTION_SOS_RESET -> handleSosReset(context.applicationContext)
        }
    }

    private fun handleSosTap(appContext: Context) {
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(SETTLE_TIMEOUT_MS)
                val snapshotBefore = safetyCoordinator.snapshot.value
                val decision = Sos3TapWidgetProvider.evaluateAndPersistTap(
                    appContext = appContext,
                    activeState = snapshotBefore.state,
                    elapsedMs = elapsedMs,
                )

                when (decision) {
                    is SosTapDecision.Advance -> {
                        HapticCompat.performLightTick(appContext)
                        Sos3TapWidgetProvider.scheduleResetAlarm(
                            appContext,
                            decision.scheduleResetAtElapsedMs,
                        )
                    }

                    is SosTapDecision.Trigger -> {
                        HapticCompat.performEmergencyConfirm(appContext)
                        Sos3TapWidgetProvider.scheduleResetAlarm(
                            appContext,
                            elapsedMs + Sos3TapWidgetPolicy.RESET_WINDOW_MS,
                        )
                        // Render all 3 filled dots immediately before awaiting coordinator effects.
                        Sos3TapWidgetProvider.refreshWidgets(
                            context = appContext,
                            safetyCoordinator = safetyCoordinator,
                        )
                        val revBefore = safetyCoordinator.snapshot.value.revision
                        safetyCoordinator.dispatch(
                            SafetyEvent.WidgetSos3TapTriggered(elapsedMs = elapsedMs),
                        )
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.snapshot.first { it.revision > revBefore }
                        }
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.awaitEffectsIdle()
                        }
                    }

                    is SosTapDecision.IgnoredBusy -> {
                        Sos3TapWidgetProvider.cancelResetAlarm(appContext)
                        showLocalizedToast(appContext, R.string.widget_sos_3tap_toast_busy)
                    }
                }

                Sos3TapWidgetProvider.refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleSosReset(appContext: Context) {
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                Sos3TapWidgetProvider.applyResetTimeout(appContext, elapsedMs)
                Sos3TapWidgetProvider.refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun showLocalizedToast(
        appContext: Context,
        @StringRes messageResId: Int,
    ) {
        // Resolve locale off Main thread so API 29–32 SharedPreferences lookup stays StrictMode-clean.
        val localizedContext = LocaleCompat.wrapContextForLocale(appContext)
        val message = localizedContext.getString(messageResId)
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                Toast.makeText(localizedContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val SETTLE_TIMEOUT_MS = 2_000L
    }
}
