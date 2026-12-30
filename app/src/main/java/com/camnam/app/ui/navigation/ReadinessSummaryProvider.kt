package com.camnam.app.ui.navigation

import com.camnam.app.data.ConfigPreferences
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.readiness.ReadinessEnvironmentProvider
import com.camnam.app.ui.readiness.ReadinessPolicy
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides a single-source traffic-light readiness badge level for the global Top App Bar pill.
 * Delegates all OS evaluation to [ReadinessEnvironmentProvider] + [ReadinessPolicy] with zero disk I/O.
 */
fun interface ReadinessSummaryProvider {
    fun evaluateBaselineReadiness(): ReadinessBadgeLevel

    fun evaluateReadiness(configPrefs: ConfigPreferences): ReadinessBadgeLevel =
        evaluateBaselineReadiness()
}

@Singleton
class AndroidReadinessSummaryProvider @Inject constructor(
    private val environmentProvider: ReadinessEnvironmentProvider,
    private val capabilities: FlavorCapabilities,
) : ReadinessSummaryProvider {

    override fun evaluateBaselineReadiness(): ReadinessBadgeLevel =
        evaluateReadiness(ConfigPreferences())

    override fun evaluateReadiness(configPrefs: ConfigPreferences): ReadinessBadgeLevel {
        val snapshot = environmentProvider.captureSnapshot()
        return ReadinessPolicy.evaluate(
            snapshot = snapshot,
            capabilities = capabilities,
            config = configPrefs,
        ).badgeLevel
    }
}
