package com.camnam.app.compat

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationManager
import android.os.Build

/**
 * Platform-only `LocationManager` compatibility adapter (zero GMS / Play Services).
 * - API 31–36: Races `FUSED_PROVIDER` + `GPS_PROVIDER`.
 * - API 29–30: Races `GPS_PROVIDER` + `NETWORK_PROVIDER`.
 */
object LocationCompat {

    const val PROVIDER_FUSED = "fused"
    const val PROVIDER_GPS = "gps"
    const val PROVIDER_NETWORK = "network"

    fun preferredRaceProviders(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (CompatLayer.supportsFusedLocationProvider(sdkInt)) {
            listOf(PROVIDER_FUSED, PROVIDER_GPS)
        } else {
            listOf(PROVIDER_GPS, PROVIDER_NETWORK)
        }

    fun availableRaceProviders(
        locationManager: LocationManager,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> {
        val allProviders = runCatching { locationManager.allProviders }.getOrDefault(emptyList())
        return preferredRaceProviders(sdkInt).filter { provider ->
            provider in allProviders && runCatching {
                locationManager.isProviderEnabled(provider)
            }.getOrDefault(false)
        }
    }

    @SuppressLint("MissingPermission")
    fun getLastKnownLocationSafe(
        locationManager: LocationManager,
        provider: String,
    ): Location? = runCatching {
        locationManager.getLastKnownLocation(provider)
    }.getOrNull()
}
