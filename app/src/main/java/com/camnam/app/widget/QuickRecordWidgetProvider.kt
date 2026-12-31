package com.camnam.app.widget

import android.Manifest
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.camnam.app.R
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared (`direct` + `play`) neutral Quick Stealth Record home screen widget
 * (`docs/UI_UX_SPEC.md §4.3`, `docs/ARCHITECTURE.md §3.1, §6.1`).
 *
 * - Zero idle polling (`updatePeriodMillis="0"`, zero wake locks).
 * - Uses fail-closed neutral icon & title from `NotificationCompatExt`.
 * - Routes every tap through `SafetyCoordinator.dispatch(WidgetQuickRecordToggle)`.
 */
@AndroidEntryPoint
class QuickRecordWidgetProvider : AppWidgetProvider() {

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
        super.onReceive(context, intent)
        if (intent.action == ACTION_TOGGLE_RECORD) {
            handleToggleTap(context.applicationContext)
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
                refreshWidgetsSuspending(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                    configPreferencesRepo = configPreferencesRepo,
                    explicitIds = appWidgetIds,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleToggleTap(appContext: Context) {
        val elapsedMs = SystemClock.elapsedRealtime()
        val pendingResult = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(SETTLE_TIMEOUT_MS)
                val currentSnapshot = safetyCoordinator.snapshot.value
                val hasCamera = hasCameraPermission(appContext)

                when (QuickRecordWidgetPolicy.resolveTapAction(currentSnapshot.state, hasCamera)) {
                    QuickRecordWidgetTapAction.DISPATCH_TOGGLE -> {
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

                refreshWidgetsSuspending(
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
        const val ACTION_TOGGLE_RECORD = "com.camnam.app.widget.action.TOGGLE_RECORD"
        const val REQUEST_CODE_TOGGLE = 3801
        private const val SETTLE_TIMEOUT_MS = 2_000L

        private const val COLOR_ON_SURFACE = 0xFFF1F5F9.toInt()
        private const val COLOR_ON_SURFACE_VARIANT = 0xFF94A3B8.toInt()
        private const val COLOR_ON_SURFACE_DISABLED = 0xFF64748B.toInt()

        fun syncAll(
            context: Context,
            safetyCoordinator: SafetyCoordinator,
            configPreferencesRepo: ConfigPreferencesRepo,
            scope: CoroutineScope,
            ioDispatcher: CoroutineDispatcher,
        ) {
            val appContext = context.applicationContext
            val widgetIds = activeWidgetIds(appContext)
            if (widgetIds.isEmpty()) return
            scope.launch(ioDispatcher) {
                refreshWidgetsSuspending(
                    context = appContext,
                    safetyCoordinator = safetyCoordinator,
                    configPreferencesRepo = configPreferencesRepo,
                    explicitIds = widgetIds,
                )
            }
        }

        internal suspend fun refreshWidgetsSuspending(
            context: Context,
            safetyCoordinator: SafetyCoordinator,
            configPreferencesRepo: ConfigPreferencesRepo,
            explicitIds: IntArray? = null,
        ) {
            val appContext = context.applicationContext
            val manager = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
                ?: return
            val widgetIds = explicitIds ?: activeWidgetIds(appContext, manager)
            if (widgetIds.isEmpty()) return

            val prefs = try {
                configPreferencesRepo.current()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ConfigPreferences()
            }

            val views = buildRemoteViews(
                context = appContext,
                state = safetyCoordinator.snapshot.value.state,
                hasCameraPermission = hasCameraPermission(appContext),
                neutralCustomTitle = prefs.neutralNotificationTitle,
                neutralIconId = prefs.neutralNotificationIconId,
            )
            runCatching { manager.updateAppWidget(widgetIds, views) }
        }

        private fun buildRemoteViews(
            context: Context,
            state: SafetyState,
            hasCameraPermission: Boolean,
            neutralCustomTitle: String,
            neutralIconId: Int,
        ): RemoteViews {
            val localizedContext = LocaleCompat.wrapContextForLocale(context)
            val visualState = QuickRecordWidgetPolicy.resolveVisualState(state, hasCameraPermission)
            val neutralTitle = NotificationCompatExt.resolveNeutralTitle(
                context = localizedContext,
                customTitle = neutralCustomTitle,
            )
            val neutralIconResId = NotificationCompatExt.resolveNeutralIconResId(neutralIconId)

            val backgroundResId = when (visualState) {
                QuickRecordWidgetVisualState.IDLE -> R.drawable.widget_bg_neutral
                QuickRecordWidgetVisualState.RECORDING -> R.drawable.widget_bg_recording
                QuickRecordWidgetVisualState.BUSY,
                QuickRecordWidgetVisualState.SETUP_REQUIRED,
                -> R.drawable.widget_bg_muted
            }
            val iconColor = when (visualState) {
                QuickRecordWidgetVisualState.IDLE -> COLOR_ON_SURFACE_VARIANT
                QuickRecordWidgetVisualState.RECORDING -> COLOR_ON_SURFACE
                QuickRecordWidgetVisualState.BUSY,
                QuickRecordWidgetVisualState.SETUP_REQUIRED,
                -> COLOR_ON_SURFACE_DISABLED
            }
            val labelColor = when (visualState) {
                QuickRecordWidgetVisualState.IDLE,
                QuickRecordWidgetVisualState.RECORDING,
                -> COLOR_ON_SURFACE

                QuickRecordWidgetVisualState.BUSY,
                QuickRecordWidgetVisualState.SETUP_REQUIRED,
                -> COLOR_ON_SURFACE_VARIANT
            }
            val actionLabel = when (visualState) {
                QuickRecordWidgetVisualState.IDLE ->
                    localizedContext.getString(R.string.widget_quick_record_action_idle)

                QuickRecordWidgetVisualState.RECORDING ->
                    localizedContext.getString(R.string.widget_quick_record_action_stop)

                QuickRecordWidgetVisualState.BUSY ->
                    localizedContext.getString(R.string.widget_quick_record_action_busy)

                QuickRecordWidgetVisualState.SETUP_REQUIRED ->
                    localizedContext.getString(R.string.widget_quick_record_action_setup)
            }
            val contentDescription = when (visualState) {
                QuickRecordWidgetVisualState.IDLE ->
                    localizedContext.getString(R.string.widget_quick_record_cd_idle, neutralTitle)

                QuickRecordWidgetVisualState.RECORDING ->
                    localizedContext.getString(
                        R.string.widget_quick_record_cd_recording,
                        neutralTitle,
                    )

                QuickRecordWidgetVisualState.BUSY ->
                    localizedContext.getString(R.string.widget_quick_record_cd_busy, neutralTitle)

                QuickRecordWidgetVisualState.SETUP_REQUIRED ->
                    localizedContext.getString(R.string.widget_quick_record_cd_setup, neutralTitle)
            }

            val toggleIntent = Intent(context, QuickRecordWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_RECORD
            }
            val togglePendingIntent = NotificationCompatExt.createBroadcastActionPendingIntent(
                context = context,
                requestCode = REQUEST_CODE_TOGGLE,
                intent = toggleIntent,
            )

            return RemoteViews(context.packageName, R.layout.widget_quick_record).apply {
                setInt(R.id.widget_quick_record_root, "setBackgroundResource", backgroundResId)
                setContentDescription(R.id.widget_quick_record_root, contentDescription)
                setOnClickPendingIntent(R.id.widget_quick_record_root, togglePendingIntent)
                setImageViewResource(R.id.widget_quick_record_icon, neutralIconResId)
                setInt(R.id.widget_quick_record_icon, "setColorFilter", iconColor)
                setTextViewText(R.id.widget_quick_record_label, actionLabel)
                setTextColor(R.id.widget_quick_record_label, labelColor)
            }
        }

        private fun activeWidgetIds(
            context: Context,
            manager: AppWidgetManager? = runCatching { AppWidgetManager.getInstance(context) }.getOrNull(),
        ): IntArray {
            if (manager == null) return IntArray(0)
            return runCatching {
                manager.getAppWidgetIds(
                    ComponentName(context, QuickRecordWidgetProvider::class.java),
                )
            }.getOrDefault(IntArray(0))
        }

        private fun hasCameraPermission(context: Context): Boolean = runCatching {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}
