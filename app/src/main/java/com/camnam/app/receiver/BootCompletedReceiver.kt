package com.camnam.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Shared boot and app-update recovery receiver (`directBootAware="false"`, `BOOT_COMPLETED` and
 * `MY_PACKAGE_REPLACED` ONLY).
 *
 * Delegates immediately to [BootReconcileOrchestrator] via `goAsync()` so only `specialUse`
 * [com.camnam.app.service.WatchdogService] is ever started on boot (never `camera`, `microphone`,
 * `location`, or `mediaPlayback` FGS).
 */
@AndroidEntryPoint
class BootCompletedReceiver : BroadcastReceiver() {

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (!BootReconcileOrchestrator.isSupportedBootAction(action)) return

        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.handleBootBroadcast(action)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
