package com.camnam.app.compat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * API 29–36 notification permission, full-screen intent capability, channel setup,
 * and zero-polling chronometer builder extensions.
 */
object NotificationCompatExt {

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
