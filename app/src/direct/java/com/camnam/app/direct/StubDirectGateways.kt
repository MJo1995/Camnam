package com.camnam.app.direct

import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Clean temporary direct-flavor gateway stubs remaining until T-23 replaces them.
 */
@Singleton
class StubDirectTrampolineLaunchGateway @Inject constructor() : TrampolineLaunchGateway {
    override suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult =
        TrampolineLaunchResult.FallbackNotificationPosted
}

@Singleton
class StubDirectRemoteGpsGateway @Inject constructor() : RemoteGpsGateway {
    override fun isAvailable(): Boolean = false
    override suspend fun ensureLocationEnabled(): RemoteGpsResult =
        RemoteGpsResult.PermissionUnavailable
}
