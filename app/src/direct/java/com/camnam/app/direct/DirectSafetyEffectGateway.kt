package com.camnam.app.direct

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.camnam.app.compat.SimCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TrackingKind
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.data.VaultRepository
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.direct.admin.IntruderCaptureOutcome
import com.camnam.app.direct.admin.IntruderPhotoCapture
import com.camnam.app.direct.sms.AlertKind
import com.camnam.app.direct.sms.SmsEngine
import com.camnam.app.direct.sms.SmsMessageFormatter
import com.camnam.app.direct.sms.SmsRateLimiter
import com.camnam.app.direct.sos.SosTrackingService
import com.camnam.app.engine.location.LocationEngine
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorSafetyEffectGateway
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Narrow telemetry/WakeLock port enabling deterministic JVM verification of
 * [DirectSafetyEffectGateway] without Robolectric.
 */
interface DirectTelemetryPort {
    fun readBatteryPct(): Int
    fun isLocationEnabled(): Boolean
    fun activeSimCount(): Int
    suspend fun withTelemetryWakeLock(timeoutMs: Long = TELEMETRY_WAKE_LOCK_TIMEOUT_MS, block: suspend () -> Unit)

    companion object {
        const val TELEMETRY_WAKE_LOCK_TIMEOUT_MS = 20_000L
    }
}

/**
 * Narrow tracking-service launcher port isolating `SosTrackingService` intents from pure JVM tests.
 */
interface DirectTrackingServicePort {
    fun startSosTracking(
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean = true,
    ): Boolean

    fun startAntiTheftTracking(
        senderNumber: String,
        subscriptionId: Int,
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean = true,
    ): Boolean

    fun stopTracking(kind: TrackingKind?)
}

@Singleton
class AndroidDirectTelemetryPort @Inject constructor(
    @ApplicationContext private val context: Context,
) : DirectTelemetryPort {

    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeBursts: Int = 0
    private var maxExpiryElapsedMs: Long = 0L

    override fun readBatteryPct(): Int {
        // One-shot sticky query — never registers a persistent idle receiver.
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return 0
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return 0
        return ((level * 100L) / scale).toInt().coerceIn(0, 100)
    }

    override fun isLocationEnabled(): Boolean {
        val manager = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching { manager.isLocationEnabled }.getOrDefault(false)
    }

    override fun activeSimCount(): Int =
        runCatching { SimCompat.readActiveSimFingerprints(context).size }.getOrDefault(0)

    override suspend fun withTelemetryWakeLock(timeoutMs: Long, block: suspend () -> Unit) {
        acquireBurstWakeLock(timeoutMs)
        try {
            block()
        } finally {
            releaseBurstWakeLock()
        }
    }

    private fun acquireBurstWakeLock(timeoutMs: Long) {
        synchronized(wakeLockGuard) {
            val now = SystemClock.elapsedRealtime()
            val targetExpiry = now + timeoutMs.coerceAtLeast(0L)
            activeBursts++
            val existing = wakeLock
            if (existing != null) {
                if (targetExpiry <= maxExpiryElapsedMs && existing.isHeld) {
                    return
                }
                val renewed = runCatching {
                    existing.acquire(timeoutMs)
                    true
                }.getOrDefault(false)
                if (renewed) {
                    maxExpiryElapsedMs = maxOf(maxExpiryElapsedMs, targetExpiry)
                    return
                }
                wakeLock = null
                maxExpiryElapsedMs = 0L
            }
            val powerManager = context.getSystemService(PowerManager::class.java) ?: return
            val created = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
            }
            val acquired = runCatching {
                created.acquire(timeoutMs)
                true
            }.getOrDefault(false)
            if (acquired) {
                wakeLock = created
                maxExpiryElapsedMs = targetExpiry
            }
        }
    }

    private fun releaseBurstWakeLock() {
        synchronized(wakeLockGuard) {
            activeBursts = (activeBursts - 1).coerceAtLeast(0)
            if (activeBursts == 0) {
                val held = wakeLock
                wakeLock = null
                maxExpiryElapsedMs = 0L
                if (held != null && held.isHeld) {
                    runCatching { held.release() }
                }
            }
        }
    }

    companion object {
        const val WAKE_LOCK_TAG = "camnam:telemetry_burst"
    }
}

@Singleton
class AndroidDirectTrackingServicePort @Inject constructor(
    @ApplicationContext private val context: Context,
) : DirectTrackingServicePort {
    override fun startSosTracking(
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): Boolean = SosTrackingService.startSosTracking(
        context = context,
        intervalMinutes = intervalMinutes,
        endsAtEpochMs = endsAtEpochMs,
        sendImmediately = sendImmediately,
    )

    override fun startAntiTheftTracking(
        senderNumber: String,
        subscriptionId: Int,
        intervalMinutes: Int,
        endsAtEpochMs: Long,
        sendImmediately: Boolean,
    ): Boolean = SosTrackingService.startAntiTheftTracking(
        context = context,
        senderNumber = senderNumber,
        subscriptionId = subscriptionId,
        intervalMinutes = intervalMinutes,
        endsAtEpochMs = endsAtEpochMs,
        sendImmediately = sendImmediately,
    )

    override fun stopTracking(kind: TrackingKind?) {
        SosTrackingService.stop(context, kind)
    }
}

/**
 * Direct-flavor executor for all SOS, SMS anti-theft (`LOCATE`, `TRACK`, `LOCK`, `CALL`,
 * `WIPE`, `STATUS`, `STOP`), intruder capture, SIM change, low-battery, and safe-charging
 * reassurance [SafetyEffect]s (`src/direct` only).
 *
 * Guarantees:
 * - Zero head-of-line blocking on `SafetyCoordinator`'s FIFO effect channel: slow GPS/SMS/capture
 *   bursts run asynchronously on [effectScope] bounded by `20_000ms` telemetry WakeLocks.
 * - `StartCallbackCall` runs inline AFTER `StopAlarmAndTorch` with explicit [delayFn] audio settle
 *   (200ms) before dialing.
 * - `ExecuteRemoteWipe` checks fail-closed Safe Simulation Mode before touching Keystore or vault
 *   directories; simulated wipes log `[SIMULATED REMOTE WIPE]` with `0` files deleted.
 * - `AbortIntruderCapture` cancels and awaits active front-camera teardown (`<= 1_000ms`) before
 *   returning so subsequent camera/torch/wipe effects never collide with Camera2.
 */
@Singleton
class DirectSafetyEffectGateway internal constructor(
    private val effectScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val safetyCoordinatorProvider: () -> SafetyCoordinator,
    private val configProvider: suspend () -> ConfigPreferences,
    private val smsDispatchGateway: SmsDispatchGateway,
    private val smsMessageFormatter: SmsMessageFormatter,
    private val callDispatchGateway: CallDispatchGateway,
    private val deviceAdminGateway: DeviceAdminGateway,
    private val intruderPhotoCapture: IntruderPhotoCapture,
    private val vaultRepository: VaultRepository,
    private val simulationLogStore: SimulationLogStore,
    private val remoteGpsGateway: RemoteGpsGateway,
    private val acquireLocation: suspend () -> LocationOutcome,
    private val telemetryPort: DirectTelemetryPort,
    private val trackingServicePort: DirectTrackingServicePort,
    private val wallClockMs: () -> Long,
    private val elapsedClockMs: () -> Long,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val trampolineLaunchGateway: TrampolineLaunchGateway = object : TrampolineLaunchGateway {
        override suspend fun launchFromLockScreen(actionToken: String): TrampolineLaunchResult =
            TrampolineLaunchResult.UnsupportedInFlavor
    },
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
    private val startLocationWarmUp: (CoroutineScope, Long) -> Unit = { _, _ -> },
    private val stopLocationWarmUp: () -> Unit = {},
) : FlavorSafetyEffectGateway {

    @Inject
    constructor(
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        configPreferencesRepo: ConfigPreferencesRepo,
        smsDispatchGateway: SmsDispatchGateway,
        smsMessageFormatter: SmsMessageFormatter,
        callDispatchGateway: CallDispatchGateway,
        deviceAdminGateway: DeviceAdminGateway,
        intruderPhotoCapture: IntruderPhotoCapture,
        vaultRepository: VaultRepository,
        simulationLogStore: SimulationLogStore,
        remoteGpsGateway: RemoteGpsGateway,
        trampolineLaunchGateway: TrampolineLaunchGateway,
        locationEngine: LocationEngine,
        telemetryPort: DirectTelemetryPort,
        trackingServicePort: DirectTrackingServicePort,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ) : this(
        effectScope = applicationScope,
        ioDispatcher = ioDispatcher,
        safetyCoordinatorProvider = { safetyCoordinatorProvider.get() },
        configProvider = { configPreferencesRepo.current() },
        smsDispatchGateway = smsDispatchGateway,
        smsMessageFormatter = smsMessageFormatter,
        callDispatchGateway = callDispatchGateway,
        deviceAdminGateway = deviceAdminGateway,
        intruderPhotoCapture = intruderPhotoCapture,
        vaultRepository = vaultRepository,
        simulationLogStore = simulationLogStore,
        remoteGpsGateway = remoteGpsGateway,
        acquireLocation = { locationEngine.acquireBestFix() },
        telemetryPort = telemetryPort,
        trackingServicePort = trackingServicePort,
        wallClockMs = System::currentTimeMillis,
        elapsedClockMs = SystemClock::elapsedRealtime,
        trampolineLaunchGateway = trampolineLaunchGateway,
        onDiagnosticError = { tag, throwable ->
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = tag,
                throwable = throwable,
            )
        },
        startLocationWarmUp = { scope, maxDurationMs ->
            locationEngine.startWarmUp(scope, maxDurationMs)
        },
        stopLocationWarmUp = { locationEngine.stopWarmUp() },
    )

    private val countdownLock = Any()
    private var countdownJob: Job? = null
    private var countdownSessionId: String? = null

    private val captureLock = Any()
    private val captureSequence = AtomicLong(0L)
    private var activeCaptureSessionId: String? = null
    private var activeCaptureJob: Job? = null

    override suspend fun execute(effect: SafetyEffect) {
        when (effect) {
            is SafetyEffect.StartSosCountdown -> handleStartSosCountdown(effect)
            is SafetyEffect.CancelSosCountdown -> handleCancelSosCountdown(effect)
            is SafetyEffect.StartSosActive -> handleStartSosActive(effect)
            is SafetyEffect.StopSosActive -> handleStopSosActive(effect)
            is SafetyEffect.StartLockMessage -> handleStartLockMessage(effect)
            SafetyEffect.DismissLockMessageOverlay -> deviceAdminGateway.dismissRecoveryOverlay()
            is SafetyEffect.StartCallbackCall -> handleStartCallbackCall(effect)
            is SafetyEffect.StartIntruderCapture -> handleStartIntruderCapture()
            SafetyEffect.AbortIntruderCapture -> handleAbortIntruderCapture()
            is SafetyEffect.EncryptIntruderPhoto -> Unit // Encrypted atomically from RAM inside IntruderPhotoCapture.
            is SafetyEffect.ExecuteRemoteWipe -> handleExecuteRemoteWipe(effect)
            is SafetyEffect.SendRemoteWipeConfirmation -> handleSendRemoteWipeConfirmation(effect)
            is SafetyEffect.ReplySmsAck -> handleReplySmsAck(effect)
            is SafetyEffect.DispatchParallelLocate -> handleDispatchParallelLocate(effect)
            is SafetyEffect.DispatchParallelStatus -> handleDispatchParallelStatus(effect)
            is SafetyEffect.DispatchParallelIntruderSms -> handleDispatchParallelIntruderSms(effect)
            is SafetyEffect.DispatchParallelSimChangeAlert -> handleDispatchParallelSimChangeAlert(effect)
            is SafetyEffect.DispatchParallelLowBatteryAlert -> handleDispatchParallelLowBatteryAlert(effect)
            is SafetyEffect.SendSafeChargingReassuranceSms -> handleSendSafeChargingReassuranceSms(effect)
            is SafetyEffect.StartAntiTheftTracking -> handleStartAntiTheftTracking(effect)
            is SafetyEffect.StopTracking -> trackingServicePort.stopTracking(effect.kind)
            else -> Unit
        }
    }

    private fun handleStartSosCountdown(effect: SafetyEffect.StartSosCountdown) {
        val totalSec = effect.durationSeconds.coerceAtLeast(1)
        val previous = synchronized(countdownLock) {
            val old = countdownJob
            countdownSessionId = effect.sessionId
            old
        }
        previous?.cancel()
        // Start bounded GNSS warm-up strictly during SosCountdown (`ISS-07` / `DEC-04`, never in IDLE).
        runCatching {
            startLocationWarmUp(effectScope, (totalSec * COUNTDOWN_TICK_MS) + 2_000L)
        }
        val job = effectScope.launch(ioDispatcher) {
            try {
                for (remaining in totalSec - 1 downTo 1) {
                    delayFn(COUNTDOWN_TICK_MS)
                    safetyCoordinatorProvider().dispatch(
                        SafetyEvent.SosCountdownTick(
                            sessionId = effect.sessionId,
                            remainingSeconds = remaining,
                            elapsedMs = elapsedClockMs(),
                        ),
                    )
                }
                delayFn(COUNTDOWN_TICK_MS)
                safetyCoordinatorProvider().dispatch(
                    SafetyEvent.SosCountdownElapsed(
                        sessionId = effect.sessionId,
                        elapsedMs = elapsedClockMs(),
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                synchronized(countdownLock) {
                    if (countdownSessionId == effect.sessionId) {
                        countdownJob = null
                        countdownSessionId = null
                    }
                }
            }
        }
        synchronized(countdownLock) {
            if (countdownSessionId == effect.sessionId) {
                countdownJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun handleCancelSosCountdown(effect: SafetyEffect.CancelSosCountdown) {
        val toCancel = synchronized(countdownLock) {
            if (countdownSessionId == effect.sessionId) {
                countdownSessionId = null
                val old = countdownJob
                countdownJob = null
                old
            } else {
                null
            }
        }
        toCancel?.cancel()
        runCatching { stopLocationWarmUp() }
    }

    private fun handleStartSosActive(effect: SafetyEffect.StartSosActive) {
        val coordinator = safetyCoordinatorProvider()
        if (!isSosSessionStillActive(effect.sessionId)) return
        val endsAtEpochMs = coordinator.snapshot.value.telemetry.sosTrackingSession?.endsAtEpochMs ?: return
        val directStarted = trackingServicePort.startSosTracking(
            intervalMinutes = effect.trackingIntervalMinutes,
            endsAtEpochMs = endsAtEpochMs,
            sendImmediately = true,
        )
        if (directStarted) {
            if (effect.autoCallEnabled) {
                effectScope.launch(ioDispatcher) {
                    telemetryPort.withTelemetryWakeLock(DirectTelemetryPort.TELEMETRY_WAKE_LOCK_TIMEOUT_MS) {
                        if (effect.audioSettleDelayMs > 0L) {
                            delayFn(effect.audioSettleDelayMs)
                        }
                        val config = readConfigFailSafe()
                        val primaryContact = config.emergencyContacts().firstOrNull() ?: return@withTelemetryWakeLock
                        if (!isSosSessionStillActive(effect.sessionId)) return@withTelemetryWakeLock
                        placeCallRespectingSim(
                            effectSimulated = effect.safeSimulationEnabled,
                            phoneNumber = primaryContact.phone,
                            callSiteTag = TAG_SOS_AUTO_CALL,
                        )
                    }
                }
            }
            return
        }

        // Run trampoline handoff asynchronously so effectDispatcher is never stalled.
        effectScope.launch(ioDispatcher) {
            val trampolineResult = trampolineLaunchGateway.launchSosTrackingFromLockScreen(
                intervalMinutes = effect.trackingIntervalMinutes,
                endsAtEpochMs = endsAtEpochMs,
                sendImmediately = true,
            )
            val startedViaTrampoline = trampolineResult == TrampolineLaunchResult.Launched ||
                trampolineResult == TrampolineLaunchResult.AcceptedUnconfirmed
            if (startedViaTrampoline) {
                if (effect.autoCallEnabled) {
                    telemetryPort.withTelemetryWakeLock(DirectTelemetryPort.TELEMETRY_WAKE_LOCK_TIMEOUT_MS) {
                        if (effect.audioSettleDelayMs > 0L) {
                            delayFn(effect.audioSettleDelayMs)
                        }
                        val config = readConfigFailSafe()
                        val primaryContact = config.emergencyContacts().firstOrNull() ?: return@withTelemetryWakeLock
                        if (!isSosSessionStillActive(effect.sessionId)) return@withTelemetryWakeLock
                        placeCallRespectingSim(
                            effectSimulated = effect.safeSimulationEnabled,
                            phoneNumber = primaryContact.phone,
                            callSiteTag = TAG_SOS_AUTO_CALL,
                        )
                    }
                }
                return@launch
            }
            if (!isSosSessionStillActive(effect.sessionId)) return@launch
            coordinator.dispatch(
                SafetyEvent.FgsStartNotAllowed(
                    targetService = SosTrackingService.SERVICE_NAME,
                    reason = "location_fgs_start_blocked",
                    elapsedMs = elapsedClockMs(),
                ),
            )
            // Fallback: never drop emergency SOS SMS/call when background location FGS is blocked.
            // Dispatch SMS #1 immediately while running accuracy-first GNSS concurrently for SMS #2 (`ISS-07`).
            val fallbackBudgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(
                contactCount = MAX_SOS_CONTACTS,
                includeCallMargin = effect.autoCallEnabled,
            )
            telemetryPort.withTelemetryWakeLock(fallbackBudgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                if (!isSosSessionStillActive(effect.sessionId)) return@withTelemetryWakeLock
                val arabic = config.smsArabicTemplateEnabled
                val immediateAlertBody = smsMessageFormatter.formatImmediateAlertOnly(
                    kind = AlertKind.SOS,
                    batteryPct = readBatterySafe(),
                    arabic = arabic,
                )
                val outcomes = coroutineScope {
                    val locationDeferred = async(ioDispatcher) {
                        ensureRemoteGpsSafely()
                        acquireLocationSafely()
                    }
                    sendImmediateAlertBatchRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipients = contacts.map { it.phone },
                        alertBody = immediateAlertBody,
                        resolveLocationBody = {
                            val loc = locationDeferred.await()
                            smsMessageFormatter.formatLocationPayload(loc)
                                ?: smsMessageFormatter.formatLocationUnavailableFollowUp(arabic)
                        },
                        preferredSubscriptionId = null,
                        shouldContinueBeforeSecond = { isSosSessionStillActive(effect.sessionId) },
                    )
                }
                var deliveredCount = 0
                var failedCount = 0
                for (result in outcomes.values) {
                    when (result) {
                        SmsDispatchResult.Sent,
                        SmsDispatchResult.Simulated,
                        -> deliveredCount++
                        SmsDispatchResult.RateLimited,
                        SmsDispatchResult.UnsupportedInFlavor,
                        is SmsDispatchResult.Failed,
                        -> failedCount++
                    }
                }
                if (isSosSessionStillActive(effect.sessionId)) {
                    coordinator.dispatch(
                        SafetyEvent.SosDeliveryOutcomeUpdated(
                            sessionId = effect.sessionId,
                            deliveredContactsCount = deliveredCount,
                            failedContactsCount = failedCount,
                            elapsedMs = elapsedClockMs(),
                        ),
                    )
                }
                if (effect.autoCallEnabled) {
                    if (effect.audioSettleDelayMs > 0L) {
                        delayFn(effect.audioSettleDelayMs)
                    }
                    if (!isSosSessionStillActive(effect.sessionId)) return@withTelemetryWakeLock
                    placeCallRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        phoneNumber = contacts.first().phone,
                        callSiteTag = TAG_SOS_AUTO_CALL,
                    )
                }
            }
        }
    }

    private fun isSosSessionStillActive(sessionId: String): Boolean {
        val state = safetyCoordinatorProvider().snapshot.value.state
        return state is SafetyState.SosActive && state.sessionId == sessionId
    }

    private fun handleStopSosActive(effect: SafetyEffect.StopSosActive) {
        runCatching { stopLocationWarmUp() }
        trackingServicePort.stopTracking(TrackingKind.SOS)
        if (!effect.sendReassuranceSms || effect.notifiedContactsCount <= 0) return
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeSingleSmsBurstBudgetMs(contactCount = MAX_SOS_CONTACTS)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                val body = smsMessageFormatter.formatSafeStopReassurance(config.smsArabicTemplateEnabled)
                for (contact in contacts) {
                    sendSingleRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipient = contact.phone,
                        body = body,
                        preferredSubscriptionId = null,
                    )
                }
            }
        }
    }

    private suspend fun handleStartLockMessage(effect: SafetyEffect.StartLockMessage) {
        deviceAdminGateway.lockDeviceNow()
        deviceAdminGateway.launchRecoveryOverlay(
            message = effect.recoveryContact,
            callbackNumber = effect.recoveryContact,
        )
    }

    private suspend fun handleStartCallbackCall(effect: SafetyEffect.StartCallbackCall) {
        // Inline delay ensures StopAlarmAndTorch finishes AND OEM audio routing settles 200ms
        // strictly before dialing the callback number.
        if (effect.audioSettleDelayMs > 0L) {
            delayFn(effect.audioSettleDelayMs)
        }
        val activeState = safetyCoordinatorProvider().snapshot.value.state
        if (activeState !is SafetyState.AntiTheftCallbackCall ||
            activeState.senderNumber != effect.senderNumber ||
            activeState.subscriptionId != effect.subscriptionId
        ) {
            return
        }
        placeCallRespectingSim(
            effectSimulated = effect.safeSimulationEnabled,
            phoneNumber = effect.senderNumber,
            callSiteTag = TAG_CALLBACK_CALL,
        )
    }

    private fun handleStartIntruderCapture() {
        val captureSessionId = "intruder-${captureSequence.incrementAndGet()}"
        val previous = synchronized(captureLock) {
            val old = activeCaptureJob
            activeCaptureSessionId = captureSessionId
            old
        }
        previous?.cancel()

        val job = effectScope.launch(ioDispatcher) {
            try {
                when (val outcome = intruderPhotoCapture.captureAndEncrypt(sessionId = captureSessionId)) {
                    is IntruderCaptureOutcome.Captured -> safetyCoordinatorProvider().dispatch(
                        SafetyEvent.IntruderCaptureCompleted(
                            photoFileId = outcome.entryId,
                            error = null,
                            elapsedMs = elapsedClockMs(),
                        ),
                    )

                    IntruderCaptureOutcome.SkippedRecordingActive -> safetyCoordinatorProvider().dispatch(
                        SafetyEvent.IntruderCaptureCompleted(
                            photoFileId = null,
                            error = "camera_held_by_stealth_record",
                            elapsedMs = elapsedClockMs(),
                        ),
                    )

                    is IntruderCaptureOutcome.Failed -> safetyCoordinatorProvider().dispatch(
                        SafetyEvent.IntruderCaptureCompleted(
                            photoFileId = null,
                            error = outcome.reason,
                            elapsedMs = elapsedClockMs(),
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                synchronized(captureLock) {
                    if (activeCaptureSessionId == captureSessionId) {
                        activeCaptureJob = null
                        activeCaptureSessionId = null
                    }
                }
            }
        }
        synchronized(captureLock) {
            if (activeCaptureSessionId == captureSessionId) {
                activeCaptureJob = job
            } else {
                job.cancel()
            }
        }
    }

    private suspend fun handleAbortIntruderCapture() {
        val (sessionId, job) = synchronized(captureLock) {
            val id = activeCaptureSessionId
            val currentJob = activeCaptureJob
            activeCaptureSessionId = null
            activeCaptureJob = null
            id to currentJob
        }
        val deadlineMs = elapsedClockMs() + IntruderPhotoCapture.ABORT_WAIT_TIMEOUT_MS
        withTimeoutOrNull(IntruderPhotoCapture.ABORT_WAIT_TIMEOUT_MS) {
            deviceAdminGateway.abortIntruderCapture(sessionId)
            job?.cancel()
            val remaining = (deadlineMs - elapsedClockMs()).coerceAtLeast(0L)
            if (job != null && remaining > 0L) {
                job.join()
            }
        }
    }

    private suspend fun handleExecuteRemoteWipe(effect: SafetyEffect.ExecuteRemoteWipe) {
        val effectiveSimulated = effect.simulatedOnly || isSimulationFailClosed()
        if (effectiveSimulated) {
            simulationLogStore.append(
                category = SimulationCategory.REMOTE_WIPE,
                target = effect.senderNumber,
                message = "[SIMULATED REMOTE WIPE] Keystore KEK and vault files preserved",
            )
            safetyCoordinatorProvider().dispatch(
                SafetyEvent.RemoteWipeCompleted(
                    success = true,
                    filesDeleted = 0,
                    simulatedOnly = true,
                    elapsedMs = elapsedClockMs(),
                ),
            )
            return
        }

        val wipeResult = try {
            withContext(NonCancellable + ioDispatcher) {
                vaultRepository.purgeAllForRemoteWipe()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(VaultRepository.TAG_REMOTE_WIPE, t)
            // Never swallow without completing P1 RemoteWipe — otherwise SafetyCoordinator deadlocks in RemoteWipe.
            com.camnam.app.data.RemoteWipeResult(
                success = false,
                filesDeleted = 0,
                kekDestroyed = false,
                purgeError = t::class.java.simpleName.ifBlank { "remote_wipe_exception" },
            )
        }
        if (!wipeResult.success) {
            onDiagnosticError(
                VaultRepository.TAG_REMOTE_WIPE,
                IllegalStateException(
                    "remote_wipe_incomplete:kekDestroyed=${wipeResult.kekDestroyed}," +
                        "kekError=${wipeResult.kekError ?: "none"}," +
                        "purgeError=${wipeResult.purgeError ?: "none"}," +
                        "filesDeleted=${wipeResult.filesDeleted}",
                ),
            )
        }
        safetyCoordinatorProvider().dispatch(
            SafetyEvent.RemoteWipeCompleted(
                success = wipeResult.success,
                filesDeleted = wipeResult.filesDeleted,
                simulatedOnly = false,
                elapsedMs = elapsedClockMs(),
            ),
        )
    }

    private fun handleSendRemoteWipeConfirmation(effect: SafetyEffect.SendRemoteWipeConfirmation) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeSingleSmsBurstBudgetMs(contactCount = 1)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val body = smsMessageFormatter.formatWipeConfirmation(
                    success = effect.success,
                    filesDeleted = effect.filesDeleted,
                    simulatedOnly = effect.simulatedOnly,
                    arabic = config.smsArabicTemplateEnabled,
                )
                sendSingleRespectingSim(
                    effectSimulated = effect.simulatedOnly,
                    recipient = effect.senderNumber,
                    body = body,
                    preferredSubscriptionId = effect.subscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId),
                )
            }
        }
    }

    private fun handleReplySmsAck(effect: SafetyEffect.ReplySmsAck) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeSingleSmsBurstBudgetMs(contactCount = 1)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val body = smsMessageFormatter.formatCommandAck(
                    command = effect.command,
                    arabic = config.smsArabicTemplateEnabled,
                )
                sendSingleRespectingSim(
                    effectSimulated = effect.safeSimulationEnabled,
                    recipient = effect.senderNumber,
                    body = body,
                    preferredSubscriptionId = effect.subscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId),
                )
            }
        }
    }

    private fun handleDispatchParallelLocate(effect: SafetyEffect.DispatchParallelLocate) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = 1)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                ensureRemoteGpsSafely()
                val location = acquireLocationSafely()
                val pair = smsMessageFormatter.formatLocationAlert(
                    kind = AlertKind.LOCATE,
                    location = location,
                    batteryPct = readBatterySafe(),
                    arabic = config.smsArabicTemplateEnabled,
                )
                sendAlertPairRespectingSim(
                    effectSimulated = effect.safeSimulationEnabled,
                    recipient = effect.senderNumber,
                    alertBody = pair.alertBody,
                    coordinateBody = pair.locationBody,
                    preferredSubscriptionId = effect.subscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId),
                )
            }
        }
    }

    private fun handleDispatchParallelStatus(effect: SafetyEffect.DispatchParallelStatus) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeSingleSmsBurstBudgetMs(contactCount = 1)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val arabic = config.smsArabicTemplateEnabled
                val activeMode = formatActiveMode(safetyCoordinatorProvider().snapshot.value.state, arabic)
                val body = smsMessageFormatter.formatStatusReply(
                    batteryPct = readBatterySafe(),
                    activeMode = activeMode,
                    gpsEnabled = runCatching { telemetryPort.isLocationEnabled() }.getOrDefault(false),
                    simCount = runCatching { telemetryPort.activeSimCount() }.getOrDefault(0),
                    arabic = arabic,
                )
                sendSingleRespectingSim(
                    effectSimulated = effect.safeSimulationEnabled,
                    recipient = effect.senderNumber,
                    body = body,
                    preferredSubscriptionId = effect.subscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId),
                )
            }
        }
    }

    private fun handleDispatchParallelIntruderSms(effect: SafetyEffect.DispatchParallelIntruderSms) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = MAX_SOS_CONTACTS)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                val location = acquireLocationSafely()
                val pair = smsMessageFormatter.formatLocationAlert(
                    kind = AlertKind.INTRUDER,
                    location = location,
                    batteryPct = readBatterySafe(),
                    arabic = config.smsArabicTemplateEnabled,
                    failedAttempts = effect.failedAttemptCount,
                )
                for (contact in contacts) {
                    sendAlertPairRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipient = contact.phone,
                        alertBody = pair.alertBody,
                        coordinateBody = pair.locationBody,
                        preferredSubscriptionId = null,
                    )
                }
            }
        }
    }

    private fun handleDispatchParallelSimChangeAlert(effect: SafetyEffect.DispatchParallelSimChangeAlert) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = MAX_SOS_CONTACTS)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                val location = acquireLocationSafely()
                val pair = smsMessageFormatter.formatLocationAlert(
                    kind = AlertKind.SIM_CHANGE,
                    location = location,
                    batteryPct = readBatterySafe(),
                    arabic = config.smsArabicTemplateEnabled,
                    detail = effect.fingerprintSummary,
                )
                val preferredSubId = effect.newSubscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId)
                for (contact in contacts) {
                    sendAlertPairRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipient = contact.phone,
                        alertBody = pair.alertBody,
                        coordinateBody = pair.locationBody,
                        preferredSubscriptionId = preferredSubId,
                    )
                }
            }
        }
    }

    private fun handleDispatchParallelLowBatteryAlert(effect: SafetyEffect.DispatchParallelLowBatteryAlert) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = MAX_SOS_CONTACTS)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                val location = acquireLocationSafely()
                val pair = smsMessageFormatter.formatLocationAlert(
                    kind = AlertKind.LOW_BATTERY,
                    location = location,
                    batteryPct = effect.batteryPct,
                    arabic = config.smsArabicTemplateEnabled,
                )
                for (contact in contacts) {
                    sendAlertPairRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipient = contact.phone,
                        alertBody = pair.alertBody,
                        coordinateBody = pair.locationBody,
                        preferredSubscriptionId = null,
                    )
                }
            }
        }
    }

    private fun handleSendSafeChargingReassuranceSms(effect: SafetyEffect.SendSafeChargingReassuranceSms) {
        effectScope.launch(ioDispatcher) {
            val budgetMs = WakeLockBudgetPolicy.computeSingleSmsBurstBudgetMs(contactCount = MAX_SOS_CONTACTS)
            telemetryPort.withTelemetryWakeLock(budgetMs) {
                val config = readConfigFailSafe()
                val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                if (contacts.isEmpty()) return@withTelemetryWakeLock
                val body = smsMessageFormatter.formatSafeChargingReassurance(
                    batteryPct = readBatterySafe(),
                    arabic = config.smsArabicTemplateEnabled,
                )
                for (contact in contacts) {
                    sendSingleRespectingSim(
                        effectSimulated = effect.safeSimulationEnabled,
                        recipient = contact.phone,
                        body = body,
                        preferredSubscriptionId = null,
                    )
                }
            }
        }
    }

    private fun handleStartAntiTheftTracking(effect: SafetyEffect.StartAntiTheftTracking) {
        val coordinator = safetyCoordinatorProvider()
        val endsAtEpochMs = coordinator.snapshot.value.telemetry.antiTheftTrackingSession?.endsAtEpochMs
            ?: (wallClockMs() + effect.maxDurationMs.coerceAtMost(SafetyCoordinator.MAX_TRACKING_DURATION_MS))
        val directStarted = trackingServicePort.startAntiTheftTracking(
            senderNumber = effect.senderNumber,
            subscriptionId = effect.subscriptionId,
            intervalMinutes = effect.intervalMinutes,
            endsAtEpochMs = endsAtEpochMs,
            sendImmediately = true,
        )
        if (directStarted) return

        effectScope.launch(ioDispatcher) {
            val trampolineResult = trampolineLaunchGateway.launchAntiTheftTrackingFromLockScreen(
                senderNumber = effect.senderNumber,
                subscriptionId = effect.subscriptionId,
                intervalMinutes = effect.intervalMinutes,
                endsAtEpochMs = endsAtEpochMs,
                sendImmediately = true,
            )
            if (trampolineResult == TrampolineLaunchResult.Launched ||
                trampolineResult == TrampolineLaunchResult.AcceptedUnconfirmed
            ) {
                return@launch
            }
            coordinator.dispatch(
                SafetyEvent.FgsStartNotAllowed(
                    targetService = SosTrackingService.SERVICE_NAME,
                    reason = "location_fgs_start_blocked",
                    elapsedMs = elapsedClockMs(),
                ),
            )
            val fallbackBudgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(contactCount = 1)
            telemetryPort.withTelemetryWakeLock(fallbackBudgetMs) {
                val config = readConfigFailSafe()
                ensureRemoteGpsSafely()
                val location = acquireLocationSafely()
                val pair = smsMessageFormatter.formatLocationAlert(
                    kind = AlertKind.TRACK,
                    location = location,
                    batteryPct = readBatterySafe(),
                    arabic = config.smsArabicTemplateEnabled,
                )
                sendAlertPairRespectingSim(
                    effectSimulated = effect.safeSimulationEnabled,
                    recipient = effect.senderNumber,
                    alertBody = pair.alertBody,
                    coordinateBody = pair.locationBody,
                    preferredSubscriptionId = effect.subscriptionId.takeIf(SmsEngine::isConcreteSubscriptionId),
                )
            }
        }
    }

    private suspend fun sendSingleRespectingSim(
        effectSimulated: Boolean,
        recipient: String,
        body: String,
        preferredSubscriptionId: Int?,
    ): SmsDispatchResult {
        if (effectSimulated || isSimulationFailClosed()) {
            val cleanRecipient = SmsRateLimiter.normalizeRecipient(recipient)
            if (cleanRecipient.isEmpty()) return SmsDispatchResult.Failed("invalid_recipient")
            val cleanBody = SmsEngine.sanitizeOutboundBody(body)
            if (cleanBody.isEmpty()) return SmsDispatchResult.Failed("empty_body")
            val target = if (preferredSubscriptionId != null && SmsEngine.isConcreteSubscriptionId(preferredSubscriptionId)) {
                "${recipient.trim()} (SUB $preferredSubscriptionId)"
            } else {
                recipient.trim()
            }
            simulationLogStore.append(
                category = SimulationCategory.SMS,
                target = target,
                message = cleanBody,
            )
            return SmsDispatchResult.Simulated
        }
        val result = smsDispatchGateway.sendSingle(
            recipient = recipient,
            body = body,
            preferredSubscriptionId = preferredSubscriptionId,
        )
        recordSmsDispatchAnomaly(result)
        return result
    }

    private suspend fun sendAlertPairRespectingSim(
        effectSimulated: Boolean,
        recipient: String,
        alertBody: String,
        coordinateBody: String?,
        preferredSubscriptionId: Int?,
        shouldContinueBeforeSecond: () -> Boolean = { true },
    ): SmsDispatchResult {
        if (effectSimulated || isSimulationFailClosed()) {
            val cleanRecipient = SmsRateLimiter.normalizeRecipient(recipient)
            if (cleanRecipient.isEmpty()) return SmsDispatchResult.Failed("invalid_recipient")
            val target = if (preferredSubscriptionId != null && SmsEngine.isConcreteSubscriptionId(preferredSubscriptionId)) {
                "${recipient.trim()} (SUB $preferredSubscriptionId)"
            } else {
                recipient.trim()
            }
            val cleanAlert = SmsEngine.sanitizeOutboundBody(alertBody)
            if (cleanAlert.isNotEmpty()) {
                simulationLogStore.append(
                    category = SimulationCategory.SMS,
                    target = target,
                    message = cleanAlert,
                )
            }
            val cleanCoords = coordinateBody?.let(SmsEngine::sanitizeOutboundBody).orEmpty()
            if (cleanCoords.isNotEmpty() && shouldContinueBeforeSecond()) {
                simulationLogStore.append(
                    category = SimulationCategory.SMS,
                    target = target,
                    message = cleanCoords,
                )
            }
            return SmsDispatchResult.Simulated
        }
        val result = smsDispatchGateway.sendAlertPair(
            recipient = recipient,
            alertBody = alertBody,
            coordinateBody = coordinateBody,
            preferredSubscriptionId = preferredSubscriptionId,
            shouldContinueBeforeSecond = shouldContinueBeforeSecond,
        )
        recordSmsDispatchAnomaly(result)
        return result
    }

    private suspend fun sendImmediateAlertBatchRespectingSim(
        effectSimulated: Boolean,
        recipients: List<String>,
        alertBody: String,
        resolveLocationBody: suspend () -> String?,
        preferredSubscriptionId: Int?,
        shouldContinueBeforeSecond: () -> Boolean = { true },
    ): Map<String, SmsDispatchResult> {
        if (effectSimulated || isSimulationFailClosed()) {
            val results = LinkedHashMap<String, SmsDispatchResult>(recipients.size)
            val cleanAlert = SmsEngine.sanitizeOutboundBody(alertBody)
            if (cleanAlert.isEmpty()) {
                for (r in recipients) results[r] = SmsDispatchResult.Failed("empty_sms_body")
                return results
            }
            val validTargets = mutableListOf<Pair<String, String>>()
            for (recipient in recipients) {
                val cleanRecipient = SmsRateLimiter.normalizeRecipient(recipient)
                if (cleanRecipient.isEmpty()) {
                    results[recipient] = SmsDispatchResult.Failed("invalid_recipient")
                    continue
                }
                val target = if (preferredSubscriptionId != null && SmsEngine.isConcreteSubscriptionId(preferredSubscriptionId)) {
                    "${recipient.trim()} (SUB $preferredSubscriptionId)"
                } else {
                    recipient.trim()
                }
                simulationLogStore.append(
                    category = SimulationCategory.SMS,
                    target = target,
                    message = cleanAlert,
                )
                validTargets += recipient to target
                results[recipient] = SmsDispatchResult.Simulated
            }
            if (validTargets.isEmpty()) return results
            val cleanCoords = resolveLocationBody()?.let(SmsEngine::sanitizeOutboundBody).orEmpty()
            if (cleanCoords.isNotEmpty() && shouldContinueBeforeSecond()) {
                for ((_, target) in validTargets) {
                    simulationLogStore.append(
                        category = SimulationCategory.SMS,
                        target = target,
                        message = cleanCoords,
                    )
                }
            }
            return results
        }
        val outcomes = smsDispatchGateway.sendImmediateAlertBatchWithDeferredLocation(
            recipients = recipients,
            alertBody = alertBody,
            resolveLocationBody = resolveLocationBody,
            preferredSubscriptionId = preferredSubscriptionId,
            shouldContinueBeforeSecond = shouldContinueBeforeSecond,
        )
        for (result in outcomes.values) {
            recordSmsDispatchAnomaly(result)
        }
        return outcomes
    }

    private fun recordSmsDispatchAnomaly(result: SmsDispatchResult) {
        when (result) {
            is SmsDispatchResult.Failed -> onDiagnosticError(
                TAG_SMS_DISPATCH,
                IllegalStateException("sms_failed:${result.reason}"),
            )
            SmsDispatchResult.RateLimited -> onDiagnosticError(
                TAG_SMS_DISPATCH,
                IllegalStateException("sms_rate_limited"),
            )
            SmsDispatchResult.UnsupportedInFlavor -> onDiagnosticError(
                TAG_SMS_DISPATCH,
                IllegalStateException("sms_unsupported_in_flavor"),
            )
            SmsDispatchResult.Sent,
            SmsDispatchResult.Simulated,
            -> Unit
        }
    }

    private suspend fun placeCallRespectingSim(
        effectSimulated: Boolean,
        phoneNumber: String,
        callSiteTag: String,
    ): CallDispatchResult {
        if (effectSimulated || isSimulationFailClosed()) {
            val clean = SmsRateLimiter.normalizeRecipient(phoneNumber)
            if (clean.isEmpty()) {
                val failed = CallDispatchResult.Failed("invalid_phone_number")
                onDiagnosticError(callSiteTag, IllegalStateException("call_failed:${failed.reason}"))
                return failed
            }
            simulationLogStore.append(
                category = SimulationCategory.CALL,
                target = phoneNumber.trim(),
                message = "Emergency call intercepted by snapshot Safe Simulation",
            )
            return CallDispatchResult.Simulated
        }
        val result = callDispatchGateway.placeEmergencyCall(
            phoneNumber = phoneNumber,
            isUserInitiatedTap = false,
        )
        when (result) {
            is CallDispatchResult.Failed -> onDiagnosticError(
                callSiteTag,
                IllegalStateException("call_failed:${result.reason}"),
            )
            CallDispatchResult.UnsupportedInFlavor -> onDiagnosticError(
                callSiteTag,
                IllegalStateException("call_unsupported_in_flavor"),
            )
            CallDispatchResult.Initiated,
            CallDispatchResult.Simulated,
            CallDispatchResult.DialerOpened,
            -> Unit
        }
        return result
    }

    private suspend fun isSimulationFailClosed(): Boolean {
        if (safetyCoordinatorProvider().snapshot.value.telemetry.safeSimulationEnabled) {
            return true
        }
        return try {
            configProvider().safeSimulationModeEnabled
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_DIRECT_CONFIG, t)
            true // Fail-closed: never run destructive wipe if simulation pref cannot be read.
        }
    }

    private suspend fun readConfigFailSafe(): ConfigPreferences = try {
        configProvider()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        onDiagnosticError(TAG_DIRECT_CONFIG, t)
        ConfigPreferences(safeSimulationModeEnabled = true)
    }

    private suspend fun ensureRemoteGpsSafely() {
        try {
            remoteGpsGateway.ensureLocationEnabled()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onDiagnosticError(TAG_REMOTE_GPS, t)
        }
    }

    private suspend fun acquireLocationSafely(): LocationOutcome = try {
        acquireLocation()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        onDiagnosticError(TAG_LOCATION, t)
        LocationOutcome.Unavailable(t.message ?: "location_error")
    }

    private fun readBatterySafe(): Int =
        runCatching { telemetryPort.readBatteryPct() }.getOrDefault(0).coerceIn(0, 100)

    private fun formatActiveMode(state: SafetyState, arabic: Boolean): String = if (arabic) {
        when (state) {
            SafetyState.Idle -> "عادي"
            is SafetyState.FlushingMedia -> "حفظ"
            is SafetyState.StealthRecord -> "تسجيل"
            is SafetyState.SosCountdown -> "طوارئ"
            is SafetyState.SosActive -> "طوارئ نشطة"
            is SafetyState.SafetyTimerAlarm -> "منبه مؤقت"
            is SafetyState.AntiTheftAlarmFlash -> "إنذار"
            is SafetyState.AntiTheftLockMessage -> "مقفل"
            is SafetyState.AntiTheftCallbackCall -> "اتصال"
            is SafetyState.ChargerAlarm -> "إنذار شاحن"
            is SafetyState.ManualSiren -> "صافرة"
            is SafetyState.IntruderCapture -> "دخيل"
            is SafetyState.RemoteWipe -> "مسح"
        }
    } else {
        when (state) {
            SafetyState.Idle -> "IDLE"
            is SafetyState.FlushingMedia -> "FLUSHING"
            is SafetyState.StealthRecord -> "RECORDING"
            is SafetyState.SosCountdown -> "SOS_COUNTDOWN"
            is SafetyState.SosActive -> "SOS_ACTIVE"
            is SafetyState.SafetyTimerAlarm -> "TIMER_ALARM"
            is SafetyState.AntiTheftAlarmFlash -> "ALARM"
            is SafetyState.AntiTheftLockMessage -> "LOCKED"
            is SafetyState.AntiTheftCallbackCall -> "CALL"
            is SafetyState.ChargerAlarm -> "CHARGER_ALARM"
            is SafetyState.ManualSiren -> "SIREN"
            is SafetyState.IntruderCapture -> "INTRUDER"
            is SafetyState.RemoteWipe -> "WIPE"
        }
    }

    companion object {
        const val MAX_SOS_CONTACTS = 2
        const val COUNTDOWN_TICK_MS = 1_000L
        const val SOS_FALLBACK_WAKE_LOCK_TIMEOUT_MS = 35_000L
        const val TAG_SOS_AUTO_CALL = "SOS_AUTO_CALL"
        const val TAG_CALLBACK_CALL = "CALLBACK_CALL"
        const val TAG_SMS_DISPATCH = "SMS_DISPATCH"
        const val TAG_DIRECT_CONFIG = "DIRECT_CONFIG"
        const val TAG_REMOTE_GPS = "REMOTE_GPS"
        const val TAG_LOCATION = "LOCATION"
    }
}
