package com.camnam.app.compat

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

/**
 * Coarse API-tier buckets used by Readiness Shield and versioned platform adapters
 * across CamNam's supported Android 10–16 matrix (minSdk 29, targetSdk 36).
 */
enum class ApiTier {
    API_29_30,
    API_31_33,
    API_34_36,
}

/**
 * Central API-tier facade encapsulating OS version checks (`Build.VERSION.SDK_INT`)
 * and shared platform compat helpers so core engines and UI never branch on raw SDK ints.
 */
object CompatLayer {

    const val SDK_ANDROID_10 = 29
    const val SDK_ANDROID_11 = 30
    const val SDK_ANDROID_12 = 31
    const val SDK_ANDROID_13 = 33
    const val SDK_ANDROID_14 = 34
    const val SDK_ANDROID_15 = 35
    const val SDK_ANDROID_16 = 36

    fun currentSdkInt(): Int = Build.VERSION.SDK_INT

    fun deviceManufacturer(): String = Build.MANUFACTURER.orEmpty()

    fun androidVersionRelease(): String = Build.VERSION.RELEASE.orEmpty()

    fun apiTier(sdkInt: Int = Build.VERSION.SDK_INT): ApiTier = when {
        sdkInt >= SDK_ANDROID_14 -> ApiTier.API_34_36
        sdkInt >= SDK_ANDROID_12 -> ApiTier.API_31_33
        else -> ApiTier.API_29_30
    }

    fun supportsGetCurrentLocation(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_11

    fun requiresTwoStepBackgroundLocation(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_11

    fun supportsFusedLocationProvider(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_12

    fun supportsMediaRecorderContextConstructor(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_12

    fun requiresExactAlarmCapabilityCheck(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_12

    fun requiresPostNotificationsPermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_13

    fun requiresExplicitReceiverExportFlag(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_13

    fun requiresRestrictedSettingsGuide(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_13

    fun requiresFullScreenIntentGrant(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_14

    fun requiresForegroundServiceTypes(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_14

    fun requiresTilePendingIntent(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_14

    fun locksSmsBehindRestrictedSettings(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_15

    fun supportsBalCreatorOptIn(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_15

    fun supportsBalAllowIfVisible(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_16

    fun requiresVisibleOverlayForBgFgs(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= SDK_ANDROID_15

    fun canDrawOverlays(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun isDeviceSecure(context: Context): Boolean = runCatching {
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
    }.getOrDefault(false)

    fun isNotificationPolicyAccessGranted(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    fun isDeviceLockedOrScreenOff(context: Context): Boolean {
        val keyguardLocked = runCatching {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)
        val screenOff = runCatching {
            context.getSystemService(PowerManager::class.java)?.isInteractive == false
        }.getOrDefault(false)
        return keyguardLocked || screenOff
    }

    fun isLocationEnabled(context: Context): Boolean = runCatching {
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }.getOrDefault(false)

    fun createMediaRecorder(context: Context): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
    }

    /**
     * Registers a dynamic receiver with mandatory Android 13+ export visibility flags.
     * Pass `exported = true` ONLY for system broadcasts (e.g. `ACTION_SCREEN_ON/OFF`),
     * and `exported = false` for all internal broadcasts.
     */
    fun registerDynamicReceiver(
        context: Context,
        receiver: BroadcastReceiver,
        filter: IntentFilter,
        exported: Boolean,
    ): Intent? {
        val flags = if (exported) {
            ContextCompat.RECEIVER_EXPORTED
        } else {
            ContextCompat.RECEIVER_NOT_EXPORTED
        }
        return ContextCompat.registerReceiver(context, receiver, filter, flags)
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun createAppDetailsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createExactAlarmSettingsIntent(packageName: String): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            createAppDetailsIntent(packageName)
        }
    }

    fun createBatteryOptimizationSettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createSecuritySettingsIntent(): Intent =
        Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createNotificationPolicySettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createOverlaySettingsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createGesturesSettingsIntent(): Intent =
        Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * Resolves an [SmsManager] bound to [subscriptionId] for multi-SIM reply affinity
     * across Android 10–16 (`ARCHITECTURE.md §2.5`).
     */
    fun getSmsManager(
        context: Context,
        subscriptionId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID,
    ): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = requireNotNull(context.getSystemService(SmsManager::class.java)) {
                "SmsManager system service unavailable"
            }
            if (subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                base.createForSubscriptionId(subscriptionId)
            } else {
                base
            }
        } else {
            @Suppress("DEPRECATION")
            if (subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
            } else {
                SmsManager.getDefault()
            }
        }
    }
}
