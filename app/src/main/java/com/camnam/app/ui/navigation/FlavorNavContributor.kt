package com.camnam.app.ui.navigation

import androidx.navigation.NavDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController

/**
 * Shared navigation callbacks handed to flavor-contributed destinations so `src/direct`
 * screens can navigate back into `src/main` routes without duplicating graph logic.
 */
data class MainShellNavActions(
    val navigateBack: () -> Unit,
    val openSafetyTimer: () -> Unit,
    val openBatteryAlerts: () -> Unit,
    val openSosCountdown: () -> Unit,
    val openSosActive: () -> Unit,
    val openReadinessShield: () -> Unit,
    val openSafeSimulation: () -> Unit,
    val openSettings: () -> Unit,
    val hasAnyTopBanner: () -> Boolean = { false },
)

/**
 * Compile-time navigation extension contract implemented separately in `src/direct` and `src/play`.
 *
 * Keeps `src/main` completely free of `com.camnam.app.direct.*` imports while allowing
 * `direct`-only destinations (`S06` SOS Dashboard/Countdown/Active, `S09` Battery Alerts)
 * to plug cleanly into `NavHost` and completely vanish from `play`.
 */
interface FlavorNavContributor {
    val thirdTabRoute: Any
    val thirdTabLabelResId: Int
    val thirdTabIsSos: Boolean
    val batteryAlertsRoute: Any?
    val sosCountdownRoute: Any?
    val sosActiveRoute: Any?

    fun registerFlavorRoutes(
        builder: NavGraphBuilder,
        navController: NavHostController,
        actions: MainShellNavActions,
    )

    fun navigateToThirdTab(
        navController: NavHostController,
        popUpToRoute: CamNamRoute,
    )

    fun navigateToBatteryAlerts(navController: NavHostController): Boolean = false

    fun navigateToSosCountdown(navController: NavHostController): Boolean = false

    fun navigateToSosActive(navController: NavHostController): Boolean = false

    fun isThirdTabDestination(destination: NavDestination?): Boolean

    fun isSosCountdownDestination(destination: NavDestination?): Boolean = false

    fun isSosActiveDestination(destination: NavDestination?): Boolean = false
}
