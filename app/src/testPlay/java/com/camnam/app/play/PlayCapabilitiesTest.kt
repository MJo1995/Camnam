package com.camnam.app.play

import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.SmsDispatchResult
import com.camnam.app.gateway.TrampolineLaunchResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlayCapabilitiesTest {

    @Test
    fun playCapabilitiesDisablesAllRestrictedFeatures() {
        val caps = PlayCapabilities()
        assertFalse(caps.isDirectFlavor)
        assertFalse(caps.supportsSms)
        assertFalse(caps.supportsCall)
        assertFalse(caps.supportsLocation)
        assertFalse(caps.supportsDeviceAdmin)
        assertFalse(caps.supportsSimMonitor)
        assertFalse(caps.supportsTrampoline)
        assertFalse(caps.supportsPowerTrigger)
        assertFalse(caps.supportsBatteryAlerts)
        assertFalse(caps.supportsShizuku)
        assertFalse(caps.runsPersistentWatchdog)
    }

    @Test
    fun playNoOpGatewaysReturnUnsupportedOrSafeFallback() = runTest {
        assertEquals(
            SmsDispatchResult.UnsupportedInFlavor,
            NoOpSmsDispatchGateway().sendAlertPair("+201000000000", "SOS", "30.0,31.0"),
        )
        assertFalse(NoOpDeviceAdminGateway().isAdminActive())
        assertEquals(
            DeviceAdminResult.UnsupportedInFlavor,
            NoOpDeviceAdminGateway().lockDeviceNow(),
        )
        assertEquals(
            TrampolineLaunchResult.FallbackNotificationPosted,
            NoOpTrampolineLaunchGateway().launchFromLockScreen("token-1"),
        )
        assertFalse(NoOpRemoteGpsGateway().isAvailable())
        assertEquals(
            RemoteGpsResult.UnsupportedInFlavor,
            NoOpRemoteGpsGateway().ensureLocationEnabled(),
        )
    }
}
