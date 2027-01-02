package com.camnam.app.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import com.camnam.app.R
import com.camnam.app.compat.HapticCompat
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Internal (`android:exported="false"`) broadcast receiver handling Quick Record widget tap
 * actions (`ISS-06`).
 *
 * Isolates [QuickRecordWidgetProvider.ACTION_TOGGLE_RECORD] from the exported
 * [QuickRecordWidgetProvider] so `android:intentMatchingFlags="enforceIntentFilter"` passes
 * cleanly on Android 16/17 while blocking external spoofing.
 */
@AndroidEntryPoint
class QuickRecordWidgetActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != QuickRecordWidgetProvider.ACTION_TOGGLE_RECORD) return
        val appContext = context.applicationContext
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(SETTLE_TIMEOUT_MS)
                val currentSnapshot = safetyCoordinator.snapshot.value
                val hasCamera = QuickRecordWidgetProvider.hasCameraPermission(appContext)

                when (QuickRecordWidgetPolicy.resolveTapAction(currentSnapshot.state, hasCamera)) {
                    QuickRecordWidgetTapAction.DISPATCH_TOGGLE -> {
                        HapticCompat.performConfirmClick(appContext)
                        val revBefore = safetyCoordinator.snapshot.value.revision
                        safetyCoordinator.dispatch(
                            SafetyEvent.WidgetQuickRecordToggle(elapsedMs = elapsedMs),
                        )
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.snapshot.first { it.revision > revBefore }
                        }
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.awaitEffectsIdle()
                        }
                    }

                    QuickRecordWidgetTapAction.SHOW_BUSY_TOAST -> {
                        showLocalizedToast(appContext, R.string.widget_quick_record_toast_busy)
                    }

                    QuickRecordWidgetTapAction.SHOW_SETUP_TOAST -> {
                        showLocalizedToast(
                            appContext,
                            R.string.widget_quick_record_toast_setup_required,
                        )
                    }
                }

                QuickRecordWidgetProvider.refreshWidgetsSuspending(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                    configPreferencesRepo = configPreferencesRepo,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun showLocalizedToast(
        appContext: Context,
        @StringRes messageResId: Int,
    ) {
        // Resolve locale off Main thread so API 29–32 SharedPreferences lookup stays StrictMode-clean.
        val localizedContext = LocaleCompat.wrapContextForLocale(appContext)
        val message = localizedContext.getString(messageResId)
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                Toast.makeText(localizedContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val SETTLE_TIMEOUT_MS = 2_000L
    }
}
