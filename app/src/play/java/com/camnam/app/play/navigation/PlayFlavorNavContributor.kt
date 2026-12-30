package com.camnam.app.play.navigation

import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import com.camnam.app.R
import com.camnam.app.ui.navigation.CamNamRoute
import com.camnam.app.ui.navigation.FlavorNavContributor
import com.camnam.app.ui.navigation.MainShellNavActions
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `play` flavor implementation of [FlavorNavContributor].
 * Promotes shared `S07` Safety Timer to Tab 3 and registers ZERO restricted routes.
 */
@Singleton
class PlayFlavorNavContributor @Inject constructor() : FlavorNavContributor {

    override val thirdTabRoute: Any = CamNamRoute.SafetyTimer
    override val thirdTabLabelResId: Int = R.string.nav_tab_timer
    override val thirdTabIsSos: Boolean = false
    override val batteryAlertsRoute: Any? = null
    override val sosCountdownRoute: Any? = null
    override val sosActiveRoute: Any? = null

    override fun registerFlavorRoutes(
        builder: NavGraphBuilder,
        navController: NavHostController,
        actions: MainShellNavActions,
    ) {
        // Intentionally empty: S06 and S09 are completely omitted in Play builds.
    }

    override fun navigateToThirdTab(
        navController: NavHostController,
        popUpToRoute: CamNamRoute,
    ) {
        navController.navigate(CamNamRoute.SafetyTimer) {
            popUpTo(popUpToRoute) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    override fun isThirdTabDestination(destination: NavDestination?): Boolean =
        destination?.hasRoute<CamNamRoute.SafetyTimer>() == true
}
