package com.camnam.app.ui.navigation

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Emergency
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.camnam.app.R
import com.camnam.app.ui.alarm.ChargerAlarmActivity
import com.camnam.app.ui.antitheft.AntiTheftScreen
import com.camnam.app.ui.antitheft.AntiTheftViewModel
import com.camnam.app.ui.components.SecureFlagEffect
import com.camnam.app.ui.onboarding.LicenseActivationScreen
import com.camnam.app.ui.onboarding.OnboardingLicenseViewModel
import com.camnam.app.ui.onboarding.OnboardingScreen
import com.camnam.app.ui.onboarding.VaultPinSetupScreen
import com.camnam.app.ui.onboarding.VaultPinSetupViewModel
import com.camnam.app.ui.readiness.ReadinessShieldScreen
import com.camnam.app.ui.readiness.ReadinessViewModel
import com.camnam.app.ui.record.RecordDashboardScreen
import com.camnam.app.ui.record.RecordDashboardViewModel
import com.camnam.app.ui.simulation.SafeSimulationScreen
import com.camnam.app.ui.simulation.SafeSimulationViewModel
import com.camnam.app.ui.settings.SettingsScreen
import com.camnam.app.ui.settings.SettingsViewModel
import com.camnam.app.ui.timer.SafetyTimerScreen
import com.camnam.app.ui.timer.SafetyTimerViewModel
import com.camnam.app.ui.vault.VaultPlayerScreen
import com.camnam.app.ui.vault.VaultPlayerViewModel
import com.camnam.app.ui.vault.VaultScreen
import com.camnam.app.ui.vault.VaultViewModel
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.tabularNumbers
import kotlinx.coroutines.delay

/**
 * Single-activity Navigation Shell (`docs/UI_UX_SPEC.md §2, §5`) hosting:
 * - Pinned global Safe Simulation amber banner (non-dismissible while active)
 * - Active `SafetyState` & parallel `SafetyTimer` / localized Health Notice banners
 * - Adaptive 4-tab `NavigationBar` (`< 600dp`) / scrollable `NavigationRail` (`>= 600dp`)
 * - Shared top-level Top App Bar with Readiness Shield Pill (`S10`) and Settings (`S12`)
 * - Single stable `NavHost` slot across onboarding and main shell transitions
 * - Plug-in `FlavorNavContributor` routes (`S06`, `S09` in `direct`; omitted completely in `play`)
 */
@Composable
fun MainShell(
    viewModel: MainShellViewModel,
    onSelectLanguage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val startGate = uiState.startGate

    if (startGate !is StartGateState.Ready) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(CamNamColors.SurfaceBase)
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(color = CamNamColors.Primary)
        }
        return
    }

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val contributor = viewModel.flavorNavContributor

    val isInitialOnboardingRoute = remember(backStackEntry, startGate.startRoute) {
        if (currentDestination == null) {
            startGate.startRoute != CamNamRoute.RecordDashboard
        } else {
            when {
                currentDestination.hasRoute<CamNamRoute.Onboarding>() -> true
                currentDestination.hasRoute<CamNamRoute.LicenseActivation>() -> {
                    val args = runCatching {
                        backStackEntry?.toRoute<CamNamRoute.LicenseActivation>()
                    }.getOrNull()
                    args?.fromSettings == false
                }
                currentDestination.hasRoute<CamNamRoute.VaultPinSetup>() -> {
                    val args = runCatching {
                        backStackEntry?.toRoute<CamNamRoute.VaultPinSetup>()
                    }.getOrNull()
                    args?.isChangeFlow == false
                }
                else -> false
            }
        }
    }

    val isTopLevelTab = remember(currentDestination, contributor) {
        currentDestination != null && (
            currentDestination.hasRoute<CamNamRoute.RecordDashboard>() ||
                currentDestination.hasRoute<CamNamRoute.Vault>() ||
                contributor.isThirdTabDestination(currentDestination) ||
                currentDestination.hasRoute<CamNamRoute.AntiTheftCenter>()
            )
    }

    val topBarTitle = resolveTopBarTitle(
        currentDestination = currentDestination,
        contributor = contributor,
        neutralAppTitle = uiState.neutralAppTitle,
    )

    val hasAnyTopBannerState = remember { androidx.compose.runtime.mutableStateOf(false) }

    val actions = remember(navController, contributor) {
        MainShellNavActions(
            navigateBack = { navController.popBackStack() },
            openSafetyTimer = {
                if (!contributor.thirdTabIsSos) {
                    contributor.navigateToThirdTab(
                        navController = navController,
                        popUpToRoute = CamNamRoute.RecordDashboard,
                    )
                } else {
                    navController.navigate(CamNamRoute.SafetyTimer) { launchSingleTop = true }
                }
            },
            openBatteryAlerts = { contributor.navigateToBatteryAlerts(navController) },
            openSosCountdown = { contributor.navigateToSosCountdown(navController) },
            openSosActive = { contributor.navigateToSosActive(navController) },
            openReadinessShield = {
                navController.navigate(CamNamRoute.ReadinessShield) { launchSingleTop = true }
            },
            openSafeSimulation = {
                navController.navigate(CamNamRoute.SafeSimulation) { launchSingleTop = true }
            },
            openSettings = {
                navController.navigate(CamNamRoute.Settings) { launchSingleTop = true }
            },
            hasAnyTopBanner = { hasAnyTopBannerState.value },
        )
    }

    val tabIds = remember(uiState.isDirectFlavor) {
        MainShellPolicy.resolveTopLevelTabIds(uiState.isDirectFlavor)
    }

    val onTabSelected: (MainNavTabId) -> Unit = { tabId ->
        when (tabId) {
            MainNavTabId.RECORD -> navController.navigate(CamNamRoute.RecordDashboard) {
                popUpTo(CamNamRoute.RecordDashboard) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            MainNavTabId.VAULT -> navController.navigate(CamNamRoute.Vault) {
                popUpTo(CamNamRoute.RecordDashboard) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            MainNavTabId.SOS, MainNavTabId.TIMER -> contributor.navigateToThirdTab(
                navController = navController,
                popUpToRoute = CamNamRoute.RecordDashboard,
            )
            MainNavTabId.PROTECT -> navController.navigate(CamNamRoute.AntiTheftCenter) {
                popUpTo(CamNamRoute.RecordDashboard) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    var lastRouteWasSecure by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(
            startGate.startRoute is CamNamRoute.VaultPinSetup ||
                startGate.startRoute is CamNamRoute.Vault ||
                startGate.startRoute is CamNamRoute.VaultPlayer,
        )
    }
    val currentIsSecure = if (currentDestination != null) {
        currentDestination.hasRoute<CamNamRoute.VaultPinSetup>() ||
            currentDestination.hasRoute<CamNamRoute.Vault>() ||
            currentDestination.hasRoute<CamNamRoute.VaultPlayer>()
    } else {
        lastRouteWasSecure
    }
    LaunchedEffect(currentDestination) {
        if (currentDestination != null) {
            lastRouteWasSecure = currentIsSecure
        }
    }
    SecureFlagEffect(enabled = currentIsSecure)

    val onSafetyTimerRoute = currentDestination?.hasRoute<CamNamRoute.SafetyTimer>() == true
    val hideStaleTimerOnS07 = onSafetyTimerRoute &&
        uiState.banners.healthNotice is HealthNoticeBanner.StaleSafetyTimerMissed
    val showHealthNoticeBanner = remember(currentDestination, startGate.startRoute, hideStaleTimerOnS07) {
        if (hideStaleTimerOnS07) {
            false
        } else if (currentDestination == null) {
            startGate.startRoute != CamNamRoute.RecordDashboard
        } else {
            !currentDestination.hasRoute<CamNamRoute.RecordDashboard>()
        }
    }
    val isRemoteWipeActive = uiState.banners.safetyBanner is ActiveSafetyBanner.RemoteWipe
    val showShellChrome = !isInitialOnboardingRoute
    val showTopChrome = showShellChrome && isTopLevelTab

    val hideDuplicateSafetyBanner = when (uiState.banners.safetyBanner) {
        is ActiveSafetyBanner.SosCountdown -> contributor.isSosCountdownDestination(currentDestination)
        is ActiveSafetyBanner.SosActive -> contributor.isSosActiveDestination(currentDestination)
        ActiveSafetyBanner.SafetyTimerAlarm -> onSafetyTimerRoute
        else -> false
    }
    val showSafetyBanner = !hideDuplicateSafetyBanner
    val showTimerBanner = !onSafetyTimerRoute

    val hasAnyTopBanner = showShellChrome && (
        uiState.banners.showSimulationBanner ||
            (showSafetyBanner && uiState.banners.safetyBanner != null) ||
            (showTimerBanner && uiState.banners.timerBanner != null) ||
            (showHealthNoticeBanner && uiState.banners.healthNotice != null)
        )
    androidx.compose.runtime.SideEffect {
        hasAnyTopBannerState.value = hasAnyTopBanner
    }

    LaunchedEffect(viewModel, navController, contributor) {
        viewModel.oneShotEvents.collect { event ->
            when (event) {
                MainShellOneShotEvent.OpenRecordDashboard -> {
                    onTabSelected(MainNavTabId.RECORD)
                }
                MainShellOneShotEvent.OpenSosDashboard -> {
                    if (contributor.thirdTabIsSos) {
                        onTabSelected(MainNavTabId.SOS)
                    }
                }
            }
        }
    }

    // Edge-triggered auto-open of SOS modals on newly entered session IDs (zero-op in play).
    var lastAutoOpenedCountdownSessionId by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    var lastAutoOpenedActiveSessionId by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    LaunchedEffect(showShellChrome, uiState.activeSosCountdownSessionId) {
        val sessionId = uiState.activeSosCountdownSessionId
        if (sessionId == null) {
            lastAutoOpenedCountdownSessionId = null
        } else if (showShellChrome && sessionId != lastAutoOpenedCountdownSessionId) {
            lastAutoOpenedCountdownSessionId = sessionId
            actions.openSosCountdown()
        }
    }
    LaunchedEffect(showShellChrome, uiState.activeSosActiveSessionId) {
        val sessionId = uiState.activeSosActiveSessionId
        if (sessionId == null) {
            lastAutoOpenedActiveSessionId = null
        } else if (showShellChrome && sessionId != lastAutoOpenedActiveSessionId) {
            lastAutoOpenedActiveSessionId = sessionId
            actions.openSosActive()
        }
    }

    val context = LocalContext.current
    val openChargerAlarmOverlay: () -> Unit = remember(context) {
        {
            val intent = Intent(context, ChargerAlarmActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { context.startActivity(intent) }
        }
    }
    val shellLifecycleOwner = LocalLifecycleOwner.current
    var lastAutoOpenedChargerAlarmElapsedMs by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf<Long?>(null)
    }
    LaunchedEffect(showShellChrome, uiState.activeChargerAlarmTriggeredAtElapsedMs, shellLifecycleOwner) {
        val triggeredAt = uiState.activeChargerAlarmTriggeredAtElapsedMs
        if (triggeredAt == null) {
            lastAutoOpenedChargerAlarmElapsedMs = null
        } else if (showShellChrome && triggeredAt != lastAutoOpenedChargerAlarmElapsedMs) {
            shellLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (triggeredAt != lastAutoOpenedChargerAlarmElapsedMs) {
                    lastAutoOpenedChargerAlarmElapsedMs = triggeredAt
                    openChargerAlarmOverlay()
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(CamNamColors.SurfaceBase),
    ) {
        val useRail = maxWidth >= CamNamSpacing.AdaptiveRailBreakpoint

        Column(modifier = Modifier.fillMaxSize()) {
            if (showShellChrome) {
                GlobalPinnedBanners(
                    banners = uiState.banners,
                    applyTopInset = true,
                    showSafetyBanner = showSafetyBanner,
                    showTimerBanner = showTimerBanner,
                    showHealthNoticeBanner = showHealthNoticeBanner,
                    currentElapsedMsProvider = viewModel::currentElapsedMs,
                    onOpenSafeSimulation = actions.openSafeSimulation,
                    onOpenSafetyTimer = actions.openSafetyTimer,
                    onOpenSosCountdown = actions.openSosCountdown,
                    onOpenSosActive = actions.openSosActive,
                    onOpenChargerAlarm = openChargerAlarmOverlay,
                    onStopRecording = viewModel::stopStealthRecording,
                    onCancelSosCountdown = viewModel::cancelSosCountdown,
                    onSafeStop = viewModel::triggerSafeStop,
                    onStopManualSiren = viewModel::stopManualSiren,
                    onConfirmTimerSafe = viewModel::confirmSafetyTimerSafe,
                    onDismissHealthNotice = viewModel::dismissHealthNotice,
                )
            }

            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (useRail && showTopChrome) {
                    CamNamNavigationRail(
                        tabIds = tabIds,
                        currentDestination = currentDestination,
                        contributor = contributor,
                        applyTopInset = !hasAnyTopBanner,
                        onTabSelected = onTabSelected,
                    )
                }

                Scaffold(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    containerColor = CamNamColors.SurfaceBase,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = {
                        if (showTopChrome) {
                            MainTopAppBar(
                                title = topBarTitle,
                                readinessLevel = uiState.readinessLevel,
                                applyTopInset = !hasAnyTopBanner,
                                onReadinessClick = actions.openReadinessShield,
                                onSettingsClick = actions.openSettings,
                            )
                        }
                    },
                    bottomBar = {
                        if (!useRail && showTopChrome) {
                            CamNamNavigationBar(
                                tabIds = tabIds,
                                currentDestination = currentDestination,
                                contributor = contributor,
                                onTabSelected = onTabSelected,
                            )
                        }
                    },
                ) { innerPadding ->
                    val contentInsets = if (useRail && showTopChrome) {
                        WindowInsets.navigationBars
                            .only(WindowInsetsSides.Bottom)
                            .union(WindowInsets.displayCutout.only(WindowInsetsSides.End))
                    } else if (showTopChrome) {
                        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                    } else {
                        WindowInsets(0, 0, 0, 0)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .windowInsetsPadding(contentInsets),
                    ) {
                        // Single stable NavHost slot — prevents destruction/recreation when
                        // leaving Onboarding/PIN setup into MainShell.
                        NavHost(
                            navController = navController,
                            startDestination = startGate.startRoute,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            composable<CamNamRoute.Onboarding> {
                                val onboardingVm: OnboardingLicenseViewModel = hiltViewModel()
                                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                                    onboardingVm.refreshStatus()
                                }
                                OnboardingScreen(
                                    onSelectLanguage = onSelectLanguage,
                                    onStartSetup = {
                                        if (onboardingVm.uiState.value.isAlreadyActivated) {
                                            navController.navigate(
                                                CamNamRoute.VaultPinSetup(isChangeFlow = false),
                                            ) {
                                                launchSingleTop = true
                                            }
                                        } else {
                                            navController.navigate(
                                                CamNamRoute.LicenseActivation(fromSettings = false),
                                            ) {
                                                launchSingleTop = true
                                            }
                                        }
                                    },
                                )
                            }
                            composable<CamNamRoute.LicenseActivation> { entry ->
                                val route = entry.toRoute<CamNamRoute.LicenseActivation>()
                                val licenseVm: OnboardingLicenseViewModel = hiltViewModel()
                                LicenseActivationScreen(
                                    viewModel = licenseVm,
                                    fromSettings = route.fromSettings,
                                    showBackButton = route.fromSettings || navController.previousBackStackEntry != null,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = actions.navigateBack,
                                    onContinue = {
                                        if (route.fromSettings) {
                                            actions.navigateBack()
                                        } else {
                                            navController.navigate(
                                                CamNamRoute.VaultPinSetup(isChangeFlow = false),
                                            ) {
                                                launchSingleTop = true
                                            }
                                        }
                                    },
                                    onSkipBasicMode = {
                                        navController.navigate(
                                            CamNamRoute.VaultPinSetup(isChangeFlow = false),
                                        ) {
                                            launchSingleTop = true
                                        }
                                    },
                                )
                            }
                            composable<CamNamRoute.VaultPinSetup> { entry ->
                                val route = entry.toRoute<CamNamRoute.VaultPinSetup>()
                                val pinVm: VaultPinSetupViewModel = hiltViewModel()
                                VaultPinSetupScreen(
                                    viewModel = pinVm,
                                    showBackButton = route.isChangeFlow || navController.previousBackStackEntry != null,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = actions.navigateBack,
                                    onCompleted = {
                                        if (route.isChangeFlow) {
                                            if (!navController.popBackStack()) {
                                                navController.navigate(CamNamRoute.RecordDashboard) {
                                                    popUpTo(navController.graph.id) { inclusive = true }
                                                    launchSingleTop = true
                                                }
                                            }
                                        } else {
                                            navController.navigate(CamNamRoute.RecordDashboard) {
                                                popUpTo(navController.graph.id) { inclusive = true }
                                                launchSingleTop = true
                                            }
                                        }
                                    },
                                )
                            }
                            composable<CamNamRoute.RecordDashboard> {
                                val recordVm: RecordDashboardViewModel = hiltViewModel()
                                RecordDashboardScreen(
                                    viewModel = recordVm,
                                    onOpenReadinessShield = actions.openReadinessShield,
                                    onOpenSettings = actions.openSettings,
                                )
                            }
                            composable<CamNamRoute.Vault> {
                                val vaultVm: VaultViewModel = hiltViewModel()
                                VaultScreen(
                                    viewModel = vaultVm,
                                    onOpenMedia = { fileId ->
                                        navController.navigate(CamNamRoute.VaultPlayer(fileId = fileId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onGoToStealthRecord = {
                                        onTabSelected(MainNavTabId.RECORD)
                                    },
                                )
                            }
                            composable<CamNamRoute.VaultPlayer> {
                                val playerVm: VaultPlayerViewModel = hiltViewModel()
                                VaultPlayerScreen(
                                    viewModel = playerVm,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = {
                                        if (navController.currentBackStackEntry?.destination
                                                ?.hasRoute<CamNamRoute.VaultPlayer>() == true
                                        ) {
                                            navController.popBackStack()
                                        }
                                    },
                                )
                            }
                            composable<CamNamRoute.SafetyTimer> {
                                val timerVm: SafetyTimerViewModel = hiltViewModel()
                                val asPlayTab = !contributor.thirdTabIsSos
                                SafetyTimerScreen(
                                    viewModel = timerVm,
                                    asPlayTab = asPlayTab,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = {
                                        if (navController.currentBackStackEntry?.destination
                                                ?.hasRoute<CamNamRoute.SafetyTimer>() == true
                                        ) {
                                            navController.popBackStack()
                                        }
                                    },
                                    onOpenSosContacts = {
                                        if (contributor.thirdTabIsSos) {
                                            navController.popBackStack<CamNamRoute.SafetyTimer>(inclusive = true)
                                            if (!contributor.isThirdTabDestination(
                                                    navController.currentBackStackEntry?.destination,
                                                )
                                            ) {
                                                contributor.navigateToThirdTab(
                                                    navController = navController,
                                                    popUpToRoute = CamNamRoute.RecordDashboard,
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                            composable<CamNamRoute.AntiTheftCenter> {
                                val antiTheftVm: AntiTheftViewModel = hiltViewModel()
                                AntiTheftScreen(
                                    viewModel = antiTheftVm,
                                    onOpenBatteryAlerts = { actions.openBatteryAlerts() },
                                    onOpenReadinessShield = actions.openReadinessShield,
                                    onOpenSafeSimulation = actions.openSafeSimulation,
                                )
                            }
                            composable<CamNamRoute.ReadinessShield> {
                                val readinessVm: ReadinessViewModel = hiltViewModel()
                                ReadinessShieldScreen(
                                    viewModel = readinessVm,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = {
                                        if (navController.currentBackStackEntry?.destination
                                                ?.hasRoute<CamNamRoute.ReadinessShield>() == true
                                        ) {
                                            navController.popBackStack()
                                        }
                                    },
                                    onOpenSafeSimulation = actions.openSafeSimulation,
                                    onReadinessChanged = viewModel::refreshReadiness,
                                )
                            }
                            composable<CamNamRoute.SafeSimulation> {
                                val simulationVm: SafeSimulationViewModel = hiltViewModel()
                                SafeSimulationScreen(
                                    viewModel = simulationVm,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = {
                                        if (navController.currentBackStackEntry?.destination
                                                ?.hasRoute<CamNamRoute.SafeSimulation>() == true
                                        ) {
                                            navController.popBackStack()
                                        }
                                    },
                                    onOpenReadinessShield = actions.openReadinessShield,
                                    onOpenSettings = actions.openSettings,
                                )
                            }
                            composable<CamNamRoute.Settings> {
                                val settingsVm: SettingsViewModel = hiltViewModel()
                                SettingsScreen(
                                    viewModel = settingsVm,
                                    applyTopInset = !hasAnyTopBanner,
                                    onBack = {
                                        if (navController.currentBackStackEntry?.destination
                                                ?.hasRoute<CamNamRoute.Settings>() == true
                                        ) {
                                            navController.popBackStack()
                                        }
                                    },
                                    onSelectLanguage = onSelectLanguage,
                                    onOpenReadinessShield = actions.openReadinessShield,
                                    onOpenChangeVaultPin = {
                                        navController.navigate(
                                            CamNamRoute.VaultPinSetup(isChangeFlow = true),
                                        ) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenLicenseActivation = {
                                        navController.navigate(
                                            CamNamRoute.LicenseActivation(fromSettings = true),
                                        ) {
                                            launchSingleTop = true
                                        }
                                    },
                                )
                            }
                            contributor.registerFlavorRoutes(
                                builder = this,
                                navController = navController,
                                actions = actions,
                            )
                        }

                        if (isRemoteWipeActive) {
                            val simulated = (uiState.banners.safetyBanner as? ActiveSafetyBanner.RemoteWipe)?.simulatedOnly == true
                            RemoteWipeBlockingScrim(simulatedOnly = simulated)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteWipeBlockingScrim(simulatedOnly: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CamNamColors.SurfaceBase.copy(alpha = 0.88f))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.padding(CamNamSpacing.Xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            CircularProgressIndicator(color = CamNamColors.SosCrimsonBright)
            Text(
                text = stringResource(
                    if (simulatedOnly) {
                        R.string.banner_state_remote_wipe_sim
                    } else {
                        R.string.banner_state_remote_wipe
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                color = CamNamColors.OnSurface,
            )
        }
    }
}

@Composable
private fun resolveTopBarTitle(
    currentDestination: NavDestination?,
    contributor: FlavorNavContributor,
    neutralAppTitle: String,
): String = when {
    currentDestination == null -> neutralAppTitle.ifBlank { stringResource(R.string.app_name) }
    currentDestination.hasRoute<CamNamRoute.RecordDashboard>() ->
        neutralAppTitle.ifBlank { stringResource(R.string.app_name) }
    currentDestination.hasRoute<CamNamRoute.Vault>() -> stringResource(R.string.screen_title_vault)
    contributor.isThirdTabDestination(currentDestination) ->
        stringResource(contributor.thirdTabLabelResId)
    currentDestination.hasRoute<CamNamRoute.AntiTheftCenter>() ->
        stringResource(R.string.screen_title_antitheft)
    else -> neutralAppTitle.ifBlank { stringResource(R.string.app_name) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopAppBar(
    title: String,
    readinessLevel: ReadinessBadgeLevel,
    applyTopInset: Boolean,
    onReadinessClick: () -> Unit,
    onSettingsClick: () -> Unit,
) {
    val barInsets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }
    TopAppBar(
        windowInsets = barInsets,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = CamNamColors.SurfaceContainerHigh,
            titleContentColor = CamNamColors.OnSurface,
            actionIconContentColor = CamNamColors.OnSurface,
        ),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = {
            ReadinessShieldPill(
                level = readinessLevel,
                onClick = onReadinessClick,
            )
            IconButton(
                onClick = onSettingsClick,
                modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = stringResource(R.string.nav_settings),
                )
            }
        },
    )
}

@Composable
private fun ReadinessShieldPill(
    level: ReadinessBadgeLevel,
    onClick: () -> Unit,
) {
    val containerColor: Color
    val contentColor: Color
    val borderColor: Color
    val labelRes: Int
    when (level) {
        ReadinessBadgeLevel.READY -> {
            containerColor = CamNamColors.StatusReadyContainer
            contentColor = CamNamColors.OnStatusReadyContainer
            borderColor = CamNamColors.StatusReady
            labelRes = R.string.readiness_pill_ready
        }
        ReadinessBadgeLevel.WARNING -> {
            containerColor = CamNamColors.StatusWarningContainer
            contentColor = CamNamColors.OnStatusWarningContainer
            borderColor = CamNamColors.StatusWarning
            labelRes = R.string.readiness_pill_warning
        }
        ReadinessBadgeLevel.ERROR -> {
            containerColor = CamNamColors.StatusErrorContainer
            contentColor = CamNamColors.OnStatusErrorContainer
            borderColor = CamNamColors.StatusError
            labelRes = R.string.readiness_pill_error
        }
    }

    Box(
        modifier = Modifier
            .heightIn(min = CamNamSpacing.MinTouchTarget)
            .clip(CamNamShapes.Pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = CamNamSpacing.Xs),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CamNamShapes.Pill,
            color = containerColor,
            contentColor = contentColor,
            border = BorderStroke(CamNamSpacing.CardBorderWidth, borderColor),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = CamNamSpacing.Md,
                    vertical = CamNamSpacing.Xs,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Xs),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun GlobalPinnedBanners(
    banners: GlobalBannersState,
    applyTopInset: Boolean,
    showSafetyBanner: Boolean = true,
    showTimerBanner: Boolean = true,
    showHealthNoticeBanner: Boolean,
    currentElapsedMsProvider: () -> Long,
    onOpenSafeSimulation: () -> Unit,
    onOpenSafetyTimer: () -> Unit,
    onOpenSosCountdown: () -> Unit,
    onOpenSosActive: () -> Unit,
    onOpenChargerAlarm: () -> Unit = {},
    onStopRecording: () -> Unit,
    onCancelSosCountdown: () -> Unit,
    onSafeStop: () -> Unit,
    onStopManualSiren: () -> Unit,
    onConfirmTimerSafe: () -> Unit,
    onDismissHealthNotice: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val activeRecordingStartMs = (banners.safetyBanner as? ActiveSafetyBanner.StealthRecord)?.startedAtElapsedMs
    var nowElapsedMs by remember(activeRecordingStartMs) {
        mutableLongStateOf(currentElapsedMsProvider())
    }
    LaunchedEffect(activeRecordingStartMs, lifecycleOwner) {
        if (activeRecordingStartMs != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    nowElapsedMs = currentElapsedMsProvider()
                    delay(1_000L)
                }
            }
        }
    }

    val timerBanner = if (showTimerBanner) banners.timerBanner else null
    var nowEpochMs by remember(timerBanner) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timerBanner, lifecycleOwner) {
        if (timerBanner != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    nowEpochMs = System.currentTimeMillis()
                    delay(1_000L)
                }
            }
        }
    }

    var consumedTopInset = false
    fun nextTopInsetFlag(): Boolean {
        if (!applyTopInset || consumedTopInset) return false
        consumedTopInset = true
        return true
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // 1. Non-dismissible Safe Simulation Banner (always topmost when enabled)
        if (banners.showSimulationBanner) {
            BannerSurface(
                backgroundColor = CamNamColors.SimulationAmber,
                contentColor = CamNamColors.OnSimulationAmber,
                minHeight = CamNamSpacing.SimulationBannerMinHeight,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_simulation_active),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingAction = {
                    TextButton(
                        onClick = onOpenSafeSimulation,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_exit),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSimulationAmber,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
            )
        }

        // 2. Exclusive Active SafetyState Banner (§5.1)
        if (showSafetyBanner) when (val stateBanner = banners.safetyBanner) {
            null -> Unit
            ActiveSafetyBanner.FlushingMedia -> BannerSurface(
                backgroundColor = CamNamColors.StealthSurface,
                contentColor = CamNamColors.OnSurface,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_flushing),
                leadingIcon = {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = CamNamColors.Primary,
                    )
                },
            )
            is ActiveSafetyBanner.StealthRecord -> {
                val formatted = MainShellPolicy.formatElapsedDuration(
                    nowElapsedMs - stateBanner.startedAtElapsedMs,
                )
                BannerSurface(
                    backgroundColor = CamNamColors.StealthSurface,
                    contentColor = CamNamColors.OnSurface,
                    applyTopInset = nextTopInsetFlag(),
                    text = stringResource(R.string.banner_state_recording, formatted),
                    tabular = true,
                    leadingIcon = {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(CamNamColors.StealthAccent),
                        )
                    },
                    trailingAction = {
                        TextButton(
                            onClick = onStopRecording,
                            modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                        ) {
                            Text(
                                text = stringResource(R.string.action_stop),
                                style = MaterialTheme.typography.labelLarge,
                                color = CamNamColors.Primary,
                            )
                        }
                    },
                )
            }
            is ActiveSafetyBanner.SosCountdown -> BannerSurface(
                backgroundColor = CamNamColors.SosCrimson,
                contentColor = CamNamColors.OnSos,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_sos_countdown, stateBanner.remainingSeconds),
                tabular = true,
                onClick = { onOpenSosCountdown() },
                trailingAction = {
                    TextButton(
                        onClick = onCancelSosCountdown,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSos,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
            )
            is ActiveSafetyBanner.SosActive -> BannerSurface(
                backgroundColor = CamNamColors.SosCrimson,
                contentColor = CamNamColors.OnSos,
                applyTopInset = nextTopInsetFlag(),
                text = pluralStringResource(
                    R.plurals.banner_state_sos_active,
                    stateBanner.notifiedContactsCount,
                    stateBanner.notifiedContactsCount,
                ),
                onClick = { onOpenSosActive() },
                trailingAction = {
                    TextButton(
                        onClick = onSafeStop,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_im_safe),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSos,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
            )
            ActiveSafetyBanner.SafetyTimerAlarm -> BannerSurface(
                backgroundColor = CamNamColors.SosCrimson,
                contentColor = CamNamColors.OnSos,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_timer_alarm),
                onClick = onOpenSafetyTimer,
                trailingAction = {
                    TextButton(
                        onClick = onSafeStop,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_im_safe),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSos,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
            )
            ActiveSafetyBanner.AntiTheftAlarmFlash -> BannerSurface(
                backgroundColor = CamNamColors.SosContainer,
                contentColor = CamNamColors.OnSosContainer,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_antitheft_alarm),
                trailingAction = {
                    TextButton(
                        onClick = onSafeStop,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_stop),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSosContainer,
                        )
                    }
                },
            )
            ActiveSafetyBanner.AntiTheftLockMessage -> BannerSurface(
                backgroundColor = CamNamColors.SosContainer,
                contentColor = CamNamColors.OnSosContainer,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_antitheft_lock),
                trailingAction = {
                    TextButton(
                        onClick = onSafeStop,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_dismiss),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSosContainer,
                        )
                    }
                },
            )
            ActiveSafetyBanner.AntiTheftCallbackCall -> BannerSurface(
                backgroundColor = CamNamColors.SosContainer,
                contentColor = CamNamColors.OnSosContainer,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_antitheft_call),
                trailingAction = {
                    TextButton(
                        onClick = onSafeStop,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_stop),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSosContainer,
                        )
                    }
                },
            )
            // ChargerAlarm requires Biometric/PIN authentication; banner opens ChargerAlarmActivity, never stops directly.
            ActiveSafetyBanner.ChargerAlarm -> BannerSurface(
                backgroundColor = CamNamColors.SosCrimson,
                contentColor = CamNamColors.OnSos,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_charger_alarm),
                onClick = onOpenChargerAlarm,
                trailingAction = {
                    TextButton(
                        onClick = onOpenChargerAlarm,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_verify),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSos,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                },
            )
            ActiveSafetyBanner.ManualSiren -> BannerSurface(
                backgroundColor = CamNamColors.SosContainer,
                contentColor = CamNamColors.OnSosContainer,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(R.string.banner_state_manual_siren),
                trailingAction = {
                    TextButton(
                        onClick = onStopManualSiren,
                        modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                    ) {
                        Text(
                            text = stringResource(R.string.action_stop),
                            style = MaterialTheme.typography.labelLarge,
                            color = CamNamColors.OnSosContainer,
                        )
                    }
                },
            )
            is ActiveSafetyBanner.RemoteWipe -> BannerSurface(
                backgroundColor = CamNamColors.SosCrimson,
                contentColor = CamNamColors.OnSos,
                applyTopInset = nextTopInsetFlag(),
                text = stringResource(
                    if (stateBanner.simulatedOnly) {
                        R.string.banner_state_remote_wipe_sim
                    } else {
                        R.string.banner_state_remote_wipe
                    },
                ),
                leadingIcon = {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = CamNamColors.OnSos,
                    )
                },
            )
        }

        // 3. Parallel Safety Timer Banner (§5.2)
        when (timerBanner) {
            null -> Unit
            is ParallelTimerBanner.Armed -> {
                val minutesLeft = MainShellPolicy.formatRemainingMinutesCeil(
                    timerBanner.mainDeadlineEpochMs - nowEpochMs,
                )
                BannerSurface(
                    backgroundColor = CamNamColors.PrimaryContainer,
                    contentColor = CamNamColors.OnPrimaryContainer,
                    minHeight = CamNamSpacing.SimulationBannerMinHeight,
                    applyTopInset = nextTopInsetFlag(),
                    text = stringResource(R.string.banner_timer_armed, minutesLeft),
                    tabular = true,
                    onClick = onOpenSafetyTimer,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Timer,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                )
            }
            is ParallelTimerBanner.GracePeriod -> {
                val countdown = MainShellPolicy.formatCountdownMmSs(
                    timerBanner.graceDeadlineEpochMs - nowEpochMs,
                )
                BannerSurface(
                    backgroundColor = CamNamColors.SimulationAmber,
                    contentColor = CamNamColors.OnSimulationAmber,
                    applyTopInset = nextTopInsetFlag(),
                    text = stringResource(R.string.banner_timer_grace, countdown),
                    tabular = true,
                    onClick = onOpenSafetyTimer,
                    trailingAction = {
                        TextButton(
                            onClick = onConfirmTimerSafe,
                            modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                        ) {
                            Text(
                                text = stringResource(R.string.action_im_safe),
                                style = MaterialTheme.typography.labelLarge,
                                color = CamNamColors.OnSimulationAmber,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    },
                )
            }
        }

        // 4. Localized Dismissible Health Notice Banner (§5.2)
        val healthNotice = banners.healthNotice
        if (showHealthNoticeBanner && healthNotice != null) {
            val noticeText = when (healthNotice) {
                HealthNoticeBanner.BatteryEmergency3Pct ->
                    stringResource(R.string.health_notice_battery_3pct)
                HealthNoticeBanner.LowStorageCutoff ->
                    stringResource(R.string.health_notice_low_storage)
                HealthNoticeBanner.StaleSafetyTimerMissed ->
                    stringResource(R.string.health_notice_stale_timer)
                HealthNoticeBanner.RecordingPreconditionsFailed ->
                    stringResource(R.string.health_notice_recording_preconditions)
                is HealthNoticeBanner.GenericDetail ->
                    stringResource(R.string.health_notice_generic, healthNotice.rawDetail)
                is HealthNoticeBanner.DiagnosticAlert ->
                    stringResource(
                        R.string.banner_diagnostic_alert,
                        healthNotice.tag,
                        healthNotice.exceptionClass,
                    )
            }
            BannerSurface(
                backgroundColor = CamNamColors.StatusWarningContainer,
                contentColor = CamNamColors.OnStatusWarningContainer,
                minHeight = CamNamSpacing.SimulationBannerMinHeight,
                applyTopInset = nextTopInsetFlag(),
                text = noticeText,
                trailingAction = {
                    IconButton(
                        onClick = onDismissHealthNotice,
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_dismiss),
                            tint = CamNamColors.OnStatusWarningContainer,
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun BannerSurface(
    backgroundColor: Color,
    contentColor: Color,
    text: String,
    modifier: Modifier = Modifier,
    minHeight: androidx.compose.ui.unit.Dp = CamNamSpacing.StateBannerMinHeight,
    applyTopInset: Boolean = false,
    tabular: Boolean = false,
    onClick: (() -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    val clickableModifier = if (onClick != null) {
        modifier.clickable(onClick = onClick)
    } else {
        modifier
    }
    val insets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }
    Surface(
        modifier = clickableModifier.fillMaxWidth(),
        color = backgroundColor,
        contentColor = contentColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(insets)
                .heightIn(min = minHeight)
                .padding(horizontal = CamNamSpacing.Lg, vertical = CamNamSpacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
        ) {
            if (leadingIcon != null) {
                leadingIcon()
            }
            val baseStyle = MaterialTheme.typography.labelLarge
            Text(
                text = text,
                style = if (tabular) baseStyle.tabularNumbers() else baseStyle,
                modifier = Modifier.weight(1f),
            )
            if (trailingAction != null) {
                trailingAction()
            }
        }
    }
}

@Composable
private fun CamNamNavigationBar(
    tabIds: List<MainNavTabId>,
    currentDestination: NavDestination?,
    contributor: FlavorNavContributor,
    onTabSelected: (MainNavTabId) -> Unit,
) {
    val navBarInsets = WindowInsets.navigationBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(color = CamNamColors.OutlineVariant, thickness = CamNamSpacing.CardBorderWidth)
        NavigationBar(
            modifier = Modifier.heightIn(min = CamNamSpacing.NavBarMinHeight),
            containerColor = CamNamColors.SurfaceContainerLow,
            contentColor = CamNamColors.OnSurface,
            tonalElevation = 0.dp,
            windowInsets = navBarInsets,
        ) {
            tabIds.forEach { tabId ->
                val selected = isTabSelected(tabId, currentDestination, contributor)
                NavigationBarItem(
                    selected = selected,
                    onClick = { onTabSelected(tabId) },
                    icon = {
                        Icon(
                            imageVector = iconForTab(tabId),
                            contentDescription = null,
                        )
                    },
                    label = {
                        Text(
                            text = labelForTab(tabId, contributor),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = if (tabId == MainNavTabId.SOS) {
                            CamNamColors.SosCrimsonBright
                        } else {
                            CamNamColors.Primary
                        },
                        selectedTextColor = if (tabId == MainNavTabId.SOS) {
                            CamNamColors.SosCrimsonBright
                        } else {
                            CamNamColors.Primary
                        },
                        indicatorColor = if (tabId == MainNavTabId.SOS) {
                            CamNamColors.SosContainer
                        } else {
                            CamNamColors.SurfaceContainerHighest
                        },
                        unselectedIconColor = CamNamColors.OnSurfaceVariant,
                        unselectedTextColor = CamNamColors.OnSurfaceVariant,
                    ),
                )
            }
        }
    }
}

@Composable
private fun CamNamNavigationRail(
    tabIds: List<MainNavTabId>,
    currentDestination: NavDestination?,
    contributor: FlavorNavContributor,
    applyTopInset: Boolean,
    onTabSelected: (MainNavTabId) -> Unit,
) {
    val baseInsets = WindowInsets.navigationBars
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Start)
    val railInsets = if (applyTopInset) {
        baseInsets.union(WindowInsets.statusBars.only(WindowInsetsSides.Top))
    } else {
        baseInsets
    }

    Row(modifier = Modifier.fillMaxHeight()) {
        NavigationRail(
            containerColor = CamNamColors.SurfaceContainerLow,
            contentColor = CamNamColors.OnSurface,
            windowInsets = railInsets,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                tabIds.forEach { tabId ->
                    val selected = isTabSelected(tabId, currentDestination, contributor)
                    NavigationRailItem(
                        selected = selected,
                        onClick = { onTabSelected(tabId) },
                        icon = {
                            Icon(
                                imageVector = iconForTab(tabId),
                                contentDescription = null,
                            )
                        },
                        label = {
                            Text(
                                text = labelForTab(tabId, contributor),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = if (tabId == MainNavTabId.SOS) {
                                CamNamColors.SosCrimsonBright
                            } else {
                                CamNamColors.Primary
                            },
                            selectedTextColor = if (tabId == MainNavTabId.SOS) {
                                CamNamColors.SosCrimsonBright
                            } else {
                                CamNamColors.Primary
                            },
                            indicatorColor = if (tabId == MainNavTabId.SOS) {
                                CamNamColors.SosContainer
                            } else {
                                CamNamColors.SurfaceContainerHighest
                            },
                            unselectedIconColor = CamNamColors.OnSurfaceVariant,
                            unselectedTextColor = CamNamColors.OnSurfaceVariant,
                        ),
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(CamNamSpacing.CardBorderWidth)
                .background(CamNamColors.OutlineVariant),
        )
    }
}

private fun isTabSelected(
    tabId: MainNavTabId,
    destination: NavDestination?,
    contributor: FlavorNavContributor,
): Boolean = when (tabId) {
    MainNavTabId.RECORD -> destination?.hasRoute<CamNamRoute.RecordDashboard>() == true
    MainNavTabId.VAULT -> destination?.hasRoute<CamNamRoute.Vault>() == true
    MainNavTabId.SOS, MainNavTabId.TIMER -> contributor.isThirdTabDestination(destination)
    MainNavTabId.PROTECT -> destination?.hasRoute<CamNamRoute.AntiTheftCenter>() == true
}

private fun iconForTab(tabId: MainNavTabId): ImageVector = when (tabId) {
    MainNavTabId.RECORD -> Icons.Rounded.Videocam
    MainNavTabId.VAULT -> Icons.Rounded.Lock
    MainNavTabId.SOS -> Icons.Rounded.Emergency
    MainNavTabId.TIMER -> Icons.Rounded.Timer
    MainNavTabId.PROTECT -> Icons.Rounded.Security
}

@Composable
private fun labelForTab(
    tabId: MainNavTabId,
    contributor: FlavorNavContributor,
): String = when (tabId) {
    MainNavTabId.RECORD -> stringResource(R.string.nav_tab_record)
    MainNavTabId.VAULT -> stringResource(R.string.nav_tab_vault)
    MainNavTabId.SOS, MainNavTabId.TIMER -> stringResource(contributor.thirdTabLabelResId)
    MainNavTabId.PROTECT -> stringResource(R.string.nav_tab_protect)
}
