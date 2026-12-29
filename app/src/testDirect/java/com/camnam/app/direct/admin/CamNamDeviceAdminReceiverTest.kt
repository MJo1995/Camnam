package com.camnam.app.direct.admin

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
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CamNamDeviceAdminReceiverTest {

    @Test
    fun receiverOverridesOnlyThreeArgUserHandlePasswordCallbacks() {
        val declared = CamNamDeviceAdminReceiver::class.java.declaredMethods
            .filter { it.name == "onPasswordFailed" || it.name == "onPasswordSucceeded" }
        assertEquals(2, declared.size)
        assertTrue(declared.all { it.parameterCount == 3 })
    }

    @Test
    fun workProfileFailuresAndSuccessesAreCompletelyIgnored() = runTest {
        val harness = createHarness(this, initialPersistedCount = 2)

        assertNull(harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = false, elapsedMs = 100L))
        assertFalse(harness.unlockCoordinator.handlePasswordSucceeded(isPersonalProfile = false, elapsedMs = 200L))
        advanceUntilIdle()

        assertEquals(2, harness.persistedCount)
        assertEquals(0L, harness.coordinator.snapshot.value.revision)
        assertTrue(harness.effects.isEmpty())
    }

    @Test
    fun coldStartAfterTwoPersistedFailuresTriggersIntruderAlertAndCaptureOnThirdFailureWithoutStall() = runTest {
        val harness = createHarness(this, initialPersistedCount = 2, safeSimEnabled = true)

        val count = harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 1_000L)
        assertEquals("Non-blocking dispatch must NOT stall 2s on timeout", 0L, currentTime)
        advanceUntilIdle()

        assertEquals(3, count)
        assertEquals(3, harness.persistedCount)
        assertTrue(harness.coordinator.snapshot.value.state is SafetyState.IntruderCapture)
        val smsEffect = harness.effects.filterIsInstance<SafetyEffect.DispatchParallelIntruderSms>().single()
        assertEquals(3, smsEffect.failedAttemptCount)
        assertTrue(smsEffect.safeSimulationEnabled)
        assertEquals(1, harness.effects.filterIsInstance<SafetyEffect.StartIntruderCapture>().size)
    }

    @Test
    fun fifoQueuePreservesFailThenSucceedOrderAndResetsWithoutDoubleStall() = runTest {
        val harness = createHarness(this, initialPersistedCount = 1)

        harness.unlockCoordinator.enqueuePasswordFailed(elapsedMs = 100L)
        harness.unlockCoordinator.enqueuePasswordSucceeded(elapsedMs = 200L)
        harness.unlockCoordinator.drainPending()
        assertEquals(0L, currentTime)
        advanceUntilIdle()

        assertEquals(0, harness.persistedCount)
        assertEquals(0, harness.effects.filterIsInstance<SafetyEffect.DispatchParallelIntruderSms>().size)
    }

    @Test
    fun transientPersistenceReadErrorDoesNotPoisonSeededFlag() = runTest {
        var failFirstRead = true
        val harness = createHarness(
            scope = this,
            initialPersistedCount = 2,
            loadOverride = {
                if (failFirstRead) {
                    failFirstRead = false
                    null
                } else {
                    2
                }
            },
        )

        // First call sees null (transient error) -> increments to 1 without poisoning seededFromPersistence.
        assertEquals(1, harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 100L))
        // Second call re-reads persisted 2 -> increments to 3!
        assertEquals(3, harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 200L))
        advanceUntilIdle()
        assertEquals(1, harness.effects.filterIsInstance<SafetyEffect.DispatchParallelIntruderSms>().size)
    }

    @Test
    fun thirdFailureDuringStealthRecordSkipsCameraAndEmitsParallelSmsOnly() = runTest {
        val harness = createHarness(this, initialPersistedCount = 0)
        harness.coordinator.dispatch(SafetyEvent.UiStartStealthRecord(elapsedMs = 100L))
        advanceUntilIdle()
        assertTrue(harness.coordinator.snapshot.value.state is SafetyState.StealthRecord)

        harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 200L)
        harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 300L)
        harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 400L)
        assertEquals("StealthRecord failure #3 must NOT stall waiting on revision", 0L, currentTime)
        advanceUntilIdle()

        assertTrue(
            "StealthRecord MUST keep camera lease on 3rd failed unlock",
            harness.coordinator.snapshot.value.state is SafetyState.StealthRecord,
        )
        assertEquals(0, harness.effects.filterIsInstance<SafetyEffect.StartIntruderCapture>().size)
        assertEquals(1, harness.effects.filterIsInstance<SafetyEffect.DispatchParallelIntruderSms>().size)
    }

    @Test
    fun passwordSucceededIsNoOpWhenAlreadyZeroAndResetsWhenPositive() = runTest {
        val zeroHarness = createHarness(this, initialPersistedCount = 0)
        assertFalse(zeroHarness.unlockCoordinator.handlePasswordSucceeded(isPersonalProfile = true, elapsedMs = 100L))
        advanceUntilIdle()
        assertEquals(0, zeroHarness.persistedCount)

        val harness = createHarness(this, initialPersistedCount = 2)
        assertTrue(harness.unlockCoordinator.handlePasswordSucceeded(isPersonalProfile = true, elapsedMs = 500L))
        advanceUntilIdle()
        assertEquals(0, harness.persistedCount)

        assertEquals(1, harness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 600L))
        advanceUntilIdle()
        assertEquals(SafetyState.Idle, harness.coordinator.snapshot.value.state)

        val disabledHarness = createHarness(this, intruderAlertEnabled = false)
        assertNull(disabledHarness.unlockCoordinator.handlePasswordFailed(isPersonalProfile = true, elapsedMs = 700L))
        assertTrue(disabledHarness.effects.filterIsInstance<SafetyEffect.DispatchParallelIntruderSms>().isEmpty())
    }

    private class Harness(
        val coordinator: SafetyCoordinator,
        val unlockCoordinator: FailedUnlockCoordinator,
        val effects: MutableList<SafetyEffect>,
        var persistedCount: Int,
    )

    private fun createHarness(
        scope: TestScope,
        initialPersistedCount: Int = 0,
        intruderAlertEnabled: Boolean = true,
        safeSimEnabled: Boolean = false,
        loadOverride: (suspend () -> Int?)? = null,
    ): Harness {
        val dispatcher = UnconfinedTestDispatcher(scope.testScheduler)
        val effects = mutableListOf<SafetyEffect>()
        lateinit var harnessRef: Harness
        val coordinator = SafetyCoordinator(
            scope = scope.backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider {
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    deviceAdminActive = true,
                    canStartRecording = true,
                )
            },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect ->
                effects += effect
                if (effect is SafetyEffect.PersistRuntimeState) {
                    harnessRef.persistedCount = effect.persisted.failedUnlockCount
                }
            },
        )
        val orchestrator = BootReconcileOrchestrator(
            capabilities = DirectCapabilities(),
            loadPersistedState = { PersistedRuntimeState(failedUnlockCount = harnessRef.persistedCount) },
            chargingStateProvider = { false },
            watchdogLauncher = { true },
            safetyCoordinator = coordinator,
            elapsedClockMs = { 500L },
        )
        val unlockCoordinator = FailedUnlockCoordinator(
            reconcileAndAwaitSettled = { timeout -> orchestrator.ensureReconciledAndAwaitSettled(timeout) },
            isIntruderAlertEnabled = { intruderAlertEnabled },
            isSafeSimulationEnabled = { safeSimEnabled },
            loadPersistedFailedCount = loadOverride ?: { harnessRef.persistedCount },
            safetyCoordinator = coordinator,
        )
        harnessRef = Harness(coordinator, unlockCoordinator, effects, initialPersistedCount)
        return harnessRef
    }
}
