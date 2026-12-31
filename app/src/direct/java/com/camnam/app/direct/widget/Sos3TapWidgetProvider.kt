package com.camnam.app.direct.widget

import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.edit
import com.camnam.app.R
import com.camnam.app.compat.HapticCompat
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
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
 * Direct-only 2x1 3-Tap SOS home screen widget (`docs/UI_UX_SPEC.md §4.3`,
 * `docs/ARCHITECTURE.md §3.1, §6.2`).
 *
 * - Requires 3 taps within a rolling `2_000ms` window (`elapsedRealtime`) to prevent pocket triggers.
 * - Uses non-wakeup `AlarmManager.set(ELAPSED_REALTIME, ...)` only during the 2s tap window
 *   (zero idle battery drain, zero wake locks, `updatePeriodMillis="0"`).
 * - Safe Simulation Mode still routes through `SafetyCoordinator` (`WidgetSos3TapTriggered`),
 *   where `SimulationSmsDecorator` blocks real SMS/calls/wipes, while displaying a `SIM` badge.
 */
@AndroidEntryPoint
class Sos3TapWidgetProvider : AppWidgetProvider() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_SOS_TAP -> handleSosTap(context.applicationContext)
            ACTION_SOS_RESET -> handleSosReset(context.applicationContext)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(SETTLE_TIMEOUT_MS)
                refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                    explicitIds = appWidgetIds,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        val appContext = context.applicationContext
        cancelResetAlarm(appContext)
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                synchronized(stateLock) {
                    writeTapState(appContext, SosTapSequenceState())
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleSosTap(appContext: Context) {
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(SETTLE_TIMEOUT_MS)
                val snapshotBefore = safetyCoordinator.snapshot.value
                val decision = synchronized(stateLock) {
                    val current = readTapState(appContext)
                    val evaluated = Sos3TapWidgetPolicy.onTap(
                        current = current,
                        activeState = snapshotBefore.state,
                        nowElapsedMs = elapsedMs,
                    )
                    val stateToPersist = when (evaluated) {
                        is SosTapDecision.Advance -> evaluated.nextState
                        is SosTapDecision.Trigger -> evaluated.nextState
                        is SosTapDecision.IgnoredBusy -> evaluated.resetState
                    }
                    writeTapState(appContext, stateToPersist)
                    evaluated
                }

                when (decision) {
                    is SosTapDecision.Advance -> {
                        HapticCompat.performLightTick(appContext)
                        scheduleResetAlarm(appContext, decision.scheduleResetAtElapsedMs)
                    }

                    is SosTapDecision.Trigger -> {
                        HapticCompat.performLightTick(appContext)
                        scheduleResetAlarm(
                            appContext,
                            elapsedMs + Sos3TapWidgetPolicy.RESET_WINDOW_MS,
                        )
                        // Render all 3 filled dots immediately before awaiting coordinator effects.
                        refreshWidgets(
                            context = appContext,
                            safetyCoordinator = safetyCoordinator,
                        )
                        val revBefore = safetyCoordinator.snapshot.value.revision
                        safetyCoordinator.dispatch(
                            SafetyEvent.WidgetSos3TapTriggered(elapsedMs = elapsedMs),
                        )
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.snapshot.first { it.revision > revBefore }
                        }
                        withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                            safetyCoordinator.awaitEffectsIdle()
                        }
                    }

                    is SosTapDecision.IgnoredBusy -> {
                        cancelResetAlarm(appContext)
                        showLocalizedToast(appContext, R.string.widget_sos_3tap_toast_busy)
                    }
                }

                refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleSosReset(appContext: Context) {
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                synchronized(stateLock) {
                    val current = readTapState(appContext)
                    val next = Sos3TapWidgetPolicy.onResetTimeout(current, elapsedMs)
                    if (next != current) {
                        writeTapState(appContext, next)
                    }
                }
                refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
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
        const val ACTION_SOS_TAP = "com.camnam.app.direct.widget.action.SOS_TAP"
        const val ACTION_SOS_RESET = "com.camnam.app.direct.widget.action.SOS_RESET"
        const val REQUEST_CODE_SOS_TAP = 3811
        const val REQUEST_CODE_SOS_RESET = 3812

        private const val PREFS_NAME = "camnam_sos_widget_state"
        private const val KEY_TAP_COUNT = "tap_count"
        private const val KEY_LAST_TAP_ELAPSED_MS = "last_tap_elapsed_ms"
        private const val SETTLE_TIMEOUT_MS = 2_000L

        private const val COLOR_ON_SURFACE = 0xFFF1F5F9.toInt()
        private const val COLOR_ON_SURFACE_VARIANT = 0xFF94A3B8.toInt()

        private val stateLock = Any()

        fun syncAll(
            context: Context,
            safetyCoordinator: SafetyCoordinator,
            scope: CoroutineScope,
            ioDispatcher: CoroutineDispatcher,
        ) {
            val appContext = context.applicationContext
            val widgetIds = activeWidgetIds(appContext)
            if (widgetIds.isEmpty()) return
            scope.launch(ioDispatcher) {
                refreshWidgets(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                    explicitIds = widgetIds,
                )
            }
        }

        internal fun refreshWidgets(
            context: Context,
            safetyCoordinator: SafetyCoordinator,
            explicitIds: IntArray? = null,
        ) {
            val appContext = context.applicationContext
            val manager = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
                ?: return
            val widgetIds = explicitIds ?: activeWidgetIds(appContext, manager)
            if (widgetIds.isEmpty()) return

            val snapshot = safetyCoordinator.snapshot.value
            val tapState = synchronized(stateLock) { readTapState(appContext) }
            val views = buildRemoteViews(
                context = appContext,
                activeState = snapshot.state,
                safeSimulationEnabled = snapshot.telemetry.safeSimulationEnabled,
                tapState = tapState,
                nowElapsedMs = SystemClock.elapsedRealtime(),
            )
            runCatching { manager.updateAppWidget(widgetIds, views) }
        }

        private fun buildRemoteViews(
            context: Context,
            activeState: SafetyState,
            safeSimulationEnabled: Boolean,
            tapState: SosTapSequenceState,
            nowElapsedMs: Long,
        ): RemoteViews {
            val localizedContext = LocaleCompat.wrapContextForLocale(context)
            val isBusy = Sos3TapWidgetPolicy.isBusyState(activeState)
            val dotCount = if (isBusy) {
                0
            } else {
                Sos3TapWidgetPolicy.effectiveDotCount(tapState, nowElapsedMs)
            }

            val backgroundResId = if (isBusy) {
                R.drawable.widget_sos_bg_muted
            } else {
                R.drawable.widget_sos_bg_ready
            }
            val titleColor = if (isBusy) COLOR_ON_SURFACE_VARIANT else COLOR_ON_SURFACE

            val contentDescription = when {
                isBusy && safeSimulationEnabled ->
                    localizedContext.getString(R.string.widget_sos_3tap_cd_busy_sim)

                isBusy ->
                    localizedContext.getString(R.string.widget_sos_3tap_cd_busy)

                safeSimulationEnabled ->
                    localizedContext.getString(
                        R.string.widget_sos_3tap_cd_progress_sim,
                        dotCount,
                        Sos3TapWidgetPolicy.REQUIRED_TAPS,
                    )

                else ->
                    localizedContext.getString(
                        R.string.widget_sos_3tap_cd_progress,
                        dotCount,
                        Sos3TapWidgetPolicy.REQUIRED_TAPS,
                    )
            }

            val tapIntent = Intent(context, Sos3TapWidgetProvider::class.java).apply {
                action = ACTION_SOS_TAP
            }
            val tapPendingIntent = NotificationCompatExt.createBroadcastActionPendingIntent(
                context = context,
                requestCode = REQUEST_CODE_SOS_TAP,
                intent = tapIntent,
            )

            return RemoteViews(context.packageName, R.layout.widget_sos_3tap).apply {
                setInt(R.id.widget_sos_3tap_root, "setBackgroundResource", backgroundResId)
                setContentDescription(R.id.widget_sos_3tap_root, contentDescription)
                setOnClickPendingIntent(R.id.widget_sos_3tap_root, tapPendingIntent)
                setTextViewText(
                    R.id.widget_sos_3tap_title,
                    localizedContext.getString(R.string.widget_sos_3tap_title),
                )
                setTextColor(R.id.widget_sos_3tap_title, titleColor)
                setViewVisibility(
                    R.id.widget_sos_3tap_sim_badge,
                    if (safeSimulationEnabled) View.VISIBLE else View.GONE,
                )
                setTextViewText(
                    R.id.widget_sos_3tap_sim_badge,
                    localizedContext.getString(R.string.widget_sos_3tap_sim_badge),
                )
                setImageViewResource(
                    R.id.widget_sos_dot_1,
                    if (dotCount >= 1) R.drawable.widget_sos_dot_filled else R.drawable.widget_sos_dot_empty,
                )
                setImageViewResource(
                    R.id.widget_sos_dot_2,
                    if (dotCount >= 2) R.drawable.widget_sos_dot_filled else R.drawable.widget_sos_dot_empty,
                )
                setImageViewResource(
                    R.id.widget_sos_dot_3,
                    if (dotCount >= 3) R.drawable.widget_sos_dot_filled else R.drawable.widget_sos_dot_empty,
                )
            }
        }

        private fun scheduleResetAlarm(
            context: Context,
            triggerAtElapsedMs: Long,
        ) {
            val alarmManager = runCatching {
                context.getSystemService(AlarmManager::class.java)
            }.getOrNull() ?: return
            val resetPendingIntent = createResetPendingIntent(context)
            runCatching {
                alarmManager.cancel(resetPendingIntent)
                alarmManager.set(
                    AlarmManager.ELAPSED_REALTIME,
                    triggerAtElapsedMs,
                    resetPendingIntent,
                )
            }
        }

        private fun cancelResetAlarm(context: Context) {
            val alarmManager = runCatching {
                context.getSystemService(AlarmManager::class.java)
            }.getOrNull() ?: return
            val resetPendingIntent = createResetPendingIntent(context)
            runCatching { alarmManager.cancel(resetPendingIntent) }
        }

        private fun createResetPendingIntent(context: Context) =
            NotificationCompatExt.createBroadcastActionPendingIntent(
                context = context,
                requestCode = REQUEST_CODE_SOS_RESET,
                intent = Intent(context, Sos3TapWidgetProvider::class.java).apply {
                    action = ACTION_SOS_RESET
                },
            )

        private fun readTapState(context: Context): SosTapSequenceState {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return SosTapSequenceState(
                tapCount = prefs.getInt(KEY_TAP_COUNT, 0),
                lastTapElapsedMs = prefs.getLong(KEY_LAST_TAP_ELAPSED_MS, -1L),
            )
        }

        private fun writeTapState(context: Context, state: SosTapSequenceState) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putInt(KEY_TAP_COUNT, state.tapCount)
                putLong(KEY_LAST_TAP_ELAPSED_MS, state.lastTapElapsedMs)
            }
        }

        private fun activeWidgetIds(
            context: Context,
            manager: AppWidgetManager? = runCatching { AppWidgetManager.getInstance(context) }.getOrNull(),
        ): IntArray {
            if (manager == null) return IntArray(0)
            return runCatching {
                manager.getAppWidgetIds(
                    ComponentName(context, Sos3TapWidgetProvider::class.java),
                )
            }.getOrDefault(IntArray(0))
        }
    }
}
