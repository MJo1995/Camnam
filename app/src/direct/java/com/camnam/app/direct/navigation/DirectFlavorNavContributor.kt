package com.camnam.app.direct.navigation

import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.camnam.app.R
import com.camnam.app.ui.navigation.CamNamRoutePlaceholder
import com.camnam.app.ui.navigation.FlavorNavContributor
import com.camnam.app.ui.navigation.MainShellNavActions
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `direct` flavor implementation of [FlavorNavContributor] exposing Tab 3 (`S06` SOS)
 * and registering `S06` (`SosDashboard`, `SosCountdown`, `SosActive`) and `S09` (`BatteryAlerts`).
 */
@Singleton
class DirectFlavorNavContributor @Inject constructor() : FlavorNavContributor {

    override val thirdTabRoute: Any = SosDashboardRoute
    override val thirdTabLabelResId: Int = R.string.nav_tab_sos
    override val thirdTabIsSos: Boolean = true
    override val batteryAlertsRoute: Any = BatteryAlertsRoute
    override val sosCountdownRoute: Any = SosCountdownRoute
    override val sosActiveRoute: Any = SosActiveRoute

    override fun registerFlavorRoutes(
        builder: NavGraphBuilder,
        navController: NavHostController,
        actions: MainShellNavActions,
    ) {
        builder.composable<SosDashboardRoute> {
            CamNamRoutePlaceholder(
                titleResId = R.string.screen_title_sos,
                subtitleResId = R.string.shell_module_ready_subtitle,
                showTopBar = false,
            )
        }
        builder.composable<SosCountdownRoute> {
            CamNamRoutePlaceholder(
                titleResId = R.string.screen_title_sos_countdown,
                subtitleResId = R.string.shell_module_ready_subtitle,
                showTopBar = true,
                showBackButton = true,
                onBack = actions.navigateBack,
            )
        }
        builder.composable<SosActiveRoute> {
            CamNamRoutePlaceholder(
                titleResId = R.string.screen_title_sos_active,
                subtitleResId = R.string.shell_module_ready_subtitle,
                showTopBar = true,
                showBackButton = true,
                onBack = actions.navigateBack,
            )
        }
        builder.composable<BatteryAlertsRoute> {
            CamNamRoutePlaceholder(
                titleResId = R.string.screen_title_battery_alerts,
                subtitleResId = R.string.shell_module_ready_subtitle,
                showTopBar = true,
                showBackButton = true,
                onBack = actions.navigateBack,
            )
        }
    }

    override fun navigateToThirdTab(
        navController: NavHostController,
        popUpToRoute: com.camnam.app.ui.navigation.CamNamRoute,
    ) {
        navController.navigate(SosDashboardRoute) {
            popUpTo(popUpToRoute) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    override fun navigateToBatteryAlerts(navController: NavHostController): Boolean {
        navController.navigate(BatteryAlertsRoute) {
            launchSingleTop = true
        }
        return true
    }

    override fun navigateToSosCountdown(navController: NavHostController): Boolean {
        navController.navigate(SosCountdownRoute) {
            launchSingleTop = true
        }
        return true
    }

    override fun navigateToSosActive(navController: NavHostController): Boolean {
        navController.navigate(SosActiveRoute) {
            launchSingleTop = true
        }
        return true
    }

    override fun isThirdTabDestination(destination: NavDestination?): Boolean =
        destination?.hasRoute<SosDashboardRoute>() == true
}
