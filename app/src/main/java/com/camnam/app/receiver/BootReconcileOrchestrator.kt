package com.camnam.app.receiver

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import com.camnam.app.coordinator.PersistedRuntimeState
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.toPersistedRuntimeState
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.service.WatchdogService
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Abstraction for starting the `specialUse` [WatchdogService] safely across API 29–36.
 */
fun interface WatchdogLauncher {
    /**
     * Attempts to start `WatchdogService` (`specialUse` FGS).
     * Returns `true` if the start request succeeded, or `false` if blocked by OS/OEM FGS policy.
     */
    fun startWatchdog(): Boolean
}

/**
 * One-shot sticky query of whether the device is currently connected to external power.
 * Never registers a persistent `ACTION_BATTERY_CHANGED` receiver in `IDLE`.
 */
fun interface ChargingStateProvider {
    fun isDevicePluggedIn(): Boolean
}

@Singleton
class AndroidWatchdogLauncher @Inject constructor(
    @ApplicationContext private val context: Context,
) : WatchdogLauncher {
    override fun startWatchdog(): Boolean = WatchdogService.start(context)
}

@Singleton
class AndroidChargingStateProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : ChargingStateProvider {
    override fun isDevicePluggedIn(): Boolean {
        val batteryStatus = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val plugged = batteryStatus.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }
}

/**
 * Result of executing the boot / process-restart reconciliation protocol.
 */
data class BootReconcileOutcome(
    val ignoredAction: Boolean = false,
    val reconciledDispatched: Boolean = false,
    val watchdogStartAttempted: Boolean = false,
    val watchdogStarted: Boolean = false,
    val chargerAlarmRemainsArmed: Boolean = false,
)

/**
 * Shared boot and process-restart reconciliation orchestrator (`STATE_AND_INTERACTIONS.md §5.3`,
 * `ARCHITECTURE.md §3.1, §3.3`).
 *
 * Strictly enforces:
 * - Only `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` are accepted (never `LOCKED_BOOT_COMPLETED`).
 * - Starts **only** `specialUse` [WatchdogService] — never `camera`, `microphone`, `location`,
 *   or `mediaPlayback` FGS from boot.
 * - `direct` flavor starts `WatchdogService` persistently 24/7; `play` flavor starts it
 *   on-demand **only** while Charger Alarm is armed and the device is still plugged in.
 */
@Singleton
class BootReconcileOrchestrator internal constructor(
    private val capabilities: FlavorCapabilities,
    private val loadPersistedState: suspend () -> PersistedRuntimeState,
    private val chargingStateProvider: ChargingStateProvider,
    private val watchdogLauncher: WatchdogLauncher,
    private val safetyCoordinator: SafetyCoordinator,
    private val elapsedClockMs: () -> Long,
    private val loadSafeSimulationEnabled: suspend () -> Boolean = { false },
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) {
    @Inject
    constructor(
        capabilities: FlavorCapabilities,
        runtimeStateRepo: RuntimeStateRepo,
        configPreferencesRepo: ConfigPreferencesRepo,
        chargingStateProvider: ChargingStateProvider,
        watchdogLauncher: WatchdogLauncher,
        safetyCoordinator: SafetyCoordinator,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        capabilities = capabilities,
        loadPersistedState = { runtimeStateRepo.current().toPersistedRuntimeState() },
        chargingStateProvider = chargingStateProvider,
        watchdogLauncher = watchdogLauncher,
        safetyCoordinator = safetyCoordinator,
        elapsedClockMs = SystemClock::elapsedRealtime,
        loadSafeSimulationEnabled = { configPreferencesRepo.current().safeSimulationModeEnabled },
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    private val processReconciled = AtomicBoolean(false)

    suspend fun handleBootBroadcast(action: String?): BootReconcileOutcome {
        if (!isSupportedBootAction(action)) {
            return BootReconcileOutcome(ignoredAction = true)
        }

        val (persisted, loadFailed) = readPersistedStateSafe()
        val safeSimEnabled = loadFailed || readSafeSimulationFailClosed()
        val isPluggedIn = chargingStateProvider.isDevicePluggedIn()
        val nowElapsed = elapsedClockMs()

        val dispatched = dispatchProcessReconcileOnce(
            persisted = persisted,
            isDevicePluggedIn = isPluggedIn,
            elapsedMs = nowElapsed,
            safeSimulationEnabled = safeSimEnabled,
        )
        val shouldStart = shouldStartWatchdog(
            runsPersistentWatchdog = capabilities.runsPersistentWatchdog,
            chargerAlarmArmed = persisted.chargerAlarmArmed,
            isDevicePluggedIn = isPluggedIn,
        )

        var started = false
        if (shouldStart) {
            started = try {
                watchdogLauncher.startWatchdog()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_BOOT_RECONCILE, t)
                false
            }
            if (!started) {
                safetyCoordinator.dispatch(
                    SafetyEvent.FgsStartNotAllowed(
                        targetService = WATCHDOG_SERVICE_NAME,
                        reason = "boot_fgs_start_not_allowed",
                        elapsedMs = elapsedClockMs(),
                    ),
                )
            }
        }

        return BootReconcileOutcome(
            ignoredAction = false,
            reconciledDispatched = dispatched,
            watchdogStartAttempted = shouldStart,
            watchdogStarted = started,
            chargerAlarmRemainsArmed = persisted.chargerAlarmArmed && isPluggedIn,
        )
    }

    /**
     * Ensures `ProcessRestartReconcile` runs at most once on cold process startup (before any
     * live user/coordinator event has advanced `revision > 0L`), covering both cold UI launches
     * (`CamNamApplication`) and `START_STICKY` service restarts without `BOOT_COMPLETED`.
     */
    suspend fun ensureReconciledOnProcessStart(): Boolean {
        if (safetyCoordinator.snapshot.value.revision > 0L) {
            processReconciled.set(true)
            return false
        }
        if (processReconciled.get()) return false
        val (persisted, loadFailed) = readPersistedStateSafe()
        val safeSimEnabled = loadFailed || readSafeSimulationFailClosed()
        val isPluggedIn = chargingStateProvider.isDevicePluggedIn()
        return dispatchProcessReconcileOnce(
            persisted = persisted,
            isDevicePluggedIn = isPluggedIn,
            elapsedMs = elapsedClockMs(),
            safeSimulationEnabled = safeSimEnabled,
        )
    }

    /**
     * Alias retained for service startup callers.
     */
    suspend fun ensureReconciledOnServiceStart(): Boolean = ensureReconciledOnProcessStart()

    /**
     * Cold-start safe variant for [WatchdogService] and [SafetyTimerAlarmReceiver]:
     * if [SafetyCoordinator] is already live (`revision > 0L`), returns the live charger-armed
     * flag immediately without ever dispatching `ProcessRestartReconcile`. Otherwise dispatches
     * `ProcessRestartReconcile` once and awaits reducer settlement (`revision > 0L`).
     */
    suspend fun ensureReconciledAndAwaitSettled(
        settleTimeoutMs: Long = RECONCILE_SETTLE_TIMEOUT_MS,
    ): Boolean {
        val currentSnapshot = safetyCoordinator.snapshot.value
        if (currentSnapshot.revision > 0L) {
            processReconciled.set(true)
            return currentSnapshot.telemetry.chargerAlarmArmed
        }

        val (persisted, loadFailed) = readPersistedStateSafe()
        val safeSimEnabled = loadFailed || readSafeSimulationFailClosed()
        val isPluggedIn = chargingStateProvider.isDevicePluggedIn()
        val persistedChargerRemainsArmed = persisted.chargerAlarmArmed && isPluggedIn

        dispatchProcessReconcileOnce(
            persisted = persisted,
            isDevicePluggedIn = isPluggedIn,
            elapsedMs = elapsedClockMs(),
            safeSimulationEnabled = safeSimEnabled,
        )

        if (safetyCoordinator.snapshot.value.revision == 0L) {
            withTimeoutOrNull(settleTimeoutMs) {
                safetyCoordinator.snapshot.first { it.revision > 0L }
            }
        }

        val settled = safetyCoordinator.snapshot.value
        return if (settled.revision > 0L) {
            settled.telemetry.chargerAlarmArmed
        } else {
            persistedChargerRemainsArmed
        }
    }

    private suspend fun readPersistedStateSafe(): Pair<PersistedRuntimeState, Boolean> = try {
        loadPersistedState() to false
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        onDiagnosticError(TAG_BOOT_RECONCILE, t)
        // Proceed with defaults and force safeSimulationEnabled=true so persistent Watchdog starts.
        PersistedRuntimeState() to true
    }

    private suspend fun readSafeSimulationFailClosed(): Boolean = try {
        loadSafeSimulationEnabled()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        onDiagnosticError(TAG_BOOT_RECONCILE, t)
        true
    }

    private fun dispatchProcessReconcileOnce(
        persisted: PersistedRuntimeState,
        isDevicePluggedIn: Boolean,
        elapsedMs: Long,
        safeSimulationEnabled: Boolean,
    ): Boolean {
        if (safetyCoordinator.snapshot.value.revision > 0L) {
            processReconciled.set(true)
            return false
        }
        if (!processReconciled.compareAndSet(false, true)) return false
        safetyCoordinator.dispatch(
            SafetyEvent.ProcessRestartReconcile(
                persisted = persisted,
                isDevicePluggedIn = isDevicePluggedIn,
                elapsedMs = elapsedMs,
                safeSimulationEnabled = safeSimulationEnabled,
            ),
        )
        return true
    }

    companion object {
        const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
        const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
        const val WATCHDOG_SERVICE_NAME = "WatchdogService"
        const val RECONCILE_SETTLE_TIMEOUT_MS = 2_000L
        const val BOOT_RECEIVER_TIMEOUT_MS = 8_000L
        const val TAG_BOOT_RECEIVER = "BOOT_RECEIVER"
        const val TAG_BOOT_RECONCILE = "BOOT_RECONCILE"

        fun isSupportedBootAction(action: String?): Boolean =
            action == ACTION_BOOT_COMPLETED || action == ACTION_MY_PACKAGE_REPLACED

        /**
         * Bounded `goAsync()` execution wrapper with idempotent once-guard around [onFinish]
         * so slow Keystore/DataStore I/O on boot never triggers a 10s BroadcastReceiver ANR.
         */
        suspend fun runBoundedBootWork(
            timeoutMs: Long = BOOT_RECEIVER_TIMEOUT_MS,
            work: suspend () -> Unit,
            onFinish: () -> Unit,
            onTimeout: () -> Unit = {},
            onError: (Throwable) -> Unit = {},
        ): Boolean {
            val finishedOnce = AtomicBoolean(false)
            fun finishOnce() {
                if (finishedOnce.compareAndSet(false, true)) {
                    onFinish()
                }
            }
            return try {
                val completed = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                    work()
                    true
                }
                if (completed == null) {
                    onTimeout()
                    false
                } else {
                    true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onError(t)
                false
            } finally {
                finishOnce()
            }
        }

        /**
         * Flavor lifecycle invariant (`BUILD_AND_TEST_PLAN.md §1 Phase 2.2`, `ARCHITECTURE.md §3.1`):
         * - `direct`: runs `WatchdogService` (`specialUse`) persistently 24/7.
         * - `play`: runs `WatchdogService` on-demand ONLY while Charger Alarm is armed and plugged in.
         */
        fun shouldStartWatchdog(
            runsPersistentWatchdog: Boolean,
            chargerAlarmArmed: Boolean,
            isDevicePluggedIn: Boolean,
        ): Boolean = runsPersistentWatchdog || (chargerAlarmArmed && isDevicePluggedIn)
    }
}
