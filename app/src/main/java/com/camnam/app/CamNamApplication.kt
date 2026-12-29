package com.camnam.app

import android.app.Application
import com.camnam.app.compat.StrictModeCompat
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.FlavorGatewaySet
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@HiltAndroidApp
class CamNamApplication : Application() {

    @Inject
    lateinit var flavorGateways: FlavorGatewaySet

    @Inject
    lateinit var vaultAuthGate: VaultAuthGate

    @Inject
    lateinit var recentsVisibilityController: RecentsVisibilityController

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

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
        vaultAuthGate.attachProcessLifecycle()
        // Always restore Recents visibility on cold process start so OEM users can Lock in Recents
        // even after a crash during StealthRecord in play flavor (where WatchdogService does not run).
        recentsVisibilityController.setExcludedFromRecents(false)
        // Reconcile persisted runtime state, timers, and orphaned staging files strictly off Main thread.
        applicationScope.launch(ioDispatcher) {
            runCatching { bootReconcileOrchestrator.ensureReconciledOnProcessStart() }
        }
    }
}
