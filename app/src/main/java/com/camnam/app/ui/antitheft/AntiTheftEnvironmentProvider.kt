package com.camnam.app.ui.antitheft

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.camnam.app.gateway.SimMonitorGateway
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Platform environment bridge for `S08` Anti-Theft Control Center so [AntiTheftViewModel]
 * remains unit-testable on pure JVM with zero `Context` references.
 */
interface AntiTheftEnvironmentProvider {
    /**
     * Reads current charger connection state via a one-shot sticky `ACTION_BATTERY_CHANGED`
     * query (never registers a persistent live receiver).
     */
    fun isDevicePluggedIn(): Boolean

    /** Starts dynamic `SubscriptionManager.OnSubscriptionsChangedListener` monitoring (`direct`). */
    fun startSimMonitoring()

    /** Stops dynamic SIM subscription monitoring (`direct`). */
    fun stopSimMonitoring()
}

@Singleton
class AndroidAntiTheftEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val simMonitorGateway: SimMonitorGateway,
) : AntiTheftEnvironmentProvider {

    override fun isDevicePluggedIn(): Boolean {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }

    override fun startSimMonitoring() {
        runCatching { simMonitorGateway.startMonitoring(context) }
    }

    override fun stopSimMonitoring() {
        runCatching { simMonitorGateway.stopMonitoring() }
    }
}
