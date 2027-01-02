package com.camnam.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.engine.power.PowerTriggerEngine
import com.camnam.app.gateway.BatteryAlertGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.FullScreenIntentGateway
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.receiver.ChargerConnectionReceiver
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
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
    lateinit var fullScreenIntentGateway: FullScreenIntentGateway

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
    lateinit var sirenStrobeEngine: SirenStrobeEngine

    @Inject
    lateinit var fieldDiagnosticStore: FieldDiagnosticStore

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is Error) {
            fieldDiagnosticStore.recordFatalSync(tag = TAG_WATCHDOG_FGS, throwable = throwable)
            throw throwable
        }
        fieldDiagnosticStore.recordAsync(
            severity = DiagnosticSeverity.ENGINE_ERROR,
            tag = TAG_WATCHDOG_FGS,
            throwable = throwable,
        )
    }

    private val serviceScope by lazy {
        CoroutineScope(SupervisorJob() + ioDispatcher + serviceExceptionHandler)
    }
    private val monitorLock = Any()
    private val notificationLock = Any()
    private val reconciledReady = AtomicBoolean(false)
    private var neutralPrefsObserverJob: Job? = null

    @Volatile
    private var fallbackAlarmHosted: Boolean = false

    @Volatile
    private var ownedFallbackGeneration: Long? = null

    @Volatile
    private var persistedChargerRemainsArmed: Boolean = false

    @Volatile
    private var lastNeutralTitle: String? = null

    @Volatile
    private var lastNeutralIconId: Int = 0

    @Volatile
    private var lastPower4xAction: String = "STEALTH_RECORD"

    private var receiversRegistered: Boolean = false
    private var chargerReceiver: ChargerConnectionReceiver? = null
    private var screenToggleReceiver: BroadcastReceiver? = null
    private var batteryGatewayActive: Boolean = false
    private var simMonitorActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        synchronized(notificationLock) {
            isServiceRunning = true
        }
        // Synchronously satisfy the 5-second FGS SLA before any async I/O.
        val promoted = promoteToForeground(
            customTitle = lastNeutralTitle,
            iconId = lastNeutralIconId,
            chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
        )
        if (!promoted) {
            synchronized(notificationLock) {
                isServiceRunning = false
            }
            stopSelf()
            return
        }
        registerEventDrivenMonitors()
        startStartupReconcileAndObservation()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(notificationLock) {
            isServiceRunning = true
        }
        when (intent?.action) {
            ACTION_START_FALLBACK_ALARM -> {
                val mode = AlarmService.parseMode(intent.getStringExtra(AlarmService.EXTRA_ALARM_MODE))
                val withTorch = intent.getBooleanExtra(AlarmService.EXTRA_WITH_TORCH, false)
                val overrideDnd = intent.getBooleanExtra(AlarmService.EXTRA_OVERRIDE_DND, false)
                startHostedFallbackAlarm(
                    mode = mode,
                    withTorch = withTorch,
                    overrideDnd = overrideDnd,
                )
            }

            ACTION_STOP_FALLBACK_ALARM -> {
                val restore = intent.getBooleanExtra(AlarmService.EXTRA_RESTORE_VOLUME_AND_DND, true)
                stopHostedFallbackAlarm(restoreVolumeAndDnd = restore)
                if (shouldStopForPlayIdle()) {
                    stopWatchdogCleanly()
                    return START_NOT_STICKY
                }
            }

            ACTION_STOP_IF_IDLE -> {
                if (shouldStopForPlayIdle()) {
                    stopWatchdogCleanly()
                    return START_NOT_STICKY
                }
            }

            ACTION_REFRESH_NOTIFICATION -> {
                updateForegroundNotification(
                    customTitle = lastNeutralTitle,
                    iconId = lastNeutralIconId,
                    chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
                )
            }
        }

        // Re-ensure foreground promotion synchronously on every start command.
        val promoted = promoteToForeground(
            customTitle = lastNeutralTitle,
            iconId = lastNeutralIconId,
            chargerArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
        )
        if (!promoted) {
            stopWatchdogCleanly()
            return START_NOT_STICKY
        }
        registerEventDrivenMonitors()

        return if (capabilities.runsPersistentWatchdog ||
            safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed ||
            persistedChargerRemainsArmed ||
            fallbackAlarmHosted
        ) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        neutralPrefsObserverJob?.cancel()
        neutralPrefsObserverJob = null
        synchronized(notificationLock) {
            isServiceRunning = false
        }
        if (fallbackAlarmHosted) {
            stopHostedFallbackAlarm(restoreVolumeAndDnd = true)
        }
        unregisterEventDrivenMonitors()
        powerTriggerEngine.reset()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildWatchdogNotification(
        customTitle: String?,
        iconId: Int,
        chargerArmed: Boolean,
    ): Notification {
        val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(this)
        if (legacyChannelDeleted.compareAndSet(false, true)) {
            NotificationCompatExt.deleteChannel(this, LEGACY_CHANNEL_ID)
        }
        NotificationCompatExt.ensureChannel(
            context = this,
            channelId = CHANNEL_ID,
            name = localizedContext.getString(R.string.notif_channel_watchdog_name),
            description = localizedContext.getString(R.string.notif_channel_watchdog_desc),
            importance = NotificationManager.IMPORTANCE_MIN,
            silent = true,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )

        val title = NotificationCompatExt.resolveNeutralTitle(localizedContext, customTitle)
        val smallIconRes = NotificationCompatExt.resolveNeutralIconResId(iconId)
        val text = if (chargerArmed) {
            localizedContext.getString(R.string.notif_watchdog_text_charger_armed)
        } else {
            localizedContext.getString(R.string.notif_watchdog_text_default)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = NotificationCompatExt.createContentActivityPendingIntent(
            context = this,
            requestCode = REQUEST_CODE_OPEN_APP,
            intent = launchIntent,
            mode = BalStartMode.ALLOW_IF_VISIBLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun promoteToForeground(
        customTitle: String?,
        iconId: Int,
        chargerArmed: Boolean,
    ): Boolean {
        return try {
            val notification = buildWatchdogNotification(
                customTitle = customTitle,
                iconId = iconId,
                chargerArmed = chargerArmed,
            )
            ServiceCompatExt.startForegroundTyped(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = notification,
                type = CamNamFgsType.SPECIAL_USE,
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Error) {
            throw err
        } catch (t: Throwable) {
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = TAG_WATCHDOG_FGS,
                throwable = t,
            )
            false
        }
    }

    private fun updateForegroundNotification(
        customTitle: String?,
        iconId: Int,
        chargerArmed: Boolean,
    ) {
        synchronized(notificationLock) {
            if (!isServiceRunning) return
            runCatching {
                val notification = buildWatchdogNotification(
                    customTitle = customTitle,
                    iconId = iconId,
                    chargerArmed = chargerArmed,
                )
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, notification)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (err is Error) throw err
                fieldDiagnosticStore.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = TAG_WATCHDOG_FGS,
                    throwable = err,
                )
            }
        }
    }

    private fun registerEventDrivenMonitors() = synchronized(monitorLock) {
        if (receiversRegistered) return@synchronized
        receiversRegistered = true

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
                            resolvePower4xHapticPattern(lastPower4xAction)?.let { pattern ->
                                com.camnam.app.compat.HapticCompat.performPattern(
                                    context = this@WatchdogService,
                                    pattern = pattern,
                                )
                            }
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

    private fun unregisterEventDrivenMonitors() = synchronized(monitorLock) {
        if (!receiversRegistered) return@synchronized
        receiversRegistered = false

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

    private fun startHostedFallbackAlarm(
        mode: AlarmMode,
        withTorch: Boolean,
        overrideDnd: Boolean,
    ) {
        fallbackAlarmHosted = true
        ownedFallbackGeneration = sirenStrobeEngine.start(
            withTorch = withTorch,
            overrideDnd = overrideDnd,
        )
        runCatching {
            val notification = AlarmService.buildAlarmNotification(
                context = this,
                mode = mode,
                isDirectFlavor = capabilities.isDirectFlavor,
                fullScreenIntentGateway = fullScreenIntentGateway,
            )
            val notificationId = AlarmService.notificationIdFor(mode, isFallback = true)
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(notificationId, notification)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            if (err is Error) throw err
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = TAG_WATCHDOG_FGS,
                throwable = err,
            )
        }
    }

    private fun stopHostedFallbackAlarm(restoreVolumeAndDnd: Boolean) {
        fallbackAlarmHosted = false
        val gen = ownedFallbackGeneration
        ownedFallbackGeneration = null
        if (gen != null) {
            sirenStrobeEngine.stop(
                restoreVolumeAndDnd = restoreVolumeAndDnd,
                expectedGeneration = gen,
            )
        }
        NotificationCompatExt.cancelNotification(this, AlarmService.FALLBACK_NOTIFICATION_ID)
        NotificationCompatExt.cancelNotification(this, AlarmService.CHARGER_NOTIFICATION_ID)
    }

    private fun startStartupReconcileAndObservation() {
        serviceScope.launch {
            val chargerRemainsArmed = bootReconcileOrchestrator.ensureReconciledAndAwaitSettled()
            persistedChargerRemainsArmed = chargerRemainsArmed
            reconciledReady.set(true)

            val initialPrefs = runCatching { configPreferencesRepo.current() }.getOrNull()
            lastNeutralTitle = initialPrefs?.neutralNotificationTitle
            lastNeutralIconId = initialPrefs?.neutralNotificationIconId ?: 0
            lastPower4xAction = initialPrefs?.power4xAction ?: "STEALTH_RECORD"

            val effectiveChargerArmed =
                safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed ||
                    (chargerRemainsArmed && safetyCoordinator.snapshot.value.revision == 0L)

            updateForegroundNotification(
                customTitle = lastNeutralTitle,
                iconId = lastNeutralIconId,
                chargerArmed = effectiveChargerArmed,
            )

            if (shouldStopForPlayIdle()) {
                stopWatchdogCleanly()
                return@launch
            }

            // Purely reactive observation (zero polling) so S12 Neutral Presence edits
            // (title/iconId), 4x Power action, and charger-armed state stay in sync live.
            neutralPrefsObserverJob?.cancel()
            neutralPrefsObserverJob = launch {
                val neutralPrefsFlow = configPreferencesRepo.data
                    .map { prefs ->
                        lastPower4xAction = prefs.power4xAction
                        prefs.neutralNotificationTitle to prefs.neutralNotificationIconId
                    }
                    .catch { emit("" to 0) }
                    .distinctUntilChanged()

                val chargerArmedFlow = safetyCoordinator.snapshot
                    .map { snap ->
                        snap.telemetry.chargerAlarmArmed ||
                            (persistedChargerRemainsArmed && snap.revision == 0L)
                    }
                    .distinctUntilChanged()

                combine(neutralPrefsFlow, chargerArmedFlow) { (title, iconId), armed ->
                    Triple(title, iconId, armed)
                }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { (title, iconId, armed) ->
                        lastNeutralTitle = title
                        lastNeutralIconId = iconId
                        updateForegroundNotification(
                            customTitle = title,
                            iconId = iconId,
                            chargerArmed = armed,
                        )
                    }
            }

            // Purely reactive observation (zero polling) to enforce Play on-demand teardown.
            // Guard against revision == 0L so a play reboot while armed never tears down prematurely.
            safetyCoordinator.snapshot.collect { snapshot ->
                val settledOrUnarmed = snapshot.revision > 0L || !persistedChargerRemainsArmed
                if (!capabilities.runsPersistentWatchdog &&
                    settledOrUnarmed &&
                    !snapshot.telemetry.chargerAlarmArmed &&
                    !fallbackAlarmHosted
                ) {
                    stopWatchdogCleanly()
                }
            }
        }
    }

    private fun shouldStopForPlayIdle(): Boolean = evaluatePlayIdleTeardown(
        runsPersistentWatchdog = capabilities.runsPersistentWatchdog,
        reconciledReady = reconciledReady.get(),
        fallbackAlarmHosted = fallbackAlarmHosted,
        chargerAlarmArmed = safetyCoordinator.snapshot.value.telemetry.chargerAlarmArmed,
        persistedChargerRemainsArmed = persistedChargerRemainsArmed,
        coordinatorRevision = safetyCoordinator.snapshot.value.revision,
    )

    private fun stopWatchdogCleanly() {
        neutralPrefsObserverJob?.cancel()
        neutralPrefsObserverJob = null
        synchronized(notificationLock) {
            isServiceRunning = false
        }
        unregisterEventDrivenMonitors()
        ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
        stopSelf()
    }

    companion object {
        private const val TAG_WATCHDOG_FGS = "WATCHDOG_FGS"
        private const val LEGACY_CHANNEL_ID = "camnam_watchdog_channel"
        const val CHANNEL_ID = "camnam_watchdog_channel_v2"
        private val legacyChannelDeleted = AtomicBoolean(false)
        const val NOTIFICATION_ID = NotificationCompatExt.NotificationIds.WATCHDOG
        private const val REQUEST_CODE_OPEN_APP = 1001
        const val ACTION_START = "com.camnam.app.service.WatchdogService.ACTION_START"
        const val ACTION_STOP_IF_IDLE = "com.camnam.app.service.WatchdogService.ACTION_STOP_IF_IDLE"
        const val ACTION_REFRESH_NOTIFICATION =
            "com.camnam.app.service.WatchdogService.ACTION_REFRESH_NOTIFICATION"
        const val ACTION_START_FALLBACK_ALARM =
            "com.camnam.app.service.WatchdogService.ACTION_START_FALLBACK_ALARM"
        const val ACTION_STOP_FALLBACK_ALARM =
            "com.camnam.app.service.WatchdogService.ACTION_STOP_FALLBACK_ALARM"

        @Volatile
        internal var isServiceRunning: Boolean = false

        /**
         * Pure-Kotlin haptic pattern selector for 4x Power trigger (`ISS-12`).
         * Returns `null` when 4x Power action is disabled (`"OFF"`).
         */
        internal fun resolvePower4xHapticPattern(
            power4xAction: String,
        ): com.camnam.app.compat.HapticPattern? = when (power4xAction.trim().uppercase()) {
            "OFF", "DISABLED" -> null
            "SOS" -> com.camnam.app.compat.HapticPattern.EMERGENCY_CONFIRM
            else -> com.camnam.app.compat.HapticPattern.CONFIRM_CLICK
        }

        /**
         * Pure-Kotlin evaluator for Play-flavor on-demand teardown (unit-testable on JVM).
         */
        internal fun evaluatePlayIdleTeardown(
            runsPersistentWatchdog: Boolean,
            reconciledReady: Boolean,
            fallbackAlarmHosted: Boolean,
            chargerAlarmArmed: Boolean,
            persistedChargerRemainsArmed: Boolean,
            coordinatorRevision: Long,
        ): Boolean {
            if (runsPersistentWatchdog) return false
            if (!reconciledReady) return false
            if (fallbackAlarmHosted) return false
            val armedInPersistedBeforeSettle = persistedChargerRemainsArmed && coordinatorRevision == 0L
            return !chargerAlarmArmed && !armedInPersistedBeforeSettle
        }

        /**
         * Pure-Kotlin dispatch plan for [stopIfIdle] / [stopFallbackAlarm] preventing spurious
         * Watchdog spawns in `play` when the service is not running and preventing unconditional
         * `stopService()` from killing a hosted fallback alarm.
         */
        internal fun resolveControlActionWhenRunning(
            running: Boolean,
            action: String,
        ): String? = if (running) action else null

        fun start(context: Context): Boolean {
            val intent = Intent(context, WatchdogService::class.java).apply {
                action = ACTION_START
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        /**
         * Refreshes the active Watchdog foreground notification (e.g., after live EN/AR locale switch)
         * ONLY if [WatchdogService] is currently running — never spawns Watchdog in `play` idle.
         */
        fun refreshNotificationIfRunning(context: Context) {
            val action = resolveControlActionWhenRunning(
                running = isServiceRunning,
                action = ACTION_REFRESH_NOTIFICATION,
            ) ?: return
            val intent = Intent(context, WatchdogService::class.java).apply {
                this.action = action
            }
            runCatching { context.startService(intent) }
        }

        /**
         * Routes fallback siren/strobe playback into the already-running [WatchdogService] when
         * API 31+ blocks background `AlarmService` (`mediaPlayback` FGS) starts (e.g. `play` on
         * `ACTION_POWER_DISCONNECTED`).
         */
        fun startFallbackAlarm(
            context: Context,
            mode: AlarmMode,
            withTorch: Boolean,
            overrideDnd: Boolean,
        ): Boolean {
            val intent = Intent(context, WatchdogService::class.java).apply {
                action = ACTION_START_FALLBACK_ALARM
                putExtra(AlarmService.EXTRA_ALARM_MODE, mode.name)
                putExtra(AlarmService.EXTRA_WITH_TORCH, withTorch)
                putExtra(AlarmService.EXTRA_OVERRIDE_DND, overrideDnd)
            }
            // Prefer startService when WatchdogService is already active in foreground;
            // fall back to startForegroundServiceSafe otherwise.
            val delivered = if (isServiceRunning) {
                runCatching { context.startService(intent) != null }.getOrDefault(false)
            } else {
                false
            }
            return delivered || ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun stopFallbackAlarm(
            context: Context,
            restoreVolumeAndDnd: Boolean = true,
        ) {
            NotificationCompatExt.cancelNotification(context, AlarmService.FALLBACK_NOTIFICATION_ID)
            NotificationCompatExt.cancelNotification(context, AlarmService.CHARGER_NOTIFICATION_ID)
            val action = resolveControlActionWhenRunning(
                running = isServiceRunning,
                action = ACTION_STOP_FALLBACK_ALARM,
            ) ?: return
            val intent = Intent(context, WatchdogService::class.java).apply {
                this.action = action
                putExtra(AlarmService.EXTRA_RESTORE_VOLUME_AND_DND, restoreVolumeAndDnd)
            }
            runCatching { context.startService(intent) }
        }

        fun stopIfIdle(context: Context) {
            val action = resolveControlActionWhenRunning(
                running = isServiceRunning,
                action = ACTION_STOP_IF_IDLE,
            ) ?: return
            val intent = Intent(context, WatchdogService::class.java).apply {
                this.action = action
            }
            // Deliver ACTION_STOP_IF_IDLE instead of unconditional stopService() so an active
            // hosted fallback alarm (e.g. SafetyTimerAlarm / ChargerAlarm) is never killed.
            runCatching { context.startService(intent) }
        }
    }
}
