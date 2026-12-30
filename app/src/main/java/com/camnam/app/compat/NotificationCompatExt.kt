package com.camnam.app.compat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.camnam.app.R
import com.camnam.app.ui.theme.NeutralPresenceIcons

/**
 * API 29–36 notification permission, full-screen intent capability, centralized unique IDs,
 * neutral presence icon/title resolution, immutable BAL-safe PendingIntent builders,
 * channel setup, and zero-polling chronometer builder extensions.
 */
object NotificationCompatExt {

    /**
     * Alias to centralized unique notification IDs (`NotificationPolicy.NotificationIds`).
     */
    object NotificationIds {
        const val WATCHDOG = NotificationPolicy.NotificationIds.WATCHDOG
        const val RECORDING = NotificationPolicy.NotificationIds.RECORDING
        const val ALARM = NotificationPolicy.NotificationIds.ALARM
        const val ALARM_FALLBACK = NotificationPolicy.NotificationIds.ALARM_FALLBACK
        const val SOS_TRACKING = NotificationPolicy.NotificationIds.SOS_TRACKING
        const val SAFETY_TIMER_GRACE = NotificationPolicy.NotificationIds.SAFETY_TIMER_GRACE
        const val FGS_BLOCKED = NotificationPolicy.NotificationIds.FGS_BLOCKED
        const val RECOVERY_LOCK_FSI = NotificationPolicy.NotificationIds.RECOVERY_LOCK_FSI
        const val CHARGER_ALARM = NotificationPolicy.NotificationIds.CHARGER_ALARM
    }

    fun hasPostNotificationsPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return true
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.canUseFullScreenIntent()
    }

    fun createFullScreenIntentSettingsIntent(packageName: String): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            CompatLayer.createAppDetailsIntent(packageName)
        }
    }

    fun createNotificationSettingsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * Resolves the monochrome neutral small-icon drawable from persisted `S12` icon ID (`0..3`).
     */
    @DrawableRes
    fun resolveNeutralIconResId(iconId: Int): Int =
        NeutralPresenceIcons.resolve(NotificationPolicy.resolveNeutralIconId(iconId)).iconResId

    /**
     * Resolves the neutral notification title configured in `S12`, falling back to localized
     * `"System Sync"` when blank.
     */
    fun resolveNeutralTitle(
        context: Context,
        customTitle: String?,
    ): String = NotificationPolicy.resolveNeutralTitle(
        customTitle = customTitle,
        defaultTitle = context.getString(R.string.notif_watchdog_title_default),
    )

    fun createContentActivityPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        mode: BalStartMode = BalStartMode.ALLOW_IF_VISIBLE,
    ): PendingIntent = BalCompat.createImmutableActivityPendingIntent(
        context = context,
        requestCode = requestCode,
        intent = intent,
        mode = mode,
    )

    fun createServiceActionPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
    ): PendingIntent = BalCompat.createImmutableServicePendingIntent(
        context = context,
        requestCode = requestCode,
        intent = intent,
    )

    fun createBroadcastActionPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
    ): PendingIntent = BalCompat.createImmutableBroadcastPendingIntent(
        context = context,
        requestCode = requestCode,
        intent = intent,
    )

    fun cancelNotification(context: Context, notificationId: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(notificationId) }
    }

    fun deleteChannel(context: Context, channelId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.deleteNotificationChannel(channelId) }
    }

    fun ensureChannel(
        context: Context,
        channelId: String,
        name: CharSequence,
        description: String,
        importance: Int,
        silent: Boolean = true,
        lockscreenVisibility: Int = NotificationCompat.VISIBILITY_PUBLIC,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(channelId, name, importance).apply {
            this.description = description
            this.lockscreenVisibility = lockscreenVisibility
            if (silent) {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Configures an ongoing stealth recording notification using the native system
     * chronometer so SystemUI renders elapsed duration with zero 1-second `notify()` polling.
     */
    fun NotificationCompat.Builder.configureChronometerRecording(
        startWallClockMs: Long,
    ): NotificationCompat.Builder = apply {
        setWhen(startWallClockMs)
        setShowWhen(true)
        setUsesChronometer(true)
        setOngoing(true)
        setOnlyAlertOnce(true)
        setSilent(true)
        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
    }
}
