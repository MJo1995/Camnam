package com.camnam.app.gateway

import android.content.Context
import com.camnam.app.compat.SimFingerprint

/**
 * Flavor-agnostic contract for dynamic SIM subscription monitoring
 * via SubscriptionManager.OnSubscriptionsChangedListener and post-boot checks.
 */
interface SimMonitorGateway {
    fun startMonitoring(context: Context)
    fun stopMonitoring()
    suspend fun verifyActiveSims(): Boolean

    /**
     * Captures and persists the currently active SIM inventory as the trusted baseline
     * (`direct` flavor), or returns an empty list in flavors without SIM monitoring (`play`).
     */
    suspend fun trustCurrentSims(): List<SimFingerprint> = emptyList()
}
