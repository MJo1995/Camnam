package com.camnam.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.WatchdogService
import com.camnam.app.ui.navigation.MainShell
import com.camnam.app.ui.navigation.MainShellViewModel
import com.camnam.app.ui.theme.CamNamTheme
import com.camnam.app.widget.ExternalSurfaceSyncCoordinator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject
    lateinit var flavorCapabilities: FlavorCapabilities

    @Inject
    lateinit var watchdogLauncher: WatchdogLauncher

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var recentsVisibilityController: RecentsVisibilityController

    @Inject
    lateinit var externalSurfaceSyncCoordinator: ExternalSurfaceSyncCoordinator

    private val shellViewModel: MainShellViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleCompat.wrapContextForLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            CamNamTheme {
                MainShell(
                    viewModel = shellViewModel,
                    onSelectLanguage = { tag ->
                        LocaleCompat.applyAppLocale(this@MainActivity, tag)
                        WatchdogService.refreshNotificationIfRunning(this@MainActivity)
                        externalSurfaceSyncCoordinator.syncAll()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        restoreRecentsIfIdle()
    }

    override fun onResume() {
        super.onResume()
        if (flavorCapabilities.runsPersistentWatchdog && !WatchdogService.isServiceRunning) {
            runCatching { watchdogLauncher.startWatchdog() }
        }
        restoreRecentsIfIdle()
        shellViewModel.refreshReadiness()
        externalSurfaceSyncCoordinator.syncIfChanged()
    }

    private fun restoreRecentsIfIdle() {
        if (safetyCoordinator.snapshot.value.state is SafetyState.Idle) {
            recentsVisibilityController.setExcludedFromRecents(false)
        }
    }
}
