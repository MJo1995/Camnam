package com.camnam.app.ui.readiness

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.OemReadinessRegistry
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Platform environment bridge for `S10` Readiness Shield and `AndroidReadinessSummaryProvider`.
 * Evaluated strictly on demand with zero disk I/O, zero persistent receivers, and zero polling.
 */
fun interface ReadinessEnvironmentProvider {
    fun captureSnapshot(): ReadinessEnvironmentSnapshot
}

@Singleton
class AndroidReadinessEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilities: FlavorCapabilities,
    private val deviceAdminGateway: DeviceAdminGateway,
) : ReadinessEnvironmentProvider {

    override fun captureSnapshot(): ReadinessEnvironmentSnapshot {
        val sdkInt = CompatLayer.currentSdkInt()
        val manufacturer = CompatLayer.deviceManufacturer()
        val detectedOem = OemReadinessRegistry.resolveFamily(manufacturer)

        return ReadinessEnvironmentSnapshot(
            sdkInt = sdkInt,
            androidVersionRelease = CompatLayer.androidVersionRelease(),
            manufacturer = manufacturer,
            detectedOemFamily = detectedOem,
            // Shared runtime permissions
            hasCameraPermission = hasPermission(Manifest.permission.CAMERA),
            hasRecordAudioPermission = hasPermission(Manifest.permission.RECORD_AUDIO),
            hasPostNotificationsPermission =
                NotificationCompatExt.hasPostNotificationsPermission(context),
            // Direct-only runtime permissions (strictly short-circuited in play; NEVER checks READ_SMS)
            hasFineLocationPermission = capabilities.supportsLocation &&
                hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
            hasBackgroundLocationPermission = capabilities.supportsLocation &&
                hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            hasSendSmsPermission = capabilities.supportsSms &&
                hasPermission(Manifest.permission.SEND_SMS),
            hasReceiveSmsPermission = capabilities.supportsSms &&
                hasPermission(Manifest.permission.RECEIVE_SMS),
            hasCallPhonePermission = capabilities.supportsCall &&
                hasPermission(Manifest.permission.CALL_PHONE),
            hasReadPhoneStatePermission = capabilities.supportsCall &&
                hasPermission(Manifest.permission.READ_PHONE_STATE),
            // Shared security & special OS access
            isDeviceSecure = CompatLayer.isDeviceSecure(context),
            canScheduleExactAlarms = CompatLayer.canScheduleExactAlarms(context),
            hasDndPolicyAccess = CompatLayer.isNotificationPolicyAccessGranted(context),
            // Direct-only special OS access (strictly short-circuited in play)
            isDeviceAdminActive = capabilities.supportsDeviceAdmin &&
                runCatching { deviceAdminGateway.isAdminActive() }.getOrDefault(false),
            canDrawOverlays = capabilities.supportsTrampoline &&
                CompatLayer.canDrawOverlays(context),
            canUseFullScreenIntent = capabilities.supportsTrampoline &&
                NotificationCompatExt.canUseFullScreenIntent(context),
        )
    }

    private fun hasPermission(permission: String): Boolean = runCatching {
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}
