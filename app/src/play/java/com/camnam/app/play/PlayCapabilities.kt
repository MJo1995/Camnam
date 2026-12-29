package com.camnam.app.play

import com.camnam.app.gateway.FlavorCapabilities
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlayCapabilities @Inject constructor() : FlavorCapabilities {
    override val isDirectFlavor: Boolean = false
    override val supportsSms: Boolean = false
    override val supportsCall: Boolean = false
    override val supportsLocation: Boolean = false
    override val supportsDeviceAdmin: Boolean = false
    override val supportsSimMonitor: Boolean = false
    override val supportsTrampoline: Boolean = false
    override val supportsPowerTrigger: Boolean = false
    override val supportsBatteryAlerts: Boolean = false
    override val supportsShizuku: Boolean = false
    override val runsPersistentWatchdog: Boolean = false
}
