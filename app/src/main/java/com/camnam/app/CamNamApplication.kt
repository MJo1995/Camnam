package com.camnam.app

import android.app.Application
import com.camnam.app.compat.StrictModeCompat
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class CamNamApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictModeCompat.enableDebugPolicies()
        }
    }
}
