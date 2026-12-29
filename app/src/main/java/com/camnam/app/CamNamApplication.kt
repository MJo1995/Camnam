package com.camnam.app

import android.app.Application
import com.camnam.app.compat.StrictModeCompat
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.gateway.FlavorGatewaySet
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CamNamApplication : Application() {

    @Inject
    lateinit var flavorGateways: FlavorGatewaySet

    @Inject
    lateinit var vaultAuthGate: VaultAuthGate

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictModeCompat.enableDebugPolicies()
        }
        vaultAuthGate.attachProcessLifecycle()
    }
}
