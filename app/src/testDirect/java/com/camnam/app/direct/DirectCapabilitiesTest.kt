package com.camnam.app.direct

import com.camnam.app.gateway.CallDispatchResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectCapabilitiesTest {

    @Test
    fun directCapabilitiesEnablesAllDirectFeatures() {
        val caps = DirectCapabilities()
        assertTrue(caps.isDirectFlavor)
        assertTrue(caps.supportsSms)
        assertTrue(caps.supportsCall)
        assertTrue(caps.supportsLocation)
        assertTrue(caps.supportsDeviceAdmin)
        assertTrue(caps.supportsSimMonitor)
        assertTrue(caps.supportsTrampoline)
        assertTrue(caps.supportsPowerTrigger)
        assertTrue(caps.supportsBatteryAlerts)
        assertTrue(caps.supportsShizuku)
        assertTrue(caps.runsPersistentWatchdog)
    }

    @Test
    fun temporaryDirectStubsAreSafeNonThrowing() = runTest {
        val callStub = StubDirectCallDispatchGateway()
        assertEquals(CallDispatchResult.Simulated, callStub.placeEmergencyCall("+201000000000"))
    }
}
