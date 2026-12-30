package com.camnam.app.direct.navigation

import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.camnam.app.R
import com.camnam.app.ui.antitheft.BatteryAlertsScreen
import com.camnam.app.ui.antitheft.BatteryAlertsViewModel
import com.camnam.app.ui.navigation.CamNamRoute
import com.camnam.app.ui.navigation.FlavorNavContributor
import com.camnam.app.ui.navigation.MainShellNavActions
import com.camnam.app.ui.sos.SosActiveScreen
import com.camnam.app.ui.sos.SosCountdownScreen
import com.camnam.app.ui.sos.SosDashboardScreen
import com.camnam.app.ui.sos.SosViewModel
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
            val sosVm: SosViewModel = hiltViewModel()
            SosDashboardScreen(
                viewModel = sosVm,
                onOpenReadinessShield = actions.openReadinessShield,
                onOpenSafetyTimer = actions.openSafetyTimer,
                onOpenSosCountdown = { navigateToSosCountdown(navController) },
                onOpenSosActive = { navigateToSosActive(navController) },
            )
        }
        builder.composable<SosCountdownRoute> {
            val sosVm: SosViewModel = hiltViewModel()
            SosCountdownScreen(
                viewModel = sosVm,
                applyTopInset = !actions.hasAnyTopBanner(),
                onNavigateAway = { popIfCurrent<SosCountdownRoute>(navController) },
                onDismiss = { popIfCurrent<SosCountdownRoute>(navController) },
            )
        }
        builder.composable<SosActiveRoute> {
            val sosVm: SosViewModel = hiltViewModel()
            SosActiveScreen(
                viewModel = sosVm,
                applyTopInset = !actions.hasAnyTopBanner(),
                onNavigateAway = { popIfCurrent<SosActiveRoute>(navController) },
                onDismiss = { popIfCurrent<SosActiveRoute>(navController) },
            )
        }
        builder.composable<BatteryAlertsRoute> {
            val batteryVm: BatteryAlertsViewModel = hiltViewModel()
            BatteryAlertsScreen(
                viewModel = batteryVm,
                applyTopInset = !actions.hasAnyTopBanner(),
                onBack = { popIfCurrent<BatteryAlertsRoute>(navController) },
                onOpenReadinessShield = actions.openReadinessShield,
                onOpenSosContacts = {
                    navController.popBackStack<BatteryAlertsRoute>(inclusive = true)
                    if (!isThirdTabDestination(navController.currentBackStackEntry?.destination)) {
                        navigateToThirdTab(
                            navController = navController,
                            popUpToRoute = CamNamRoute.RecordDashboard,
                        )
                    }
                },
            )
        }
    }

    override fun navigateToThirdTab(
        navController: NavHostController,
        popUpToRoute: CamNamRoute,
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
        if (navController.currentBackStackEntry?.destination?.hasRoute<SosCountdownRoute>() == true) {
            return true
        }
        navController.navigate(SosCountdownRoute) {
            launchSingleTop = true
        }
        return true
    }

    override fun navigateToSosActive(navController: NavHostController): Boolean {
        val currentDest = navController.currentBackStackEntry?.destination
        if (currentDest?.hasRoute<SosActiveRoute>() == true) {
            return true
        }
        navController.navigate(SosActiveRoute) {
            if (currentDest?.hasRoute<SosCountdownRoute>() == true) {
                popUpTo<SosCountdownRoute> { inclusive = true }
            }
            launchSingleTop = true
        }
        return true
    }

    override fun isThirdTabDestination(destination: NavDestination?): Boolean =
        destination?.hasRoute<SosDashboardRoute>() == true

    override fun isSosCountdownDestination(destination: NavDestination?): Boolean =
        destination?.hasRoute<SosCountdownRoute>() == true

    override fun isSosActiveDestination(destination: NavDestination?): Boolean =
        destination?.hasRoute<SosActiveRoute>() == true

    private inline fun <reified T : Any> popIfCurrent(navController: NavHostController) {
        if (navController.currentBackStackEntry?.destination?.hasRoute<T>() == true) {
            navController.popBackStack()
        }
    }
}
