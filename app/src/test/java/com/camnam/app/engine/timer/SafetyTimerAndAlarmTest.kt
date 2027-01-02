package com.camnam.app.engine.timer

import com.camnam.app.coordinator.PersistedRuntimeState
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.engine.alarm.SirenHardwarePort
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.receiver.ChargingStateProvider
import com.camnam.app.receiver.SafetyTimerAlarmReceiver
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.AlarmMode
import com.camnam.app.service.AlarmService
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SafetyTimerAndAlarmTest {

    @Test
    fun safetyTimerEngine_usesSetAlarmClockWhenExactAllowed() {
        val port = FakeSafetyTimerAlarmPort(exactAllowed = true)
        val engine = SafetyTimerEngine(port)

        val mainResult = engine.scheduleMainExpiry(1_700_000_060_000L)
        val graceResult = engine.scheduleGraceExpiry(1_700_000_120_000L)

        assertEquals(TimerSchedulePrecision.EXACT_ALARM_CLOCK, mainResult)
        assertEquals(TimerSchedulePrecision.EXACT_ALARM_CLOCK, graceResult)
        assertEquals(
            listOf(
                Triple(1_700_000_060_000L, SafetyTimerEngine.ACTION_MAIN_EXPIRED, SafetyTimerEngine.REQUEST_CODE_MAIN),
                Triple(1_700_000_120_000L, SafetyTimerEngine.ACTION_GRACE_EXPIRED, SafetyTimerEngine.REQUEST_CODE_GRACE),
            ),
            port.exactCalls,
        )
        assertTrue(port.inexactCalls.isEmpty())
    }

    @Test
    fun safetyTimerEngine_fallsBackToSetAndAllowWhileIdleWhenExactDeniedOrThrowsSecurityException() {
        val deniedPort = FakeSafetyTimerAlarmPort(exactAllowed = false)
        val deniedEngine = SafetyTimerEngine(deniedPort)

        assertEquals(
            TimerSchedulePrecision.INEXACT_FALLBACK,
            deniedEngine.scheduleMainExpiry(1_700_000_060_000L),
        )
        assertTrue(deniedPort.exactCalls.isEmpty())
        assertEquals(1, deniedPort.inexactCalls.size)

        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val throwingPort = FakeSafetyTimerAlarmPort(exactAllowed = true, throwSecurityOnExact = true)
        val throwingEngine = SafetyTimerEngine(
            alarmPort = throwingPort,
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        assertEquals(
            TimerSchedulePrecision.INEXACT_FALLBACK,
            throwingEngine.scheduleGraceExpiry(1_700_000_120_000L),
        )
        assertEquals(1, throwingPort.inexactCalls.size)
        assertTrue(diagnostics.any { it.first == SafetyTimerEngine.TAG_SAFETY_TIMER })
    }

    @Test
    fun safetyTimerEngine_cancelAllClearsBothStagesAndUsesDedicatedGraceChannel() {
        val port = FakeSafetyTimerAlarmPort(exactAllowed = true)
        val engine = SafetyTimerEngine(port)

        engine.postGraceCheckInNotification()
        engine.cancelAll()

        assertEquals(1, port.graceNotificationPostedCount)
        assertEquals(1, port.graceNotificationCanceledCount)
        assertEquals(
            listOf(
                SafetyTimerEngine.ACTION_MAIN_EXPIRED to SafetyTimerEngine.REQUEST_CODE_MAIN,
                SafetyTimerEngine.ACTION_GRACE_EXPIRED to SafetyTimerEngine.REQUEST_CODE_GRACE,
            ),
            port.canceledAlarms,
        )
        // H-3 invariant: audible timer grace channel must NEVER collide with silent AlarmService channel.
        assertNotEquals(AlarmService.CHANNEL_ID, SafetyTimerEngine.GRACE_CHANNEL_ID)
    }

    @Test
    fun safetyTimerAlarmReceiver_mapsOnlyKnownTimerActions() {
        assertEquals(
            SafetyEvent.SafetyTimerMainExpired(elapsedMs = 42_000L),
            SafetyTimerAlarmReceiver.mapActionToEvent(
                action = SafetyTimerEngine.ACTION_MAIN_EXPIRED,
                elapsedMs = 42_000L,
            ),
        )
        assertEquals(
            SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 43_000L),
            SafetyTimerAlarmReceiver.mapActionToEvent(
                action = SafetyTimerEngine.ACTION_GRACE_EXPIRED,
                elapsedMs = 43_000L,
            ),
        )
        assertNull(SafetyTimerAlarmReceiver.mapActionToEvent("com.example.UNKNOWN", 1L))
        assertNull(SafetyTimerAlarmReceiver.mapActionToEvent(null, 1L))
    }

    @Test
    fun safetyTimerAlarmReceiver_coldProcessDeathRestoresAndEscalatesWithoutDroppingOrDoubling() = runTest {
        val wallNow = 1_700_000_000_000L

        // Case 1: Cold start on ACTION_MAIN_EXPIRED with 50ms RTC jitter before mainDeadline ->
        // reconciles to Armed, then dispatches SafetyTimerMainExpired -> enters GracePeriod!
        val mainJitter = createColdAlarmHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = wallNow + 50L,
                safetyTimerGraceDeadlineEpochMs = wallNow + 60_050L,
            ),
            wallNowMs = wallNow,
        )
        val dispatchedMain = SafetyTimerAlarmReceiver.handleTimerAlarm(
            action = SafetyTimerEngine.ACTION_MAIN_EXPIRED,
            elapsedMs = 10_000L,
            bootReconcileOrchestrator = mainJitter.orchestrator,
            safetyCoordinator = mainJitter.coordinator,
        )
        assertTrue(dispatchedMain)
        assertTrue(mainJitter.coordinator.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.GracePeriod)
        assertEquals(1, mainJitter.effects.count { it is SafetyEffect.NotifySafetyTimerGraceCheckIn })

        // Case 2: Cold start on ACTION_MAIN_EXPIRED when nowWall >= mainDeadline (< graceDeadline) ->
        // ProcessRestartReconcile already moved timer into GracePeriod; must NOT double-notify.
        val mainExact = createColdAlarmHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = wallNow - 500L,
                safetyTimerGraceDeadlineEpochMs = wallNow + 59_500L,
            ),
            wallNowMs = wallNow,
        )
        val dispatchedDupMain = SafetyTimerAlarmReceiver.handleTimerAlarm(
            action = SafetyTimerEngine.ACTION_MAIN_EXPIRED,
            elapsedMs = 10_000L,
            bootReconcileOrchestrator = mainExact.orchestrator,
            safetyCoordinator = mainExact.coordinator,
        )
        assertFalse(dispatchedDupMain)
        assertTrue(mainExact.coordinator.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.GracePeriod)
        assertEquals(1, mainExact.effects.count { it is SafetyEffect.NotifySafetyTimerGraceCheckIn })

        // Case 3: Cold start on ACTION_GRACE_EXPIRED in play flavor with 50ms jitter ->
        // reconciles to GracePeriod, then dispatches SafetyTimerGraceExpired -> SafetyTimerAlarm!
        val graceJitter = createColdAlarmHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = null,
                safetyTimerGraceDeadlineEpochMs = wallNow + 50L,
            ),
            wallNowMs = wallNow,
        )
        val dispatchedGrace = SafetyTimerAlarmReceiver.handleTimerAlarm(
            action = SafetyTimerEngine.ACTION_GRACE_EXPIRED,
            elapsedMs = 20_000L,
            bootReconcileOrchestrator = graceJitter.orchestrator,
            safetyCoordinator = graceJitter.coordinator,
        )
        assertTrue(dispatchedGrace)
        assertTrue(graceJitter.coordinator.snapshot.value.state is SafetyState.SafetyTimerAlarm)
        assertEquals(1, graceJitter.effects.count { it is SafetyEffect.StartSafetyTimerAlarm })

        // Case 4: Cold start on ACTION_GRACE_EXPIRED when nowWall >= graceDeadline (< 30m overdue) ->
        // ProcessRestartReconcile escalates once; must NOT double-escalate!
        val graceOverdue = createColdAlarmHarness(
            isDirect = true,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = null,
                safetyTimerGraceDeadlineEpochMs = wallNow - 1_000L,
            ),
            wallNowMs = wallNow,
        )
        val dispatchedDupGrace = SafetyTimerAlarmReceiver.handleTimerAlarm(
            action = SafetyTimerEngine.ACTION_GRACE_EXPIRED,
            elapsedMs = 20_000L,
            bootReconcileOrchestrator = graceOverdue.orchestrator,
            safetyCoordinator = graceOverdue.coordinator,
        )
        assertFalse(dispatchedDupGrace)
        assertTrue(graceOverdue.coordinator.snapshot.value.state is SafetyState.SosActive)
        assertEquals(1, graceOverdue.effects.count { it is SafetyEffect.StartSosActive })
    }

    @Test
    fun sirenStrobeEngine_restoresVolumeAndDndProtectsOwnershipAndTurnsTorchOffCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeSirenHardwarePort(
            initialAlarmVolume = 3,
            maxAlarmVolume = 15,
            dndGranted = true,
            initialFilter = 2, // PRIORITY
        )
        val engine = SirenStrobeEngine(
            hardwarePort = port,
            applicationScope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        val gen1 = engine.start(withTorch = true, overrideDnd = true)
        assertTrue(engine.isPlaying.value)
        assertEquals(15, port.currentAlarmVolume)
        assertEquals(1, port.currentFilter) // INTERRUPTION_FILTER_ALL
        assertEquals(1, port.activeAudioTracks)

        // Advance virtual time so torch strobe toggles ON/OFF multiple cycles.
        advanceTimeBy(600L)
        runCurrent()
        assertTrue("Expected torch strobe toggles", port.torchEvents.any { it })

        // Start a second alarm (simulating WatchdogService fallback taking ownership before stale AlarmService.onDestroy).
        val gen2 = engine.start(withTorch = true, overrideDnd = true)
        assertNotEquals(gen1, gen2)

        // Stale gen1 stop must be ignored (returns false) and keep gen2 playing!
        assertFalse(engine.stop(restoreVolumeAndDnd = true, expectedGeneration = gen1))
        assertTrue(engine.isPlaying.value)
        assertEquals(1, port.activeAudioTracks)

        // Suspending stopAndAwaitTorchOff joins strobeJob and guarantees torch ends OFF with original volume/DND restored.
        assertTrue(engine.stopAndAwaitTorchOff(restoreVolumeAndDnd = true, expectedGeneration = gen2))
        assertFalse(engine.isPlaying.value)
        assertEquals(0, port.activeAudioTracks)
        assertEquals(3, port.currentAlarmVolume)
        assertEquals(2, port.currentFilter)
        assertFalse("Final torch state must be OFF", port.torchEvents.last())

        // Advancing time further must NEVER produce a late torch-ON toggle.
        val eventCountAfterStop = port.torchEvents.size
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(eventCountAfterStop, port.torchEvents.size)
    }

    @Test
    fun sirenStrobeEngine_generatesNonSilentDualTonePcmAndAlarmModeParsesCleanly() {
        val pcm = SirenStrobeEngine.generateDualToneSirenPcm()
        assertEquals(SirenStrobeEngine.SAMPLE_RATE_HZ, pcm.size)
        val maxAbs = pcm.maxOf { abs(it.toInt()) }
        assertTrue("Expected audible siren waveform peak > 20_000, got $maxAbs", maxAbs > 20_000)

        assertEquals(AlarmMode.CHARGER_ALARM, AlarmService.parseMode("CHARGER_ALARM"))
        assertEquals(AlarmMode.SAFETY_TIMER_ALARM, AlarmService.parseMode("SAFETY_TIMER_ALARM"))
        assertEquals(AlarmMode.ANTI_THEFT_ALARM_FLASH, AlarmService.parseMode("ANTI_THEFT_ALARM_FLASH"))
        assertEquals(AlarmMode.MANUAL_SIREN, AlarmService.parseMode("MANUAL_SIREN"))
        assertEquals(AlarmMode.MANUAL_SIREN, AlarmService.parseMode(null))
    }

    private fun TestScope.createColdAlarmHarness(
        isDirect: Boolean,
        persisted: PersistedRuntimeState,
        wallNowMs: Long,
    ): ColdAlarmHarness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val effects = mutableListOf<SafetyEffect>()
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = isDirect) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect -> effects += effect },
            wallClockMs = { wallNowMs },
        )
        val orchestrator = BootReconcileOrchestrator(
            capabilities = FakeCapabilities(isDirect),
            loadPersistedState = { persisted },
            chargingStateProvider = ChargingStateProvider { false },
            watchdogLauncher = WatchdogLauncher { true },
            safetyCoordinator = coordinator,
            elapsedClockMs = { 5_000L },
        )
        return ColdAlarmHarness(coordinator, orchestrator, effects)
    }

    private class ColdAlarmHarness(
        val coordinator: SafetyCoordinator,
        val orchestrator: BootReconcileOrchestrator,
        val effects: List<SafetyEffect>,
    )

    private class FakeCapabilities(isDirect: Boolean) : FlavorCapabilities {
        override val isDirectFlavor: Boolean = isDirect
        override val supportsSms: Boolean = isDirect
        override val supportsCall: Boolean = isDirect
        override val supportsLocation: Boolean = isDirect
        override val supportsDeviceAdmin: Boolean = isDirect
        override val supportsSimMonitor: Boolean = isDirect
        override val supportsTrampoline: Boolean = isDirect
        override val supportsPowerTrigger: Boolean = isDirect
        override val supportsBatteryAlerts: Boolean = isDirect
        override val supportsShizuku: Boolean = isDirect
        override val runsPersistentWatchdog: Boolean = isDirect
    }

    private class FakeSirenHardwarePort(
        initialAlarmVolume: Int,
        private val maxAlarmVolume: Int,
        private val dndGranted: Boolean,
        initialFilter: Int,
    ) : SirenHardwarePort {
        var currentAlarmVolume: Int = initialAlarmVolume
        var currentFilter: Int = initialFilter
        var activeAudioTracks: Int = 0
        val torchEvents = mutableListOf<Boolean>()

        override fun getAlarmVolume(): Int = currentAlarmVolume
        override fun getMaxAlarmVolume(): Int = maxAlarmVolume
        override fun setAlarmVolume(volume: Int) {
            currentAlarmVolume = volume
        }

        override fun isNotificationPolicyAccessGranted(): Boolean = dndGranted
        override fun getInterruptionFilter(): Int = currentFilter
        override fun setInterruptionFilter(filter: Int) {
            currentFilter = filter
        }

        override fun startLoopingSiren(pcmSamples: ShortArray, sampleRateHz: Int): () -> Unit {
            activeAudioTracks++
            var stopped = false
            return {
                if (!stopped) {
                    stopped = true
                    activeAudioTracks--
                }
            }
        }

        override fun resolveFlashCameraId(): String = "0"

        override fun setTorchMode(cameraId: String, enabled: Boolean) {
            torchEvents += enabled
        }
    }

    private class FakeSafetyTimerAlarmPort(
        private val exactAllowed: Boolean,
        private val throwSecurityOnExact: Boolean = false,
    ) : SafetyTimerAlarmPort {
        val exactCalls = mutableListOf<Triple<Long, String, Int>>()
        val inexactCalls = mutableListOf<Triple<Long, String, Int>>()
        val canceledAlarms = mutableListOf<Pair<String, Int>>()
        var graceNotificationPostedCount = 0
        var graceNotificationCanceledCount = 0

        override fun canScheduleExactAlarms(): Boolean = exactAllowed

        override fun scheduleExactAlarmClock(
            triggerAtEpochMs: Long,
            action: String,
            requestCode: Int,
        ) {
            if (throwSecurityOnExact) {
                throw SecurityException("SCHEDULE_EXACT_ALARM revoked")
            }
            exactCalls += Triple(triggerAtEpochMs, action, requestCode)
        }

        override fun scheduleInexactAllowWhileIdle(
            triggerAtEpochMs: Long,
            action: String,
            requestCode: Int,
        ) {
            inexactCalls += Triple(triggerAtEpochMs, action, requestCode)
        }

        override fun cancelAlarm(action: String, requestCode: Int) {
            canceledAlarms += action to requestCode
        }

        override fun postGraceCheckInNotification() {
            graceNotificationPostedCount++
        }

        override fun cancelGraceCheckInNotification() {
            graceNotificationCanceledCount++
        }
    }
}
