package com.camnam.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.power.PowerTriggerEngine
import com.camnam.app.gateway.BatteryAlertGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.receiver.ChargerConnectionReceiver
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight, 100% event-driven passive watchdog (`foregroundServiceType="specialUse"`).
 *
 * Flavor Lifecycle Invariant (`docs/ARCHITECTURE.md §3.1`, `docs/BUILD_AND_TEST_PLAN.md §1 Phase 2.2`):
 * - `direct`: Runs persistently 24/7 (`START_STICKY`) hosting `ChargerConnectionReceiver`,
 *   `ACTION_SCREEN_ON/OFF` -> [PowerTriggerEngine], two-stage [BatteryAlertGateway], and
 *   [SimMonitorGateway].
 * - `play`: Runs **on-demand ONLY while Charger Unplug Alarm is armed** (or while hosting an
 *   active fallback alarm) and stops itself immediately when disarmed to maintain `0%` idle footprint.
 *
 * Power Invariants:
 * - Strictly ZERO `PARTIAL_WAKE_LOCK` held in `WatchdogService`.
 * - Strictly ZERO polling loops, timers, or idle `ACTION_BATTERY_CHANGED` listeners.
 */
@AndroidEntryPoint
class WatchdogService : Service() {

    @Inject
    lateinit var capabilities: FlavorCapabilities

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var powerTriggerEngine: PowerTriggerEngine

    @Inject
    lateinit var batteryAlertGateway: BatteryAlertGateway

    @Inject
    lateinit var simMonitorGateway: SimMonitorGateway

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val serviceScope by lazy { CoroutineScope(SupervisorJob() + ioDispatcher) }
    private val receiversRegistered = AtomicBoolean(false)
    private val reconciledReady = AtomicBoolean(false)

    @Volatile
    private var fallbackAlarmHosted: Boolean = false

    private var chargerReceiver: ChargerConnectionReceiver? = null
    private var screenToggleReceiver: BroadcastReceiver? = null
    private var batteryGatewayActive: Boolean = false
    private var simMonitorActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // Synchronously satisfy the 5-second FGS SLA before any async I/O.
        promoteToForeground(
            customTitle = null,
            chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
        )
        registerEventDrivenMonitors()
        startStartupReconcileAndObservation()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_IF_IDLE) {
            if (shouldStopForPlayIdle()) {
                stopWatchdogCleanly()
                return START_NOT_STICKY
            }
        }

        // Re-ensure foreground promotion synchronously on every start command.
        promoteToForeground(
            customTitle = null,
            chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
        )
        registerEventDrivenMonitors()

        return if (capabilities.runsPersistentWatchdog ||
            safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed ||
            fallbackAlarmHosted
        ) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterEventDrivenMonitors()
        powerTriggerEngine.reset()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(
        customTitle: String?,
        chargerArmed: Boolean,
    ) {
        NotificationCompatExt.ensureChannel(
            context = this,
            channelId = CHANNEL_ID,
            name = getString(R.string.notif_channel_watchdog_name),
            description = getString(R.string.notif_channel_watchdog_desc),
            importance = NotificationManager.IMPORTANCE_LOW,
            silent = true,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )

        val title = customTitle?.takeIf { it.isNotBlank() }
            ?: getString(R.string.notif_watchdog_title_default)
        val text = if (chargerArmed) {
            getString(R.string.notif_watchdog_text_charger_armed)
        } else {
            getString(R.string.notif_watchdog_text_default)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        ServiceCompatExt.startForegroundTyped(
            service = this,
            notificationId = NOTIFICATION_ID,
            notification = notification,
            type = CamNamFgsType.SPECIAL_USE,
        )
    }

    private fun registerEventDrivenMonitors() {
        if (!receiversRegistered.compareAndSet(false, true)) return

        // 1. Shared Charger Unplug monitor (dynamic, zero static registration)
        val charger = ChargerConnectionReceiver {
            safetyCoordinator.dispatch(
                SafetyEvent.ChargerDisconnected(elapsedMs = SystemClock.elapsedRealtime()),
            )
        }
        CompatLayer.registerDynamicReceiver(
            context = this,
            receiver = charger,
            filter = IntentFilter(Intent.ACTION_POWER_DISCONNECTED),
            exported = true,
        )
        chargerReceiver = charger

        // 2. Direct-only 4x Power Button detector (ACTION_SCREEN_ON / ACTION_SCREEN_OFF)
        if (capabilities.supportsPowerTrigger) {
            val screenReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    if (action != Intent.ACTION_SCREEN_ON && action != Intent.ACTION_SCREEN_OFF) {
                        return
                    }
                    when (val result = powerTriggerEngine.onScreenToggle()) {
                        is PowerTriggerEngine.TriggerResult.Triggered -> {
                            safetyCoordinator.dispatch(
                                SafetyEvent.PowerButton4xTriggered(elapsedMs = result.triggeredAtMs),
                            )
                        }
                        else -> Unit
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            CompatLayer.registerDynamicReceiver(
                context = this,
                receiver = screenReceiver,
                filter = filter,
                exported = true,
            )
            screenToggleReceiver = screenReceiver
        }

        // 3. Direct-only two-stage ACTION_BATTERY_LOW monitor (zero idle ACTION_BATTERY_CHANGED)
        if (capabilities.supportsBatteryAlerts) {
            batteryAlertGateway.register(this)
            batteryGatewayActive = true
        }

        // 4. Direct-only SIM subscription monitor (OnSubscriptionsChangedListener, zero static SIM_STATE_CHANGED)
        if (capabilities.supportsSimMonitor) {
            simMonitorGateway.startMonitoring(this)
            simMonitorActive = true
        }
    }

    private fun unregisterEventDrivenMonitors() {
        if (!receiversRegistered.compareAndSet(true, false)) return

        chargerReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        chargerReceiver = null

        screenToggleReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        screenToggleReceiver = null

        if (batteryGatewayActive) {
            runCatching { batteryAlertGateway.unregister(this) }
            batteryGatewayActive = false
        }

        if (simMonitorActive) {
            runCatching { simMonitorGateway.stopMonitoring() }
            simMonitorActive = false
        }
    }

    private fun startStartupReconcileAndObservation() {
        serviceScope.launch {
            bootReconcileOrchestrator.ensureReconciledOnServiceStart()
            reconciledReady.set(true)

            val customTitle = runCatching {
                configPreferencesRepo.current().neutralNotificationTitle
            }.getOrNull()

            if (!customTitle.isNullOrBlank()) {
                promoteToForeground(
                    customTitle = customTitle,
                    chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
                )
            }

            if (shouldStopForPlayIdle()) {
                stopWatchdogCleanly()
                return@launch
            }

            // Purely reactive observation (zero polling) to enforce Play on-demand teardown
            safetyCoordinator.snapshot.collect { snapshot ->
                if (!capabilities.runsPersistentWatchdog &&
                    !snapshot.telemetry.chargerAlarmArmed &&
                    !fallbackAlarmHosted
                ) {
                    stopWatchdogCleanly()
                }
            }
        }
    }

    private fun shouldStopForPlayIdle(): Boolean =
        !capabilities.runsPersistentWatchdog &&
            reconciledReady.get() &&
            !safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed &&
            !fallbackAlarmHosted

    private fun stopWatchdogCleanly() {
        unregisterEventDrivenMonitors()
        ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
        stopSelf()
    }

    companion object {
        const val CHANNEL_ID = "camnam_watchdog_channel"
        const val NOTIFICATION_ID = 1001
        private const val REQUEST_CODE_OPEN_APP = 1001
        const val ACTION_START = "com.camnam.app.service.WatchdogService.ACTION_START"
        const val ACTION_STOP_IF_IDLE = "com.camnam.app.service.WatchdogService.ACTION_STOP_IF_IDLE"

        fun start(context: Context): Boolean {
            val intent = Intent(context, WatchdogService::class.java).apply {
                action = ACTION_START
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun stopIfIdle(context: Context) {
            val intent = Intent(context, WatchdogService::class.java)
            runCatching { context.stopService(intent) }
        }
    }
}
