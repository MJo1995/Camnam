package com.camnam.app.gateway

/**
 * Compile-time flavor capability contract queried by shared engines and UI screens
 * to gate direct-only features cleanly without dead placeholders in Play builds.
 */
interface FlavorCapabilities {
    val isDirectFlavor: Boolean
    val supportsSms: Boolean
    val supportsCall: Boolean
    val supportsLocation: Boolean
    val supportsDeviceAdmin: Boolean
    val supportsSimMonitor: Boolean
    val supportsTrampoline: Boolean
    val supportsPowerTrigger: Boolean
    val supportsBatteryAlerts: Boolean
    val supportsShizuku: Boolean
    val runsPersistentWatchdog: Boolean
}
