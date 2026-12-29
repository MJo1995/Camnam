package com.camnam.app.gateway

import android.content.Context

/**
 * Flavor-agnostic contract for dynamic SIM subscription monitoring
 * via SubscriptionManager.OnSubscriptionsChangedListener and post-boot checks.
 */
interface SimMonitorGateway {
    fun startMonitoring(context: Context)
    fun stopMonitoring()
    suspend fun verifyActiveSims(): Boolean
}
