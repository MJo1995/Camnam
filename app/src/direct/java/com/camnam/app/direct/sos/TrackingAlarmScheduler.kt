package com.camnam.app.direct.sos

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.camnam.app.compat.CompatLayer
import com.camnam.app.coordinator.TrackingKind
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure-Kotlin Doze-safe alarm scheduling port for periodic SOS and anti-theft tracking cycles
 * (`ISS-11`). Replaces in-memory coroutine delays that stall under Android Deep Doze.
 *
 * Zero-idle invariant: alarms are scheduled strictly while a tracking session is active and
 * MUST be cancelled unconditionally on stop, expiry, Safe Stop, or service teardown.
 */
interface TrackingAlarmScheduler {
    fun scheduleNextCycle(kind: TrackingKind, triggerAtElapsedMs: Long): Boolean
    fun cancel(kind: TrackingKind)
    fun cancelAll() {
        cancel(TrackingKind.SOS)
        cancel(TrackingKind.ANTI_THEFT)
    }
}

@Singleton
class AndroidTrackingAlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) : TrackingAlarmScheduler {

    override fun scheduleNextCycle(kind: TrackingKind, triggerAtElapsedMs: Long): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val pendingIntent = buildPendingIntent(kind, createIfMissing = true) ?: return false
        val safeTriggerAt = triggerAtElapsedMs.coerceAtLeast(0L)
        if (CompatLayer.canScheduleExactAlarms(context)) {
            val exactScheduled = runCatching {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    safeTriggerAt,
                    pendingIntent,
                )
                true
            }.getOrDefault(false)
            if (exactScheduled) return true
        }
        return runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                safeTriggerAt,
                pendingIntent,
            )
            true
        }.getOrDefault(false)
    }

    override fun cancel(kind: TrackingKind) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val existing = buildPendingIntent(kind, createIfMissing = false) ?: return
        runCatching { alarmManager?.cancel(existing) }
        runCatching { existing.cancel() }
    }

    private fun buildPendingIntent(kind: TrackingKind, createIfMissing: Boolean): PendingIntent? {
        val intent = Intent(context, TrackingAlarmReceiver::class.java).apply {
            action = ACTION_TRACKING_ALARM_TICK
            putExtra(EXTRA_TRACKING_KIND, kind.name)
        }
        val flags = if (createIfMissing) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(kind),
            intent,
            flags,
        )
    }

    companion object {
        const val ACTION_TRACKING_ALARM_TICK = "com.camnam.app.direct.sos.ACTION_TRACKING_ALARM_TICK"
        const val EXTRA_TRACKING_KIND = "extra_tracking_kind"
        private const val REQUEST_CODE_SOS_TICK = 4101
        private const val REQUEST_CODE_ANTI_THEFT_TICK = 4102

        fun requestCodeFor(kind: TrackingKind): Int = when (kind) {
            TrackingKind.SOS -> REQUEST_CODE_SOS_TICK
            TrackingKind.ANTI_THEFT -> REQUEST_CODE_ANTI_THEFT_TICK
        }
    }
}

/**
 * Non-exported broadcast receiver waking [SosTrackingService] from Android Deep Doze for the
 * next spaced single-shot location + SMS tracking cycle (`src/direct` only, `ISS-11`).
 */
class TrackingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AndroidTrackingAlarmScheduler.ACTION_TRACKING_ALARM_TICK) return
        val rawKind = intent.getStringExtra(AndroidTrackingAlarmScheduler.EXTRA_TRACKING_KIND)
        val kind = TrackingKind.entries.firstOrNull { it.name == rawKind } ?: return
        SosTrackingService.dispatchAlarmTick(context, kind)
    }
}
