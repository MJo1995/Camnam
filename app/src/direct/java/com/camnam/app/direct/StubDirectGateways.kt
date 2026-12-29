package com.camnam.app.direct

import android.content.Context
import com.camnam.app.gateway.BatteryAlertGateway
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Clean temporary direct-flavor gateway stubs bound during Phase 1–2.
 * Each binding is replaced one-by-one by its real Phase 3 implementation (T-18 through T-23).
 */
@Singleton
class StubDirectSmsDispatchGateway @Inject constructor() : SmsDispatchGateway {
    override suspend fun sendAlertPair(
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult = SmsDispatchResult.Simulated

    override suspend fun sendSingle(
        recipient: String,
        body: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult = SmsDispatchResult.Simulated
}

@Singleton
class StubDirectCallDispatchGateway @Inject constructor() : CallDispatchGateway {
    override suspend fun placeEmergencyCall(
        phoneNumber: String,
        isUserInitiatedTap: Boolean,
    ): CallDispatchResult = CallDispatchResult.Simulated
}

@Singleton
class StubDirectDeviceAdminGateway @Inject constructor() : DeviceAdminGateway {
    override fun isAdminActive(): Boolean = false

    override suspend fun lockDeviceNow(): DeviceAdminResult = DeviceAdminResult.NotActive

    override suspend fun launchRecoveryOverlay(
        message: String,
        callbackNumber: String?,
    ): DeviceAdminResult = DeviceAdminResult.Simulated

    override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult =
        DeviceAdminResult.Simulated
}

@Singleton
class StubDirectSimMonitorGateway @Inject constructor() : SimMonitorGateway {
    override fun startMonitoring(context: Context) = Unit
    override fun stopMonitoring() = Unit
    override suspend fun verifyActiveSims(): Boolean = true
}

@Singleton
class StubDirectTrampolineLaunchGateway @Inject constructor() : TrampolineLaunchGateway {
    override suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult =
        TrampolineLaunchResult.FallbackNotificationPosted
}

@Singleton
class StubDirectBatteryAlertGateway @Inject constructor() : BatteryAlertGateway {
    override fun register(context: Context) = Unit
    override fun unregister(context: Context) = Unit
}

@Singleton
class StubDirectRemoteGpsGateway @Inject constructor() : RemoteGpsGateway {
    override fun isAvailable(): Boolean = false
    override suspend fun ensureLocationEnabled(): RemoteGpsResult =
        RemoteGpsResult.PermissionUnavailable
}
