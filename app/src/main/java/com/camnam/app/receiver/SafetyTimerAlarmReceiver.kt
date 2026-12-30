package com.camnam.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.timer.SafetyTimerEngine
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared non-exported exact-alarm & notification-action receiver for Automatic Safety Timer
 * (`ARCHITECTURE.md §3.1, §3.3, §6.1`).
 *
 * Uses `goAsync()` + cold-start reconciliation via [BootReconcileOrchestrator] so alarms firing
 * after process death (especially in `play` flavor where `WatchdogService` is not persistent)
 * restore the persisted timer state first without ever dropping the expiry or double-escalating.
 */
@AndroidEntryPoint
class SafetyTimerAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (mapActionToEvent(action = action, elapsedMs = 0L) == null) return

        val elapsedMs = SystemClock.elapsedRealtime()
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                handleTimerAlarm(
                    action = action,
                    elapsedMs = elapsedMs,
                    bootReconcileOrchestrator = bootReconcileOrchestrator,
                    safetyCoordinator = safetyCoordinator,
                    onCancelGraceNotification = {
                        NotificationCompatExt.cancelNotification(
                            appContext,
                            NotificationCompatExt.NotificationIds.SAFETY_TIMER_GRACE,
                        )
                    },
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val SETTLE_TIMEOUT_MS = 2_000L

        fun mapActionToEvent(action: String?, elapsedMs: Long): SafetyEvent? = when (action) {
            SafetyTimerEngine.ACTION_MAIN_EXPIRED ->
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = elapsedMs)

            SafetyTimerEngine.ACTION_GRACE_EXPIRED ->
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = elapsedMs)

            SafetyTimerEngine.ACTION_CANCEL_FROM_NOTIFICATION ->
                SafetyEvent.UiCancelSafetyTimer(elapsedMs = elapsedMs)

            else -> null
        }

        /**
         * Cold-process safe handler for Safety Timer alarms and `"I'm Safe"` notification action
         * (directly unit-testable on JVM):
         * 1. Ensures persisted runtime state is reconciled if the process was freshly spawned.
         * 2. Dispatches the event ONLY if reconciliation did not already advance past this stage.
         * 3. Awaits reducer settlement and effect draining before returning so `goAsync()`
         *    keeps the broadcast wake window open until alarm scheduling / escalation completes.
         */
        internal suspend fun handleTimerAlarm(
            action: String?,
            elapsedMs: Long,
            bootReconcileOrchestrator: BootReconcileOrchestrator,
            safetyCoordinator: SafetyCoordinator,
            settleTimeoutMs: Long = SETTLE_TIMEOUT_MS,
            onCancelGraceNotification: (() -> Unit)? = null,
        ): Boolean {
            val event = mapActionToEvent(action = action, elapsedMs = elapsedMs) ?: return false

            if (event is SafetyEvent.UiCancelSafetyTimer) {
                onCancelGraceNotification?.invoke()
            }

            bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(settleTimeoutMs)

            val snapBefore = safetyCoordinator.snapshot.value
            val shouldDispatch = when (event) {
                is SafetyEvent.SafetyTimerMainExpired ->
                    snapBefore.telemetry.safetyTimer is SafetyTimerStatus.Armed

                is SafetyEvent.SafetyTimerGraceExpired ->
                    snapBefore.telemetry.safetyTimer !is SafetyTimerStatus.Inactive

                is SafetyEvent.UiCancelSafetyTimer ->
                    snapBefore.telemetry.safetyTimer !is SafetyTimerStatus.Inactive ||
                        snapBefore.state is SafetyState.SafetyTimerAlarm

                else -> false
            }

            if (shouldDispatch) {
                val revBefore = snapBefore.revision
                safetyCoordinator.dispatch(event)
                withTimeoutOrNull(settleTimeoutMs) {
                    safetyCoordinator.snapshot.first { it.revision > revBefore }
                }
            }

            withTimeoutOrNull(settleTimeoutMs) {
                safetyCoordinator.awaitEffectsIdle()
            }
            return shouldDispatch
        }
    }
}
