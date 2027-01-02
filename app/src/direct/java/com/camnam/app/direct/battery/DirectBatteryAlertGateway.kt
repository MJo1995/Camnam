package com.camnam.app.direct.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import com.camnam.app.compat.CompatLayer
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.BatteryAlertGateway
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Port abstracting dynamic receiver registration and sticky battery reads for pure-JVM testing.
 */
interface BatteryReceiverPort {
    fun registerStage1(
        context: Context?,
        onBatteryLow: () -> Unit,
        onBatteryOkay: () -> Unit,
        onPowerConnected: () -> Unit,
    )

    fun unregisterStage1(context: Context?)

    fun registerStage2BatteryChanged(
        context: Context?,
        onBatteryChanged: (batteryPct: Int, isPluggedIn: Boolean) -> Unit,
    )

    fun unregisterStage2BatteryChanged(context: Context?)

    fun readCurrentBatterySnapshot(context: Context?): Pair<Int, Boolean>?
}

@Singleton
class AndroidBatteryReceiverPort @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
) : BatteryReceiverPort {

    private val portLock = Any()
    private var stage1Receiver: BatteryAlertReceiver? = null
    private var stage2Receiver: BatteryAlertReceiver? = null

    override fun registerStage1(
        context: Context?,
        onBatteryLow: () -> Unit,
        onBatteryOkay: () -> Unit,
        onPowerConnected: () -> Unit,
    ) {
        synchronized(portLock) {
            if (stage1Receiver != null) return
            val targetContext = context?.applicationContext ?: appContext
            val receiver = BatteryAlertReceiver(
                onBatteryLow = onBatteryLow,
                onBatteryOkay = onBatteryOkay,
                onPowerConnected = onPowerConnected,
            )
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            CompatLayer.registerDynamicReceiver(
                context = targetContext,
                receiver = receiver,
                filter = filter,
                exported = true,
            )
            stage1Receiver = receiver
        }
    }

    override fun unregisterStage1(context: Context?) {
        val receiver = synchronized(portLock) {
            val existing = stage1Receiver ?: return
            stage1Receiver = null
            existing
        }
        val targetContext = context?.applicationContext ?: appContext
        runCatching { targetContext.unregisterReceiver(receiver) }
    }

    override fun registerStage2BatteryChanged(
        context: Context?,
        onBatteryChanged: (batteryPct: Int, isPluggedIn: Boolean) -> Unit,
    ) {
        synchronized(portLock) {
            if (stage2Receiver != null) return
            val targetContext = context?.applicationContext ?: appContext
            val receiver = BatteryAlertReceiver(onBatteryChanged = onBatteryChanged)
            CompatLayer.registerDynamicReceiver(
                context = targetContext,
                receiver = receiver,
                filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                exported = true,
            )
            stage2Receiver = receiver
        }
    }

    override fun unregisterStage2BatteryChanged(context: Context?) {
        val receiver = synchronized(portLock) {
            val existing = stage2Receiver ?: return
            stage2Receiver = null
            existing
        }
        val targetContext = context?.applicationContext ?: appContext
        runCatching { targetContext.unregisterReceiver(receiver) }
    }

    override fun readCurrentBatterySnapshot(context: Context?): Pair<Int, Boolean>? {
        val targetContext = context?.applicationContext ?: appContext
        // One-shot sticky query — zero persistent listener registered in IDLE.
        val sticky = runCatching {
            targetContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return null
        val pct = BatteryAlertReceiver.extractBatteryPct(
            level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
        ) ?: return null
        val plugged = BatteryAlertReceiver.extractIsPluggedIn(
            sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
        )
        return pct to plugged
    }
}

/**
 * Direct-flavor two-stage battery monitor (`src/direct` only).
 *
 * Battery Drain Invariant (`AGENTS.md §2`, `ARCHITECTURE.md §3.1`):
 * - Stage 1 registers ONLY `ACTION_BATTERY_LOW`, `ACTION_BATTERY_OKAY`, and `ACTION_POWER_CONNECTED`.
 *   ZERO `ACTION_BATTERY_CHANGED` receiver is registered while battery is `100%–16%` (`IDLE`).
 * - If user threshold is `15%`, dispatches `BatteryLowThresholdReached` immediately on
 *   `ACTION_BATTERY_LOW` without attaching Stage 2.
 * - If user threshold is `5%–14%`, temporarily attaches Stage 2 (`ACTION_BATTERY_CHANGED`)
 *   ONLY while `<= 15%` until the threshold fires OR `ACTION_BATTERY_OKAY` /
 *   `ACTION_POWER_CONNECTED` / battery `> 15%` / `unregister()` detaches it cleanly.
 */
@Singleton
class DirectBatteryAlertGateway internal constructor(
    private val receiverPort: BatteryReceiverPort,
    private val readBatteryConfig: suspend () -> Pair<Boolean, Int>,
    private val isLowBatteryLatchSet: suspend () -> Boolean,
    private val onThresholdReached: (batteryPct: Int, elapsedMs: Long) -> Unit,
    private val onPowerConnected: (elapsedMs: Long) -> Unit,
    private val gatewayScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val elapsedClockMs: () -> Long,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) : BatteryAlertGateway {

    @Inject
    constructor(
        receiverPort: BatteryReceiverPort,
        configPreferencesRepo: ConfigPreferencesRepo,
        runtimeStateRepo: RuntimeStateRepo,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        fieldDiagnosticStore: FieldDiagnosticStore,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        receiverPort = receiverPort,
        readBatteryConfig = {
            val prefs = configPreferencesRepo.current()
            prefs.lowBatteryAlertEnabled to prefs.lowBatteryThresholdPct.coerceIn(MIN_THRESHOLD_PCT, MAX_THRESHOLD_PCT)
        },
        isLowBatteryLatchSet = {
            val snap = safetyCoordinatorProvider.get().snapshot.value
            if (snap.revision > 0L) {
                snap.telemetry.lowBatteryAlertSentLatch
            } else {
                runtimeStateRepo.current().lowBatteryAlertSentLatch
            }
        },
        onThresholdReached = { batteryPct, elapsedMs ->
            safetyCoordinatorProvider.get().dispatch(
                SafetyEvent.BatteryLowThresholdReached(
                    batteryPct = batteryPct,
                    elapsedMs = elapsedMs,
                ),
            )
        },
        onPowerConnected = { elapsedMs ->
            val coordinator = safetyCoordinatorProvider.get()
            if (coordinator.snapshot.value.revision > 0L) {
                coordinator.dispatch(SafetyEvent.PowerConnected(elapsedMs = elapsedMs))
            } else {
                applicationScope.launch(ioDispatcher) {
                    withTimeoutOrNull(STARTUP_RECONCILE_WAIT_MS) {
                        coordinator.snapshot.first { it.revision > 0L }
                    }
                    coordinator.dispatch(SafetyEvent.PowerConnected(elapsedMs = elapsedMs))
                }
            }
        },
        gatewayScope = applicationScope,
        ioDispatcher = ioDispatcher,
        elapsedClockMs = SystemClock::elapsedRealtime,
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    private val receiverLock = Any()
    private var isRegistered: Boolean = false
    private var stage2Attached: Boolean = false
    private var registrationGeneration: Long = 0L
    private var lowCycleGen: Long = 0L
    private var lastStage2Pct: Int? = null
    private var registeredContext: Context? = null
    private val pendingJobs = HashSet<Job>()

    override fun register(context: Context) {
        registerInternal(context.applicationContext ?: context)
    }

    override fun unregister(context: Context) {
        unregisterInternal(context.applicationContext ?: context)
    }

    internal fun registerInternal(context: Context?) {
        synchronized(receiverLock) {
            if (isRegistered) return
            isRegistered = true
            stage2Attached = false
            lastStage2Pct = null
            registrationGeneration++
            lowCycleGen++
            registeredContext = context
            try {
                receiverPort.registerStage1(
                    context = context,
                    onBatteryLow = ::handleBatteryLowBroadcast,
                    onBatteryOkay = ::handleBatteryOkayBroadcast,
                    onPowerConnected = ::handlePowerConnectedBroadcast,
                )
            } catch (t: Throwable) {
                isRegistered = false
                stage2Attached = false
                lastStage2Pct = null
                registeredContext = null
                registrationGeneration++
                lowCycleGen++
                throw t
            }
        }
    }

    internal fun unregisterInternal(context: Context?) {
        val jobsToCancel = synchronized(receiverLock) {
            isRegistered = false
            registrationGeneration++
            lowCycleGen++
            lastStage2Pct = null
            val ctx = registeredContext ?: context
            registeredContext = null
            if (stage2Attached) {
                stage2Attached = false
                runCatching { receiverPort.unregisterStage2BatteryChanged(ctx) }
                    .onFailure { t -> onDiagnosticError(TAG_BATTERY_ALERT, t) }
            }
            runCatching { receiverPort.unregisterStage1(ctx) }
                .onFailure { t -> onDiagnosticError(TAG_BATTERY_ALERT, t) }
            val jobs = pendingJobs.toList()
            pendingJobs.clear()
            jobs
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun handleBatteryLowBroadcast() {
        val (gen, cycle, ctx) = synchronized(receiverLock) {
            if (!isRegistered) return
            Triple(registrationGeneration, lowCycleGen, registeredContext)
        }
        launchTrackedJob {
            val (enabled, rawThreshold) = try {
                readBatteryConfig()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_BATTERY_ALERT, t)
                return@launchTrackedJob
            }
            if (!enabled) return@launchTrackedJob

            val latched = try {
                isLowBatteryLatchSet()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_BATTERY_ALERT, t)
                return@launchTrackedJob
            }
            if (latched) return@launchTrackedJob

            val snapshot = receiverPort.readCurrentBatterySnapshot(ctx) ?: return@launchTrackedJob
            val currentPct = snapshot.first
            val isPluggedIn = snapshot.second
            if (isPluggedIn || currentPct > MAX_THRESHOLD_PCT) return@launchTrackedJob

            val thresholdPct = rawThreshold.coerceIn(MIN_THRESHOLD_PCT, MAX_THRESHOLD_PCT)
            if (thresholdPct >= MAX_THRESHOLD_PCT || currentPct <= thresholdPct) {
                val shouldDispatch = synchronized(receiverLock) {
                    if (!isRegistered || registrationGeneration != gen || lowCycleGen != cycle) {
                        false
                    } else {
                        detachStage2Locked()
                        true
                    }
                }
                if (shouldDispatch) {
                    onThresholdReached(currentPct.coerceIn(1, MAX_THRESHOLD_PCT), elapsedClockMs())
                }
            } else {
                attachStage2IfStillRegistered(ctx, gen, cycle)
            }
        }
    }

    private fun handleBatteryOkayBroadcast() {
        synchronized(receiverLock) {
            lowCycleGen++
            detachStage2Locked()
        }
    }

    private fun handlePowerConnectedBroadcast() {
        val active = synchronized(receiverLock) {
            if (!isRegistered) return
            lowCycleGen++
            detachStage2Locked()
            true
        }
        if (active) {
            onPowerConnected(elapsedClockMs())
        }
    }

    private fun handleStage2BatteryChanged(
        batteryPct: Int,
        isPluggedIn: Boolean,
        expectedGen: Long,
        expectedCycle: Long,
    ) {
        if (isPluggedIn || batteryPct > MAX_THRESHOLD_PCT) {
            detachStage2IfGenerationMatches(expectedGen, expectedCycle)
            return
        }
        val shouldCheck = synchronized(receiverLock) {
            if (!isRegistered || registrationGeneration != expectedGen || lowCycleGen != expectedCycle || !stage2Attached) {
                false
            } else if (lastStage2Pct == batteryPct) {
                false
            } else {
                lastStage2Pct = batteryPct
                true
            }
        }
        if (!shouldCheck) return

        launchTrackedJob {
            val stillValid = synchronized(receiverLock) {
                isRegistered && registrationGeneration == expectedGen && lowCycleGen == expectedCycle && stage2Attached
            }
            if (!stillValid) return@launchTrackedJob

            val (enabled, rawThreshold) = try {
                readBatteryConfig()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_BATTERY_ALERT, t)
                resetStage2PctIfMatches(expectedGen, expectedCycle, batteryPct)
                return@launchTrackedJob
            }
            if (!enabled) {
                detachStage2IfGenerationMatches(expectedGen, expectedCycle)
                return@launchTrackedJob
            }

            val latched = try {
                isLowBatteryLatchSet()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_BATTERY_ALERT, t)
                resetStage2PctIfMatches(expectedGen, expectedCycle, batteryPct)
                return@launchTrackedJob
            }
            if (latched) {
                detachStage2IfGenerationMatches(expectedGen, expectedCycle)
                return@launchTrackedJob
            }

            val thresholdPct = rawThreshold.coerceIn(MIN_THRESHOLD_PCT, MAX_THRESHOLD_PCT)
            if (batteryPct <= thresholdPct) {
                val detached = detachStage2IfGenerationMatches(expectedGen, expectedCycle)
                if (detached) {
                    onThresholdReached(batteryPct.coerceIn(1, MAX_THRESHOLD_PCT), elapsedClockMs())
                }
            }
        }
    }

    private fun resetStage2PctIfMatches(expectedGen: Long, expectedCycle: Long, pct: Int) {
        synchronized(receiverLock) {
            if (registrationGeneration == expectedGen && lowCycleGen == expectedCycle && lastStage2Pct == pct) {
                lastStage2Pct = null
            }
        }
    }

    private fun attachStage2IfStillRegistered(
        context: Context?,
        expectedGen: Long,
        expectedCycle: Long,
    ) {
        synchronized(receiverLock) {
            if (!isRegistered || registrationGeneration != expectedGen || lowCycleGen != expectedCycle || stage2Attached) {
                return
            }
            stage2Attached = true
            lastStage2Pct = null
            try {
                receiverPort.registerStage2BatteryChanged(context) { pct, plugged ->
                    handleStage2BatteryChanged(pct, plugged, expectedGen, expectedCycle)
                }
            } catch (t: Throwable) {
                stage2Attached = false
                lastStage2Pct = null
                onDiagnosticError(TAG_BATTERY_ALERT, t)
                throw t
            }
        }
    }

    private fun detachStage2IfGenerationMatches(
        expectedGen: Long,
        expectedCycle: Long,
    ): Boolean = synchronized(receiverLock) {
        if (!isRegistered || registrationGeneration != expectedGen || lowCycleGen != expectedCycle || !stage2Attached) {
            return@synchronized false
        }
        detachStage2Locked()
        true
    }

    private fun detachStage2Locked() {
        lastStage2Pct = null
        if (!stage2Attached) return
        stage2Attached = false
        runCatching { receiverPort.unregisterStage2BatteryChanged(registeredContext) }
            .onFailure { t -> onDiagnosticError(TAG_BATTERY_ALERT, t) }
    }

    private fun launchTrackedJob(block: suspend () -> Unit) {
        var selfJob: Job? = null
        val job = gatewayScope.launch(context = ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                val toRemove = selfJob
                if (toRemove != null) {
                    synchronized(receiverLock) {
                        pendingJobs.remove(toRemove)
                    }
                }
            }
        }
        selfJob = job
        val shouldStart = synchronized(receiverLock) {
            if (isRegistered) {
                pendingJobs.add(job)
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            job.start()
        } else {
            job.cancel()
        }
    }

    companion object {
        const val MIN_THRESHOLD_PCT = 5
        const val MAX_THRESHOLD_PCT = 15
        const val TAG_BATTERY_ALERT = "BATTERY_ALERT"
        private const val STARTUP_RECONCILE_WAIT_MS = 2_000L
    }
}
