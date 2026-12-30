package com.camnam.app.ui.simulation

import com.camnam.app.coordinator.CooldownDecision
import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.coordinator.TriggerSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil

enum class SimulationTriggerId(val directOnly: Boolean) {
    POWER_4X(directOnly = true),
    SOS_COUNTDOWN_ACTIVE(directOnly = true),
    SIMULATED_SMS_COMMAND(directOnly = true),
    SAFETY_TIMER_EXPIRY(directOnly = false),
    INTRUDER_ALERT_3X(directOnly = true),
    LOW_BATTERY_ALERT(directOnly = true),
    CHARGER_UNPLUG_ALARM(directOnly = false),
}

enum class SimulatedSmsCommand(val token: String) {
    LOCATE("LOCATE"),
    TRACK("TRACK"),
    ALARM("ALARM"),
    LOCK("LOCK"),
    CALL("CALL"),
    WIPE("WIPE"),
    STATUS("STATUS"),
    STOP("STOP"),
}

sealed interface SimulationFeedback {
    data object EnableSimulationFirst : SimulationFeedback
    data object Power4xDisabledInSettings : SimulationFeedback
    data object DeviceAdminRequired : SimulationFeedback
    data class SosCooldownActive(val remainingSeconds: Int) : SimulationFeedback
    data object BlockedByHigherPriorityMode : SimulationFeedback
    data object RequiresIdleState : SimulationFeedback
    data class TriggerDispatched(val triggerId: SimulationTriggerId) : SimulationFeedback
    data class SmsCommandDispatched(val command: SimulatedSmsCommand) : SimulationFeedback
    data object LogCleared : SimulationFeedback
    data object UnavailableInFlavor : SimulationFeedback
    data object PersistenceFailed : SimulationFeedback
}

sealed interface TriggerDispatchPlan {
    data class Dispatch(
        val events: List<SafetyEvent>,
        val feedback: SimulationFeedback,
    ) : TriggerDispatchPlan

    data object OpenSmsCommandPicker : TriggerDispatchPlan

    data class Blocked(
        val feedback: SimulationFeedback,
    ) : TriggerDispatchPlan
}

/**
 * Pure-Kotlin fail-closed simulation policy (`docs/UI_UX_SPEC.md §2.3, §3 S11, §5.2`).
 *
 * Contains zero `android.*` imports for deterministic JVM unit testing.
 */
object SafeSimulationPolicy {

    const val SYNTHETIC_SIMULATION_NUMBER = "+10000000000"
    const val SYNTHETIC_SUBSCRIPTION_ID = -1
    const val SIMULATION_TIMER_MAIN_MS = 1_000L
    const val SIMULATION_TIMER_GRACE_MS = 1_000L
    const val MIN_LOW_BATTERY_PCT = 5
    const val MAX_LOW_BATTERY_PCT = 15

    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun availableTriggers(isDirectFlavor: Boolean): List<SimulationTriggerId> =
        if (isDirectFlavor) {
            SimulationTriggerId.entries.toList()
        } else {
            SimulationTriggerId.entries.filter { !it.directOnly }
        }

    /**
     * Fail-closed simulation gate: BOTH in-memory [SafetyCoordinator] telemetry AND persisted
     * encrypted `ConfigPreferencesRepo` must confirm Safe Simulation is enabled before any
     * test trigger is allowed to dispatch.
     */
    fun isSimulationFullyActive(
        coordinatorEnabled: Boolean,
        persistedEnabled: Boolean,
    ): Boolean = coordinatorEnabled && persistedEnabled

    fun planTrigger(
        triggerId: SimulationTriggerId,
        isDirectFlavor: Boolean,
        snapshot: SafetySnapshot,
        persistedSimulationEnabled: Boolean,
        power4xAction: String,
        lowBatteryThresholdPct: Int,
        isDeviceAdminActive: Boolean,
        nowElapsedMs: Long,
    ): TriggerDispatchPlan {
        if (triggerId.directOnly && !isDirectFlavor) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.UnavailableInFlavor)
        }
        if (!isSimulationFullyActive(snapshot.telemetry.safeSimulationEnabled, persistedSimulationEnabled)) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.EnableSimulationFirst)
        }

        return when (triggerId) {
            SimulationTriggerId.POWER_4X -> planPower4x(
                snapshot = snapshot,
                power4xAction = power4xAction,
                nowElapsedMs = nowElapsedMs,
            )

            SimulationTriggerId.SOS_COUNTDOWN_ACTIVE -> planSosTrigger(
                snapshot = snapshot,
                source = TriggerSource.UI_TAP,
                nowElapsedMs = nowElapsedMs,
                event = SafetyEvent.UiTriggerSos(
                    bypassCountdown = false,
                    elapsedMs = nowElapsedMs,
                ),
                triggerId = SimulationTriggerId.SOS_COUNTDOWN_ACTIVE,
            )

            SimulationTriggerId.SIMULATED_SMS_COMMAND -> TriggerDispatchPlan.OpenSmsCommandPicker

            SimulationTriggerId.SAFETY_TIMER_EXPIRY -> planSafetyTimerExpiry(
                snapshot = snapshot,
                nowElapsedMs = nowElapsedMs,
            )

            SimulationTriggerId.INTRUDER_ALERT_3X -> {
                if (!isDeviceAdminActive) {
                    TriggerDispatchPlan.Blocked(SimulationFeedback.DeviceAdminRequired)
                } else {
                    TriggerDispatchPlan.Dispatch(
                        events = listOf(
                            SafetyEvent.PasswordFailed(
                                consecutiveCount = 3,
                                elapsedMs = nowElapsedMs,
                            ),
                        ),
                        feedback = SimulationFeedback.TriggerDispatched(SimulationTriggerId.INTRUDER_ALERT_3X),
                    )
                }
            }

            SimulationTriggerId.LOW_BATTERY_ALERT -> {
                val thresholdPct = lowBatteryThresholdPct.coerceIn(
                    MIN_LOW_BATTERY_PCT,
                    MAX_LOW_BATTERY_PCT,
                )
                val events = buildList {
                    if (snapshot.telemetry.lowBatteryAlertSentLatch) {
                        add(SafetyEvent.PowerConnected(elapsedMs = nowElapsedMs))
                    }
                    add(
                        SafetyEvent.BatteryLowThresholdReached(
                            batteryPct = thresholdPct,
                            elapsedMs = nowElapsedMs,
                        ),
                    )
                }
                TriggerDispatchPlan.Dispatch(
                    events = events,
                    feedback = SimulationFeedback.TriggerDispatched(SimulationTriggerId.LOW_BATTERY_ALERT),
                )
            }

            SimulationTriggerId.CHARGER_UNPLUG_ALARM -> {
                if (snapshot.state !is SafetyState.Idle) {
                    TriggerDispatchPlan.Blocked(SimulationFeedback.RequiresIdleState)
                } else {
                    val events = buildList {
                        if (!snapshot.telemetry.chargerAlarmArmed) {
                            add(SafetyEvent.UiArmChargerAlarm(elapsedMs = nowElapsedMs))
                        }
                        add(SafetyEvent.ChargerDisconnected(elapsedMs = nowElapsedMs))
                    }
                    TriggerDispatchPlan.Dispatch(
                        events = events,
                        feedback = SimulationFeedback.TriggerDispatched(SimulationTriggerId.CHARGER_UNPLUG_ALARM),
                    )
                }
            }
        }
    }

    fun planSmsCommand(
        command: SimulatedSmsCommand,
        isDirectFlavor: Boolean,
        snapshot: SafetySnapshot,
        persistedSimulationEnabled: Boolean,
        nowElapsedMs: Long,
    ): TriggerDispatchPlan {
        if (!isDirectFlavor) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.UnavailableInFlavor)
        }
        if (!isSimulationFullyActive(snapshot.telemetry.safeSimulationEnabled, persistedSimulationEnabled)) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.EnableSimulationFirst)
        }

        val event: SafetyEvent = when (command) {
            SimulatedSmsCommand.LOCATE -> SafetyEvent.SmsLocate(
                senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                elapsedMs = nowElapsedMs,
            )

            SimulatedSmsCommand.TRACK -> SafetyEvent.SmsTrackStart(
                senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                elapsedMs = nowElapsedMs,
            )

            SimulatedSmsCommand.ALARM -> {
                if (!ModePriority.P3_ANTI_THEFT.dominatesOrEquals(snapshot.state.priority)) {
                    return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                }
                SafetyEvent.SmsAlarmFlash(
                    senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                    subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                    elapsedMs = nowElapsedMs,
                )
            }

            SimulatedSmsCommand.LOCK -> {
                if (!ModePriority.P3_ANTI_THEFT.dominatesOrEquals(snapshot.state.priority)) {
                    return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                }
                SafetyEvent.SmsLockMessage(
                    senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                    subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                    recoveryContact = SYNTHETIC_SIMULATION_NUMBER,
                    elapsedMs = nowElapsedMs,
                )
            }

            SimulatedSmsCommand.CALL -> {
                if (!ModePriority.P3_ANTI_THEFT.dominatesOrEquals(snapshot.state.priority)) {
                    return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                }
                SafetyEvent.SmsCallbackCall(
                    senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                    subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                    elapsedMs = nowElapsedMs,
                )
            }

            SimulatedSmsCommand.WIPE -> {
                if (snapshot.state is SafetyState.RemoteWipe) {
                    return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                }
                SafetyEvent.SmsRemoteWipe(
                    senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                    subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                    elapsedMs = nowElapsedMs,
                )
            }

            SimulatedSmsCommand.STATUS -> SafetyEvent.SmsStatus(
                senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                elapsedMs = nowElapsedMs,
            )

            SimulatedSmsCommand.STOP -> {
                if (snapshot.state is SafetyState.RemoteWipe) {
                    return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                }
                SafetyEvent.SmsStopAll(
                    senderNumber = SYNTHETIC_SIMULATION_NUMBER,
                    subscriptionId = SYNTHETIC_SUBSCRIPTION_ID,
                    elapsedMs = nowElapsedMs,
                )
            }
        }

        return TriggerDispatchPlan.Dispatch(
            events = listOf(event),
            feedback = SimulationFeedback.SmsCommandDispatched(command),
        )
    }

    fun formatTimestampLtr(
        timestampEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = Instant.ofEpochMilli(timestampEpochMs)
        .atZone(zoneId)
        .format(timestampFormatter)

    private fun planPower4x(
        snapshot: SafetySnapshot,
        power4xAction: String,
        nowElapsedMs: Long,
    ): TriggerDispatchPlan {
        return when (power4xAction.trim().uppercase(Locale.ROOT)) {
            "STEALTH_RECORD" -> {
                val canToggle = snapshot.state is SafetyState.StealthRecord ||
                    ModePriority.P4_STEALTH_RECORD.dominates(snapshot.state.priority)
                if (!canToggle) {
                    TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
                } else {
                    TriggerDispatchPlan.Dispatch(
                        events = listOf(SafetyEvent.PowerButton4xTriggered(elapsedMs = nowElapsedMs)),
                        feedback = SimulationFeedback.TriggerDispatched(SimulationTriggerId.POWER_4X),
                    )
                }
            }

            "SOS" -> planSosTrigger(
                snapshot = snapshot,
                source = TriggerSource.POWER_BUTTON_4X,
                nowElapsedMs = nowElapsedMs,
                event = SafetyEvent.PowerButton4xTriggered(elapsedMs = nowElapsedMs),
                triggerId = SimulationTriggerId.POWER_4X,
            )

            else -> TriggerDispatchPlan.Blocked(SimulationFeedback.Power4xDisabledInSettings)
        }
    }

    private fun planSosTrigger(
        snapshot: SafetySnapshot,
        source: TriggerSource,
        nowElapsedMs: Long,
        event: SafetyEvent,
        triggerId: SimulationTriggerId,
    ): TriggerDispatchPlan {
        if (!ModePriority.P2_SOS.dominates(snapshot.state.priority)) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
        }
        val decision = CooldownGuard().evaluateSosTrigger(
            source = source,
            nowElapsedMs = nowElapsedMs,
            lastLocalMs = snapshot.telemetry.lastLocalTriggerAtElapsedMs,
            lastSosMs = snapshot.telemetry.lastSosTriggeredAtElapsedMs,
        )
        return when (decision) {
            CooldownDecision.Allowed -> TriggerDispatchPlan.Dispatch(
                events = listOf(event),
                feedback = SimulationFeedback.TriggerDispatched(triggerId),
            )

            is CooldownDecision.RejectedLocalDebounce -> TriggerDispatchPlan.Blocked(
                SimulationFeedback.SosCooldownActive(
                    remainingSeconds = ceil(decision.remainingMs / 1_000.0).toInt().coerceAtLeast(1),
                ),
            )

            is CooldownDecision.RejectedGlobalSosCooldown -> TriggerDispatchPlan.Blocked(
                SimulationFeedback.SosCooldownActive(
                    remainingSeconds = ceil(decision.remainingMs / 1_000.0).toInt().coerceAtLeast(1),
                ),
            )
        }
    }

    private fun planSafetyTimerExpiry(
        snapshot: SafetySnapshot,
        nowElapsedMs: Long,
    ): TriggerDispatchPlan {
        if (!ModePriority.P2_SOS.dominates(snapshot.state.priority)) {
            return TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode)
        }
        val events = when (snapshot.telemetry.safetyTimer) {
            SafetyTimerStatus.Inactive -> listOf(
                SafetyEvent.UiArmSafetyTimer(
                    mainDurationMs = SIMULATION_TIMER_MAIN_MS,
                    graceDurationMs = SIMULATION_TIMER_GRACE_MS,
                    elapsedMs = nowElapsedMs,
                ),
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = nowElapsedMs),
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = nowElapsedMs),
            )

            is SafetyTimerStatus.Armed -> listOf(
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = nowElapsedMs),
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = nowElapsedMs),
            )

            is SafetyTimerStatus.GracePeriod -> listOf(
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = nowElapsedMs),
            )
        }
        return TriggerDispatchPlan.Dispatch(
            events = events,
            feedback = SimulationFeedback.TriggerDispatched(SimulationTriggerId.SAFETY_TIMER_EXPIRY),
        )
    }
}
