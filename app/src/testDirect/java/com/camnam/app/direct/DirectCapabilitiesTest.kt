package com.camnam.app.direct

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
}
