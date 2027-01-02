package com.camnam.app.direct.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SubscriptionManager
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Incoming SMS anti-theft command receiver (`src/direct` only, guarded by `BROADCAST_SMS`).
 *
 * Security & lifecycle invariants (`ARCHITECTURE.md §2.5, §3.1, §6.2`):
 * - Uses `goAsync()` with an `AtomicBoolean` once-guard + `invokeOnCompletion` AND a global
 *   `7_000ms` broadcast budget so `SMS_RECEIVED` can never ANR past Android's 10s limit.
 * - Extracts multi-SIM `subscriptionId` (rejecting `DEFAULT_SUBSCRIPTION_ID` / `Int.MAX_VALUE`).
 * - Reassembles multi-PDU SMS fragments per originating sender (skipping incomplete senders).
 * - Silently ignores unauthenticated/malformed SMS (zero reconcile wakeup, zero reply, zero log).
 * - Runs `ensureReconciledAndAwaitSettled` at most ONCE per broadcast burst and clamps all
 *   per-step timeouts to the remaining global deadline.
 * - Fails CLOSED on Safe Simulation Mode read errors or sync timeout: never dispatches a live
 *   command (especially `SmsRemoteWipe`) unless simulation state is safely confirmed.
 */
@AndroidEntryPoint
class SmsCommandReceiver : BroadcastReceiver() {

    @Inject
    lateinit var securityPreferencesRepo: SecurityPreferencesRepo

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    lateinit var smsCommandParser: SmsCommandParser

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var fieldDiagnosticStore: FieldDiagnosticStore

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = runCatching {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        }.getOrNull().orEmpty()
        if (messages.isEmpty()) return

        val groupedBySender = LinkedHashMap<String, StringBuilder>()
        val corruptedSenders = HashSet<String>()
        for (sms in messages) {
            val sender = sms.originatingAddress?.trim().orEmpty()
            val bodyPart = sms.messageBody
            if (sender.isEmpty()) continue
            if (bodyPart.isNullOrEmpty()) {
                corruptedSenders += sender
                continue
            }
            groupedBySender.getOrPut(sender) { StringBuilder() }.append(bodyPart)
        }
        for (badSender in corruptedSenders) {
            groupedBySender.remove(badSender)
        }
        if (groupedBySender.isEmpty()) return

        val subscriptionId = runCatching {
            extractSubscriptionId { key, default -> intent.getIntExtra(key, default) }
        }.getOrDefault(INVALID_SUBSCRIPTION_ID)

        val elapsedMs = SystemClock.elapsedRealtime()
        val deadlineElapsedMs = elapsedMs + BROADCAST_BUDGET_MS
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                pendingResult.finish()
            }
        }

        try {
            val job = applicationScope.launch(ioDispatcher) {
                try {
                    val completedInBudget = withTimeoutOrNull(BROADCAST_BUDGET_MS) {
                        val expectedPin = readExpectedPinSafely(securityPreferencesRepo)
                        if (expectedPin.isBlank()) return@withTimeoutOrNull true

                        val safeSimEnabled = readSafeSimulationFailClosed(configPreferencesRepo)
                        val burstEntries = groupedBySender.map { (sender, builder) ->
                            sender to builder.toString()
                        }
                        handleIncomingSmsBurst(
                            messagesBySender = burstEntries,
                            subscriptionId = subscriptionId,
                            elapsedMs = elapsedMs,
                            deadlineElapsedMs = deadlineElapsedMs,
                            elapsedClockMs = SystemClock::elapsedRealtime,
                            expectedPin = expectedPin,
                            parser = smsCommandParser,
                            loadSafeSimulationEnabled = { safeSimEnabled },
                            bootReconcileOrchestrator = bootReconcileOrchestrator,
                            safetyCoordinator = safetyCoordinator,
                            onDiagnosticError = { reason ->
                                fieldDiagnosticStore.recordAsync(
                                    severity = DiagnosticSeverity.ENGINE_ERROR,
                                    tag = TAG_SMS_RECEIVER,
                                    throwable = IllegalStateException(reason),
                                )
                            },
                        )
                        true
                    }
                    if (completedInBudget == null) {
                        fieldDiagnosticStore.recordAsync(
                            severity = DiagnosticSeverity.ENGINE_ERROR,
                            tag = TAG_SMS_RECEIVER,
                            throwable = IllegalStateException("sms_broadcast_budget_exceeded"),
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = TAG_SMS_RECEIVER,
                        throwable = t,
                    )
                } finally {
                    finishOnce()
                }
            }
            job.invokeOnCompletion { finishOnce() }
        } catch (t: Throwable) {
            runCatching {
                fieldDiagnosticStore.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = TAG_SMS_RECEIVER,
                    throwable = t,
                )
            }
            finishOnce()
        }
    }

    private suspend fun readExpectedPinSafely(repo: SecurityPreferencesRepo): String = try {
        repo.current().smsSecretPin
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        "" // Fail closed on auth.
    }

    companion object {
        const val BROADCAST_BUDGET_MS = 7_000L
        const val RECONCILE_TIMEOUT_MS = 2_000L
        const val SIM_SYNC_TIMEOUT_MS = 2_000L
        const val ACCEPT_TIMEOUT_MS = 1_500L
        const val TAG_SMS_RECEIVER = "SMS_RECEIVER"
        const val INVALID_SUBSCRIPTION_ID = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        const val DEFAULT_SUBSCRIPTION_ID = SubscriptionManager.DEFAULT_SUBSCRIPTION_ID

        private val SUBSCRIPTION_EXTRA_KEYS = listOf(
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
            "subscription",
            "android.telephony.extra.SUBSCRIPTION_ID",
            "sub_id",
        )

        internal suspend fun readSafeSimulationFailClosed(repo: ConfigPreferencesRepo): Boolean = try {
            repo.current().safeSimulationModeEnabled
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            true // Fail closed to Safe Simulation Mode on DataStore/Keystore read faults.
        }

        fun extractSubscriptionId(
            getIntExtra: (key: String, defaultValue: Int) -> Int,
        ): Int {
            for (key in SUBSCRIPTION_EXTRA_KEYS) {
                val value = getIntExtra(key, INVALID_SUBSCRIPTION_ID)
                if (SmsEngine.isConcreteSubscriptionId(value)) return value
            }
            return INVALID_SUBSCRIPTION_ID
        }

        fun mapCommandToEvent(
            command: SmsCommand,
            senderNumber: String,
            subscriptionId: Int,
            elapsedMs: Long,
        ): SafetyEvent = when (command) {
            SmsCommand.Locate -> SafetyEvent.SmsLocate(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            SmsCommand.Track -> SafetyEvent.SmsTrackStart(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            SmsCommand.Alarm -> SafetyEvent.SmsAlarmFlash(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            is SmsCommand.Lock -> SafetyEvent.SmsLockMessage(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                recoveryContact = command.recoveryContact.ifBlank { senderNumber },
                elapsedMs = elapsedMs,
            )

            SmsCommand.Call -> SafetyEvent.SmsCallbackCall(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            SmsCommand.Wipe -> SafetyEvent.SmsRemoteWipe(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            SmsCommand.Status -> SafetyEvent.SmsStatus(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )

            SmsCommand.Stop -> SafetyEvent.SmsStopAll(
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )
        }

        /**
         * Processes a multi-sender SMS burst within a single global [deadlineElapsedMs] budget,
         * reconciling persisted coordinator state at most ONCE across the burst (and zero times
         * if no message authenticates).
         */
        internal suspend fun handleIncomingSmsBurst(
            messagesBySender: List<Pair<String, String>>,
            subscriptionId: Int,
            elapsedMs: Long,
            deadlineElapsedMs: Long,
            elapsedClockMs: () -> Long,
            expectedPin: String,
            parser: SmsCommandParser,
            loadSafeSimulationEnabled: suspend () -> Boolean,
            bootReconcileOrchestrator: BootReconcileOrchestrator,
            safetyCoordinator: SafetyCoordinator,
            onDiagnosticError: (reason: String) -> Unit = {},
        ): Int {
            if (expectedPin.isBlank() || messagesBySender.isEmpty()) return 0
            var reconciledOnce = false
            var handledCount = 0
            for ((sender, rawBody) in messagesBySender) {
                val remainingMs = deadlineElapsedMs - elapsedClockMs()
                if (remainingMs <= 0L) {
                    onDiagnosticError("sms_burst_deadline_exhausted")
                    break
                }
                val parsed = parser.parse(rawBody = rawBody, expectedPin = expectedPin)
                if (parsed !is SmsParseResult.Authenticated) continue

                val reconciledNow = !reconciledOnce
                val reconcileBudget = minOf(RECONCILE_TIMEOUT_MS, remainingMs)
                val simBudget = minOf(SIM_SYNC_TIMEOUT_MS, (deadlineElapsedMs - elapsedClockMs()).coerceAtLeast(1L))
                val acceptBudget = minOf(ACCEPT_TIMEOUT_MS, (deadlineElapsedMs - elapsedClockMs()).coerceAtLeast(1L))
                val accepted = handleIncomingSms(
                    senderNumber = sender,
                    rawBody = rawBody,
                    subscriptionId = subscriptionId,
                    elapsedMs = elapsedMs,
                    expectedPin = expectedPin,
                    parser = parser,
                    loadSafeSimulationEnabled = loadSafeSimulationEnabled,
                    bootReconcileOrchestrator = bootReconcileOrchestrator,
                    safetyCoordinator = safetyCoordinator,
                    reconcileTimeoutMs = reconcileBudget,
                    simSyncTimeoutMs = simBudget,
                    acceptTimeoutMs = acceptBudget,
                    skipReconcile = !reconciledNow,
                )
                if (reconciledNow) {
                    reconciledOnce = true
                }
                if (accepted) {
                    handledCount++
                }
            }
            return handledCount
        }

        /**
         * Cold-process safe authenticated SMS command handler (directly unit-testable on JVM).
         */
        internal suspend fun handleIncomingSms(
            senderNumber: String,
            rawBody: String,
            subscriptionId: Int,
            elapsedMs: Long,
            expectedPin: String,
            parser: SmsCommandParser,
            loadSafeSimulationEnabled: suspend () -> Boolean,
            bootReconcileOrchestrator: BootReconcileOrchestrator,
            safetyCoordinator: SafetyCoordinator,
            reconcileTimeoutMs: Long = RECONCILE_TIMEOUT_MS,
            simSyncTimeoutMs: Long = SIM_SYNC_TIMEOUT_MS,
            acceptTimeoutMs: Long = ACCEPT_TIMEOUT_MS,
            skipReconcile: Boolean = false,
        ): Boolean {
            if (senderNumber.isBlank() || expectedPin.isBlank()) return false

            val parsed = parser.parse(rawBody = rawBody, expectedPin = expectedPin)
            val authenticated = parsed as? SmsParseResult.Authenticated ?: return false

            // Reconcile persisted state first so cold-start SMS commands never run on stale defaults.
            if (!skipReconcile) {
                bootReconcileOrchestrator.ensureReconciledAndAwaitSettled(reconcileTimeoutMs)
            }

            // Fail-safe simulation read: default to true on non-cancellation read error.
            val persistedSim = try {
                loadSafeSimulationEnabled()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                true
            }

            // Strictly confirm safeSimulationEnabled == true before dispatching ANY command
            // (especially SmsRemoteWipe). Abort fail-closed on timeout or dropped event.
            if (persistedSim && !safetyCoordinator.snapshot.value.telemetry.safeSimulationEnabled) {
                safetyCoordinator.dispatch(
                    SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = elapsedMs),
                )
                val synced = withTimeoutOrNull(simSyncTimeoutMs) {
                    safetyCoordinator.snapshot.first { it.telemetry.safeSimulationEnabled }
                }
                if (synced == null && !safetyCoordinator.snapshot.value.telemetry.safeSimulationEnabled) {
                    return false
                }
            }

            val revBefore = safetyCoordinator.snapshot.value.revision
            val event = mapCommandToEvent(
                command = authenticated.command,
                senderNumber = senderNumber,
                subscriptionId = subscriptionId,
                elapsedMs = elapsedMs,
            )
            safetyCoordinator.dispatch(event)
            // Await reducer acceptance rather than blocking on unrelated slow global effects.
            withTimeoutOrNull(acceptTimeoutMs) {
                safetyCoordinator.snapshot.first { it.revision > revBefore }
            }
            return true
        }
    }
}
