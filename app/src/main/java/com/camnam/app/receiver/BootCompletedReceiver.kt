package com.camnam.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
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
 * Delegates immediately to [BootReconcileOrchestrator] via `goAsync()` with a strict timeout
 * budget (`8_000ms`) and idempotent `finish()` once-guard so slow boot I/O never causes ANR,
 * and starts only `specialUse` [com.camnam.app.service.WatchdogService] on boot.
 */
@AndroidEntryPoint
class BootCompletedReceiver : BroadcastReceiver() {

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var fieldDiagnosticStore: FieldDiagnosticStore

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
            BootReconcileOrchestrator.runBoundedBootWork(
                timeoutMs = BootReconcileOrchestrator.BOOT_RECEIVER_TIMEOUT_MS,
                work = { bootReconcileOrchestrator.handleBootBroadcast(action) },
                onFinish = { runCatching { pendingResult.finish() } },
                onTimeout = {
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = BootReconcileOrchestrator.TAG_BOOT_RECEIVER,
                        throwable = IllegalStateException("boot_reconcile_timeout_${BootReconcileOrchestrator.BOOT_RECEIVER_TIMEOUT_MS}ms"),
                    )
                },
                onError = { throwable ->
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = BootReconcileOrchestrator.TAG_BOOT_RECEIVER,
                        throwable = throwable,
                    )
                },
            )
        }
    }
}
