package com.camnam.app.ui.simulation

import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.coordinator.TelemetryState
import com.camnam.app.coordinator.TriggerSource
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeSimulationPolicyTest {

    private fun activeSnapshot(
        state: SafetyState = SafetyState.Idle,
        telemetry: TelemetryState = TelemetryState(safeSimulationEnabled = true),
    ): SafetySnapshot = SafetySnapshot(
        state = state,
        telemetry = telemetry,
    )

    @Test
    fun `availableTriggers returns 7 for direct and only 2 shared triggers for play`() {
        val direct = SafeSimulationPolicy.availableTriggers(isDirectFlavor = true)
        assertEquals(7, direct.size)
        assertEquals(
            listOf(
                SimulationTriggerId.POWER_4X,
                SimulationTriggerId.SOS_COUNTDOWN_ACTIVE,
                SimulationTriggerId.SIMULATED_SMS_COMMAND,
                SimulationTriggerId.SAFETY_TIMER_EXPIRY,
                SimulationTriggerId.INTRUDER_ALERT_3X,
                SimulationTriggerId.LOW_BATTERY_ALERT,
                SimulationTriggerId.CHARGER_UNPLUG_ALARM,
            ),
            direct,
        )

        val play = SafeSimulationPolicy.availableTriggers(isDirectFlavor = false)
        assertEquals(
            listOf(
                SimulationTriggerId.SAFETY_TIMER_EXPIRY,
                SimulationTriggerId.CHARGER_UNPLUG_ALARM,
            ),
            play,
        )
    }

    @Test
    fun `isSimulationFullyActive is strictly fail-closed`() {
        assertTrue(SafeSimulationPolicy.isSimulationFullyActive(coordinatorEnabled = true, persistedEnabled = true))
        assertFalse(SafeSimulationPolicy.isSimulationFullyActive(coordinatorEnabled = true, persistedEnabled = false))
        assertFalse(SafeSimulationPolicy.isSimulationFullyActive(coordinatorEnabled = false, persistedEnabled = true))
        assertFalse(SafeSimulationPolicy.isSimulationFullyActive(coordinatorEnabled = false, persistedEnabled = false))
    }

    @Test
    fun `all triggers are blocked with EnableSimulationFirst if either coordinator or persisted flag is false`() {
        val coordOnly = activeSnapshot(telemetry = TelemetryState(safeSimulationEnabled = true))
        val plan1 = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SAFETY_TIMER_EXPIRY,
            isDirectFlavor = true,
            snapshot = coordOnly,
            persistedSimulationEnabled = false,
            power4xAction = "STEALTH_RECORD",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = true,
            nowElapsedMs = 10_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.EnableSimulationFirst), plan1)

        val persistedOnly = activeSnapshot(telemetry = TelemetryState(safeSimulationEnabled = false))
        val plan2 = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.CHARGER_UNPLUG_ALARM,
            isDirectFlavor = false,
            snapshot = persistedOnly,
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 10_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.EnableSimulationFirst), plan2)
    }

    @Test
    fun `power4x blocks when OFF and dispatches when STEALTH_RECORD or SOS`() {
        val offPlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.POWER_4X,
            isDirectFlavor = true,
            snapshot = activeSnapshot(),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = true,
            nowElapsedMs = 10_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.Power4xDisabledInSettings), offPlan)

        val recPlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.POWER_4X,
            isDirectFlavor = true,
            snapshot = activeSnapshot(),
            persistedSimulationEnabled = true,
            power4xAction = "STEALTH_RECORD",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = true,
            nowElapsedMs = 10_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(listOf(SafetyEvent.PowerButton4xTriggered(10_000L)), recPlan.events)
    }

    @Test
    fun `sos trigger reports cooldown and higher-priority blocks`() {
        val cooldownSnapshot = activeSnapshot(
            telemetry = TelemetryState(
                safeSimulationEnabled = true,
                lastSosTriggeredAtElapsedMs = 50_000L,
            ),
        )
        val cooldownPlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SOS_COUNTDOWN_ACTIVE,
            isDirectFlavor = true,
            snapshot = cooldownSnapshot,
            persistedSimulationEnabled = true,
            power4xAction = "SOS",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = true,
            nowElapsedMs = 70_000L,
        )
        assertEquals(
            TriggerDispatchPlan.Blocked(SimulationFeedback.SosCooldownActive(remainingSeconds = 40)),
            cooldownPlan,
        )

        val activeSos = activeSnapshot(
            state = SafetyState.SosActive(
                sessionId = "s1",
                startedAtElapsedMs = 1_000L,
                source = TriggerSource.UI_TAP,
                autoCallPlaced = false,
                notifiedContactsCount = 1,
            ),
        )
        val blockedPlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SOS_COUNTDOWN_ACTIVE,
            isDirectFlavor = true,
            snapshot = activeSos,
            persistedSimulationEnabled = true,
            power4xAction = "SOS",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = true,
            nowElapsedMs = 100_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.BlockedByHigherPriorityMode), blockedPlan)
    }

    @Test
    fun `planSmsCommand maps all 8 commands with synthetic sender and subId -1`() {
        val snapshot = activeSnapshot()
        val expected = mapOf(
            SimulatedSmsCommand.LOCATE to SafetyEvent.SmsLocate("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.TRACK to SafetyEvent.SmsTrackStart("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.ALARM to SafetyEvent.SmsAlarmFlash("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.LOCK to SafetyEvent.SmsLockMessage("+10000000000", -1, "+10000000000", 5_000L),
            SimulatedSmsCommand.CALL to SafetyEvent.SmsCallbackCall("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.WIPE to SafetyEvent.SmsRemoteWipe("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.STATUS to SafetyEvent.SmsStatus("+10000000000", -1, 5_000L),
            SimulatedSmsCommand.STOP to SafetyEvent.SmsStopAll("+10000000000", -1, 5_000L),
        )

        for ((cmd, event) in expected) {
            val plan = SafeSimulationPolicy.planSmsCommand(
                command = cmd,
                isDirectFlavor = true,
                snapshot = snapshot,
                persistedSimulationEnabled = true,
                nowElapsedMs = 5_000L,
            ) as TriggerDispatchPlan.Dispatch
            assertEquals(listOf(event), plan.events)
            assertEquals(SimulationFeedback.SmsCommandDispatched(cmd), plan.feedback)
        }

        // Play flavor blocks SMS commands
        val playPlan = SafeSimulationPolicy.planSmsCommand(
            command = SimulatedSmsCommand.LOCATE,
            isDirectFlavor = false,
            snapshot = snapshot,
            persistedSimulationEnabled = true,
            nowElapsedMs = 5_000L,
        )
        assertTrue(playPlan is TriggerDispatchPlan.Blocked)
    }

    @Test
    fun `safety timer expiry builds exact FIFO sequence for Inactive, Armed, and GracePeriod`() {
        val inactivePlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SAFETY_TIMER_EXPIRY,
            isDirectFlavor = false,
            snapshot = activeSnapshot(telemetry = TelemetryState(safeSimulationEnabled = true, safetyTimer = SafetyTimerStatus.Inactive)),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 2_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(
            listOf(
                SafetyEvent.UiArmSafetyTimer(1_000L, 1_000L, 2_000L),
                SafetyEvent.SafetyTimerMainExpired(2_000L),
                SafetyEvent.SafetyTimerGraceExpired(2_000L),
            ),
            inactivePlan.events,
        )

        val armedPlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SAFETY_TIMER_EXPIRY,
            isDirectFlavor = true,
            snapshot = activeSnapshot(
                telemetry = TelemetryState(
                    safeSimulationEnabled = true,
                    safetyTimer = SafetyTimerStatus.Armed(mainDeadlineEpochMs = 99_000L, graceDurationMs = 60_000L),
                ),
            ),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 2_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(
            listOf(
                SafetyEvent.SafetyTimerMainExpired(2_000L),
                SafetyEvent.SafetyTimerGraceExpired(2_000L),
            ),
            armedPlan.events,
        )

        val gracePlan = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.SAFETY_TIMER_EXPIRY,
            isDirectFlavor = true,
            snapshot = activeSnapshot(
                telemetry = TelemetryState(
                    safeSimulationEnabled = true,
                    safetyTimer = SafetyTimerStatus.GracePeriod(graceDeadlineEpochMs = 99_000L),
                ),
            ),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 2_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(
            listOf(SafetyEvent.SafetyTimerGraceExpired(2_000L)),
            gracePlan.events,
        )
    }

    @Test
    fun `intruder alert checks deviceAdminActive, low battery resets latch, charger requires Idle`() {
        val noAdmin = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.INTRUDER_ALERT_3X,
            isDirectFlavor = true,
            snapshot = activeSnapshot(),
            persistedSimulationEnabled = true,
            power4xAction = "STEALTH_RECORD",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 3_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.DeviceAdminRequired), noAdmin)

        val latchedLowBat = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.LOW_BATTERY_ALERT,
            isDirectFlavor = true,
            snapshot = activeSnapshot(
                telemetry = TelemetryState(
                    safeSimulationEnabled = true,
                    lowBatteryAlertSentLatch = true,
                ),
            ),
            persistedSimulationEnabled = true,
            power4xAction = "STEALTH_RECORD",
            lowBatteryThresholdPct = 8,
            isDeviceAdminActive = true,
            nowElapsedMs = 3_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(
            listOf(
                SafetyEvent.PowerConnected(3_000L),
                SafetyEvent.BatteryLowThresholdReached(8, 3_000L),
            ),
            latchedLowBat.events,
        )

        val chargerUnarmed = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.CHARGER_UNPLUG_ALARM,
            isDirectFlavor = false,
            snapshot = activeSnapshot(
                state = SafetyState.Idle,
                telemetry = TelemetryState(safeSimulationEnabled = true, chargerAlarmArmed = false),
            ),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 4_000L,
        ) as TriggerDispatchPlan.Dispatch
        assertEquals(
            listOf(
                SafetyEvent.UiArmChargerAlarm(4_000L),
                SafetyEvent.ChargerDisconnected(4_000L),
            ),
            chargerUnarmed.events,
        )

        val chargerBusy = SafeSimulationPolicy.planTrigger(
            triggerId = SimulationTriggerId.CHARGER_UNPLUG_ALARM,
            isDirectFlavor = false,
            snapshot = activeSnapshot(
                state = SafetyState.ManualSiren(startedAtElapsedMs = 1_000L, torchEnabled = false, dndOverridden = false),
            ),
            persistedSimulationEnabled = true,
            power4xAction = "OFF",
            lowBatteryThresholdPct = 10,
            isDeviceAdminActive = false,
            nowElapsedMs = 4_000L,
        )
        assertEquals(TriggerDispatchPlan.Blocked(SimulationFeedback.RequiresIdleState), chargerBusy)
    }

    @Test
    fun `formatTimestampLtr formats deterministic HH mm ss in Latin digits`() {
        // 1970-01-01T14:05:09Z
        val epochMs = ((14 * 3600) + (5 * 60) + 9) * 1_000L
        assertEquals("14:05:09", SafeSimulationPolicy.formatTimestampLtr(epochMs, ZoneOffset.UTC))
    }
}
