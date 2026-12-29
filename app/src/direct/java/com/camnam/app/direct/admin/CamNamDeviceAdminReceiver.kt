package com.camnam.app.direct.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import com.camnam.app.R
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serialized unlock-event coordinator for `CamNamDeviceAdminReceiver`.
 *
 * Guarantees:
 * - Strictly FIFO processing via [enqueue] + single-consumer draining inside [mutex] so rapid
 *   `onPasswordFailed` -> `onPasswordSucceeded` broadcasts can never overtake each other.
 * - Single persistence owner: delegates `failedUnlockCount` persistence exclusively to
 *   [SafetyCoordinator] (`PersistRuntimeState` effect) — eliminating dual-writer DataStore races.
 * - Zero artificial 2s stall on failures #1/#2, `StealthRecord` failure #3, or normal unlocks
 *   (does NOT wait on `snapshot.revision` for non-state-changing events).
 * - Fail-closed Safe Simulation sync: aborts without dispatching if `persistedSim == true` and
 *   simulation telemetry cannot be confirmed before timeout.
 * - Transient persistence read errors return `null` and never poison `seededFromPersistence`.
 */
@Singleton
class FailedUnlockCoordinator internal constructor(
    private val reconcileAndAwaitSettled: suspend (Long) -> Unit,
    private val isIntruderAlertEnabled: suspend () -> Boolean,
    private val isSafeSimulationEnabled: suspend () -> Boolean,
    private val loadPersistedFailedCount: suspend () -> Int?,
    private val safetyCoordinator: SafetyCoordinator,
    private val settleTimeoutMs: Long = SETTLE_TIMEOUT_MS,
) {
    @Inject
    constructor(
        bootReconcileOrchestrator: BootReconcileOrchestrator,
        configPreferencesRepo: ConfigPreferencesRepo,
        runtimeStateRepo: RuntimeStateRepo,
        safetyCoordinator: SafetyCoordinator,
    ) : this(
        reconcileAndAwaitSettled = { timeout ->
            bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(timeout)
        },
        isIntruderAlertEnabled = {
            try {
                configPreferencesRepo.current().intruderAlertEnabled
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
        },
        isSafeSimulationEnabled = {
            try {
                configPreferencesRepo.current().safeSimulationModeEnabled
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                true // Fail-safe to simulation on DataStore/Keystore read fault.
            }
        },
        loadPersistedFailedCount = {
            try {
                runtimeStateRepo.current().failedUnlockCount.coerceAtLeast(0)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null // Do not poison seededFromPersistence on transient read errors.
            }
        },
        safetyCoordinator = safetyCoordinator,
    )

    private sealed interface UnlockSignal {
        val elapsedMs: Long

        data class Failed(override val elapsedMs: Long) : UnlockSignal
        data class Succeeded(override val elapsedMs: Long) : UnlockSignal
    }

    private val mutex = Mutex()
    private val signalQueue = Channel<UnlockSignal>(capacity = Channel.UNLIMITED)
    private var seededFromPersistence: Boolean = false
    private var inMemoryFailedCount: Int = 0

    fun enqueuePasswordFailed(elapsedMs: Long) {
        signalQueue.trySend(UnlockSignal.Failed(elapsedMs))
    }

    fun enqueuePasswordSucceeded(elapsedMs: Long) {
        signalQueue.trySend(UnlockSignal.Succeeded(elapsedMs))
    }

    suspend fun drainPending() {
        mutex.withLock {
            while (true) {
                val signal = signalQueue.tryReceive().getOrNull() ?: break
                when (signal) {
                    is UnlockSignal.Failed -> processPasswordFailedLocked(signal.elapsedMs)
                    is UnlockSignal.Succeeded -> processPasswordSucceededLocked(signal.elapsedMs)
                }
            }
        }
    }

    suspend fun handlePasswordFailed(
        isPersonalProfile: Boolean,
        elapsedMs: Long,
    ): Int? {
        if (!isPersonalProfile) return null
        return mutex.withLock {
            processPasswordFailedLocked(elapsedMs)
        }
    }

    suspend fun handlePasswordSucceeded(
        isPersonalProfile: Boolean,
        elapsedMs: Long,
    ): Boolean {
        if (!isPersonalProfile) return false
        return mutex.withLock {
            processPasswordSucceededLocked(elapsedMs)
        }
    }

    private suspend fun processPasswordFailedLocked(elapsedMs: Long): Int? {
        reconcileAndAwaitSettled(settleTimeoutMs)
        if (!isIntruderAlertEnabled()) return null

        if (!syncSafeSimulationIfNeeded(elapsedMs)) {
            return null // Fail closed: never emit intruder SMS if simulation sync timed out.
        }

        if (!seededFromPersistence) {
            val loaded = loadPersistedFailedCount()
            if (loaded != null) {
                inMemoryFailedCount = loaded.coerceAtLeast(0)
                seededFromPersistence = true
            }
        }

        val nextCount = inMemoryFailedCount + 1
        inMemoryFailedCount = nextCount

        // SafetyCoordinator is the single serialized persistence owner for failedUnlockCount.
        safetyCoordinator.dispatch(
            SafetyEvent.PasswordFailed(
                consecutiveCount = nextCount,
                elapsedMs = elapsedMs,
            ),
        )
        return nextCount
    }

    private suspend fun processPasswordSucceededLocked(elapsedMs: Long): Boolean {
        reconcileAndAwaitSettled(settleTimeoutMs)
        if (!seededFromPersistence) {
            val loaded = loadPersistedFailedCount()
            if (loaded != null) {
                inMemoryFailedCount = loaded.coerceAtLeast(0)
                seededFromPersistence = true
            }
        }
        // Skip unnecessary DataStore write and event dispatch on normal unlocks when already 0.
        if (seededFromPersistence && inMemoryFailedCount == 0) {
            return false
        }
        inMemoryFailedCount = 0
        safetyCoordinator.dispatch(SafetyEvent.PasswordSucceeded(elapsedMs = elapsedMs))
        return true
    }

    private suspend fun syncSafeSimulationIfNeeded(elapsedMs: Long): Boolean {
        val persistedSim = isSafeSimulationEnabled()
        if (!persistedSim || safetyCoordinator.snapshot.value.telemetry.safeSimulationEnabled) {
            return true
        }
        safetyCoordinator.dispatch(
            SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = elapsedMs),
        )
        val synced = withTimeoutOrNull(settleTimeoutMs) {
            safetyCoordinator.snapshot.first { it.telemetry.safeSimulationEnabled }
        }
        return synced != null || safetyCoordinator.snapshot.value.telemetry.safeSimulationEnabled
    }

    companion object {
        const val SETTLE_TIMEOUT_MS = 2_000L
    }
}

/**
 * Direct-flavor `DeviceAdminReceiver` (`src/direct` only, guarded by `BIND_DEVICE_ADMIN`).
 *
 * Strictly complies with Android 10–16 (`ARCHITECTURE.md §3.1, §6.2`):
 * - Overrides **ONLY** the 3-argument `onPasswordFailed(context, intent, user)` and
 *   `onPasswordSucceeded(context, intent, user)` (never deprecated 2-arg versions).
 * - Immediately drops Work Profile callbacks (`user != Process.myUserHandle()`).
 * - Enqueues synchronously onto a FIFO queue before draining under `goAsync()` with an
 *   `AtomicBoolean` once-guard + `invokeOnCompletion` and a `7_000ms` budget.
 */
@AndroidEntryPoint
class CamNamDeviceAdminReceiver : DeviceAdminReceiver() {

    @Inject
    lateinit var failedUnlockCoordinator: FailedUnlockCoordinator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onPasswordFailed(context: Context, intent: Intent, user: UserHandle) {
        if (!isCurrentPersonalUser(user)) return
        failedUnlockCoordinator.enqueuePasswordFailed(SystemClock.elapsedRealtime())
        drainAsync()
    }

    override fun onPasswordSucceeded(context: Context, intent: Intent, user: UserHandle) {
        if (!isCurrentPersonalUser(user)) return
        failedUnlockCoordinator.enqueuePasswordSucceeded(SystemClock.elapsedRealtime())
        drainAsync()
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        context.getString(R.string.device_admin_disable_warning)

    private fun drainAsync() {
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        try {
            val job = applicationScope.launch(ioDispatcher) {
                try {
                    withTimeoutOrNull(BROADCAST_BUDGET_MS) {
                        failedUnlockCoordinator.drainPending()
                    }
                } finally {
                    finishOnce()
                }
            }
            job.invokeOnCompletion { finishOnce() }
        } catch (_: Throwable) {
            finishOnce()
        }
    }

    companion object {
        const val BROADCAST_BUDGET_MS = 7_000L

        fun isCurrentPersonalUser(
            user: UserHandle,
            myUser: UserHandle = Process.myUserHandle(),
        ): Boolean = user == myUser
    }
}
