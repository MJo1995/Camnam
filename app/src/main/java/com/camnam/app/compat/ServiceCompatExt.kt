package com.camnam.app.compat

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Logical foreground service categories mapped to exact `ServiceInfo.FOREGROUND_SERVICE_TYPE_*`
 * bitmasks per Android API tier.
 */
enum class CamNamFgsType {
    SPECIAL_USE,
    CAMERA,
    CAMERA_AND_MICROPHONE,
    LOCATION,
    MEDIA_PLAYBACK,
}

/**
 * Foreground service start/promotion compatibility helpers ensuring API 29–36 compliance
 * and safe handling of `ForegroundServiceStartNotAllowedException`.
 */
object ServiceCompatExt {

    // Exact numeric constants matching android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_*
    // defined as pure constants so mask resolution is unit-testable on JVM across all API tiers.
    const val TYPE_NONE = 0
    const val TYPE_MEDIA_PLAYBACK = 2
    const val TYPE_LOCATION = 8
    const val TYPE_CAMERA = 64
    const val TYPE_MICROPHONE = 128
    const val TYPE_SPECIAL_USE = 1073741824

    /**
     * Optional lightweight diagnostic hook wired in `CamNamApplication.onCreate()` (zero Hilt
     * coupling inside `compat/`), invoked whenever [startForegroundServiceSafe] catches a failure.
     */
    @Volatile
    var onStartFailure: ((tag: String, throwable: Throwable) -> Unit)? = null

    fun resolveServiceTypeMask(
        type: CamNamFgsType,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Int = when (type) {
        CamNamFgsType.SPECIAL_USE ->
            if (sdkInt >= CompatLayer.SDK_ANDROID_14) TYPE_SPECIAL_USE else TYPE_NONE

        CamNamFgsType.CAMERA ->
            if (sdkInt >= CompatLayer.SDK_ANDROID_11) TYPE_CAMERA else TYPE_NONE

        CamNamFgsType.CAMERA_AND_MICROPHONE ->
            if (sdkInt >= CompatLayer.SDK_ANDROID_11) {
                TYPE_CAMERA or TYPE_MICROPHONE
            } else {
                TYPE_NONE
            }

        CamNamFgsType.LOCATION -> TYPE_LOCATION
        CamNamFgsType.MEDIA_PLAYBACK -> TYPE_MEDIA_PLAYBACK
    }

    fun startForegroundTyped(
        service: Service,
        notificationId: Int,
        notification: Notification,
        type: CamNamFgsType,
    ) {
        val typeMask = resolveServiceTypeMask(type)
        ServiceCompat.startForeground(service, notificationId, notification, typeMask)
    }

    fun stopForegroundCompat(
        service: Service,
        removeNotification: Boolean = true,
    ) {
        val flags = if (removeNotification) {
            ServiceCompat.STOP_FOREGROUND_REMOVE
        } else {
            ServiceCompat.STOP_FOREGROUND_DETACH
        }
        ServiceCompat.stopForeground(service, flags)
    }

    fun isForegroundServiceStartNotAllowed(throwable: Throwable): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            throwable is ForegroundServiceStartNotAllowedException

    /**
     * Attempts to start a foreground service while safely catching API 31–36 background
     * FGS start restrictions so callers can execute defined fallbacks cleanly.
     */
    fun startForegroundServiceSafe(
        context: Context,
        intent: Intent,
    ): Boolean {
        return try {
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (t: Throwable) {
            if (isForegroundServiceStartNotAllowed(t) ||
                t is IllegalStateException ||
                t is SecurityException
            ) {
                val tag = intent.component?.shortClassName
                    ?.substringAfterLast('.')
                    ?.takeIf { it.isNotBlank() }
                    ?: intent.action?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
                    ?: "FGS_START"
                runCatching { onStartFailure?.invoke(tag, t) }
                false
            } else {
                throw t
            }
        }
    }
}
