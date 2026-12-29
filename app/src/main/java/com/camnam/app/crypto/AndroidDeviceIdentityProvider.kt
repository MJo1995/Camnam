package com.camnam.app.crypto

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android implementation of [DeviceIdentityProvider] reading `Settings.Secure.ANDROID_ID`
 * and `context.packageName` for deterministic offline device code generation.
 */
@Singleton
class AndroidDeviceIdentityProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : DeviceIdentityProvider {

    @SuppressLint("HardwareIds")
    override fun getDeviceIdentitySeed(): DeviceIdentitySeed {
        val rawId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        ).orEmpty().ifBlank { "fallback-unknown-device" }
        return DeviceIdentitySeed(
            packageName = context.packageName,
            rawDeviceId = rawId,
        )
    }
}
