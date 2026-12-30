package com.camnam.app.direct.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe `@Serializable` routes compiled strictly inside the `direct` flavor.
 * Omitted completely from `play` builds.
 */
@Serializable
data object SosDashboardRoute

@Serializable
data object SosCountdownRoute

@Serializable
data object SosActiveRoute

@Serializable
data object BatteryAlertsRoute
