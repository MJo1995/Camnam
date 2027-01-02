package com.camnam.app.direct.sms

import com.camnam.app.coordinator.PersistedRuntimeState
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.direct.DirectCapabilities
import com.camnam.app.receiver.BootReconcileOrchestrator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SmsCommandReceiverTest {

    @Test
    fun extractsSubscriptionIdAcrossKnownExtraKeysAndRejectsDefaultMaxValue() {
        assertEquals(
            3,
            SmsCommandReceiver.extractSubscriptionId { key, default ->
                if (key == "subscription") 3 else default
            },
        )
        assertEquals(
            5,
            SmsCommandReceiver.extractSubscriptionId { key, default ->
                if (key == "android.telephony.extra.SUBSCRIPTION_INDEX") 5 else default
            },
        )
        assertEquals(
            SmsCommandReceiver.INVALID_SUBSCRIPTION_ID,
            SmsCommandReceiver.extractSubscriptionId { key, default ->
                if (key == "subscription") SmsCommandReceiver.DEFAULT_SUBSCRIPTION_ID else default
            },
        )
        assertEquals(
            2,
            SmsCommandReceiver.extractSubscriptionId { key, default ->
                if (key == "sub_id") 2 else default
            },
        )
        assertEquals(
            SmsCommandReceiver.INVALID_SUBSCRIPTION_ID,
            SmsCommandReceiver.extractSubscriptionId { _, default -> default },
        )
    }

    @Test
    fun mapsAllEightCommandsWithSenderFallbackForEmptyLockContact() {
        val cases = listOf(
            SmsCommand.Locate to SafetyEvent.SmsLocate("+2010", 2, 100L),
            SmsCommand.Track to SafetyEvent.SmsTrackStart("+2010", 2, 100L),
            SmsCommand.Alarm to SafetyEvent.SmsAlarmFlash("+2010", 2, 100L),
            SmsCommand.Lock("") to SafetyEvent.SmsLockMessage("+2010", 2, "+2010", 100L),
            SmsCommand.Lock("Call Mom") to SafetyEvent.SmsLockMessage("+2010", 2, "Call Mom", 100L),
            SmsCommand.Call to SafetyEvent.SmsCallbackCall("+2010", 2, 100L),
            SmsCommand.Wipe to SafetyEvent.SmsRemoteWipe("+2010", 2, 100L),
            SmsCommand.Status to SafetyEvent.SmsStatus("+2010", 2, 100L),
            SmsCommand.Stop to SafetyEvent.SmsStopAll("+2010", 2, 100L),
        )
        for ((cmd, expected) in cases) {
            assertEquals(expected, SmsCommandReceiver.mapCommandToEvent(cmd, "+2010", 2, 100L))
        }
    }

    @Test
    fun silentlyDropsUnauthorizedOrBlankPinSmsWithoutReconcilingOrEmittingEffects() = runTest {
        val harness = createHarness(this)

        val wrongPin = SmsCommandReceiver.handleIncomingSms(
            senderNumber = "+201001111111",
            rawBody = "000000 WIPE",
            subscriptionId = 1,
            elapsedMs = 1_000L,
            expectedPin = "947261",
            parser = SmsCommandParser(),
            loadSafeSimulationEnabled = { true },
            bootReconcileOrchestrator = harness.orchestrator,
            safetyCoordinator = harness.coordinator,
        )
        val blankExpected = SmsCommandReceiver.handleIncomingSms(
            senderNumber = "+201001111111",
            rawBody = "947261 LOCATE",
            subscriptionId = 1,
            elapsedMs = 1_000L,
            expectedPin = "   ",
            parser = SmsCommandParser(),
            loadSafeSimulationEnabled = { true },
            bootReconcileOrchestrator = harness.orchestrator,
            safetyCoordinator = harness.coordinator,
        )
        advanceUntilIdle()

        assertFalse(wrongPin)
        assertFalse(blankExpected)
        assertEquals(0L, harness.coordinator.snapshot.value.revision)
        assertTrue(harness.effects.isEmpty())
    }

    @Test
    fun coldStartAuthenticatedWipeReconcilesAndSyncsSafeSimulationBeforeExecution() = runTest {
        val harness = createHarness(this)

        val handled = SmsCommandReceiver.handleIncomingSms(
            senderNumber = "+201001111111",
            rawBody = "947261 WIPE",
            subscriptionId = 4,
            elapsedMs = 5_000L,
            expectedPin = "947261",
            parser = SmsCommandParser(),
            loadSafeSimulationEnabled = { true },
            bootReconcileOrchestrator = harness.orchestrator,
            safetyCoordinator = harness.coordinator,
        )
        advanceUntilIdle()

        assertTrue(handled)
        val state = harness.coordinator.snapshot.value.state
        assertTrue("Expected RemoteWipe, got $state", state is SafetyState.RemoteWipe)
        val wipeState = state as SafetyState.RemoteWipe
        assertTrue("Cold-start simulation flag MUST force simulatedOnly=true", wipeState.simulatedOnly)
        assertEquals(4, wipeState.subscriptionId)

        val executeEffect = harness.effects.filterIsInstance<SafetyEffect.ExecuteRemoteWipe>().single()
        assertTrue(executeEffect.simulatedOnly)
        assertEquals(4, executeEffect.subscriptionId)
    }

    @Test
    fun simulationReadErrorFailsClosedToSimulatedOnlyRemoteWipe() = runTest {
        val harness = createHarness(this)

        val handled = SmsCommandReceiver.handleIncomingSms(
            senderNumber = "+201001111111",
            rawBody = "947261 WIPE",
            subscriptionId = 2,
            elapsedMs = 5_000L,
            expectedPin = "947261",
            parser = SmsCommandParser(),
            loadSafeSimulationEnabled = { error("keystore unavailable") },
            bootReconcileOrchestrator = harness.orchestrator,
            safetyCoordinator = harness.coordinator,
        )
        advanceUntilIdle()

        assertTrue(handled)
        val wipeState = harness.coordinator.snapshot.value.state as SafetyState.RemoteWipe
        assertTrue("DataStore error MUST fail closed to simulatedOnly=true", wipeState.simulatedOnly)
    }

    @Test
    fun multiSenderBurstReconcilesOnceAndStopsCleanlyWhenGlobalDeadlineExhausted() = runTest {
        val harness = createHarness(this)
        val diagnostics = mutableListOf<String>()

        val handledCount = SmsCommandReceiver.handleIncomingSmsBurst(
            messagesBySender = listOf(
                "+201001" to "wrong pin ignored",
                "+201002" to "947261 STATUS",
                "+201003" to "947261 LOCATE",
            ),
            subscriptionId = 2,
            elapsedMs = 1_000L,
            deadlineElapsedMs = 8_000L,
            elapsedClockMs = {
                if (harness.effects.any { it is SafetyEffect.DispatchParallelStatus }) {
                    8_500L
                } else {
                    1_000L
                }
            },
            expectedPin = "947261",
            parser = SmsCommandParser(),
            loadSafeSimulationEnabled = { false },
            bootReconcileOrchestrator = harness.orchestrator,
            safetyCoordinator = harness.coordinator,
            onDiagnosticError = { reason -> diagnostics += reason },
        )
        advanceUntilIdle()

        assertEquals(1, handledCount)
        assertTrue(harness.effects.any { it is SafetyEffect.DispatchParallelStatus })
        assertTrue(harness.effects.none { it is SafetyEffect.DispatchParallelLocate })
        assertEquals(listOf("sms_burst_deadline_exhausted"), diagnostics)
    }

    private class Harness(
        val coordinator: SafetyCoordinator,
        val orchestrator: BootReconcileOrchestrator,
        val effects: MutableList<SafetyEffect>,
    )

    private fun createHarness(scope: TestScope): Harness {
        val dispatcher = UnconfinedTestDispatcher(scope.testScheduler)
        val effects = mutableListOf<SafetyEffect>()
        val coordinator = SafetyCoordinator(
            scope = scope.backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect -> effects += effect },
        )
        val orchestrator = BootReconcileOrchestrator(
            capabilities = DirectCapabilities(),
            loadPersistedState = { PersistedRuntimeState() },
            chargingStateProvider = { false },
            watchdogLauncher = { true },
            safetyCoordinator = coordinator,
            elapsedClockMs = { 5_000L },
        )
        return Harness(coordinator, orchestrator, effects)
    }
}
