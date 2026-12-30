package com.camnam.app.play

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.gateway.BatteryAlertGateway
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.FlavorSafetyEffectGateway
import com.camnam.app.gateway.FullScreenIntentGateway
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NoOpSmsDispatchGateway @Inject constructor() : SmsDispatchGateway {
    override suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult = SmsDispatchResult.UnsupportedInFlavor

    override suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult = SmsDispatchResult.UnsupportedInFlavor
}

@Singleton
class NoOpCallDispatchGateway @Inject constructor(
    @ApplicationContext private val context: Context,
) : CallDispatchGateway {
    override suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean,
    ): CallDispatchResult {
        if (!isUserInitiatedTap || phoneNumber.isBlank()) {
            return CallDispatchResult.UnsupportedInFlavor
        }
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phoneNumber)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(dialIntent)
            CallDispatchResult.DialerOpened
        } catch (e: ActivityNotFoundException) {
            CallDispatchResult.Failed(e.message ?: "Dialer unavailable")
        }
    }
}

@Singleton
class NoOpDeviceAdminGateway @Inject constructor() : DeviceAdminGateway {
    override fun isAdminActive(): Boolean = false

    override suspend fun lockDeviceNow(): DeviceAdminResult =
        DeviceAdminResult.UnsupportedInFlavor

    override suspend fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult = DeviceAdminResult.UnsupportedInFlavor

    override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult =
        DeviceAdminResult.UnsupportedInFlavor

    override fun dismissRecoveryOverlay() = Unit

    override suspend fun abortIntruderCapture(sessionId: String?) = Unit
}

@Singleton
class NoOpSimMonitorGateway @Inject constructor() : SimMonitorGateway {
    override fun startMonitoring(context: Context) = Unit
    override fun stopMonitoring() = Unit
    override suspend fun verifyActiveSims(): Boolean = true
}

@Singleton
class NoOpTrampolineLaunchGateway @Inject constructor() : TrampolineLaunchGateway {
    override suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult =
        TrampolineLaunchResult.FallbackNotificationPosted

    override suspend fun launchRecordingFromLockScreen(
        sessionId: String,
        lensFacing: com.camnam.app.coordinator.CameraLens,
        audioEnabled: Boolean,
        torchEnabled: Boolean,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor

    override suspend fun launchSosTrackingFromLockScreen(
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor

    override suspend fun launchAntiTheftTrackingFromLockScreen(
        senderNumber: String,
        subscriptionId: Int,
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): TrampolineLaunchResult = TrampolineLaunchResult.UnsupportedInFlavor
}

@Singleton
class NoOpBatteryAlertGateway @Inject constructor() : BatteryAlertGateway {
    override fun register(context: Context) = Unit
    override fun unregister(context: Context) = Unit
}

@Singleton
class NoOpRemoteGpsGateway @Inject constructor() : RemoteGpsGateway {
    override fun isAvailable(): Boolean = false
    override suspend fun ensureLocationEnabled(): RemoteGpsResult =
        RemoteGpsResult.UnsupportedInFlavor
}

@Singleton
class NoOpFlavorSafetyEffectGateway @Inject constructor() : FlavorSafetyEffectGateway {
    override suspend fun execute(effect: SafetyEffect) = Unit
}

/**
 * Play-flavor strict no-op: never calls `setFullScreenIntent(...)` so `play` flavor remains
 * 100% free of `USE_FULL_SCREEN_INTENT` and FSI API calls.
 */
@Singleton
class NoOpFullScreenIntentGateway @Inject constructor() : FullScreenIntentGateway {
    override fun attachFullScreenIntentIfSupported(
        builder: NotificationCompat.Builder,
        fullScreenIntent: PendingIntent,
        highPriority: Boolean,
    ): Boolean = false
}
