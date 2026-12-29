package com.camnam.app.compat

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Platform-only `LocationManager` compatibility adapter (zero GMS / Play Services).
 * - API 31–36: Races `FUSED_PROVIDER` + `GPS_PROVIDER` via `getCurrentLocation`.
 * - API 30: Races `GPS_PROVIDER` + `NETWORK_PROVIDER` via `getCurrentLocation`.
 * - API 29: Races `GPS_PROVIDER` + `NETWORK_PROVIDER` via one-shot `requestLocationUpdates`.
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

    /**
     * Requests a single fresh fix from [provider] with cancellation cleanup.
     * Caller must verify location permissions and flavor capabilities beforehand.
     */
    @SuppressLint("MissingPermission")
    fun requestSingleLocationFix(
        locationManager: LocationManager,
        provider: String,
        cancellationSignal: CancellationSignal,
        executor: Executor,
        onResult: (Location?) -> Unit,
    ) {
        if (cancellationSignal.isCanceled) {
            onResult(null)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                locationManager.getCurrentLocation(provider, cancellationSignal, executor) { loc ->
                    onResult(loc)
                }
            } catch (_: SecurityException) {
                onResult(null)
            } catch (_: IllegalArgumentException) {
                onResult(null)
            }
            return
        }

        val completed = AtomicBoolean(false)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (completed.compareAndSet(false, true)) {
                    runCatching { locationManager.removeUpdates(this) }
                    executor.execute { onResult(location) }
                }
            }

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) {
                if (completed.compareAndSet(false, true)) {
                    runCatching { locationManager.removeUpdates(this) }
                    executor.execute { onResult(null) }
                }
            }
        }

        cancellationSignal.setOnCancelListener {
            if (completed.compareAndSet(false, true)) {
                runCatching { locationManager.removeUpdates(listener) }
            }
        }

        try {
            locationManager.requestLocationUpdates(
                provider,
                0L,
                0f,
                listener,
                Looper.getMainLooper(),
            )
        } catch (_: SecurityException) {
            if (completed.compareAndSet(false, true)) {
                executor.execute { onResult(null) }
            }
        } catch (_: IllegalArgumentException) {
            if (completed.compareAndSet(false, true)) {
                executor.execute { onResult(null) }
            }
        }
    }
}
