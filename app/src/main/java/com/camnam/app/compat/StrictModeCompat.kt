package com.camnam.app.compat

import android.os.Build
import android.os.StrictMode

/**
 * Encapsulates API-versioned debug StrictMode configuration, including
 * Android 12+ unsafe intent detection and Android 16 (API 36) blocked
 * Background Activity Launch (BAL) detection.
 */
object StrictModeCompat {

    fun enableDebugPolicies() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build()
        )

        val vmPolicyBuilder = StrictMode.VmPolicy.Builder()
            .detectActivityLeaks()
            .detectLeakedClosableObjects()
            .detectLeakedRegistrationObjects()
            .detectFileUriExposure()
            .penaltyLog()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            vmPolicyBuilder.detectUnsafeIntentLaunch()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            vmPolicyBuilder.detectBlockedBackgroundActivityLaunch()
        }

        StrictMode.setVmPolicy(vmPolicyBuilder.build())
    }
}
