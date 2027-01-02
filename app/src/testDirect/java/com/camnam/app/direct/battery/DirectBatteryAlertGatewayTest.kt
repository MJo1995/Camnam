package com.camnam.app.direct.battery

import android.content.Context
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectBatteryAlertGatewayTest {

    @Test
    fun pureHelpersComputeBatteryPctAndPluggedStateSafely() {
        assertEquals(15, BatteryAlertReceiver.extractBatteryPct(15, 100))
        assertEquals(7, BatteryAlertReceiver.extractBatteryPct(7, 100))
        assertEquals(null, BatteryAlertReceiver.extractBatteryPct(-1, 100))
        assertEquals(null, BatteryAlertReceiver.extractBatteryPct(10, 0))
        assertFalse(BatteryAlertReceiver.extractIsPluggedIn(0))
        assertTrue(BatteryAlertReceiver.extractIsPluggedIn(2))
    }

    @Test
    fun twoStageBatteryGateEnforcesZeroIdleBatteryChangedHandles15And7PctLatchAndNoLeakOnUnregister() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeBatteryPort()
        var enabled = true
        var threshold = 15
        var latched = false
        val lowEvents = mutableListOf<Int>()
        var powerConnectedCount = 0

        val gateway = DirectBatteryAlertGateway(
            receiverPort = port,
            readBatteryConfig = { enabled to threshold },
            isLowBatteryLatchSet = { latched },
            onThresholdReached = { pct, _ ->
                latched = true
                lowEvents += pct
            },
            onPowerConnected = {
                latched = false
                powerConnectedCount++
            },
            gatewayScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 9_000L },
        )

        // 1. Registering Stage 1 in IDLE attaches ZERO ACTION_BATTERY_CHANGED receiver
        gateway.registerInternal(null)
        assertTrue(port.stage1Registered)
        assertFalse(port.stage2Registered)
        assertEquals(0, port.stage2RegisterCalls)

        // 2. Threshold 15%: fires immediately on ACTION_BATTERY_LOW without attaching Stage 2
        port.snapshot = 15 to false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertEquals(listOf(15), lowEvents)
        assertEquals(0, port.stage2RegisterCalls)
        assertFalse(port.stage2Registered)

        // 3. Latch prevents duplicate fire on repeated ACTION_BATTERY_LOW
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertEquals(listOf(15), lowEvents)

        // 4. Power connected resets latch cleanly
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertFalse(latched)
        assertEquals(1, powerConnectedCount)

        // 5. Threshold 7%: ACTION_BATTERY_LOW at 15% attaches Stage 2; fires at 7% and detaches immediately
        threshold = 7
        port.snapshot = 15 to false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue("Stage 2 must attach while battery <= 15% for 7% threshold", port.stage2Registered)
        assertEquals(1, port.stage2RegisterCalls)

        port.onBatteryChanged!!.invoke(12, false)
        port.onBatteryChanged!!.invoke(8, false)
        runCurrent()
        assertTrue(port.stage2Registered)
        assertEquals(listOf(15), lowEvents)

        port.onBatteryChanged!!.invoke(7, false)
        runCurrent()
        assertEquals(listOf(15, 7), lowEvents)
        assertFalse("Stage 2 MUST detach immediately after threshold triggers", port.stage2Registered)

        // 6. ACTION_BATTERY_OKAY detaches Stage 2 cleanly without firing
        latched = false
        port.snapshot = 15 to false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(port.stage2Registered)
        port.onBatteryOkay!!.invoke()
        runCurrent()
        assertFalse(port.stage2Registered)
        assertEquals(listOf(15, 7), lowEvents)

        // 7. ACTION_POWER_CONNECTED detaches active Stage 2 cleanly
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(port.stage2Registered)
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertFalse(port.stage2Registered)
        assertEquals(2, powerConnectedCount)

        // 8. Battery > 15% during Stage 2 detaches immediately
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(port.stage2Registered)
        port.onBatteryChanged!!.invoke(17, false)
        runCurrent()
        assertFalse(port.stage2Registered)

        // 9. Null sticky battery snapshot aborts cleanly without fabricating a 15% alert
        threshold = 15
        port.snapshot = null
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertEquals(listOf(15, 7), lowEvents)
        assertFalse(port.stage2Registered)

        // 10. In-flight ACTION_BATTERY_LOW racing with unregister() MUST NOT leak Stage 2
        threshold = 7
        port.snapshot = 15 to false
        port.onBatteryLow!!.invoke()
        gateway.unregisterInternal(null)
        runCurrent()
        assertFalse(port.stage1Registered)
        assertFalse(port.stage2Registered)

        // 11. Re-register then detach with active Stage 2 -> zero leak on unregister
        gateway.registerInternal(null)
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(port.stage2Registered)
        gateway.unregisterInternal(null)
        assertFalse(port.stage1Registered)
        assertFalse(port.stage2Registered)
        assertEquals(port.stage1RegisterCalls, port.stage1UnregisterCalls)
        assertEquals(port.stage2RegisterCalls, port.stage2UnregisterCalls)
    }

    @Test
    fun powerConnectedAndBatteryOkayCancelInFlightBatteryLowPreventingDistressAndStage2Attach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeBatteryPort()
        var threshold = 15
        var configGate = CompletableDeferred<Unit>()
        val lowEvents = mutableListOf<Int>()
        var powerEvents = 0

        val gateway = DirectBatteryAlertGateway(
            receiverPort = port,
            readBatteryConfig = {
                configGate.await()
                true to threshold
            },
            isLowBatteryLatchSet = { false },
            onThresholdReached = { pct, _ -> lowEvents += pct },
            onPowerConnected = { powerEvents++ },
            gatewayScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 12_000L },
        )

        gateway.registerInternal(null)
        port.snapshot = 15 to false

        // Scenario A: 15% threshold — POWER_CONNECTED arrives while ACTION_BATTERY_LOW is suspended
        port.onBatteryLow!!.invoke()
        runCurrent()
        port.onPowerConnected!!.invoke()
        configGate.complete(Unit)
        runCurrent()
        assertTrue("Distress alert MUST NOT fire after POWER_CONNECTED invalidated cycle", lowEvents.isEmpty())
        assertFalse(port.stage2Registered)
        assertEquals(1, powerEvents)

        // Scenario B: 7% threshold — BATTERY_OKAY arrives while ACTION_BATTERY_LOW is suspended
        threshold = 7
        configGate = CompletableDeferred()
        port.onBatteryLow!!.invoke()
        runCurrent()
        port.onBatteryOkay!!.invoke()
        configGate.complete(Unit)
        runCurrent()
        assertFalse("Stage 2 MUST NOT attach after BATTERY_OKAY invalidated cycle", port.stage2Registered)
        assertTrue(lowEvents.isEmpty())

        gateway.unregisterInternal(null)
    }

    @Test
    fun stage2DeduplicatesSamePctAndCancellationExceptionNeverDispatchesPostUnregister() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeBatteryPort()
        var configReadCalls = 0
        var throwCancelOnLatch = false
        val lowEvents = mutableListOf<Int>()

        val gateway = DirectBatteryAlertGateway(
            receiverPort = port,
            readBatteryConfig = {
                configReadCalls++
                true to 7
            },
            isLowBatteryLatchSet = {
                if (throwCancelOnLatch) throw CancellationException("cancelled")
                false
            },
            onThresholdReached = { pct, _ -> lowEvents += pct },
            onPowerConnected = {},
            gatewayScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 15_000L },
        )

        gateway.registerInternal(null)
        port.snapshot = 15 to false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(port.stage2Registered)
        assertEquals(1, configReadCalls)

        // Repeated non-plugged updates at 12% only query config once
        port.onBatteryChanged!!.invoke(12, false)
        port.onBatteryChanged!!.invoke(12, false)
        port.onBatteryChanged!!.invoke(12, false)
        runCurrent()
        assertEquals(2, configReadCalls)

        // CancellationException thrown during latch check aborts cleanly without firing
        throwCancelOnLatch = true
        port.onBatteryChanged!!.invoke(7, false)
        runCurrent()
        assertTrue(lowEvents.isEmpty())

        gateway.unregisterInternal(null)
        // Post-unregister callback MUST be ignored
        port.onBatteryLow!!.invoke()
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertTrue(lowEvents.isEmpty())
    }

    @Test
    fun configReadFailureLogsBatteryAlertDiagnosticWithoutCrashing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeBatteryPort()
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val gateway = DirectBatteryAlertGateway(
            receiverPort = port,
            readBatteryConfig = { throw IllegalStateException("battery_prefs_read_error") },
            isLowBatteryLatchSet = { false },
            onThresholdReached = { _, _ -> },
            onPowerConnected = { },
            gatewayScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 10_000L },
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        gateway.registerInternal(null)
        port.onBatteryLow!!.invoke()
        runCurrent()

        assertTrue(diagnostics.any { it.first == DirectBatteryAlertGateway.TAG_BATTERY_ALERT })
    }

    @Test
    fun endToEndWithSafetyCoordinatorPersistsLatchAndEmitsSingleSafeChargingReassuranceSms() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeBatteryPort()
        var reassuranceEnabled = true
        val recordedEffects = mutableListOf<SafetyEffect>()

        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider {
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    safeChargingReassuranceEnabled = reassuranceEnabled,
                )
            },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect -> recordedEffects += effect },
        )

        val gateway = DirectBatteryAlertGateway(
            receiverPort = port,
            readBatteryConfig = { true to 15 },
            isLowBatteryLatchSet = { coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch },
            onThresholdReached = { pct, elapsedMs ->
                coordinator.dispatch(SafetyEvent.BatteryLowThresholdReached(pct, elapsedMs))
            },
            onPowerConnected = { elapsedMs ->
                coordinator.dispatch(SafetyEvent.PowerConnected(elapsedMs))
            },
            gatewayScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 20_000L },
        )

        gateway.registerInternal(null)
        port.snapshot = 14 to false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
        assertEquals(1, recordedEffects.filterIsInstance<SafetyEffect.DispatchParallelLowBatteryAlert>().size)
        assertEquals(1, recordedEffects.filterIsInstance<SafetyEffect.PersistRuntimeState>().size)

        // First charger connect clears latch & emits exactly one reassurance SMS
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertFalse(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
        assertEquals(1, recordedEffects.filterIsInstance<SafetyEffect.SendSafeChargingReassuranceSms>().size)

        // Duplicate charger connect with latch cleared emits ZERO extra reassurance SMS
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertEquals(1, recordedEffects.filterIsInstance<SafetyEffect.SendSafeChargingReassuranceSms>().size)

        // Disabled reassurance setting clears latch with ZERO reassurance SMS
        reassuranceEnabled = false
        port.onBatteryLow!!.invoke()
        runCurrent()
        assertTrue(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
        port.onPowerConnected!!.invoke()
        runCurrent()
        assertFalse(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
        assertEquals(1, recordedEffects.filterIsInstance<SafetyEffect.SendSafeChargingReassuranceSms>().size)

        gateway.unregisterInternal(null)
    }

    private class FakeBatteryPort : BatteryReceiverPort {
        var stage1Registered = false
        var stage2Registered = false
        var stage1RegisterCalls = 0
        var stage1UnregisterCalls = 0
        var stage2RegisterCalls = 0
        var stage2UnregisterCalls = 0
        var snapshot: Pair<Int, Boolean>? = 15 to false

        var onBatteryLow: (() -> Unit)? = null
        var onBatteryOkay: (() -> Unit)? = null
        var onPowerConnected: (() -> Unit)? = null
        var onBatteryChanged: ((Int, Boolean) -> Unit)? = null

        override fun registerStage1(
            context: Context?,
            onBatteryLow: () -> Unit,
            onBatteryOkay: () -> Unit,
            onPowerConnected: () -> Unit,
        ) {
            stage1Registered = true
            stage1RegisterCalls++
            this.onBatteryLow = onBatteryLow
            this.onBatteryOkay = onBatteryOkay
            this.onPowerConnected = onPowerConnected
        }

        override fun unregisterStage1(context: Context?) {
            stage1Registered = false
            stage1UnregisterCalls++
        }

        override fun registerStage2BatteryChanged(
            context: Context?,
            onBatteryChanged: (batteryPct: Int, isPluggedIn: Boolean) -> Unit,
        ) {
            stage2Registered = true
            stage2RegisterCalls++
            this.onBatteryChanged = onBatteryChanged
        }

        override fun unregisterStage2BatteryChanged(context: Context?) {
            stage2Registered = false
            stage2UnregisterCalls++
            this.onBatteryChanged = null
        }

        override fun readCurrentBatterySnapshot(context: Context?): Pair<Int, Boolean>? = snapshot
    }
}
