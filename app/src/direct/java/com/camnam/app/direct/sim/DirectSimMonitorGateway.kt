package com.camnam.app.direct.sim

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionManager
import com.camnam.app.compat.SimCompat
import com.camnam.app.compat.SimFingerprint
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.SimMonitorGateway
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Narrow `SubscriptionManager` port enabling pure-JVM unit testing of [DirectSimMonitorGateway].
 * Strictly forbids `getIccId()` and static `SIM_STATE_CHANGED` receivers.
 */
interface SimSubscriptionPort {
    fun readActiveSimFingerprints(): List<SimFingerprint>
    fun registerListener(
        context: Context?,
        onSubscriptionsChanged: () -> Unit,
        onAttachFailed: () -> Unit = {},
    ): Boolean
    fun unregisterListener(context: Context?)
}

@Singleton
class AndroidSimSubscriptionPort @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
) : SimSubscriptionPort {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { cmd -> mainHandler.post(cmd) }
    private var active: Boolean = false
    private var generation: Long = 0L
    private var registeredListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var pendingMainPost: Runnable? = null

    override fun readActiveSimFingerprints(): List<SimFingerprint> =
        SimCompat.readActiveSimFingerprints(appContext)

    override fun registerListener(
        context: Context?,
        onSubscriptionsChanged: () -> Unit,
        onAttachFailed: () -> Unit,
    ): Boolean {
        val targetContext = context?.applicationContext ?: appContext
        val myGen: Long
        synchronized(lock) {
            if (active) return true
            active = true
            generation++
            myGen = generation
        }

        // Always bind on main Looper so API 29 1-arg addOnSubscriptionsChangedListener
        // never attaches callbacks to a short-lived worker Looper.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return attachOnLooperThread(targetContext, myGen, onSubscriptionsChanged, onAttachFailed)
        }

        val task = Runnable {
            attachOnLooperThread(targetContext, myGen, onSubscriptionsChanged, onAttachFailed)
        }
        synchronized(lock) {
            if (!active || generation != myGen) return false
            pendingMainPost = task
        }
        val posted = mainHandler.post(task)
        if (!posted) {
            synchronized(lock) {
                if (generation == myGen) {
                    pendingMainPost = null
                    active = false
                }
            }
        }
        return posted
    }

    private fun attachOnLooperThread(
        context: Context,
        expectedGen: Long,
        onSubscriptionsChanged: () -> Unit,
        onAttachFailed: () -> Unit,
    ): Boolean {
        synchronized(lock) {
            if (generation == expectedGen) {
                pendingMainPost = null
            }
            if (!active || generation != expectedGen) return false
        }
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                val stillActive = synchronized(lock) { active && generation == expectedGen }
                if (stillActive) {
                    onSubscriptionsChanged()
                }
            }
        }
        val added = SimCompat.addOnSubscriptionsChangedListener(
            context = context,
            executor = mainExecutor,
            listener = listener,
        )
        if (!added) {
            val notifyFailure = synchronized(lock) {
                if (generation == expectedGen) {
                    active = false
                    true
                } else {
                    false
                }
            }
            if (notifyFailure) {
                onAttachFailed()
            }
            return false
        }
        var shouldRemoveImmediately = false
        synchronized(lock) {
            if (!active || generation != expectedGen) {
                shouldRemoveImmediately = true
            } else {
                registeredListener = listener
            }
        }
        if (shouldRemoveImmediately) {
            SimCompat.removeOnSubscriptionsChangedListener(context, listener)
            return false
        }
        return true
    }

    override fun unregisterListener(context: Context?) {
        val targetContext = context?.applicationContext ?: appContext
        val pending: Runnable?
        val toRemove: SubscriptionManager.OnSubscriptionsChangedListener?
        synchronized(lock) {
            active = false
            generation++
            pending = pendingMainPost
            pendingMainPost = null
            toRemove = registeredListener
            registeredListener = null
        }
        if (pending != null) {
            mainHandler.removeCallbacks(pending)
        }
        if (toRemove != null) {
            SimCompat.removeOnSubscriptionsChangedListener(targetContext, toRemove)
        }
    }
}

/**
 * Direct-flavor SIM change detector (`src/direct` only).
 *
 * Platform & Privacy Invariants (`ARCHITECTURE.md §3.1, §4.1`):
 * - Uses `SubscriptionManager.addOnSubscriptionsChangedListener` inside `WatchdogService` +
 *   post-boot [verifyActiveSims]. Zero static `SIM_STATE_CHANGED` manifest receiver.
 * - Uses privacy-safe [SimFingerprint] (`subscriptionId`, `carrierId`, `simSlotIndex`,
 *   `mccString`, `mncString`). Zero `getIccId()` calls.
 * - Ignores transient empty `current` SIM lists (airplane mode / modem reset), transient
 *   incomplete roaming/carrier-config metadata for already-trusted slots, and transient
 *   dual-SIM partial lists where every active SIM is already in the trusted baseline.
 * - Debounces listener bursts and deduplicates repeated alerts for the same unrecognized inventory.
 */
@Singleton
class DirectSimMonitorGateway internal constructor(
    private val simPort: SimSubscriptionPort,
    private val isSimAlertEnabled: suspend () -> Boolean,
    private val loadKnownSimJson: suspend () -> String,
    private val saveKnownSimJson: suspend (String) -> Unit,
    private val onSimChangeDetected: (newSubscriptionId: Int, fingerprintSummary: String, elapsedMs: Long) -> Unit,
    private val monitorScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val elapsedClockMs: () -> Long,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
) : SimMonitorGateway {

    @Inject
    constructor(
        simPort: SimSubscriptionPort,
        configPreferencesRepo: ConfigPreferencesRepo,
        runtimeStateRepo: RuntimeStateRepo,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        fieldDiagnosticStore: FieldDiagnosticStore,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        simPort = simPort,
        isSimAlertEnabled = { configPreferencesRepo.current().simChangeAlertEnabled },
        loadKnownSimJson = {
            runtimeStateRepo.current().knownSimFingerprintsJson
        },
        saveKnownSimJson = { encoded ->
            runtimeStateRepo.update { state ->
                state.copy(knownSimFingerprintsJson = encoded)
            }
        },
        onSimChangeDetected = { subId, summary, elapsedMs ->
            safetyCoordinatorProvider.get().dispatch(
                SafetyEvent.SimChangeDetected(
                    newSubscriptionId = subId,
                    fingerprintSummary = summary,
                    elapsedMs = elapsedMs,
                ),
            )
        },
        monitorScope = applicationScope,
        ioDispatcher = ioDispatcher,
        elapsedClockMs = SystemClock::elapsedRealtime,
        settleDelayMs = DEFAULT_SETTLE_DELAY_MS,
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
    )

    private val listenerLock = Any()
    private val verifyMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(SimFingerprint.serializer())

    private var monitoredContext: Context? = null
    private var monitoringActive: Boolean = false
    private var monitorGen: Long = 0L
    private var pendingVerifyJob: Job? = null
    private var lastAlertedKeys: Set<String>? = null

    override fun startMonitoring(context: Context) {
        startMonitoringInternal(context.applicationContext ?: context)
    }

    internal fun startMonitoringInternal(context: Context?) {
        val myGen: Long
        val registered = synchronized(listenerLock) {
            if (monitoringActive) return
            monitoringActive = true
            monitoredContext = context
            monitorGen++
            myGen = monitorGen
            try {
                simPort.registerListener(
                    context = context,
                    onSubscriptionsChanged = { scheduleVerification() },
                    onAttachFailed = { rollbackRegistrationIfGen(myGen) },
                )
            } catch (t: Throwable) {
                rollbackRegistrationIfGen(myGen)
                throw t
            }
        }
        if (!registered) {
            rollbackRegistrationIfGen(myGen)
        }
    }

    private fun rollbackRegistrationIfGen(expectedGen: Long) {
        synchronized(listenerLock) {
            if (monitorGen == expectedGen) {
                monitoringActive = false
                monitoredContext = null
            }
        }
    }

    override fun stopMonitoring() {
        val jobToCancel = synchronized(listenerLock) {
            val wasActive = monitoringActive
            monitorGen++
            monitoringActive = false
            val ctx = monitoredContext
            monitoredContext = null
            val job = pendingVerifyJob
            pendingVerifyJob = null
            if (wasActive || ctx != null) {
                simPort.unregisterListener(ctx)
            }
            job
        }
        jobToCancel?.cancel()
    }

    private fun scheduleVerification() {
        val toCancel: Job?
        val jobToStart: Job?
        synchronized(listenerLock) {
            if (!monitoringActive) return
            toCancel = pendingVerifyJob
            val myGen = monitorGen
            val job = monitorScope.launch(context = ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    if (settleDelayMs > 0L) {
                        delay(settleDelayMs)
                    }
                    val stillActive = synchronized(listenerLock) {
                        monitoringActive && monitorGen == myGen
                    }
                    if (!stillActive) return@launch
                    verifyActiveSims()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    onDiagnosticError(TAG_SIM_MONITOR, t)
                }
            }
            pendingVerifyJob = job
            jobToStart = job
        }
        toCancel?.cancel()
        jobToStart?.start()
    }

    override suspend fun verifyActiveSims(): Boolean = verifyMutex.withLock {
        val enabled = try {
            isSimAlertEnabled()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SIM_MONITOR, t)
            false
        }
        if (!enabled) return@withLock true

        val current = try {
            simPort.readActiveSimFingerprints()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SIM_MONITOR, t)
            return@withLock true
        }

        // Ignore transient empty SIM list (airplane mode / radio reset / SIM tray eject).
        if (current.isEmpty()) return@withLock true

        val baselineJson = try {
            loadKnownSimJson()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SIM_MONITOR, t)
            return@withLock true
        }
        // Corrupt non-blank JSON must never silently enroll an unrecognized SIM as trusted baseline.
        val baseline = decodeBaselineOrNull(baselineJson) ?: return@withLock true

        if (baseline.isEmpty()) {
            // First capture: persist baseline silently without alerting.
            try {
                saveKnownSimJson(encodeFingerprints(current))
                synchronized(listenerLock) { lastAlertedKeys = null }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_SIM_MONITOR, t)
            }
            return@withLock true
        }

        if (!SimCompat.hasSimInventoryChanged(baseline, current)) {
            synchronized(listenerLock) { lastAlertedKeys = null }
            return@withLock true
        }

        val baselineKeys = baseline.mapTo(HashSet()) { it.stableKey() }
        // Ignore transient dual-SIM partial inventory and transient roaming/carrier-config
        // incomplete metadata on an already-trusted (subscriptionId, simSlotIndex).
        val unrecognized = current.firstOrNull { candidate ->
            candidate.stableKey() !in baselineKeys &&
                !SimCompat.isTransientIncompleteForTrustedSlot(baseline, candidate)
        } ?: return@withLock true

        val currentKeys = current.mapTo(HashSet()) { it.stableKey() }
        val alreadyAlerted = synchronized(listenerLock) {
            if (lastAlertedKeys == currentKeys) {
                true
            } else {
                lastAlertedKeys = currentKeys
                false
            }
        }
        if (alreadyAlerted) return@withLock false

        val summary = formatSummary(unrecognized)
        onSimChangeDetected(unrecognized.subscriptionId, summary, elapsedClockMs())
        false
    }

    override suspend fun trustCurrentSims(): List<SimFingerprint> = captureCurrentBaseline()

    /**
     * Captures and persists the current active SIM inventory as the trusted baseline
     * (used by UI `S08` when the user enables SIM change monitoring or replaces a SIM).
     */
    suspend fun captureCurrentBaseline(): List<SimFingerprint> = verifyMutex.withLock {
        val current = try {
            simPort.readActiveSimFingerprints()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SIM_MONITOR, t)
            emptyList()
        }
        if (current.isNotEmpty()) {
            try {
                saveKnownSimJson(encodeFingerprints(current))
                synchronized(listenerLock) { lastAlertedKeys = null }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_SIM_MONITOR, t)
            }
        }
        current
    }

    private fun decodeBaselineOrNull(rawJson: String): List<SimFingerprint>? {
        if (rawJson.isBlank()) return emptyList()
        return try {
            json.decodeFromString(listSerializer, rawJson)
        } catch (t: Throwable) {
            onDiagnosticError(TAG_SIM_MONITOR, t)
            null
        }
    }

    private fun encodeFingerprints(fingerprints: List<SimFingerprint>): String =
        json.encodeToString(listSerializer, fingerprints)

    companion object {
        const val DEFAULT_SETTLE_DELAY_MS = 2_000L
        const val TAG_SIM_MONITOR = "SIM_MONITOR"

        fun formatSummary(sim: SimFingerprint): String {
            val mcc = sim.mccString.orEmpty()
            val mnc = sim.mncString.orEmpty()
            return "Slot ${sim.simSlotIndex} MCC:$mcc MNC:$mnc".trim()
        }
    }
}
