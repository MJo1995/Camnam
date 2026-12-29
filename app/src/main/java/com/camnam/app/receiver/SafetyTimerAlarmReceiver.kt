package com.camnam.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.engine.timer.SafetyTimerEngine
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Shared non-exported exact-alarm receiver for Automatic Safety Timer expiry
 * (`ARCHITECTURE.md §3.1, §3.3, §6.1`).
 *
 * - `ACTION_MAIN_EXPIRED` -> dispatches [SafetyEvent.SafetyTimerMainExpired] (enters grace window).
 * - `ACTION_GRACE_EXPIRED` -> dispatches [SafetyEvent.SafetyTimerGraceExpired] (escalates to
 *   P2 `SosActive` in `direct` or P2 `SafetyTimerAlarm` in `play`).
 */
@AndroidEntryPoint
class SafetyTimerAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    override fun onReceive(context: Context, intent: Intent?) {
        val event = mapActionToEvent(
            action = intent?.action,
            elapsedMs = SystemClock.elapsedRealtime(),
        ) ?: return

        safetyCoordinator.dispatch(event)
    }

    companion object {
        fun mapActionToEvent(action: String?, elapsedMs: Long): SafetyEvent? = when (action) {
            SafetyTimerEngine.ACTION_MAIN_EXPIRED ->
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = elapsedMs)

            SafetyTimerEngine.ACTION_GRACE_EXPIRED ->
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = elapsedMs)

            else -> null
        }
    }
}
