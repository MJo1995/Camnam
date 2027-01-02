package com.camnam.app.coordinator

import java.util.concurrent.atomic.AtomicLong
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single deterministic hardware-arbitrating Finite State Machine for CamNam (`P1`–`P5` + `IDLE`).
 *
 * Concurrency & Arbitration Guarantees (`docs/STATE_AND_INTERACTIONS.md §1–§5`):
 * - All callers invoke non-suspending [dispatch], which enqueues onto a bounded FIFO channel
 *   (`capacity = 64`, `DROP_OLDEST`).
 * - A single serialized consumer running on [reducerDispatcher] (`Dispatchers.Default.limitedParallelism(1)`)
 *   acquires [reducerMutex], reduces one event atomically, increments `revision`, updates
 *   [RecentsVisibilityController], and publishes an immutable [SafetySnapshot].
 * - Slow or blocking I/O / hardware teardown NEVER runs inside [reducerMutex]; instead,
 *   ordered [SafetyEffect] batches are enqueued onto a FIFO [effectChannel] drained sequentially
 *   on [effectDispatcher] (`Dispatchers.IO.limitedParallelism(1)`) with per-effect fault isolation.
 * - Pure Kotlin with zero `android.*` imports for deterministic JVM unit testing.
 */
@Singleton
class SafetyCoordinator(
    private val scope: CoroutineScope,
    private val reducerDispatcher: CoroutineDispatcher,
    private val effectDispatcher: CoroutineDispatcher,
    private val configProvider: SafetyConfigProvider,
    private val recentsVisibilityController: RecentsVisibilityController,
    private val effectExecutor: SafetyEffectExecutor,
    private val cooldownGuard: CooldownGuard = CooldownGuard(),
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val sessionIdGenerator: () -> String = defaultSessionIdGenerator(),
    private val onEffectFailure: (SafetyEffect, Throwable) -> Unit = { _, _ -> },
) {
    private val reducerMutex = Mutex()
    private val eventChannel = Channel<SafetyEvent>(
        capacity = EVENT_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val effectChannel = Channel<List<SafetyEffect>>(
        capacity = Channel.UNLIMITED,
    )

    private val _snapshot = MutableStateFlow(SafetySnapshot())
    val snapshot: StateFlow<SafetySnapshot> = _snapshot.asStateFlow()

    private val pendingEffectBatches = MutableStateFlow(0)
    private var failedUnlockCount: Int = 0

    init {
        scope.launch(reducerDispatcher) {
            for (event in eventChannel) {
                processSingleEvent(event)
            }
        }
        scope.launch(effectDispatcher) {
            for (batch in effectChannel) {
                try {
                    for (effect in batch) {
                        try {
                            effectExecutor.execute(effect)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            // Isolate unexpected executor faults so remaining effects and subsequent
                            // batches execute cleanly while surfacing the fault to offline diagnostics.
                            runCatching { onEffectFailure(effect, t) }
                        }
                    }
                } finally {
                    pendingEffectBatches.update { (it - 1).coerceAtLeast(0) }
                }
            }
        }
    }

    /**
     * Non-suspending fire-and-forget entry point safe from UI, Services, Widgets, QS Tiles,
     * and BroadcastReceivers (`goAsync()`).
     */
    fun dispatch(event: SafetyEvent) {
        eventChannel.trySend(event)
    }

    /**
     * Suspends until all currently enqueued effect batches have finished executing.
     * Used by `goAsync()` BroadcastReceivers (e.g. `SafetyTimerAlarmReceiver`) to ensure
     * critical effects complete before releasing the receiver wake window.
     */
    suspend fun awaitEffectsIdle() {
        pendingEffectBatches.first { it == 0 }
    }

    private suspend fun processSingleEvent(event: SafetyEvent) {
        val effects: List<SafetyEffect> = reducerMutex.withLock {
            val current = _snapshot.value
            val reduction = reduce(current, event)
            if (reduction.snapshot != current || reduction.forceRecentsSync) {
                val next = reduction.snapshot.copy(revision = current.revision + 1L)
                val recentsChanged = next.recentsExcluded != current.recentsExcluded
                _snapshot.value = next
                if (reduction.forceRecentsSync || recentsChanged) {
                    recentsVisibilityController.setExcludedFromRecents(next.recentsExcluded)
                }
            }
            reduction.effects
        }

        if (effects.isNotEmpty()) {
            pendingEffectBatches.update { it + 1 }
            if (effectChannel.trySend(effects).isFailure) {
                pendingEffectBatches.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    private data class Reduction(
        val snapshot: SafetySnapshot,
        val effects: List<SafetyEffect> = emptyList(),
        val forceRecentsSync: Boolean = false,
    )

    private fun reduce(current: SafetySnapshot, event: SafetyEvent): Reduction {
        val config = configProvider.currentConfig()
        return when (event) {
            // --- P1: Remote Wipe & Safe Stop ---
            is SafetyEvent.SmsRemoteWipe -> handleRemoteWipe(current, event, config)
            is SafetyEvent.RemoteWipeCompleted -> handleRemoteWipeCompleted(current, event)
            is SafetyEvent.UiSafeStop -> handleSafeStop(current, event, smsReply = null)
            is SafetyEvent.SmsStopAll -> if (!config.isDirectFlavor) {
                Reduction(current)
            } else {
                handleSafeStop(
                    current,
                    event,
                    smsReply = event.senderNumber to event.subscriptionId,
                )
            }

            // --- P2: SOS & Safety Timer Escalation ---
            is SafetyEvent.UiTriggerSos -> handleSosTrigger(
                current = current,
                source = TriggerSource.UI_TAP,
                bypassCountdown = event.bypassCountdown || config.sosBypassCountdown,
                elapsedMs = event.elapsedMs,
                config = config,
            )
            is SafetyEvent.WidgetSos3TapTriggered -> handleSosTrigger(
                current = current,
                source = TriggerSource.HOME_WIDGET,
                bypassCountdown = config.sosBypassCountdown,
                elapsedMs = event.elapsedMs,
                config = config,
            )
            is SafetyEvent.SosCountdownTick -> handleSosCountdownTick(current, event)
            is SafetyEvent.SosCountdownElapsed -> handleSosCountdownElapsed(current, event, config)
            is SafetyEvent.UiSendSosImmediately -> handleSendSosImmediately(current, event, config)
            is SafetyEvent.UiCancelSosCountdown -> handleCancelSosCountdown(current)
            is SafetyEvent.SosDeliveryOutcomeUpdated -> handleSosDeliveryOutcomeUpdated(current, event)
            is SafetyEvent.SafetyTimerGraceExpired -> handleSafetyTimerGraceExpired(current, event, config)

            // --- P3: Authenticated SMS Anti-Theft Commands (direct only) ---
            is SafetyEvent.SmsAlarmFlash -> handleAntiTheftP3(
                current = current,
                elapsedMs = event.elapsedMs,
                config = config,
                postFlushAction = PostFlushAction.EnterAntiTheftAlarmFlash(event.senderNumber, event.subscriptionId),
            )
            is SafetyEvent.SmsLockMessage -> handleAntiTheftP3(
                current = current,
                elapsedMs = event.elapsedMs,
                config = config,
                postFlushAction = PostFlushAction.EnterAntiTheftLockMessage(
                    senderNumber = event.senderNumber,
                    subscriptionId = event.subscriptionId,
                    recoveryContact = event.recoveryContact,
                ),
            )
            is SafetyEvent.SmsCallbackCall -> handleAntiTheftP3(
                current = current,
                elapsedMs = event.elapsedMs,
                config = config,
                postFlushAction = PostFlushAction.EnterAntiTheftCallbackCall(event.senderNumber, event.subscriptionId),
            )

            // --- P4: Stealth Recording & Hardware/Widget/Tile Triggers ---
            is SafetyEvent.UiStartStealthRecord -> handleStartStealthRecord(
                current, TriggerSource.UI_TAP, event.elapsedMs, config,
            )
            is SafetyEvent.UiStopStealthRecord -> handleStopStealthRecord(current, FlushReason.USER_STOP)
            is SafetyEvent.WidgetQuickRecordToggle -> handleToggleStealthRecord(
                current, TriggerSource.HOME_WIDGET, event.elapsedMs, config,
            )
            is SafetyEvent.QsTileRecordToggle -> handleToggleStealthRecord(
                current, TriggerSource.QS_TILE, event.elapsedMs, config,
            )
            is SafetyEvent.PowerButton4xTriggered -> handlePowerButton4x(current, event, config)
            is SafetyEvent.UiToggleRecordingTorch -> handleToggleRecordingTorch(current, event)
            is SafetyEvent.BatteryEmergencyCutoff3Pct -> handleBatteryEmergencyCutoff(current, event)
            is SafetyEvent.LowStorageDetected -> handleLowStorageDetected(current, event)
            is SafetyEvent.MediaFlushCompleted -> handleMediaFlushCompleted(current, event, config)

            // --- P5: Standalone Modes (Idle only) ---
            is SafetyEvent.UiStartManualSiren -> handleStartManualSiren(current, event, config)
            is SafetyEvent.UiStopManualSiren -> handleStopManualSiren(current)
            is SafetyEvent.ChargerDisconnected -> handleChargerDisconnected(current, event, config)
            is SafetyEvent.UiDismissChargerAlarmAuthenticated -> handleDismissChargerAlarm(current)
            is SafetyEvent.PasswordFailed -> handlePasswordFailed(current, event, config)
            is SafetyEvent.PasswordSucceeded -> handlePasswordSucceeded(current)
            is SafetyEvent.IntruderCaptureCompleted -> handleIntruderCaptureCompleted(current, event)

            // --- Parallel Telemetry & Settings (Any State) ---
            is SafetyEvent.UiArmChargerAlarm -> handleSetChargerAlarmArmed(current, armed = true)
            is SafetyEvent.UiDisarmChargerAlarm -> handleSetChargerAlarmArmed(current, armed = false)
            is SafetyEvent.UiArmSafetyTimer -> handleArmSafetyTimer(current, event)
            is SafetyEvent.UiExtendSafetyTimer -> handleExtendSafetyTimer(current, event)
            is SafetyEvent.UiCancelSafetyTimer -> handleCancelSafetyTimer(current)
            is SafetyEvent.SafetyTimerMainExpired -> handleSafetyTimerMainExpired(current)
            is SafetyEvent.UiDismissHealthNotice -> Reduction(
                current.copy(telemetry = current.telemetry.copy(activeHealthNotice = null)),
            )
            is SafetyEvent.UiSetSafeSimulationMode -> Reduction(
                current.copy(telemetry = current.telemetry.copy(safeSimulationEnabled = event.enabled)),
            )
            is SafetyEvent.SmsLocate -> handleParallelSmsLocate(current, event, config)
            is SafetyEvent.SmsTrackStart -> handleParallelSmsTrackStart(current, event, config)
            is SafetyEvent.SmsStatus -> handleParallelSmsStatus(current, event, config)
            is SafetyEvent.SimChangeDetected -> handleParallelSimChange(current, event, config)
            is SafetyEvent.BatteryLowThresholdReached -> handleParallelBatteryLow(current, event, config)
            is SafetyEvent.PowerConnected -> handlePowerConnected(current, config)
            is SafetyEvent.TrackingSessionExpired -> handleTrackingSessionExpired(current, event)

            // --- OS Exceptions & Process Recovery ---
            is SafetyEvent.FgsStartNotAllowed -> handleFgsStartNotAllowed(current, event)
            is SafetyEvent.HardwareError -> handleHardwareError(current, event)
            is SafetyEvent.ProcessRestartReconcile -> handleProcessRestartReconcile(current, event, config)
        }
    }

    // -------------------------------------------------------------------------
    // P1 — Remote Wipe & Safe Stop
    // -------------------------------------------------------------------------

    private fun handleRemoteWipe(
        current: SafetySnapshot,
        event: SafetyEvent.SmsRemoteWipe,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        if (current.state is SafetyState.RemoteWipe) return Reduction(current)

        val simulated = current.telemetry.safeSimulationEnabled
        val discardStaging = !simulated
        val effects = mutableListOf<SafetyEffect>()
        val clearedTelemetry = clearTrackingAndTimer(current.telemetry, effects)

        return when (val state = current.state) {
            is SafetyState.StealthRecord -> {
                val flushing = SafetyState.FlushingMedia(
                    sessionId = state.sessionId,
                    reason = FlushReason.REMOTE_WIPE_ABORT,
                    discardStaging = discardStaging,
                    postFlushAction = PostFlushAction.EnterRemoteWipe(
                        senderNumber = event.senderNumber,
                        subscriptionId = event.subscriptionId,
                        simulatedOnly = simulated,
                    ),
                    previousLeases = state.requiredLeases,
                )
                effects += SafetyEffect.FlushRecording(
                    sessionId = state.sessionId,
                    reason = FlushReason.REMOTE_WIPE_ABORT,
                    discardStaging = discardStaging,
                )
                effects += persistEffect(clearedTelemetry)
                Reduction(
                    snapshot = current.copy(
                        state = flushing,
                        telemetry = clearedTelemetry,
                        activeLeases = flushing.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            is SafetyState.FlushingMedia -> {
                if (state.postFlushAction is PostFlushAction.EnterRemoteWipe) {
                    Reduction(current)
                } else {
                    val upgraded = state.copy(
                        reason = FlushReason.REMOTE_WIPE_ABORT,
                        discardStaging = discardStaging,
                        postFlushAction = PostFlushAction.EnterRemoteWipe(
                            senderNumber = event.senderNumber,
                            subscriptionId = event.subscriptionId,
                            simulatedOnly = simulated,
                        ),
                    )
                    effects += persistEffect(clearedTelemetry)
                    Reduction(
                        snapshot = current.copy(
                            state = upgraded,
                            telemetry = clearedTelemetry,
                            activeLeases = upgraded.requiredLeases,
                        ),
                        effects = effects,
                    )
                }
            }

            else -> {
                teardownNonRecordingState(state, clearedTelemetry, sendSosReassurance = false, effects)
                enterRemoteWipe(
                    current = current.copy(telemetry = clearedTelemetry),
                    senderNumber = event.senderNumber,
                    subscriptionId = event.subscriptionId,
                    simulatedOnly = simulated,
                    elapsedMs = event.elapsedMs,
                    effects = effects,
                )
            }
        }
    }

    private fun enterRemoteWipe(
        current: SafetySnapshot,
        senderNumber: String,
        subscriptionId: Int,
        simulatedOnly: Boolean,
        elapsedMs: Long,
        effects: MutableList<SafetyEffect>,
    ): Reduction {
        val effectiveSimulated = simulatedOnly || current.telemetry.safeSimulationEnabled
        val wipeState = SafetyState.RemoteWipe(
            senderNumber = senderNumber,
            subscriptionId = subscriptionId,
            simulatedOnly = effectiveSimulated,
            startedAtElapsedMs = elapsedMs,
        )
        effects += SafetyEffect.ExecuteRemoteWipe(
            senderNumber = senderNumber,
            subscriptionId = subscriptionId,
            simulatedOnly = effectiveSimulated,
        )
        effects += persistEffect(current.telemetry)
        return Reduction(
            snapshot = current.copy(
                state = wipeState,
                activeLeases = wipeState.requiredLeases,
                recentsExcluded = false,
            ),
            effects = effects,
        )
    }

    private fun handleRemoteWipeCompleted(
        current: SafetySnapshot,
        event: SafetyEvent.RemoteWipeCompleted,
    ): Reduction {
        val state = current.state as? SafetyState.RemoteWipe ?: return Reduction(current)
        val effects = listOf(
            SafetyEffect.SendRemoteWipeConfirmation(
                senderNumber = state.senderNumber,
                subscriptionId = state.subscriptionId,
                success = event.success,
                filesDeleted = event.filesDeleted,
                simulatedOnly = event.simulatedOnly,
            ),
        )
        return Reduction(
            snapshot = current.copy(
                state = SafetyState.Idle,
                activeLeases = emptySet(),
                recentsExcluded = false,
            ),
            effects = effects,
        )
    }

    private fun handleSafeStop(
        current: SafetySnapshot,
        event: SafetyEvent,
        smsReply: Pair<String, Int>?,
    ): Reduction {
        if (current.state is SafetyState.RemoteWipe) return Reduction(current)

        val effects = mutableListOf<SafetyEffect>()
        val clearedTelemetry = clearTrackingAndTimer(current.telemetry, effects)

        val reduction = when (val state = current.state) {
            is SafetyState.StealthRecord -> {
                val flushing = SafetyState.FlushingMedia(
                    sessionId = state.sessionId,
                    reason = FlushReason.USER_STOP,
                    discardStaging = false,
                    postFlushAction = PostFlushAction.ReturnToIdle,
                    previousLeases = state.requiredLeases,
                )
                effects += SafetyEffect.FlushRecording(
                    sessionId = state.sessionId,
                    reason = FlushReason.USER_STOP,
                    discardStaging = false,
                )
                if (smsReply != null) {
                    effects += SafetyEffect.ReplySmsAck(
                        senderNumber = smsReply.first,
                        subscriptionId = smsReply.second,
                        command = "STOP",
                        safeSimulationEnabled = clearedTelemetry.safeSimulationEnabled,
                    )
                }
                effects += persistEffect(clearedTelemetry)
                Reduction(
                    snapshot = current.copy(
                        state = flushing,
                        telemetry = clearedTelemetry,
                        activeLeases = flushing.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            is SafetyState.FlushingMedia -> {
                if (state.postFlushAction is PostFlushAction.EnterRemoteWipe) {
                    return Reduction(current)
                }
                val overridden = state.copy(postFlushAction = PostFlushAction.ReturnToIdle)
                if (smsReply != null) {
                    effects += SafetyEffect.ReplySmsAck(
                        senderNumber = smsReply.first,
                        subscriptionId = smsReply.second,
                        command = "STOP",
                        safeSimulationEnabled = clearedTelemetry.safeSimulationEnabled,
                    )
                }
                effects += persistEffect(clearedTelemetry)
                Reduction(
                    snapshot = current.copy(
                        state = overridden,
                        telemetry = clearedTelemetry,
                        activeLeases = overridden.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            else -> {
                teardownNonRecordingState(state, clearedTelemetry, sendSosReassurance = true, effects)
                if (smsReply != null) {
                    effects += SafetyEffect.ReplySmsAck(
                        senderNumber = smsReply.first,
                        subscriptionId = smsReply.second,
                        command = "STOP",
                        safeSimulationEnabled = clearedTelemetry.safeSimulationEnabled,
                    )
                }
                effects += persistEffect(clearedTelemetry)
                Reduction(
                    snapshot = current.copy(
                        state = SafetyState.Idle,
                        telemetry = clearedTelemetry,
                        activeLeases = emptySet(),
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }
        }
        return reduction
    }

    // -------------------------------------------------------------------------
    // P2 — SOS & Safety Timer Escalation
    // -------------------------------------------------------------------------

    private fun handleSosTrigger(
        current: SafetySnapshot,
        source: TriggerSource,
        bypassCountdown: Boolean,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        if (!ModePriority.P2_SOS.dominates(current.state.priority)) return Reduction(current)

        val decision = cooldownGuard.evaluateSosTrigger(
            source = source,
            nowElapsedMs = elapsedMs,
            lastLocalMs = current.telemetry.lastLocalTriggerAtElapsedMs,
            lastSosMs = current.telemetry.lastSosTriggeredAtElapsedMs,
        )
        if (decision !is CooldownDecision.Allowed) return Reduction(current)

        // Acquire only the 3s local debounce on trigger entry; the 60s global SOS cooldown
        // is recorded exclusively when SOS actually activates (enterSosActive) so canceling
        // a countdown never locks out a real emergency.
        val updatedTelemetry = if (isLocalSource(source)) {
            cooldownGuard.tryAcquireLocalTrigger(elapsedMs)
            current.telemetry.copy(lastLocalTriggerAtElapsedMs = elapsedMs)
        } else {
            current.telemetry
        }

        val postFlushAction = if (bypassCountdown) {
            PostFlushAction.EnterSosActive(source = source, bypassCountdown = true)
        } else {
            PostFlushAction.EnterSosCountdown(
                source = source,
                durationSec = config.clampedSosCountdownSeconds,
            )
        }

        return transitionToP2(
            current = current.copy(telemetry = updatedTelemetry),
            postFlushAction = postFlushAction,
            elapsedMs = elapsedMs,
            config = config,
            extraEffects = emptyList(),
        )
    }

    private fun handleSafetyTimerGraceExpired(
        current: SafetySnapshot,
        event: SafetyEvent.SafetyTimerGraceExpired,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (current.telemetry.safetyTimer is SafetyTimerStatus.Inactive) return Reduction(current)
        if (!ModePriority.P2_SOS.dominates(current.state.priority)) return Reduction(current)

        val effects = mutableListOf<SafetyEffect>(SafetyEffect.CancelSafetyTimerAlarms)
        val updatedTelemetry = current.telemetry.copy(
            safetyTimer = SafetyTimerStatus.Inactive,
        )
        effects += persistEffect(updatedTelemetry)

        val postFlushAction = if (config.isDirectFlavor) {
            PostFlushAction.EnterSosActive(source = TriggerSource.SAFETY_TIMER, bypassCountdown = true)
        } else {
            PostFlushAction.EnterSafetyTimerAlarm
        }

        return transitionToP2(
            current = current.copy(telemetry = updatedTelemetry),
            postFlushAction = postFlushAction,
            elapsedMs = event.elapsedMs,
            config = config,
            extraEffects = effects,
        )
    }

    private fun transitionToP2(
        current: SafetySnapshot,
        postFlushAction: PostFlushAction,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
        extraEffects: List<SafetyEffect>,
    ): Reduction {
        val effects = extraEffects.toMutableList()
        return when (val state = current.state) {
            is SafetyState.StealthRecord -> {
                val flushing = SafetyState.FlushingMedia(
                    sessionId = state.sessionId,
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    discardStaging = false,
                    postFlushAction = postFlushAction,
                    previousLeases = state.requiredLeases,
                )
                effects += SafetyEffect.FlushRecording(
                    sessionId = state.sessionId,
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    discardStaging = false,
                )
                Reduction(
                    snapshot = current.copy(
                        state = flushing,
                        activeLeases = flushing.requiredLeases,
                        // Keep Recents excluded across StealthRecord -> FlushingMedia -> Sos*
                        recentsExcluded = current.recentsExcluded,
                    ),
                    effects = effects,
                )
            }

            is SafetyState.FlushingMedia -> {
                val upgraded = state.copy(
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    postFlushAction = postFlushAction,
                )
                Reduction(
                    snapshot = current.copy(
                        state = upgraded,
                        activeLeases = upgraded.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            else -> {
                val needsAudioSettle =
                    HardwareLease.ALARM_AUDIO_STREAM in state.requiredLeases &&
                        postFlushAction is PostFlushAction.EnterSosActive
                teardownNonRecordingState(state, current.telemetry, sendSosReassurance = false, effects)
                enterPostFlushTarget(
                    current = current,
                    postFlushAction = postFlushAction,
                    elapsedMs = elapsedMs,
                    config = config,
                    effects = effects,
                    preserveRecentsOnSosCountdown = false,
                    callbackAudioSettleMs = if (needsAudioSettle) AUDIO_SETTLE_DELAY_MS else 0L,
                )
            }
        }
    }

    private fun handleSosCountdownTick(
        current: SafetySnapshot,
        event: SafetyEvent.SosCountdownTick,
    ): Reduction {
        val state = current.state as? SafetyState.SosCountdown ?: return Reduction(current)
        if (state.sessionId != event.sessionId) return Reduction(current)
        return Reduction(
            current.copy(state = state.copy(remainingSeconds = event.remainingSeconds.coerceAtLeast(0))),
        )
    }

    private fun handleSosCountdownElapsed(
        current: SafetySnapshot,
        event: SafetyEvent.SosCountdownElapsed,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        val state = current.state as? SafetyState.SosCountdown ?: return Reduction(current)
        if (state.sessionId != event.sessionId) return Reduction(current)
        return promoteCountdownToSosActive(current, state, event.elapsedMs, config)
    }

    private fun handleSendSosImmediately(
        current: SafetySnapshot,
        event: SafetyEvent.UiSendSosImmediately,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        val state = current.state as? SafetyState.SosCountdown ?: return Reduction(current)
        return promoteCountdownToSosActive(current, state, event.elapsedMs, config)
    }

    private fun promoteCountdownToSosActive(
        current: SafetySnapshot,
        countdown: SafetyState.SosCountdown,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        val effects = mutableListOf<SafetyEffect>(
            SafetyEffect.CancelSosCountdown(countdown.sessionId),
        )
        return enterSosActive(
            current = current,
            sessionId = countdown.sessionId,
            source = countdown.source,
            elapsedMs = elapsedMs,
            config = config,
            effects = effects,
        )
    }

    private fun handleCancelSosCountdown(current: SafetySnapshot): Reduction {
        val state = current.state as? SafetyState.SosCountdown ?: return Reduction(current)
        return Reduction(
            snapshot = current.copy(
                state = SafetyState.Idle,
                activeLeases = emptySet(),
                recentsExcluded = false,
            ),
            effects = listOf(SafetyEffect.CancelSosCountdown(state.sessionId)),
        )
    }

    private fun enterSosActive(
        current: SafetySnapshot,
        sessionId: String,
        source: TriggerSource,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
        effects: MutableList<SafetyEffect>,
        audioSettleDelayMs: Long = 0L,
    ): Reduction {
        cooldownGuard.recordSosTriggered(elapsedMs)
        val endsAtEpochMs = wallClockMs() + MAX_TRACKING_DURATION_MS
        val tracking = TrackingSession(
            kind = TrackingKind.SOS,
            startedAtElapsedMs = elapsedMs,
            maxDurationMs = MAX_TRACKING_DURATION_MS,
            intervalMinutes = config.sosTrackingIntervalMinutes,
            updatesSent = 0,
            recipientNumbers = emptyList(),
            replySubscriptionId = null,
            endsAtEpochMs = endsAtEpochMs,
        )
        val sosState = SafetyState.SosActive(
            sessionId = sessionId,
            startedAtElapsedMs = elapsedMs,
            source = source,
            autoCallPlaced = config.sosAutoCallEnabled,
            notifiedContactsCount = 0,
            failedContactsCount = 0,
        )
        val updatedTelemetry = current.telemetry.copy(
            gpsActive = true,
            sosTrackingSession = tracking,
            lastSosTriggeredAtElapsedMs = elapsedMs,
        )
        effects += SafetyEffect.StartSosActive(
            sessionId = sessionId,
            source = source,
            autoCallEnabled = config.sosAutoCallEnabled,
            trackingIntervalMinutes = config.sosTrackingIntervalMinutes,
            safeSimulationEnabled = updatedTelemetry.safeSimulationEnabled,
            audioSettleDelayMs = audioSettleDelayMs,
        )
        effects += persistEffect(updatedTelemetry)
        return Reduction(
            snapshot = current.copy(
                state = sosState,
                telemetry = updatedTelemetry,
                activeLeases = sosState.requiredLeases,
                recentsExcluded = true,
            ),
            effects = effects,
        )
    }

    private fun handleSosDeliveryOutcomeUpdated(
        current: SafetySnapshot,
        event: SafetyEvent.SosDeliveryOutcomeUpdated,
    ): Reduction {
        val active = current.state as? SafetyState.SosActive ?: return Reduction(current)
        if (event.sessionId.isNotEmpty() && active.sessionId != event.sessionId) {
            return Reduction(current)
        }
        val nextNotified = maxOf(active.notifiedContactsCount, event.deliveredContactsCount.coerceAtLeast(0))
        val nextFailed = event.failedContactsCount.coerceAtLeast(0)
        if (nextNotified == active.notifiedContactsCount && nextFailed == active.failedContactsCount) {
            return Reduction(current)
        }
        return Reduction(
            snapshot = current.copy(
                state = active.copy(
                    notifiedContactsCount = nextNotified,
                    failedContactsCount = nextFailed,
                ),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // P3 — Authenticated SMS Anti-Theft Commands (direct only)
    // -------------------------------------------------------------------------

    private fun handleAntiTheftP3(
        current: SafetySnapshot,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
        postFlushAction: PostFlushAction,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        // P3 preempts P4, P5, IDLE, and sibling P3; cannot preempt P1 or P2.
        if (!ModePriority.P3_ANTI_THEFT.dominatesOrEquals(current.state.priority)) {
            return Reduction(current)
        }

        val effects = mutableListOf<SafetyEffect>()
        return when (val state = current.state) {
            is SafetyState.StealthRecord -> {
                val flushing = SafetyState.FlushingMedia(
                    sessionId = state.sessionId,
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    discardStaging = false,
                    postFlushAction = postFlushAction,
                    previousLeases = state.requiredLeases,
                )
                effects += SafetyEffect.FlushRecording(
                    sessionId = state.sessionId,
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    discardStaging = false,
                )
                Reduction(
                    snapshot = current.copy(
                        state = flushing,
                        activeLeases = flushing.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            is SafetyState.FlushingMedia -> {
                val upgraded = state.copy(
                    reason = FlushReason.PREEMPTED_BY_HIGHER_PRIORITY,
                    postFlushAction = postFlushAction,
                )
                Reduction(
                    snapshot = current.copy(
                        state = upgraded,
                        activeLeases = upgraded.requiredLeases,
                    ),
                    effects = effects,
                )
            }

            else -> {
                val needsAudioSettle =
                    HardwareLease.ALARM_AUDIO_STREAM in state.requiredLeases &&
                        postFlushAction is PostFlushAction.EnterAntiTheftCallbackCall
                teardownNonRecordingState(state, current.telemetry, sendSosReassurance = false, effects)
                enterPostFlushTarget(
                    current = current,
                    postFlushAction = postFlushAction,
                    elapsedMs = elapsedMs,
                    config = config,
                    effects = effects,
                    preserveRecentsOnSosCountdown = false,
                    callbackAudioSettleMs = if (needsAudioSettle) AUDIO_SETTLE_DELAY_MS else 0L,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // P4 — Stealth Recording
    // -------------------------------------------------------------------------

    private fun handlePowerButton4x(
        current: SafetySnapshot,
        event: SafetyEvent.PowerButton4xTriggered,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        return when (config.powerButtonAction) {
            PowerButtonAction.STEALTH_RECORD -> handleToggleStealthRecord(
                current, TriggerSource.POWER_BUTTON_4X, event.elapsedMs, config,
            )
            PowerButtonAction.SOS -> handleSosTrigger(
                current = current,
                source = TriggerSource.POWER_BUTTON_4X,
                bypassCountdown = config.sosBypassCountdown,
                elapsedMs = event.elapsedMs,
                config = config,
            )
            PowerButtonAction.DISABLED -> Reduction(current)
        }
    }

    private fun handleToggleStealthRecord(
        current: SafetySnapshot,
        source: TriggerSource,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        return if (current.state is SafetyState.StealthRecord) {
            handleStopStealthRecord(current, FlushReason.USER_STOP)
        } else {
            handleStartStealthRecord(current, source, elapsedMs, config)
        }
    }

    private fun handleStartStealthRecord(
        current: SafetySnapshot,
        source: TriggerSource,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!ModePriority.P4_STEALTH_RECORD.dominates(current.state.priority)) {
            return Reduction(current)
        }
        if (!config.canStartRecording) {
            return Reduction(
                current.copy(
                    telemetry = current.telemetry.copy(
                        activeHealthNotice = NOTICE_RECORDING_PRECONDITIONS_FAILED,
                    ),
                ),
            )
        }

        val effects = mutableListOf<SafetyEffect>()
        teardownNonRecordingState(current.state, current.telemetry, sendSosReassurance = false, effects)

        val sessionId = sessionIdGenerator()
        val effectiveTorch = config.recordingTorchDefault && config.recordingLens == CameraLens.BACK
        val recordState = SafetyState.StealthRecord(
            sessionId = sessionId,
            startedAtElapsedMs = elapsedMs,
            lensFacing = config.recordingLens,
            audioEnabled = config.recordingAudioEnabled,
            torchEnabled = effectiveTorch,
            source = source,
        )
        effects += SafetyEffect.StartRecording(
            sessionId = sessionId,
            lensFacing = recordState.lensFacing,
            audioEnabled = recordState.audioEnabled,
            torchEnabled = recordState.torchEnabled,
            source = source,
        )

        return Reduction(
            snapshot = current.copy(
                state = recordState,
                activeLeases = recordState.requiredLeases,
                recentsExcluded = true,
            ),
            effects = effects,
        )
    }

    private fun handleStopStealthRecord(
        current: SafetySnapshot,
        reason: FlushReason,
        healthNotice: String? = null,
    ): Reduction {
        val state = current.state as? SafetyState.StealthRecord ?: return Reduction(current)
        val flushing = SafetyState.FlushingMedia(
            sessionId = state.sessionId,
            reason = reason,
            discardStaging = false,
            postFlushAction = PostFlushAction.ReturnToIdle,
            previousLeases = state.requiredLeases,
        )
        val nextTelemetry = if (healthNotice != null) {
            current.telemetry.copy(activeHealthNotice = healthNotice)
        } else {
            current.telemetry
        }
        return Reduction(
            snapshot = current.copy(
                state = flushing,
                telemetry = nextTelemetry,
                activeLeases = flushing.requiredLeases,
            ),
            effects = listOf(
                SafetyEffect.FlushRecording(
                    sessionId = state.sessionId,
                    reason = reason,
                    discardStaging = false,
                ),
            ),
        )
    }

    private fun handleToggleRecordingTorch(
        current: SafetySnapshot,
        event: SafetyEvent.UiToggleRecordingTorch,
    ): Reduction {
        val state = current.state as? SafetyState.StealthRecord ?: return Reduction(current)
        if (state.lensFacing != CameraLens.BACK || state.torchEnabled == event.enabled) {
            return Reduction(current)
        }
        val nextState = state.copy(torchEnabled = event.enabled)
        return Reduction(
            snapshot = current.copy(
                state = nextState,
                activeLeases = nextState.requiredLeases,
            ),
            effects = listOf(
                SafetyEffect.ToggleRecordingTorch(
                    sessionId = state.sessionId,
                    enabled = event.enabled,
                ),
            ),
        )
    }

    private fun handleBatteryEmergencyCutoff(
        current: SafetySnapshot,
        event: SafetyEvent.BatteryEmergencyCutoff3Pct,
    ): Reduction {
        if (event.batteryPct > BATTERY_EMERGENCY_CUTOFF_PCT) return Reduction(current)
        return handleStopStealthRecord(
            current = current,
            reason = FlushReason.BATTERY_EMERGENCY_3PCT,
            healthNotice = NOTICE_BATTERY_EMERGENCY_3PCT,
        )
    }

    private fun handleLowStorageDetected(
        current: SafetySnapshot,
        event: SafetyEvent.LowStorageDetected,
    ): Reduction {
        if (event.freeBytes >= LOW_STORAGE_THRESHOLD_BYTES) return Reduction(current)
        return handleStopStealthRecord(
            current = current,
            reason = FlushReason.LOW_STORAGE_CUTOFF,
            healthNotice = NOTICE_LOW_STORAGE_CUTOFF,
        )
    }

    private fun handleMediaFlushCompleted(
        current: SafetySnapshot,
        event: SafetyEvent.MediaFlushCompleted,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        val flushing = current.state as? SafetyState.FlushingMedia ?: return Reduction(current)
        // Strict sessionId idempotency guard: ignore stale completions from superseded sessions.
        if (flushing.sessionId != event.sessionId) return Reduction(current)

        val nextTelemetry = if (event.error != null) {
            current.telemetry.copy(activeHealthNotice = event.error)
        } else {
            current.telemetry
        }
        val baseSnapshot = current.copy(
            telemetry = nextTelemetry,
            activeLeases = emptySet(),
        )
        return enterPostFlushTarget(
            current = baseSnapshot,
            postFlushAction = flushing.postFlushAction,
            elapsedMs = event.elapsedMs,
            config = config,
            effects = mutableListOf(),
            preserveRecentsOnSosCountdown = current.recentsExcluded,
        )
    }

    private fun enterPostFlushTarget(
        current: SafetySnapshot,
        postFlushAction: PostFlushAction,
        elapsedMs: Long,
        config: SafetyCoordinatorConfig,
        effects: MutableList<SafetyEffect>,
        preserveRecentsOnSosCountdown: Boolean,
        callbackAudioSettleMs: Long = 0L,
    ): Reduction {
        return when (postFlushAction) {
            PostFlushAction.ReturnToIdle -> Reduction(
                snapshot = current.copy(
                    state = SafetyState.Idle,
                    activeLeases = emptySet(),
                    recentsExcluded = false,
                ),
                effects = effects,
            )

            is PostFlushAction.EnterSosCountdown -> {
                val sessionId = sessionIdGenerator()
                val countdown = SafetyState.SosCountdown(
                    sessionId = sessionId,
                    remainingSeconds = postFlushAction.durationSec,
                    totalSeconds = postFlushAction.durationSec,
                    source = postFlushAction.source,
                )
                effects += SafetyEffect.StartSosCountdown(
                    sessionId = sessionId,
                    durationSeconds = postFlushAction.durationSec,
                    source = postFlushAction.source,
                )
                Reduction(
                    snapshot = current.copy(
                        state = countdown,
                        activeLeases = countdown.requiredLeases,
                        recentsExcluded = preserveRecentsOnSosCountdown,
                    ),
                    effects = effects,
                )
            }

            is PostFlushAction.EnterSosActive -> enterSosActive(
                current = current,
                sessionId = sessionIdGenerator(),
                source = postFlushAction.source,
                elapsedMs = elapsedMs,
                config = config,
                effects = effects,
                audioSettleDelayMs = callbackAudioSettleMs,
            )

            PostFlushAction.EnterSafetyTimerAlarm -> {
                val alarmState = SafetyState.SafetyTimerAlarm(
                    startedAtElapsedMs = elapsedMs,
                    dndOverridden = config.dndOverrideEnabled,
                )
                effects += SafetyEffect.StartSafetyTimerAlarm(
                    dndOverridden = alarmState.dndOverridden,
                )
                Reduction(
                    snapshot = current.copy(
                        state = alarmState,
                        activeLeases = alarmState.requiredLeases,
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }

            is PostFlushAction.EnterAntiTheftAlarmFlash -> {
                val alarmState = SafetyState.AntiTheftAlarmFlash(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    startedAtElapsedMs = elapsedMs,
                    dndOverridden = config.dndOverrideEnabled,
                )
                effects += SafetyEffect.StartAlarmFlash(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    dndOverridden = alarmState.dndOverridden,
                )
                effects += SafetyEffect.ReplySmsAck(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    command = "ALARM",
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                )
                Reduction(
                    snapshot = current.copy(
                        state = alarmState,
                        activeLeases = alarmState.requiredLeases,
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }

            is PostFlushAction.EnterAntiTheftLockMessage -> {
                val lockState = SafetyState.AntiTheftLockMessage(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    recoveryContact = postFlushAction.recoveryContact,
                    screenLocked = config.deviceAdminActive,
                )
                effects += SafetyEffect.StartLockMessage(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    recoveryContact = postFlushAction.recoveryContact,
                )
                effects += SafetyEffect.ReplySmsAck(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    command = "LOCK",
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                )
                Reduction(
                    snapshot = current.copy(
                        state = lockState,
                        activeLeases = lockState.requiredLeases,
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }

            is PostFlushAction.EnterAntiTheftCallbackCall -> {
                val callState = SafetyState.AntiTheftCallbackCall(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    startedAtElapsedMs = elapsedMs,
                )
                effects += SafetyEffect.StartCallbackCall(
                    senderNumber = postFlushAction.senderNumber,
                    subscriptionId = postFlushAction.subscriptionId,
                    audioSettleDelayMs = callbackAudioSettleMs,
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                )
                Reduction(
                    snapshot = current.copy(
                        state = callState,
                        activeLeases = callState.requiredLeases,
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }

            is PostFlushAction.EnterRemoteWipe -> enterRemoteWipe(
                current = current,
                senderNumber = postFlushAction.senderNumber,
                subscriptionId = postFlushAction.subscriptionId,
                simulatedOnly = postFlushAction.simulatedOnly,
                elapsedMs = elapsedMs,
                effects = effects,
            )
        }
    }

    // -------------------------------------------------------------------------
    // P5 — Standalone Modes (Idle Only)
    // -------------------------------------------------------------------------

    private fun handleStartManualSiren(
        current: SafetySnapshot,
        event: SafetyEvent.UiStartManualSiren,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (current.state !is SafetyState.Idle) return Reduction(current)
        val siren = SafetyState.ManualSiren(
            startedAtElapsedMs = event.elapsedMs,
            torchEnabled = event.withTorch,
            dndOverridden = config.dndOverrideEnabled,
        )
        return Reduction(
            snapshot = current.copy(
                state = siren,
                activeLeases = siren.requiredLeases,
            ),
            effects = listOf(
                SafetyEffect.StartManualSiren(
                    withTorch = event.withTorch,
                    dndOverridden = siren.dndOverridden,
                ),
            ),
        )
    }

    private fun handleStopManualSiren(current: SafetySnapshot): Reduction {
        if (current.state !is SafetyState.ManualSiren) return Reduction(current)
        return Reduction(
            snapshot = current.copy(
                state = SafetyState.Idle,
                activeLeases = emptySet(),
                recentsExcluded = false,
            ),
            effects = listOf(SafetyEffect.StopAlarmAndTorch()),
        )
    }

    private fun handleChargerDisconnected(
        current: SafetySnapshot,
        event: SafetyEvent.ChargerDisconnected,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!current.telemetry.chargerAlarmArmed) return Reduction(current)
        if (current.state !is SafetyState.Idle) {
            // P5 ChargerAlarm must never preempt an active higher-priority state,
            // but the charger is now physically unplugged so clear the stale armed flag.
            val disarmedTelemetry = current.telemetry.copy(chargerAlarmArmed = false)
            return Reduction(
                snapshot = current.copy(telemetry = disarmedTelemetry),
                effects = listOf(
                    SafetyEffect.UpdateChargerAlarmMonitoring(armed = false),
                    persistEffect(disarmedTelemetry),
                ),
            )
        }

        val alarm = SafetyState.ChargerAlarm(
            triggeredAtElapsedMs = event.elapsedMs,
            dndOverridden = config.dndOverrideEnabled,
        )
        return Reduction(
            snapshot = current.copy(
                state = alarm,
                activeLeases = alarm.requiredLeases,
            ),
            effects = listOf(
                SafetyEffect.StartChargerAlarm(
                    isDirectFlavor = config.isDirectFlavor,
                    dndOverridden = alarm.dndOverridden,
                ),
            ),
        )
    }

    private fun handleDismissChargerAlarm(current: SafetySnapshot): Reduction {
        if (current.state !is SafetyState.ChargerAlarm) return Reduction(current)
        val nextTelemetry = current.telemetry.copy(chargerAlarmArmed = false)
        return Reduction(
            snapshot = current.copy(
                state = SafetyState.Idle,
                telemetry = nextTelemetry,
                activeLeases = emptySet(),
                recentsExcluded = false,
            ),
            effects = listOf(
                SafetyEffect.StopAlarmAndTorch(),
                SafetyEffect.UpdateChargerAlarmMonitoring(armed = false),
                persistEffect(nextTelemetry),
            ),
        )
    }

    private fun handlePasswordFailed(
        current: SafetySnapshot,
        event: SafetyEvent.PasswordFailed,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor || !config.deviceAdminActive) return Reduction(current)
        failedUnlockCount = event.consecutiveCount
        if (event.consecutiveCount < INTRUDER_FAILED_ATTEMPT_THRESHOLD) {
            return Reduction(current, effects = listOf(persistEffect(current.telemetry)))
        }

        val effects = mutableListOf<SafetyEffect>(
            SafetyEffect.DispatchParallelIntruderSms(
                failedAttemptCount = event.consecutiveCount,
                safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
            ),
            persistEffect(current.telemetry),
        )

        // P5 IntruderCapture runs ONLY when Idle. Under P4 (StealthRecord) or any other active
        // state, skip front-camera capture and keep parallel SMS telemetry only.
        if (current.state !is SafetyState.Idle) {
            return Reduction(current, effects = effects)
        }

        val capture = SafetyState.IntruderCapture(
            failedAttemptCount = event.consecutiveCount,
            startedAtElapsedMs = event.elapsedMs,
        )
        effects += SafetyEffect.StartIntruderCapture(event.consecutiveCount)
        return Reduction(
            snapshot = current.copy(
                state = capture,
                activeLeases = capture.requiredLeases,
            ),
            effects = effects,
        )
    }

    private fun handlePasswordSucceeded(current: SafetySnapshot): Reduction {
        if (failedUnlockCount == 0) return Reduction(current)
        failedUnlockCount = 0
        return Reduction(current, effects = listOf(persistEffect(current.telemetry)))
    }

    private fun handleIntruderCaptureCompleted(
        current: SafetySnapshot,
        event: SafetyEvent.IntruderCaptureCompleted,
    ): Reduction {
        if (current.state !is SafetyState.IntruderCapture) return Reduction(current)
        val effects = buildList {
            if (event.photoFileId != null) {
                add(SafetyEffect.EncryptIntruderPhoto(event.photoFileId))
            }
        }
        return Reduction(
            snapshot = current.copy(
                state = SafetyState.Idle,
                activeLeases = emptySet(),
                recentsExcluded = false,
            ),
            effects = effects,
        )
    }

    // -------------------------------------------------------------------------
    // Parallel Telemetry & Timers (Any State)
    // -------------------------------------------------------------------------

    private fun handleSetChargerAlarmArmed(
        current: SafetySnapshot,
        armed: Boolean,
    ): Reduction {
        val nextTelemetry = current.telemetry.copy(chargerAlarmArmed = armed)
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                persistEffect(nextTelemetry),
                SafetyEffect.UpdateChargerAlarmMonitoring(armed = armed),
            ),
        )
    }

    private fun handleArmSafetyTimer(
        current: SafetySnapshot,
        event: SafetyEvent.UiArmSafetyTimer,
    ): Reduction {
        val mainDeadline = wallClockMs() + event.mainDurationMs.coerceAtLeast(1_000L)
        val graceDuration = event.graceDurationMs.coerceAtLeast(1_000L)
        val nextTelemetry = current.telemetry.copy(
            safetyTimer = SafetyTimerStatus.Armed(
                mainDeadlineEpochMs = mainDeadline,
                graceDurationMs = graceDuration,
            ),
        )
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                SafetyEffect.ScheduleSafetyTimer(
                    mainDeadlineEpochMs = mainDeadline,
                    graceDurationMs = graceDuration,
                ),
                persistEffect(nextTelemetry),
            ),
        )
    }

    private fun handleExtendSafetyTimer(
        current: SafetySnapshot,
        event: SafetyEvent.UiExtendSafetyTimer,
    ): Reduction {
        val extMs = event.extensionMs.coerceAtLeast(1_000L)
        val timer = current.telemetry.safetyTimer
        val (nextTimer, effect) = when (timer) {
            is SafetyTimerStatus.Armed -> {
                val extended = timer.copy(mainDeadlineEpochMs = timer.mainDeadlineEpochMs + extMs)
                extended to SafetyEffect.ScheduleSafetyTimer(
                    mainDeadlineEpochMs = extended.mainDeadlineEpochMs,
                    graceDurationMs = extended.graceDurationMs,
                )
            }

            is SafetyTimerStatus.GracePeriod -> {
                val newMain = wallClockMs() + extMs
                val extended = SafetyTimerStatus.Armed(
                    mainDeadlineEpochMs = newMain,
                    graceDurationMs = timer.graceDurationMs,
                )
                extended to SafetyEffect.ScheduleSafetyTimer(
                    mainDeadlineEpochMs = extended.mainDeadlineEpochMs,
                    graceDurationMs = extended.graceDurationMs,
                )
            }

            SafetyTimerStatus.Inactive -> return Reduction(current)
        }
        val nextTelemetry = current.telemetry.copy(safetyTimer = nextTimer)
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(effect, persistEffect(nextTelemetry)),
        )
    }

    private fun handleCancelSafetyTimer(current: SafetySnapshot): Reduction {
        val nextTelemetry = current.telemetry.copy(safetyTimer = SafetyTimerStatus.Inactive)
        val effects = mutableListOf<SafetyEffect>(SafetyEffect.CancelSafetyTimerAlarms)
        val nextSnapshot = if (current.state is SafetyState.SafetyTimerAlarm) {
            effects += SafetyEffect.StopAlarmAndTorch()
            current.copy(
                state = SafetyState.Idle,
                telemetry = nextTelemetry,
                activeLeases = emptySet(),
                recentsExcluded = false,
            )
        } else {
            current.copy(telemetry = nextTelemetry)
        }
        effects += persistEffect(nextTelemetry)
        return Reduction(snapshot = nextSnapshot, effects = effects)
    }

    private fun handleSafetyTimerMainExpired(current: SafetySnapshot): Reduction {
        val armed = current.telemetry.safetyTimer as? SafetyTimerStatus.Armed
            ?: return Reduction(current)
        val graceDeadline = wallClockMs() + armed.graceDurationMs
        val nextTelemetry = current.telemetry.copy(
            safetyTimer = SafetyTimerStatus.GracePeriod(
                graceDeadlineEpochMs = graceDeadline,
                graceDurationMs = armed.graceDurationMs,
            ),
        )
        // Active StealthRecord or ChargerAlarm continues uninterrupted during the grace window.
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                SafetyEffect.ScheduleSafetyTimerGrace(graceDeadline),
                SafetyEffect.NotifySafetyTimerGraceCheckIn,
                persistEffect(nextTelemetry),
            ),
        )
    }

    private fun handleParallelSmsLocate(
        current: SafetySnapshot,
        event: SafetyEvent.SmsLocate,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        return Reduction(
            snapshot = current.copy(telemetry = current.telemetry.copy(gpsActive = true)),
            effects = listOf(
                SafetyEffect.DispatchParallelLocate(
                    senderNumber = event.senderNumber,
                    subscriptionId = event.subscriptionId,
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                ),
            ),
        )
    }

    private fun handleParallelSmsTrackStart(
        current: SafetySnapshot,
        event: SafetyEvent.SmsTrackStart,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        val endsAtEpochMs = wallClockMs() + MAX_TRACKING_DURATION_MS
        val session = TrackingSession(
            kind = TrackingKind.ANTI_THEFT,
            startedAtElapsedMs = event.elapsedMs,
            maxDurationMs = MAX_TRACKING_DURATION_MS,
            intervalMinutes = config.antiTheftTrackingIntervalMinutes,
            updatesSent = 0,
            recipientNumbers = listOf(event.senderNumber),
            replySubscriptionId = event.subscriptionId,
            endsAtEpochMs = endsAtEpochMs,
        )
        val nextTelemetry = current.telemetry.copy(
            gpsActive = true,
            antiTheftTrackingSession = session,
        )
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                SafetyEffect.StartAntiTheftTracking(
                    senderNumber = event.senderNumber,
                    subscriptionId = event.subscriptionId,
                    intervalMinutes = session.intervalMinutes,
                    maxDurationMs = session.maxDurationMs,
                    safeSimulationEnabled = nextTelemetry.safeSimulationEnabled,
                ),
                persistEffect(nextTelemetry),
            ),
        )
    }

    private fun handleParallelSmsStatus(
        current: SafetySnapshot,
        event: SafetyEvent.SmsStatus,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        return Reduction(
            snapshot = current,
            effects = listOf(
                SafetyEffect.DispatchParallelStatus(
                    senderNumber = event.senderNumber,
                    subscriptionId = event.subscriptionId,
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                ),
            ),
        )
    }

    private fun handleParallelSimChange(
        current: SafetySnapshot,
        event: SafetyEvent.SimChangeDetected,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        return Reduction(
            snapshot = current,
            effects = listOf(
                SafetyEffect.DispatchParallelSimChangeAlert(
                    newSubscriptionId = event.newSubscriptionId,
                    fingerprintSummary = event.fingerprintSummary,
                    safeSimulationEnabled = current.telemetry.safeSimulationEnabled,
                ),
            ),
        )
    }

    private fun handleParallelBatteryLow(
        current: SafetySnapshot,
        event: SafetyEvent.BatteryLowThresholdReached,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!config.isDirectFlavor) return Reduction(current)
        if (current.telemetry.lowBatteryAlertSentLatch) return Reduction(current)

        val nextTelemetry = current.telemetry.copy(lowBatteryAlertSentLatch = true)
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                SafetyEffect.DispatchParallelLowBatteryAlert(
                    batteryPct = event.batteryPct,
                    safeSimulationEnabled = nextTelemetry.safeSimulationEnabled,
                ),
                persistEffect(nextTelemetry),
            ),
        )
    }

    private fun handlePowerConnected(
        current: SafetySnapshot,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        if (!current.telemetry.lowBatteryAlertSentLatch) return Reduction(current)
        val nextTelemetry = current.telemetry.copy(lowBatteryAlertSentLatch = false)
        val effects = mutableListOf<SafetyEffect>()
        if (config.isDirectFlavor && config.safeChargingReassuranceEnabled) {
            effects += SafetyEffect.SendSafeChargingReassuranceSms(
                safeSimulationEnabled = nextTelemetry.safeSimulationEnabled,
            )
        }
        effects += persistEffect(nextTelemetry)
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = effects,
        )
    }

    private fun handleTrackingSessionExpired(
        current: SafetySnapshot,
        event: SafetyEvent.TrackingSessionExpired,
    ): Reduction {
        val nextTelemetry = when (event.kind) {
            TrackingKind.SOS -> current.telemetry.copy(
                sosTrackingSession = null,
                gpsActive = current.telemetry.antiTheftTrackingSession != null,
            )

            TrackingKind.ANTI_THEFT -> current.telemetry.copy(
                antiTheftTrackingSession = null,
                gpsActive = current.telemetry.sosTrackingSession != null,
            )
        }
        return Reduction(
            snapshot = current.copy(telemetry = nextTelemetry),
            effects = listOf(
                SafetyEffect.StopTracking(event.kind),
                persistEffect(nextTelemetry),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // OS Exceptions & Process-Death / Boot Reconciliation (§4 #8 & §5.3)
    // -------------------------------------------------------------------------

    private fun handleFgsStartNotAllowed(
        current: SafetySnapshot,
        event: SafetyEvent.FgsStartNotAllowed,
    ): Reduction {
        val notice = "${event.targetService}: ${event.reason}"
        return when (current.state) {
            is SafetyState.StealthRecord -> Reduction(
                snapshot = current.copy(
                    state = SafetyState.Idle,
                    telemetry = current.telemetry.copy(activeHealthNotice = notice),
                    activeLeases = emptySet(),
                    recentsExcluded = false,
                ),
                effects = listOf(
                    SafetyEffect.PostFgsBlockedNotice(
                        targetService = event.targetService,
                        reason = event.reason,
                        isEmergency = false,
                    ),
                ),
            )

            is SafetyState.SosActive -> Reduction(
                snapshot = current.copy(
                    telemetry = current.telemetry.copy(activeHealthNotice = notice),
                ),
                effects = listOf(
                    SafetyEffect.PostFgsBlockedNotice(
                        targetService = event.targetService,
                        reason = event.reason,
                        isEmergency = true,
                    ),
                ),
            )

            else -> Reduction(
                snapshot = current.copy(
                    telemetry = current.telemetry.copy(activeHealthNotice = notice),
                ),
                effects = listOf(
                    SafetyEffect.PostFgsBlockedNotice(
                        targetService = event.targetService,
                        reason = event.reason,
                        isEmergency = false,
                    ),
                ),
            )
        }
    }

    private fun handleHardwareError(
        current: SafetySnapshot,
        event: SafetyEvent.HardwareError,
    ): Reduction {
        val notice = "${event.component}: ${event.message}"
        if (!event.fatalToActiveMode) {
            return Reduction(current.copy(telemetry = current.telemetry.copy(activeHealthNotice = notice)))
        }
        return when (current.state) {
            is SafetyState.StealthRecord -> handleStopStealthRecord(
                current = current,
                reason = FlushReason.HARDWARE_ERROR,
                healthNotice = notice,
            )

            is SafetyState.FlushingMedia,
            is SafetyState.RemoteWipe,
            -> Reduction(
                current.copy(telemetry = current.telemetry.copy(activeHealthNotice = notice)),
            )

            else -> {
                val effects = mutableListOf<SafetyEffect>()
                teardownNonRecordingState(current.state, current.telemetry, sendSosReassurance = false, effects)
                Reduction(
                    snapshot = current.copy(
                        state = SafetyState.Idle,
                        telemetry = current.telemetry.copy(activeHealthNotice = notice),
                        activeLeases = emptySet(),
                        recentsExcluded = false,
                    ),
                    effects = effects,
                )
            }
        }
    }

    private fun handleProcessRestartReconcile(
        current: SafetySnapshot,
        event: SafetyEvent.ProcessRestartReconcile,
        config: SafetyCoordinatorConfig,
    ): Reduction {
        // Strict cold-start guard: once the coordinator has processed any event (revision > 0L),
        // never clobber live state or sweep actively recording staging files.
        if (current.revision > 0L) return Reduction(current)

        val nowWall = wallClockMs()
        val persisted = event.persisted
        val effects = mutableListOf<SafetyEffect>()

        // 2. Sweep orphaned staging files on IO; NEVER auto-restart RecordingService (§5.3.2).
        effects += SafetyEffect.SweepOrphanedStagingFiles

        failedUnlockCount = persisted.failedUnlockCount

        // 4. Charger alarm reconciliation (§5.3.4).
        val reconciledChargerArmed = persisted.chargerAlarmArmed && event.isDevicePluggedIn
        effects += SafetyEffect.UpdateChargerAlarmMonitoring(armed = reconciledChargerArmed)

        // 5. Active tracking sessions reconciliation with immutable deadline capped at 2h (§5.3.5).
        val sosTracking = persisted.activeSosTrackingEndEpochMs
            ?.takeIf { it > nowWall }
            ?.let { endEpoch ->
                val remaining = (endEpoch - nowWall).coerceAtMost(MAX_TRACKING_DURATION_MS)
                TrackingSession(
                    kind = TrackingKind.SOS,
                    startedAtElapsedMs = event.elapsedMs,
                    maxDurationMs = remaining,
                    intervalMinutes = persisted.activeSosTrackingIntervalMin
                        ?: config.sosTrackingIntervalMinutes,
                    updatesSent = 0,
                    recipientNumbers = emptyList(),
                    replySubscriptionId = null,
                    endsAtEpochMs = nowWall + remaining,
                )
            }

        val antiTheftTracking = persisted.activeAntiTheftTrackingEndEpochMs
            ?.takeIf { it > nowWall }
            ?.let { endEpoch ->
                val remaining = (endEpoch - nowWall).coerceAtMost(MAX_TRACKING_DURATION_MS)
                TrackingSession(
                    kind = TrackingKind.ANTI_THEFT,
                    startedAtElapsedMs = event.elapsedMs,
                    maxDurationMs = remaining,
                    intervalMinutes = config.antiTheftTrackingIntervalMinutes,
                    updatesSent = 0,
                    recipientNumbers = listOfNotNull(persisted.activeAntiTheftSender),
                    replySubscriptionId = persisted.activeAntiTheftSubId,
                    endsAtEpochMs = nowWall + remaining,
                )
            }

        // 3. Safety Timer reconciliation (§5.3.3).
        var healthNotice: String? = null
        var escalateTimerNow = false
        val reconciledTimer: SafetyTimerStatus = run {
            val mainDeadline = persisted.safetyTimerMainDeadlineEpochMs
            val graceDeadline = persisted.safetyTimerGraceDeadlineEpochMs
            when {
                mainDeadline != null && nowWall < mainDeadline -> {
                    val graceDuration = if (graceDeadline != null && graceDeadline > mainDeadline) {
                        graceDeadline - mainDeadline
                    } else {
                        DEFAULT_GRACE_DURATION_MS
                    }
                    effects += SafetyEffect.ScheduleSafetyTimer(mainDeadline, graceDuration)
                    SafetyTimerStatus.Armed(mainDeadline, graceDuration)
                }

                graceDeadline != null && nowWall < graceDeadline -> {
                    val graceDuration = if (mainDeadline != null && graceDeadline > mainDeadline) {
                        graceDeadline - mainDeadline
                    } else {
                        DEFAULT_GRACE_DURATION_MS
                    }
                    effects += SafetyEffect.ScheduleSafetyTimerGrace(graceDeadline)
                    effects += SafetyEffect.NotifySafetyTimerGraceCheckIn
                    SafetyTimerStatus.GracePeriod(graceDeadline, graceDuration)
                }

                graceDeadline != null && (nowWall - graceDeadline) < STALE_TIMER_CUTOFF_MS -> {
                    escalateTimerNow = true
                    effects += SafetyEffect.CancelSafetyTimerAlarms
                    SafetyTimerStatus.Inactive
                }

                graceDeadline != null || mainDeadline != null -> {
                    healthNotice = NOTICE_STALE_SAFETY_TIMER_MISSED
                    effects += SafetyEffect.CancelSafetyTimerAlarms
                    SafetyTimerStatus.Inactive
                }

                else -> SafetyTimerStatus.Inactive
            }
        }

        // 6. Post-boot SIM verification in direct flavor (§5.3.6).
        if (config.isDirectFlavor) {
            effects += SafetyEffect.VerifyActiveSimsPostBoot
        }

        val effectiveSafeSim = current.telemetry.safeSimulationEnabled || event.safeSimulationEnabled
        val reconciledTelemetry = current.telemetry.copy(
            gpsActive = sosTracking != null || antiTheftTracking != null,
            sosTrackingSession = sosTracking,
            antiTheftTrackingSession = antiTheftTracking,
            safeSimulationEnabled = effectiveSafeSim,
            safetyTimer = reconciledTimer,
            chargerAlarmArmed = reconciledChargerArmed,
            lowBatteryAlertSentLatch = persisted.lowBatteryAlertSentLatch,
            activeHealthNotice = healthNotice,
        )

        val baseSnapshot = current.copy(
            state = SafetyState.Idle,
            telemetry = reconciledTelemetry,
            activeLeases = emptySet(),
            recentsExcluded = false,
        )

        return if (escalateTimerNow) {
            val targetAction = if (config.isDirectFlavor) {
                PostFlushAction.EnterSosActive(
                    source = TriggerSource.SAFETY_TIMER,
                    bypassCountdown = true,
                )
            } else {
                PostFlushAction.EnterSafetyTimerAlarm
            }
            if (!config.isDirectFlavor) {
                effects += persistEffect(reconciledTelemetry)
            }
            enterPostFlushTarget(
                current = baseSnapshot,
                postFlushAction = targetAction,
                elapsedMs = event.elapsedMs,
                config = config,
                effects = effects,
                preserveRecentsOnSosCountdown = false,
            ).copy(forceRecentsSync = true)
        } else {
            effects += persistEffect(reconciledTelemetry)
            Reduction(
                snapshot = baseSnapshot,
                effects = effects,
                forceRecentsSync = true,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun teardownNonRecordingState(
        state: SafetyState,
        telemetry: TelemetryState,
        sendSosReassurance: Boolean,
        effects: MutableList<SafetyEffect>,
    ) {
        when (state) {
            is SafetyState.SosCountdown -> {
                effects += SafetyEffect.CancelSosCountdown(state.sessionId)
            }

            is SafetyState.SosActive -> {
                effects += SafetyEffect.StopSosActive(
                    sendReassuranceSms = sendSosReassurance,
                    notifiedContactsCount = state.notifiedContactsCount,
                    safeSimulationEnabled = telemetry.safeSimulationEnabled,
                )
            }

            is SafetyState.SafetyTimerAlarm,
            is SafetyState.AntiTheftAlarmFlash,
            is SafetyState.ChargerAlarm,
            is SafetyState.ManualSiren,
            -> {
                effects += SafetyEffect.StopAlarmAndTorch()
            }

            is SafetyState.AntiTheftLockMessage -> {
                effects += SafetyEffect.DismissLockMessageOverlay
            }

            is SafetyState.IntruderCapture -> {
                effects += SafetyEffect.AbortIntruderCapture
            }

            SafetyState.Idle,
            is SafetyState.StealthRecord,
            is SafetyState.FlushingMedia,
            is SafetyState.AntiTheftCallbackCall,
            is SafetyState.RemoteWipe,
            -> Unit
        }
    }

    private fun clearTrackingAndTimer(
        telemetry: TelemetryState,
        effects: MutableList<SafetyEffect>,
    ): TelemetryState {
        if (telemetry.sosTrackingSession != null || telemetry.antiTheftTrackingSession != null) {
            effects += SafetyEffect.StopTracking(kind = null)
        }
        if (telemetry.safetyTimer !is SafetyTimerStatus.Inactive) {
            effects += SafetyEffect.CancelSafetyTimerAlarms
        }
        return telemetry.copy(
            gpsActive = false,
            sosTrackingSession = null,
            antiTheftTrackingSession = null,
            safetyTimer = SafetyTimerStatus.Inactive,
        )
    }

    private fun persistEffect(telemetry: TelemetryState): SafetyEffect.PersistRuntimeState {
        val nowWall = wallClockMs()
        val (mainDeadline, graceDeadline) = when (val timer = telemetry.safetyTimer) {
            SafetyTimerStatus.Inactive -> null to null
            is SafetyTimerStatus.Armed -> timer.mainDeadlineEpochMs to (timer.mainDeadlineEpochMs + timer.graceDurationMs)
            is SafetyTimerStatus.GracePeriod -> null to timer.graceDeadlineEpochMs
        }
        val sosEnd = telemetry.sosTrackingSession?.let { it.endsAtEpochMs ?: (nowWall + it.maxDurationMs) }
        val antiTheftEnd = telemetry.antiTheftTrackingSession?.let { it.endsAtEpochMs ?: (nowWall + it.maxDurationMs) }

        return SafetyEffect.PersistRuntimeState(
            PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = mainDeadline,
                safetyTimerGraceDeadlineEpochMs = graceDeadline,
                chargerAlarmArmed = telemetry.chargerAlarmArmed,
                lowBatteryAlertSentLatch = telemetry.lowBatteryAlertSentLatch,
                failedUnlockCount = failedUnlockCount,
                activeSosTrackingEndEpochMs = sosEnd,
                activeSosTrackingIntervalMin = telemetry.sosTrackingSession?.intervalMinutes,
                activeAntiTheftTrackingEndEpochMs = antiTheftEnd,
                activeAntiTheftSender = telemetry.antiTheftTrackingSession?.recipientNumbers?.firstOrNull(),
                activeAntiTheftSubId = telemetry.antiTheftTrackingSession?.replySubscriptionId,
            ),
        )
    }

    private fun isLocalSource(source: TriggerSource): Boolean = when (source) {
        TriggerSource.UI_TAP,
        TriggerSource.POWER_BUTTON_4X,
        TriggerSource.HOME_WIDGET,
        TriggerSource.QS_TILE,
        -> true

        else -> false
    }

    companion object {
        const val EVENT_CHANNEL_CAPACITY = 64
        const val BATTERY_EMERGENCY_CUTOFF_PCT = 3
        const val LOW_STORAGE_THRESHOLD_BYTES = 250L * 1024L * 1024L
        const val INTRUDER_FAILED_ATTEMPT_THRESHOLD = 3
        const val AUDIO_SETTLE_DELAY_MS = 200L
        const val MAX_TRACKING_DURATION_MS = 7_200_000L
        const val STALE_TIMER_CUTOFF_MS = 30L * 60_000L
        const val DEFAULT_GRACE_DURATION_MS = 60_000L

        const val NOTICE_BATTERY_EMERGENCY_3PCT = "battery_emergency_cutoff_3pct"
        const val NOTICE_LOW_STORAGE_CUTOFF = "low_storage_cutoff"
        const val NOTICE_STALE_SAFETY_TIMER_MISSED = "safety_timer_missed_stale"
        const val NOTICE_RECORDING_PRECONDITIONS_FAILED = "recording_preconditions_failed"

        private fun defaultSessionIdGenerator(): () -> String {
            val counter = AtomicLong(0L)
            return { "sess-${counter.incrementAndGet()}" }
        }
    }
}
