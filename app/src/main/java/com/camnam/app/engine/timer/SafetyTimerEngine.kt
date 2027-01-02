package com.camnam.app.engine.timer

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.BalCompat
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.receiver.SafetyTimerAlarmReceiver
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Scheduling mode actually used by [SafetyTimerEngine], surfaced to Readiness Shield / UI.
 */
enum class TimerSchedulePrecision {
    EXACT_ALARM_CLOCK,
    INEXACT_FALLBACK,
    UNAVAILABLE,
}

/**
 * Testable alarm scheduling port isolating platform [AlarmManager] calls for deterministic JVM tests.
 */
internal interface SafetyTimerAlarmPort {
    fun canScheduleExactAlarms(): Boolean
    fun scheduleExactAlarmClock(triggerAtEpochMs: Long, action: String, requestCode: Int)
    fun scheduleInexactAllowWhileIdle(triggerAtEpochMs: Long, action: String, requestCode: Int)
    fun cancelAlarm(action: String, requestCode: Int)
    fun postGraceCheckInNotification()
    fun cancelGraceCheckInNotification()
}

/**
 * Shared exact Safety Timer engine (`src/main`) for both `direct` and `play` flavors
 * (`ARCHITECTURE.md §3.3`, `BUILD_AND_TEST_PLAN.md §1 Phase 2.5`).
 *
 * - Always checks `CompatLayer.canScheduleExactAlarms(context)` before calling
 *   `AlarmManager.setAlarmClock(...)`.
 * - Falls back cleanly to `AlarmManager.setAndAllowWhileIdle(...)` when exact alarm access
 *   is denied on Android 14–16 (never throwing `SecurityException`).
 * - Uses immutable explicit `PendingIntent`s (`FLAG_IMMUTABLE`, zero nested intents).
 */
@Singleton
class SafetyTimerEngine internal constructor(
    private val alarmPort: SafetyTimerAlarmPort,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        alarmPort = AndroidSafetyTimerAlarmPort(
            context = context,
            onDiagnosticError = { tag, throwable ->
                fieldDiagnosticStore.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = tag,
                    throwable = throwable,
                )
            },
        ),
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    fun canScheduleExactAlarms(): Boolean = alarmPort.canScheduleExactAlarms()

    fun scheduleMainExpiry(mainDeadlineEpochMs: Long): TimerSchedulePrecision =
        scheduleStage(
            triggerAtEpochMs = mainDeadlineEpochMs,
            action = ACTION_MAIN_EXPIRED,
            requestCode = REQUEST_CODE_MAIN,
        )

    fun scheduleGraceExpiry(graceDeadlineEpochMs: Long): TimerSchedulePrecision =
        scheduleStage(
            triggerAtEpochMs = graceDeadlineEpochMs,
            action = ACTION_GRACE_EXPIRED,
            requestCode = REQUEST_CODE_GRACE,
        )

    fun cancelAll() {
        alarmPort.cancelAlarm(ACTION_MAIN_EXPIRED, REQUEST_CODE_MAIN)
        alarmPort.cancelAlarm(ACTION_GRACE_EXPIRED, REQUEST_CODE_GRACE)
        alarmPort.cancelGraceCheckInNotification()
    }

    fun postGraceCheckInNotification() {
        alarmPort.postGraceCheckInNotification()
    }

    private fun scheduleStage(
        triggerAtEpochMs: Long,
        action: String,
        requestCode: Int,
    ): TimerSchedulePrecision {
        if (alarmPort.canScheduleExactAlarms()) {
            val exactResult = runCatching {
                alarmPort.scheduleExactAlarmClock(triggerAtEpochMs, action, requestCode)
            }
            if (exactResult.isSuccess) {
                return TimerSchedulePrecision.EXACT_ALARM_CLOCK
            }
            exactResult.exceptionOrNull()?.let { t ->
                onDiagnosticError(TAG_SAFETY_TIMER, t)
            }
        }

        val fallbackResult = runCatching {
            alarmPort.scheduleInexactAllowWhileIdle(triggerAtEpochMs, action, requestCode)
        }
        return if (fallbackResult.isSuccess) {
            TimerSchedulePrecision.INEXACT_FALLBACK
        } else {
            fallbackResult.exceptionOrNull()?.let { t ->
                onDiagnosticError(TAG_SAFETY_TIMER, t)
            }
            TimerSchedulePrecision.UNAVAILABLE
        }
    }

    companion object {
        const val ACTION_MAIN_EXPIRED = "com.camnam.app.timer.ACTION_MAIN_EXPIRED"
        const val ACTION_GRACE_EXPIRED = "com.camnam.app.timer.ACTION_GRACE_EXPIRED"
        const val ACTION_CANCEL_FROM_NOTIFICATION = "com.camnam.app.timer.ACTION_CANCEL_FROM_NOTIFICATION"
        const val GRACE_CHANNEL_ID = "camnam_timer_grace_channel"
        const val TAG_SAFETY_TIMER = "SAFETY_TIMER"

        const val REQUEST_CODE_MAIN = 2001
        const val REQUEST_CODE_GRACE = 2002
        const val REQUEST_CODE_SHOW_APP = 2003
        const val REQUEST_CODE_CANCEL_GRACE = 2004
        const val GRACE_NOTIFICATION_ID = NotificationCompatExt.NotificationIds.SAFETY_TIMER_GRACE
    }
}

private class AndroidSafetyTimerAlarmPort(
    private val context: Context,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) : SafetyTimerAlarmPort {

    private val alarmManager: AlarmManager?
        get() = context.getSystemService(AlarmManager::class.java)

    override fun canScheduleExactAlarms(): Boolean = CompatLayer.canScheduleExactAlarms(context)

    override fun scheduleExactAlarmClock(
        triggerAtEpochMs: Long,
        action: String,
        requestCode: Int,
    ) {
        val am = alarmManager ?: throw IllegalStateException("AlarmManager unavailable")
        val showIntent = buildShowAppPendingIntent()
        val operation = buildReceiverPendingIntent(action, requestCode)
        am.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAtEpochMs, showIntent),
            operation,
        )
    }

    override fun scheduleInexactAllowWhileIdle(
        triggerAtEpochMs: Long,
        action: String,
        requestCode: Int,
    ) {
        val am = alarmManager ?: throw IllegalStateException("AlarmManager unavailable")
        val operation = buildReceiverPendingIntent(action, requestCode)
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtEpochMs, operation)
    }

    override fun cancelAlarm(action: String, requestCode: Int) {
        val am = alarmManager ?: return
        val existing = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, SafetyTimerAlarmReceiver::class.java).apply { this.action = action },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { am.cancel(existing) }
            .onFailure { t -> onDiagnosticError(SafetyTimerEngine.TAG_SAFETY_TIMER, t) }
        existing.cancel()
    }

    override fun postGraceCheckInNotification() {
        val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(context)
        NotificationCompatExt.ensureChannel(
            context = context,
            channelId = SafetyTimerEngine.GRACE_CHANNEL_ID,
            name = localizedContext.getString(R.string.notif_channel_timer_grace_name),
            description = localizedContext.getString(R.string.notif_channel_timer_grace_desc),
            importance = NotificationManager.IMPORTANCE_HIGH,
            silent = false,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )

        val imSafePendingIntent = buildReceiverPendingIntent(
            action = SafetyTimerEngine.ACTION_CANCEL_FROM_NOTIFICATION,
            requestCode = SafetyTimerEngine.REQUEST_CODE_CANCEL_GRACE,
        )

        val notification = NotificationCompat.Builder(context, SafetyTimerEngine.GRACE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_neutral_shield)
            .setContentTitle(localizedContext.getString(R.string.notif_timer_grace_title))
            .setContentText(localizedContext.getString(R.string.notif_timer_grace_text))
            .setContentIntent(buildShowAppPendingIntent())
            .addAction(
                0,
                localizedContext.getString(R.string.action_im_safe),
                imSafePendingIntent,
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(SafetyTimerEngine.GRACE_NOTIFICATION_ID, notification) }
            .onFailure { t -> onDiagnosticError(SafetyTimerEngine.TAG_SAFETY_TIMER, t) }
    }

    override fun cancelGraceCheckInNotification() {
        NotificationCompatExt.cancelNotification(
            context = context,
            notificationId = SafetyTimerEngine.GRACE_NOTIFICATION_ID,
        )
    }

    private fun buildReceiverPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, SafetyTimerAlarmReceiver::class.java).apply {
            this.action = action
        }
        return BalCompat.createImmutableBroadcastPendingIntent(
            context = context,
            requestCode = requestCode,
            intent = intent,
        )
    }

    private fun buildShowAppPendingIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return NotificationCompatExt.createContentActivityPendingIntent(
            context = context,
            requestCode = SafetyTimerEngine.REQUEST_CODE_SHOW_APP,
            intent = intent,
            mode = BalStartMode.ALLOW_IF_VISIBLE,
        )
    }
}
