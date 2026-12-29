package com.camnam.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Alarm profile driving [AlarmService] and [WatchdogService]-hosted fallback notifications.
 */
enum class AlarmMode {
    MANUAL_SIREN,
    CHARGER_ALARM,
    SAFETY_TIMER_ALARM,
    ANTI_THEFT_ALARM_FLASH,
}

/**
 * Standalone Siren & Flashlight Strobe Foreground Service (`foregroundServiceType="mediaPlayback"`).
 *
 * When Android 12–16 blocks starting `AlarmService` from the background (e.g., `play` flavor
 * reacting to `ACTION_POWER_DISCONNECTED`), `SafetyCoordinator` falls back cleanly to playing
 * [SirenStrobeEngine] inside the already-running [WatchdogService] with a high-priority notification.
 */
@AndroidEntryPoint
class AlarmService : Service() {

    @Inject
    lateinit var sirenStrobeEngine: SirenStrobeEngine

    @Volatile
    private var ownedGeneration: Long? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_ALARM -> {
                val mode = parseMode(intent.getStringExtra(EXTRA_ALARM_MODE))
                val withTorch = intent.getBooleanExtra(EXTRA_WITH_TORCH, false)
                val overrideDnd = intent.getBooleanExtra(EXTRA_OVERRIDE_DND, false)

                val promoted = promoteToForeground(mode)
                if (!promoted) {
                    // Fallback cleanly to WatchdogService (or last-resort direct playback) so
                    // an onStartCommand startForeground failure never silently drops the alarm.
                    val hostedInWatchdog = WatchdogService.startFallbackAlarm(
                        context = this,
                        mode = mode,
                        withTorch = withTorch,
                        overrideDnd = overrideDnd,
                    )
                    if (!hostedInWatchdog) {
                        sirenStrobeEngine.start(withTorch = withTorch, overrideDnd = overrideDnd)
                        val notification = buildAlarmNotification(this, mode)
                        val manager = getSystemService(NotificationManager::class.java)
                        runCatching { manager?.notify(FALLBACK_NOTIFICATION_ID, notification) }
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                ownedGeneration = sirenStrobeEngine.start(
                    withTorch = withTorch,
                    overrideDnd = overrideDnd,
                )
            }

            ACTION_STOP_ALARM -> {
                val restore = intent.getBooleanExtra(EXTRA_RESTORE_VOLUME_AND_DND, true)
                val gen = ownedGeneration
                ownedGeneration = null
                sirenStrobeEngine.stop(restoreVolumeAndDnd = restore, expectedGeneration = gen)
                ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
                stopSelf()
            }

            else -> {
                if (!sirenStrobeEngine.isPlaying.value) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val gen = ownedGeneration
        ownedGeneration = null
        if (gen != null) {
            sirenStrobeEngine.stop(restoreVolumeAndDnd = true, expectedGeneration = gen)
        }
        super.onDestroy()
    }

    private fun promoteToForeground(mode: AlarmMode): Boolean {
        val notification = buildAlarmNotification(this, mode)
        return try {
            ServiceCompatExt.startForegroundTyped(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = notification,
                type = CamNamFgsType.MEDIA_PLAYBACK,
            )
            true
        } catch (t: Throwable) {
            if (ServiceCompatExt.isForegroundServiceStartNotAllowed(t) ||
                t is SecurityException ||
                t is IllegalStateException
            ) {
                false
            } else {
                throw t
            }
        }
    }

    companion object {
        const val SERVICE_NAME = "AlarmService"
        const val CHANNEL_ID = "camnam_alarm_channel"
        const val NOTIFICATION_ID = 1003
        const val FALLBACK_NOTIFICATION_ID = 1004
        private const val REQUEST_CODE_OPEN_ALARM = 1003

        const val ACTION_START_ALARM = "com.camnam.app.service.AlarmService.ACTION_START_ALARM"
        const val ACTION_STOP_ALARM = "com.camnam.app.service.AlarmService.ACTION_STOP_ALARM"

        const val EXTRA_ALARM_MODE = "extra_alarm_mode"
        const val EXTRA_WITH_TORCH = "extra_with_torch"
        const val EXTRA_OVERRIDE_DND = "extra_override_dnd"
        const val EXTRA_RESTORE_VOLUME_AND_DND = "extra_restore_volume_and_dnd"

        fun start(
            context: Context,
            mode: AlarmMode,
            withTorch: Boolean,
            overrideDnd: Boolean,
        ): Boolean {
            val intent = Intent(context, AlarmService::class.java).apply {
                action = ACTION_START_ALARM
                putExtra(EXTRA_ALARM_MODE, mode.name)
                putExtra(EXTRA_WITH_TORCH, withTorch)
                putExtra(EXTRA_OVERRIDE_DND, overrideDnd)
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AlarmService::class.java)
            runCatching { context.stopService(intent) }
        }

        fun buildAlarmNotification(
            context: Context,
            mode: AlarmMode,
        ): Notification {
            NotificationCompatExt.ensureChannel(
                context = context,
                channelId = CHANNEL_ID,
                name = context.getString(R.string.notif_channel_alarm_name),
                description = context.getString(R.string.notif_channel_alarm_desc),
                importance = NotificationManager.IMPORTANCE_HIGH,
                silent = true, // SirenStrobeEngine owns USAGE_ALARM audio directly
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
            )

            val titleRes = when (mode) {
                AlarmMode.MANUAL_SIREN -> R.string.notif_alarm_title_manual
                AlarmMode.CHARGER_ALARM -> R.string.notif_alarm_title_charger
                AlarmMode.SAFETY_TIMER_ALARM -> R.string.notif_alarm_title_timer
                AlarmMode.ANTI_THEFT_ALARM_FLASH -> R.string.notif_alarm_title_antitheft
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val contentIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_ALARM,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(context.getString(titleRes))
                .setContentText(context.getString(R.string.notif_alarm_text_tap_open))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        fun parseMode(raw: String?): AlarmMode = when (raw?.uppercase()) {
            AlarmMode.CHARGER_ALARM.name -> AlarmMode.CHARGER_ALARM
            AlarmMode.SAFETY_TIMER_ALARM.name -> AlarmMode.SAFETY_TIMER_ALARM
            AlarmMode.ANTI_THEFT_ALARM_FLASH.name -> AlarmMode.ANTI_THEFT_ALARM_FLASH
            else -> AlarmMode.MANUAL_SIREN
        }
    }
}
