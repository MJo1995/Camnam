package com.camnam.app.direct

import com.camnam.app.gateway.FlavorCapabilities
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DirectCapabilities @Inject constructor() : FlavorCapabilities {
    override val isDirectFlavor: Boolean = true
    override val supportsSms: Boolean = true
    override val supportsCall: Boolean = true
    override val supportsLocation: Boolean = true
    override val supportsDeviceAdmin: Boolean = true
    override val supportsSimMonitor: Boolean = true
    override val supportsTrampoline: Boolean = true
    override val supportsPowerTrigger: Boolean = true
    override val supportsBatteryAlerts: Boolean = true
    override val supportsShizuku: Boolean = true
    override val runsPersistentWatchdog: Boolean = true
}
