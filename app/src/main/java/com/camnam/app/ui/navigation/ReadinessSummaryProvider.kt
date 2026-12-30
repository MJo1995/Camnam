package com.camnam.app.ui.navigation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides a lightweight traffic-light readiness badge level for the global Top App Bar pill.
 * Delegates all OS version checks to [CompatLayer] and [NotificationCompatExt].
 */
fun interface ReadinessSummaryProvider {
    fun evaluateBaselineReadiness(): ReadinessBadgeLevel
}

@Singleton
class AndroidReadinessSummaryProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilities: FlavorCapabilities,
) : ReadinessSummaryProvider {

    override fun evaluateBaselineReadiness(): ReadinessBadgeLevel {
        val hasCamera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            return ReadinessBadgeLevel.ERROR
        }

        val hasNotifications = NotificationCompatExt.hasPostNotificationsPermission(context)
        val hasExactAlarm = CompatLayer.canScheduleExactAlarms(context)
        val needsDirectOverlayWarning = capabilities.supportsTrampoline &&
            !CompatLayer.canDrawOverlays(context)
        return if (!hasNotifications || !hasExactAlarm || needsDirectOverlayWarning) {
            ReadinessBadgeLevel.WARNING
        } else {
            ReadinessBadgeLevel.READY
        }
    }
}
