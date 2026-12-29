package com.camnam.app.gateway

import android.content.Context

/**
 * Flavor-agnostic contract for two-stage ACTION_BATTERY_LOW battery alert monitoring
 * (zero idle ACTION_BATTERY_CHANGED wakeups).
 */
interface BatteryAlertGateway {
    fun register(context: Context)
    fun unregister(context: Context)
}
