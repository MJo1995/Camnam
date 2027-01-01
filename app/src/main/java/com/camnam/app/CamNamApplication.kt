package com.camnam.app

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.compat.StrictModeCompat
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.FlavorGatewaySet
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.WatchdogService
import com.camnam.app.widget.ExternalSurfaceSyncCoordinator
import com.camnam.app.widget.NeutralShortcutFactory
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@HiltAndroidApp
class CamNamApplication : Application() {

    @Inject
    lateinit var flavorCapabilities: FlavorCapabilities

    @Inject
    lateinit var flavorGateways: FlavorGatewaySet

    @Inject
    lateinit var watchdogLauncher: WatchdogLauncher

    @Inject
    lateinit var fieldDiagnosticStore: FieldDiagnosticStore

    @Inject
    lateinit var vaultAuthGate: VaultAuthGate

    @Inject
    lateinit var recentsVisibilityController: RecentsVisibilityController

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    lateinit var externalSurfaceSyncCoordinator: ExternalSurfaceSyncCoordinator

    @Inject
    lateinit var shortcutGateway: ShortcutGateway

    @Inject
    lateinit var neutralShortcutFactory: NeutralShortcutFactory

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictModeCompat.enableDebugPolicies()
        }
        installOfflineDiagnostics()
        vaultAuthGate.attachProcessLifecycle()
        // Always restore Recents visibility on cold process start so OEM users can Lock in Recents
        // even after a crash during StealthRecord in play flavor (where WatchdogService does not run).
        recentsVisibilityController.setExcludedFromRecents(false)
        // Reconcile persisted runtime state, timers, and orphaned staging files strictly off Main thread.
        applicationScope.launch(ioDispatcher) {
            runCatching { bootReconcileOrchestrator.ensureReconciledOnProcessStart() }
            // Direct flavor runs persistent 24/7 WatchdogService; Play flavor stays on-demand only.
            if (flavorCapabilities.runsPersistentWatchdog && !WatchdogService.isServiceRunning) {
                runCatching { watchdogLauncher.startWatchdog() }
            }
            runCatching {
                val prefs = configPreferencesRepo.current()
                neutralShortcutFactory.updateCachedNeutralPresence(
                    neutralTitle = prefs.neutralNotificationTitle,
                    neutralIconId = prefs.neutralNotificationIconId,
                )
            }
            runCatching { shortcutGateway.syncDynamicShortcuts(this@CamNamApplication) }
        }
        observeWidgetSync()
    }

    private fun installOfflineDiagnostics() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                fieldDiagnosticStore.recordFatalSync(tag = TAG_UNCAUGHT, throwable = throwable)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
        ServiceCompatExt.onStartFailure = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = tag,
                throwable = throwable,
            )
        }
        fieldDiagnosticStore.loadInitialAsync()
    }

    private fun observeWidgetSync() {
        applicationScope.launch(ioDispatcher) {
            var lastNeutralPresence: Pair<String, Int>? = null
            combine(
                safetyCoordinator.snapshot.map { it.state to it.telemetry.safeSimulationEnabled },
                configPreferencesRepo.data
                    .map { it.neutralNotificationTitle to it.neutralNotificationIconId }
                    .catch { emit("" to 0) },
            ) { (state, safeSimulationEnabled), (neutralTitle, neutralIconId) ->
                WidgetSyncSnapshot(
                    state = state,
                    safeSimulationEnabled = safeSimulationEnabled,
                    neutralTitle = neutralTitle,
                    neutralIconId = neutralIconId,
                    hasCameraPermission = runCatching {
                        ContextCompat.checkSelfPermission(
                            this@CamNamApplication,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED
                    }.getOrDefault(false),
                )
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { snapshot ->
                    val neutralPresence = snapshot.neutralTitle to snapshot.neutralIconId
                    val presenceChanged = lastNeutralPresence != neutralPresence
                    if (presenceChanged) {
                        lastNeutralPresence = neutralPresence
                        neutralShortcutFactory.updateCachedNeutralPresence(
                            neutralTitle = snapshot.neutralTitle,
                            neutralIconId = snapshot.neutralIconId,
                        )
                    }
                    externalSurfaceSyncCoordinator.syncAll(includeShortcuts = presenceChanged)
                }
        }
    }

    private data class WidgetSyncSnapshot(
        val state: SafetyState,
        val safeSimulationEnabled: Boolean,
        val neutralTitle: String,
        val neutralIconId: Int,
        val hasCameraPermission: Boolean,
    )

    companion object {
        private const val TAG_UNCAUGHT = "UNCAUGHT"
    }
}
