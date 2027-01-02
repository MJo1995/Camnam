package com.camnam.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.BalCompat
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.FullScreenIntentGateway
import com.camnam.app.ui.MainActivity
import com.camnam.app.ui.alarm.ChargerAlarmActivity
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

    @Inject
    lateinit var capabilities: FlavorCapabilities

    @Inject
    lateinit var fullScreenIntentGateway: FullScreenIntentGateway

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
                        val notification = buildAlarmNotification(
                            context = this,
                            mode = mode,
                            isDirectFlavor = capabilities.isDirectFlavor,
                            fullScreenIntentGateway = fullScreenIntentGateway,
                        )
                        val manager = getSystemService(NotificationManager::class.java)
                        runCatching {
                            manager?.notify(notificationIdFor(mode, isFallback = true), notification)
                        }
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
                NotificationCompatExt.cancelNotification(this, CHARGER_NOTIFICATION_ID)
                NotificationCompatExt.cancelNotification(this, FALLBACK_NOTIFICATION_ID)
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
        NotificationCompatExt.cancelNotification(this, CHARGER_NOTIFICATION_ID)
        super.onDestroy()
    }

    private fun promoteToForeground(mode: AlarmMode): Boolean {
        val notification = buildAlarmNotification(
            context = this,
            mode = mode,
            isDirectFlavor = capabilities.isDirectFlavor,
            fullScreenIntentGateway = fullScreenIntentGateway,
        )
        return try {
            ServiceCompatExt.startForegroundTyped(
                service = this,
                notificationId = notificationIdFor(mode, isFallback = false),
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
        const val NOTIFICATION_ID = NotificationCompatExt.NotificationIds.ALARM
        const val FALLBACK_NOTIFICATION_ID = NotificationCompatExt.NotificationIds.ALARM_FALLBACK
        const val CHARGER_NOTIFICATION_ID = NotificationCompatExt.NotificationIds.CHARGER_ALARM
        private const val REQUEST_CODE_OPEN_ALARM = 1003
        private const val REQUEST_CODE_OPEN_CHARGER_ALARM = 1009
        private const val REQUEST_CODE_FSI_CHARGER_ALARM = 1019

        const val ACTION_START_ALARM = "com.camnam.app.service.AlarmService.ACTION_START_ALARM"
        const val ACTION_STOP_ALARM = "com.camnam.app.service.AlarmService.ACTION_STOP_ALARM"

        const val EXTRA_ALARM_MODE = "extra_alarm_mode"
        const val EXTRA_WITH_TORCH = "extra_with_torch"
        const val EXTRA_OVERRIDE_DND = "extra_override_dnd"
        const val EXTRA_RESTORE_VOLUME_AND_DND = "extra_restore_volume_and_dnd"

        fun notificationIdFor(mode: AlarmMode, isFallback: Boolean): Int = when {
            mode == AlarmMode.CHARGER_ALARM -> CHARGER_NOTIFICATION_ID
            isFallback -> FALLBACK_NOTIFICATION_ID
            else -> NOTIFICATION_ID
        }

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
            NotificationCompatExt.cancelNotification(context, CHARGER_NOTIFICATION_ID)
            val intent = Intent(context, AlarmService::class.java)
            runCatching { context.stopService(intent) }
        }

        fun buildAlarmNotification(
            context: Context,
            mode: AlarmMode,
            isDirectFlavor: Boolean = false,
            fullScreenIntentGateway: FullScreenIntentGateway? = null,
        ): Notification {
            val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(context)
            NotificationCompatExt.ensureChannel(
                context = context,
                channelId = CHANNEL_ID,
                name = localizedContext.getString(R.string.notif_channel_alarm_name),
                description = localizedContext.getString(R.string.notif_channel_alarm_desc),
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

            val isChargerMode = mode == AlarmMode.CHARGER_ALARM
            val launchIntent = if (isChargerMode) {
                Intent(context, ChargerAlarmActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                }
            } else {
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }

            val contentIntent = NotificationCompatExt.createContentActivityPendingIntent(
                context = context,
                requestCode = if (isChargerMode) REQUEST_CODE_OPEN_CHARGER_ALARM else REQUEST_CODE_OPEN_ALARM,
                intent = launchIntent,
                mode = BalStartMode.ALLOW_IF_VISIBLE,
            )

            val contentText = if (isChargerMode) {
                localizedContext.getString(R.string.notif_alarm_text_charger_tap_verify)
            } else {
                localizedContext.getString(R.string.notif_alarm_text_tap_open)
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_neutral_shield)
                .setContentTitle(localizedContext.getString(titleRes))
                .setContentText(contentText)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

            // Flavor-clean FSI: delegated through FullScreenIntentGateway so `play` bytecode
            // contains ZERO calls to `setFullScreenIntent(...)` and never requests USE_FULL_SCREEN_INTENT.
            if (isChargerMode && isDirectFlavor && fullScreenIntentGateway != null) {
                val fsiPendingIntent = BalCompat.createImmutableActivityPendingIntent(
                    context = context,
                    requestCode = REQUEST_CODE_FSI_CHARGER_ALARM,
                    intent = launchIntent,
                    mode = BalStartMode.ALLOWED,
                )
                fullScreenIntentGateway.attachFullScreenIntentIfSupported(
                    builder = builder,
                    fullScreenIntent = fsiPendingIntent,
                    highPriority = true,
                )
            }

            return builder.build()
        }

        fun parseMode(raw: String?): AlarmMode = when (raw?.uppercase()) {
            AlarmMode.CHARGER_ALARM.name -> AlarmMode.CHARGER_ALARM
            AlarmMode.SAFETY_TIMER_ALARM.name -> AlarmMode.SAFETY_TIMER_ALARM
            AlarmMode.ANTI_THEFT_ALARM_FLASH.name -> AlarmMode.ANTI_THEFT_ALARM_FLASH
            else -> AlarmMode.MANUAL_SIREN
        }
    }
}
