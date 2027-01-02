package com.camnam.app.coordinator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SafetyCoordinatorTest {

    private class FakeRecentsController : RecentsVisibilityController {
        val history = mutableListOf<Boolean>()
        var currentExcluded: Boolean = false
            private set

        override fun setExcludedFromRecents(excluded: Boolean) {
            currentExcluded = excluded
            history += excluded
        }
    }

    private class TestHarness(
        testScope: TestScope,
        initialConfig: SafetyCoordinatorConfig = SafetyCoordinatorConfig(isDirectFlavor = true),
        initialWallClockMs: Long = 1_700_000_000_000L,
        private val customEffectHook: (suspend (SafetyEffect) -> Unit)? = null,
    ) {
        var config: SafetyCoordinatorConfig = initialConfig
        var wallClock: Long = initialWallClockMs
        val recents = FakeRecentsController()
        val effects = mutableListOf<SafetyEffect>()
        val reducerDispatcher = StandardTestDispatcher(testScope.testScheduler)
        val effectDispatcher = StandardTestDispatcher(testScope.testScheduler)

        val coordinator = SafetyCoordinator(
            scope = testScope.backgroundScope,
            reducerDispatcher = reducerDispatcher,
            effectDispatcher = effectDispatcher,
            configProvider = SafetyConfigProvider { config },
            recentsVisibilityController = recents,
            effectExecutor = SafetyEffectExecutor { effect ->
                effects += effect
                customEffectHook?.invoke(effect)
            },
            cooldownGuard = CooldownGuard(),
            wallClockMs = { wallClock },
        )

        fun TestScope.send(vararg events: SafetyEvent) {
            for (event in events) {
                coordinator.dispatch(event)
            }
            runCurrent()
        }
    }

    // -------------------------------------------------------------------------
    // 1. Strict P1 > P2 > P3 > P4 > P5 Preemption Matrix & Lower-Priority Drops
    // -------------------------------------------------------------------------

    @Test
    fun `P4 StealthRecord preempts P5 ManualSiren and ChargerAlarm, while P5 cannot preempt P4`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartManualSiren(withTorch = true, elapsedMs = 1_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.ManualSiren)
            assertEquals(
                setOf(HardwareLease.ALARM_AUDIO_STREAM, HardwareLease.STANDALONE_TORCH),
                coordinator.snapshot.value.activeLeases,
            )

            // P4 preempts P5 -> stops alarm/torch FIRST, then starts recording
            effects.clear()
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertEquals(
                listOf(SafetyEffect.StopAlarmAndTorch::class, SafetyEffect.StartRecording::class),
                effects.map { it::class },
            )

            // Arm charger alarm & unplug while recording -> P5 silently ignored
            send(
                SafetyEvent.UiArmChargerAlarm(elapsedMs = 2_500L),
                SafetyEvent.ChargerDisconnected(elapsedMs = 3_000L),
                SafetyEvent.UiStartManualSiren(withTorch = false, elapsedMs = 3_500L),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertTrue(effects.none { it is SafetyEffect.StartChargerAlarm || it is SafetyEffect.StartManualSiren })
        }
    }

    @Test
    fun `P3 preempts P4 via FlushingMedia and P2 preempts P3 while P3-P5 cannot preempt P2`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            val recSessionId = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId

            // P3 SMS ALARM preempts P4 -> MUST flush first before acquiring torch/alarm
            effects.clear()
            send(SafetyEvent.SmsAlarmFlash(senderNumber = "+201001112222", subscriptionId = 2, elapsedMs = 5_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(recSessionId, flushing.sessionId)
            assertEquals(FlushReason.PREEMPTED_BY_HIGHER_PRIORITY, flushing.reason)
            assertFalse(flushing.discardStaging)
            assertEquals(1, effects.count { it is SafetyEffect.FlushRecording })
            assertTrue(effects.none { it is SafetyEffect.StartAlarmFlash })

            // Flush completes -> now enters AntiTheftAlarmFlash
            effects.clear()
            send(SafetyEvent.MediaFlushCompleted(recSessionId, encryptedFileId = "vid-1", error = null, elapsedMs = 6_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftAlarmFlash)
            assertTrue(effects.any { it is SafetyEffect.StartAlarmFlash })
            assertTrue(effects.any { it is SafetyEffect.ReplySmsAck && it.command == "ALARM" && it.subscriptionId == 2 })

            // P2 SOS preempts P3 -> stops alarm/torch first, enters SosActive
            effects.clear()
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 10_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertEquals(SafetyEffect.StopAlarmAndTorch(), effects.first())
            assertTrue(effects.any { it is SafetyEffect.StartSosActive })

            // Lower-priority P3, P4, P5 triggers MUST be dropped silently during P2 SosActive
            val revBefore = coordinator.snapshot.value.revision
            effects.clear()
            send(
                SafetyEvent.SmsAlarmFlash("+201001112222", 2, elapsedMs = 11_000L),
                SafetyEvent.SmsLockMessage("+201001112222", 2, "+201009998888", elapsedMs = 11_500L),
                SafetyEvent.SmsCallbackCall("+201001112222", 2, elapsedMs = 12_000L),
                SafetyEvent.UiStartStealthRecord(elapsedMs = 12_500L),
                SafetyEvent.UiStartManualSiren(withTorch = true, elapsedMs = 13_000L),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertEquals(revBefore, coordinator.snapshot.value.revision)
            assertTrue(effects.isEmpty())
        }
    }

    @Test
    fun `P1 RemoteWipe preempts StealthRecord with discardStaging=true and cannot be downgraded by SafeStop`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            val recSessionId = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId

            effects.clear()
            send(SafetyEvent.SmsRemoteWipe(senderNumber = "+201001112222", subscriptionId = 3, elapsedMs = 2_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(ModePriority.P1_WIPE_OR_SAFE_STOP, flushing.priority)
            assertTrue(flushing.discardStaging)
            assertEquals(FlushReason.REMOTE_WIPE_ABORT, flushing.reason)
            assertTrue(effects.any { it is SafetyEffect.FlushRecording && it.discardStaging })

            // UiSafeStop during an active RemoteWipe flush MUST NOT downgrade RemoteWipe
            send(SafetyEvent.UiSafeStop(elapsedMs = 2_500L))
            assertTrue((coordinator.snapshot.value.state as SafetyState.FlushingMedia).postFlushAction is PostFlushAction.EnterRemoteWipe)

            // Flush finishes -> enters RemoteWipe -> executes wipe
            effects.clear()
            send(SafetyEvent.MediaFlushCompleted(recSessionId, encryptedFileId = null, error = null, elapsedMs = 3_000L))
            val wipe = coordinator.snapshot.value.state as SafetyState.RemoteWipe
            assertFalse(wipe.simulatedOnly)
            assertEquals(3, wipe.subscriptionId)
            assertTrue(effects.any { it is SafetyEffect.ExecuteRemoteWipe && !it.simulatedOnly })

            // UiSafeStop while RemoteWipe is running is a no-op
            send(SafetyEvent.UiSafeStop(elapsedMs = 3_500L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.RemoteWipe)

            // RemoteWipe completes -> confirms SMS on subId=3 and returns to Idle with Recents visible
            effects.clear()
            send(SafetyEvent.RemoteWipeCompleted(success = true, filesDeleted = 7, simulatedOnly = false, elapsedMs = 4_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.recentsExcluded)
            assertTrue(
                effects.any {
                    it is SafetyEffect.SendRemoteWipeConfirmation &&
                        it.subscriptionId == 3 &&
                        it.filesDeleted == 7 &&
                        !it.simulatedOnly
                },
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. Stale MediaFlushCompleted Idempotency Guard
    // -------------------------------------------------------------------------

    @Test
    fun `stale MediaFlushCompleted with mismatched sessionId is ignored`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(
                SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L),
                SafetyEvent.UiStopStealthRecord(elapsedMs = 2_000L),
            )
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            val revBefore = coordinator.snapshot.value.revision

            send(
                SafetyEvent.MediaFlushCompleted(
                    sessionId = "stale-other-session",
                    encryptedFileId = "vid-stale",
                    error = null,
                    elapsedMs = 2_500L,
                ),
            )
            assertEquals(flushing, coordinator.snapshot.value.state)
            assertEquals(revBefore, coordinator.snapshot.value.revision)

            send(
                SafetyEvent.MediaFlushCompleted(
                    sessionId = flushing.sessionId,
                    encryptedFileId = "vid-real",
                    error = null,
                    elapsedMs = 3_000L,
                ),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        }
    }

    // -------------------------------------------------------------------------
    // 3. P4 Dominates PasswordFailed(3) — Parallel SMS Only, Zero Front Camera
    // -------------------------------------------------------------------------

    @Test
    fun `PasswordFailed(3) during StealthRecord skips IntruderCapture and emits parallel SMS telemetry`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            val leasesBefore = coordinator.snapshot.value.activeLeases

            effects.clear()
            send(SafetyEvent.PasswordFailed(consecutiveCount = 3, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertEquals(leasesBefore, coordinator.snapshot.value.activeLeases)
            assertFalse(HardwareLease.CAMERA_FRONT in coordinator.snapshot.value.activeLeases)
            assertTrue(effects.any { it is SafetyEffect.DispatchParallelIntruderSms && it.failedAttemptCount == 3 })
            assertTrue(effects.none { it is SafetyEffect.StartIntruderCapture })

            // From Idle, PasswordFailed(3) enters IntruderCapture and releases CAMERA_FRONT on completion
            val sessionId = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId
            send(
                SafetyEvent.UiStopStealthRecord(elapsedMs = 3_000L),
                SafetyEvent.MediaFlushCompleted(sessionId, "vid-1", null, elapsedMs = 4_000L),
            )
            effects.clear()
            send(SafetyEvent.PasswordFailed(consecutiveCount = 3, elapsedMs = 5_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.IntruderCapture)
            assertEquals(setOf(HardwareLease.CAMERA_FRONT), coordinator.snapshot.value.activeLeases)
            assertTrue(effects.any { it is SafetyEffect.StartIntruderCapture })

            send(SafetyEvent.IntruderCaptureCompleted(photoFileId = "intruder-1", error = null, elapsedMs = 6_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(coordinator.snapshot.value.activeLeases.isEmpty())
            assertTrue(effects.any { it is SafetyEffect.EncryptIntruderPhoto && it.photoFileId == "intruder-1" })
        }
    }

    // -------------------------------------------------------------------------
    // 4. Sibling P3 Handoff: SmsCallbackCall Silences AntiTheftAlarmFlash + 200ms Settle
    // -------------------------------------------------------------------------

    @Test
    fun `SmsCallbackCall silences AntiTheftAlarmFlash before dialing with 200ms audio settle`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.SmsAlarmFlash(senderNumber = "+201001112222", subscriptionId = 1, elapsedMs = 1_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftAlarmFlash)

            effects.clear()
            send(SafetyEvent.SmsCallbackCall(senderNumber = "+201001112222", subscriptionId = 1, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftCallbackCall)
            assertEquals(setOf(HardwareLease.TELEPHONY_VOICE_CALL), coordinator.snapshot.value.activeLeases)
            assertEquals(
                listOf(
                    SafetyEffect.StopAlarmAndTorch(restoreVolumeAndDnd = true),
                    SafetyEffect.StartCallbackCall(
                        senderNumber = "+201001112222",
                        subscriptionId = 1,
                        audioSettleDelayMs = SafetyCoordinator.AUDIO_SETTLE_DELAY_MS,
                        safeSimulationEnabled = false,
                    ),
                ),
                effects,
            )
        }
    }

    // -------------------------------------------------------------------------
    // 5. Battery 3% Cutoff, Low Storage < 250 MB, and Parallel Low-Battery SMS
    // -------------------------------------------------------------------------

    @Test
    fun `3pct battery cutoff and low storage flush StealthRecord while 10pct low battery runs in parallel`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))

            // 10% low-battery distress SMS runs as parallel telemetry WITHOUT stopping StealthRecord
            effects.clear()
            send(SafetyEvent.BatteryLowThresholdReached(batteryPct = 10, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertTrue(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
            assertTrue(effects.any { it is SafetyEffect.DispatchParallelLowBatteryAlert && it.batteryPct == 10 })

            // Duplicate low-battery event while latched is suppressed until PowerConnected
            effects.clear()
            send(SafetyEvent.BatteryLowThresholdReached(batteryPct = 8, elapsedMs = 2_500L))
            assertTrue(effects.none { it is SafetyEffect.DispatchParallelLowBatteryAlert })

            send(SafetyEvent.PowerConnected(elapsedMs = 2_800L))
            assertFalse(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)

            // <= 3% battery emergency cutoff terminates StealthRecord cleanly
            send(SafetyEvent.BatteryEmergencyCutoff3Pct(batteryPct = 3, elapsedMs = 3_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(FlushReason.BATTERY_EMERGENCY_3PCT, flushing.reason)
            assertFalse(flushing.discardStaging)
            assertEquals(PostFlushAction.ReturnToIdle, flushing.postFlushAction)
            assertEquals(
                SafetyCoordinator.NOTICE_BATTERY_EMERGENCY_3PCT,
                coordinator.snapshot.value.telemetry.activeHealthNotice,
            )
            send(SafetyEvent.MediaFlushCompleted(flushing.sessionId, "vid-saved", null, elapsedMs = 4_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Low storage < 250 MB also flushes cleanly
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 5_000L))
            send(SafetyEvent.LowStorageDetected(freeBytes = 100L * 1024L * 1024L, elapsedMs = 6_000L))
            val storageFlush = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(FlushReason.LOW_STORAGE_CUTOFF, storageFlush.reason)
            assertEquals(
                SafetyCoordinator.NOTICE_LOW_STORAGE_CUTOFF,
                coordinator.snapshot.value.telemetry.activeHealthNotice,
            )
        }
    }

    // -------------------------------------------------------------------------
    // 6. Safety Timer Escalation (direct SosActive vs play SafetyTimerAlarm)
    // -------------------------------------------------------------------------

    @Test
    fun `SafetyTimerMainExpired keeps StealthRecord running, and Play GraceExpired escalates to SafetyTimerAlarm`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = false))
        with(h) {
            send(
                SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L),
                SafetyEvent.UiArmSafetyTimer(mainDurationMs = 600_000L, graceDurationMs = 60_000L, elapsedMs = 1_500L),
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = 2_000L),
            )
            // Active recording MUST NOT be interrupted during grace window
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertTrue(coordinator.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.GracePeriod)

            // Grace expires in Play flavor -> flushes recording, enters SafetyTimerAlarm (P2)
            val recSessionId = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId
            send(SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 3_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(PostFlushAction.EnterSafetyTimerAlarm, flushing.postFlushAction)
            assertEquals(ModePriority.P2_SOS, flushing.priority)

            send(SafetyEvent.MediaFlushCompleted(recSessionId, "vid-timer", null, elapsedMs = 4_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SafetyTimerAlarm)
            assertEquals(setOf(HardwareLease.ALARM_AUDIO_STREAM), coordinator.snapshot.value.activeLeases)
            assertFalse(coordinator.snapshot.value.recentsExcluded)

            // P4/P5 cannot preempt SafetyTimerAlarm (P2)
            send(
                SafetyEvent.UiStartStealthRecord(elapsedMs = 5_000L),
                SafetyEvent.UiStartManualSiren(withTorch = false, elapsedMs = 5_500L),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.SafetyTimerAlarm)

            // UiCancelSafetyTimer stops alarm and returns to Idle
            send(SafetyEvent.UiCancelSafetyTimer(elapsedMs = 6_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(coordinator.snapshot.value.activeLeases.isEmpty())
        }
    }

    @Test
    fun `SafetyTimerGraceExpired in direct flavor bypasses 60s manual SOS cooldown and SosCountdown`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true))
        with(h) {
            // Trigger & stop manual SOS to start 60s global cooldown
            send(
                SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 10_000L),
                SafetyEvent.UiSafeStop(elapsedMs = 12_000L),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Arm safety timer & enter grace period
            send(
                SafetyEvent.UiArmSafetyTimer(mainDurationMs = 60_000L, graceDurationMs = 30_000L, elapsedMs = 15_000L),
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = 16_000L),
            )
            assertTrue(coordinator.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.GracePeriod)

            // Manual re-trigger 7s after SosActive MUST be dropped by 60s cooldown
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 17_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // SafetyTimerGraceExpired 1s later MUST bypass 60s cooldown and enter SosActive directly
            send(SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 18_000L))
            val active = coordinator.snapshot.value.state as SafetyState.SosActive
            assertEquals(TriggerSource.SAFETY_TIMER, active.source)
            assertTrue(coordinator.snapshot.value.recentsExcluded)
        }
    }

    // -------------------------------------------------------------------------
    // 7. RecentsVisibilityController Protocol
    // -------------------------------------------------------------------------

    @Test
    fun `RecentsVisibilityController hides on StealthRecord and preserves exclusion across FlushingMedia to SosActive`() = runTest {
        val h = TestHarness(this)
        with(h) {
            // Idle -> StealthRecord: excluded = true
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            val recSessionId = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId
            assertTrue(coordinator.snapshot.value.recentsExcluded)
            assertTrue(recents.currentExcluded)

            // StealthRecord -> FlushingMedia -> SosCountdown -> SosActive: MUST stay true throughout (zero flash!)
            recents.history.clear()
            send(SafetyEvent.UiTriggerSos(bypassCountdown = false, elapsedMs = 5_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.FlushingMedia)
            assertTrue(coordinator.snapshot.value.recentsExcluded)
            assertTrue(recents.history.none { !it })

            send(SafetyEvent.MediaFlushCompleted(recSessionId, "vid-sos", null, elapsedMs = 6_000L))
            val countdown = coordinator.snapshot.value.state as SafetyState.SosCountdown
            assertTrue(coordinator.snapshot.value.recentsExcluded)
            assertTrue(recents.history.none { !it })

            send(SafetyEvent.SosCountdownElapsed(countdown.sessionId, elapsedMs = 11_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertTrue(coordinator.snapshot.value.recentsExcluded)
            assertTrue(recents.history.none { !it })

            // SosActive -> UiSafeStop -> Idle: restores Recents visibility (false) & sends reassurance SMS
            effects.clear()
            send(SafetyEvent.UiSafeStop(elapsedMs = 15_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.recentsExcluded)
            assertFalse(recents.currentExcluded)
            assertTrue(effects.any { it is SafetyEffect.StopSosActive && it.sendReassuranceSms })
        }
    }

    @Test
    fun `UiCancelSosCountdown restores Recents without sending reassurance SMS`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiTriggerSos(bypassCountdown = false, elapsedMs = 10_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)

            effects.clear()
            send(SafetyEvent.UiCancelSosCountdown(elapsedMs = 11_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.recentsExcluded)
            assertTrue(effects.any { it is SafetyEffect.CancelSosCountdown })
            assertTrue(effects.none { it is SafetyEffect.StopSosActive })
        }
    }

    // -------------------------------------------------------------------------
    // 8. Safe Simulation Mode Propagates simulatedOnly / safeSimulationEnabled
    // -------------------------------------------------------------------------

    @Test
    fun `Safe Simulation Mode runs full RemoteWipe and SOS flows with simulatedOnly=true`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(
                SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = 1_000L),
                SafetyEvent.SmsRemoteWipe(senderNumber = "+201001112222", subscriptionId = 1, elapsedMs = 2_000L),
            )
            val wipe = coordinator.snapshot.value.state as SafetyState.RemoteWipe
            assertTrue(wipe.simulatedOnly)
            assertTrue(effects.any { it is SafetyEffect.ExecuteRemoteWipe && it.simulatedOnly })

            send(SafetyEvent.RemoteWipeCompleted(success = true, filesDeleted = 0, simulatedOnly = true, elapsedMs = 3_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            effects.clear()
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 10_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertTrue(effects.any { it is SafetyEffect.StartSosActive && it.safeSimulationEnabled })
        }
    }

    // -------------------------------------------------------------------------
    // 9. ProcessRestartReconcile (Timer <30m vs >=30m, Charger Unplugged, Expired Tracking)
    // -------------------------------------------------------------------------

    @Test
    fun `ProcessRestartReconcile escalates timer under 30m overdue with single Recents sync`() = runTest {
        val now = 1_700_000_000_000L
        val h = TestHarness(this, initialWallClockMs = now)
        with(h) {
            val persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = now - 20L * 60_000L,
                safetyTimerGraceDeadlineEpochMs = now - 10L * 60_000L, // 10 min overdue (< 30m)
                chargerAlarmArmed = true,
                activeSosTrackingEndEpochMs = now - 60_000L, // expired
            )
            send(
                SafetyEvent.ProcessRestartReconcile(
                    persisted = persisted,
                    isDevicePluggedIn = false,
                    elapsedMs = 5_000L,
                ),
            )

            // Escalated immediately to SosActive in direct flavor with a single Recents hide sync (zero flash)
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertEquals(listOf(true), recents.history)
            // Charger alarm reset to false because device was unplugged while powered off
            assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
            assertTrue(effects.any { it is SafetyEffect.SweepOrphanedStagingFiles })
            assertTrue(effects.any { it is SafetyEffect.VerifyActiveSimsPostBoot })
        }
    }

    @Test
    fun `ProcessRestartReconcile clears stale timer at least 30m overdue, resets unplugged charger, and prunes expired tracking`() = runTest {
        val now = 1_700_000_000_000L
        val h = TestHarness(this, initialWallClockMs = now)
        with(h) {
            val persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = now - 45L * 60_000L,
                safetyTimerGraceDeadlineEpochMs = now - 35L * 60_000L, // 35 min overdue (>= 30m -> stale)
                chargerAlarmArmed = true,
                activeSosTrackingEndEpochMs = now - 1_000L, // expired
                activeAntiTheftTrackingEndEpochMs = now + 30L * 60_000L, // still active (30m left)
                activeAntiTheftSender = "+201001112222",
                activeAntiTheftSubId = 2,
            )
            send(
                SafetyEvent.ProcessRestartReconcile(
                    persisted = persisted,
                    isDevicePluggedIn = false,
                    elapsedMs = 5_000L,
                ),
            )

            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.recentsExcluded)
            assertEquals(listOf(false), recents.history) // Single restore call, zero duplicate sync
            assertEquals(SafetyTimerStatus.Inactive, coordinator.snapshot.value.telemetry.safetyTimer)
            assertEquals(
                SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED,
                coordinator.snapshot.value.telemetry.activeHealthNotice,
            )
            assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
            assertNull(coordinator.snapshot.value.telemetry.sosTrackingSession)
            val antiTheft = coordinator.snapshot.value.telemetry.antiTheftTrackingSession
            assertEquals(2, antiTheft?.replySubscriptionId)
            assertEquals(30L * 60_000L, antiTheft?.maxDurationMs)
        }
    }

    // -------------------------------------------------------------------------
    // 10. Recording Torch Lease In-Place & FgsStartNotAllowed Graceful Degradation
    // -------------------------------------------------------------------------

    @Test
    fun `UiToggleRecordingTorch updates CAMERA2_TORCH in place and FgsStartNotAllowed degrades without crash`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            assertFalse(HardwareLease.CAMERA2_TORCH in coordinator.snapshot.value.activeLeases)

            send(SafetyEvent.UiToggleRecordingTorch(enabled = true, elapsedMs = 2_000L))
            assertTrue(HardwareLease.CAMERA2_TORCH in coordinator.snapshot.value.activeLeases)
            assertFalse(HardwareLease.STANDALONE_TORCH in coordinator.snapshot.value.activeLeases)
            assertTrue(effects.any { it is SafetyEffect.ToggleRecordingTorch && it.enabled })

            // FGS blocked while starting StealthRecord -> aborts cleanly to Idle & restores Recents
            send(
                SafetyEvent.FgsStartNotAllowed(
                    targetService = "RecordingService",
                    reason = "missing_saw",
                    elapsedMs = 3_000L,
                ),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.recentsExcluded)
            assertTrue(coordinator.snapshot.value.activeLeases.isEmpty())

            // FGS blocked during SosActive -> does NOT abort SOS
            send(
                SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 10_000L),
                SafetyEvent.FgsStartNotAllowed(
                    targetService = "SosTrackingService",
                    reason = "bg_location_fgs_blocked",
                    elapsedMs = 10_500L,
                ),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertTrue(effects.any { it is SafetyEffect.PostFgsBlockedNotice && it.isEmergency })
        }
    }

    @Test
    fun `PowerButton4x cancels countdown with 3s debounce only and enforces 60s cooldown only after SosActive`() = runTest {
        val h = TestHarness(this)
        with(h) {
            config = SafetyCoordinatorConfig(
                isDirectFlavor = true,
                powerButtonAction = PowerButtonAction.STEALTH_RECORD,
            )
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 1_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)

            // Pressing 4x Power again toggles StealthRecord into FlushingMedia -> Idle
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 6_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            send(SafetyEvent.MediaFlushCompleted(flushing.sessionId, "vid-pwr", null, elapsedMs = 7_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Switch 4x Power to SOS: enter countdown then cancel before any SMS is sent
            config = config.copy(powerButtonAction = PowerButtonAction.SOS)
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 20_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)
            assertNull(coordinator.snapshot.value.telemetry.lastSosTriggeredAtElapsedMs)

            send(SafetyEvent.UiCancelSosCountdown(elapsedMs = 21_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Within 3s local debounce (22_000 - 20_000 = 2_000ms) -> dropped independently of 60s SOS cooldown
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 22_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // At 3s after cancelled trigger (23_000ms) -> ALLOWED because countdown was cancelled and no SOS was sent!
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 23_000L))
            val countdown = coordinator.snapshot.value.state as SafetyState.SosCountdown

            // Now let countdown elapse into SosActive at 28_000ms -> 60s global SOS cooldown starts here
            send(
                SafetyEvent.SosCountdownElapsed(countdown.sessionId, elapsedMs = 28_000L),
                SafetyEvent.UiSafeStop(elapsedMs = 30_000L),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertEquals(28_000L, coordinator.snapshot.value.telemetry.lastSosTriggeredAtElapsedMs)

            // Past 3s local debounce (50_000ms) but within 60s of SosActive (28_000 + 60_000 = 88_000ms) -> dropped
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 50_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // At 88_000ms (60s after SosActive) -> allowed again
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 88_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)
        }
    }

    // -------------------------------------------------------------------------
    // 11. Adversarial Concurrency, Non-Blocking Reducer, FIFO & Fault Isolation
    // -------------------------------------------------------------------------

    @Test
    fun `reducer lock is never held across slow blocking IO effect and effects execute FIFO with fault isolation`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val executionLog = mutableListOf<String>()
        val h = TestHarness(
            testScope = this,
            customEffectHook = { effect ->
                when (effect) {
                    is SafetyEffect.StartManualSiren -> {
                        executionLog += "siren-start-begin"
                        gate.await() // Simulate slow blocking IO/audio startup
                        executionLog += "siren-start-end"
                        throw RuntimeException("Simulated audio HAL fault")
                    }
                    is SafetyEffect.StopAlarmAndTorch -> {
                        executionLog += "alarm-stop"
                    }
                    else -> Unit
                }
            },
        )
        with(h) {
            // Dispatch StartManualSiren -> reducer updates state, effect suspends on gate
            coordinator.dispatch(SafetyEvent.UiStartManualSiren(withTorch = false, elapsedMs = 1_000L))
            runCurrent()
            assertTrue(coordinator.snapshot.value.state is SafetyState.ManualSiren)
            assertEquals(listOf("siren-start-begin"), executionLog)

            // Dispatch UiStopManualSiren WHILE first effect is still blocked -> reducer MUST NOT block!
            coordinator.dispatch(SafetyEvent.UiStopManualSiren(elapsedMs = 1_500L))
            runCurrent()
            assertEquals(
                "Reducer must transition to Idle immediately while prior effect is suspended on IO",
                SafetyState.Idle,
                coordinator.snapshot.value.state,
            )
            // Stop effect must NOT overtake in-flight Start effect (strict FIFO ordering)
            assertEquals(listOf("siren-start-begin"), executionLog)

            // Release blocked Start effect (which also throws) -> Stop effect still runs cleanly afterward
            gate.complete(Unit)
            runCurrent()
            assertEquals(
                listOf("siren-start-begin", "siren-start-end", "alarm-stop"),
                executionLog,
            )
        }
    }

    // -------------------------------------------------------------------------
    // 12. Adversarial Mid-Flush Preemption, Stale Timer, Countdown & P3/P5 Edge Cases
    // -------------------------------------------------------------------------

    @Test
    fun `FlushingMedia upgrades mid-flush to RemoteWipe and overrides non-wipe postFlushAction on SmsStopAll`() = runTest {
        val h = TestHarness(this)
        with(h) {
            // Case A: Normal user stop -> FlushingMedia(ReturnToIdle) -> SmsRemoteWipe arrives mid-flush
            send(
                SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L),
                SafetyEvent.UiStopStealthRecord(elapsedMs = 2_000L),
            )
            val flush1 = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertFalse(flush1.discardStaging)

            send(SafetyEvent.SmsRemoteWipe(senderNumber = "+201001112222", subscriptionId = 2, elapsedMs = 2_500L))
            val upgraded = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertTrue(upgraded.discardStaging)
            assertTrue(upgraded.postFlushAction is PostFlushAction.EnterRemoteWipe)

            send(SafetyEvent.MediaFlushCompleted(flush1.sessionId, null, null, elapsedMs = 3_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.RemoteWipe)
            send(SafetyEvent.RemoteWipeCompleted(success = true, filesDeleted = 2, simulatedOnly = false, elapsedMs = 3_500L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Case B: StealthRecord preempted by SmsAlarmFlash -> FlushingMedia -> SmsStopAll overrides to ReturnToIdle
            send(
                SafetyEvent.UiStartStealthRecord(elapsedMs = 4_000L),
                SafetyEvent.SmsAlarmFlash(senderNumber = "+201001112222", subscriptionId = 2, elapsedMs = 5_000L),
            )
            val flush2 = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertTrue(flush2.postFlushAction is PostFlushAction.EnterAntiTheftAlarmFlash)

            effects.clear()
            send(SafetyEvent.SmsStopAll(senderNumber = "+201001112222", subscriptionId = 2, elapsedMs = 5_500L))
            val overridden = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(PostFlushAction.ReturnToIdle, overridden.postFlushAction)
            assertTrue(effects.any { it is SafetyEffect.ReplySmsAck && it.command == "STOP" && it.subscriptionId == 2 })

            send(SafetyEvent.MediaFlushCompleted(flush2.sessionId, "vid-2", null, elapsedMs = 6_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        }
    }

    @Test
    fun `stale SafetyTimerGraceExpired when timer is Inactive is ignored and custom graceDurationMs is preserved on extend`() = runTest {
        val h = TestHarness(this)
        with(h) {
            // Stale grace expiry when timer was never armed / already cancelled -> NO-OP
            val revBefore = coordinator.snapshot.value.revision
            send(SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 1_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertEquals(revBefore, coordinator.snapshot.value.revision)

            // Arm with custom 90s grace -> cancel -> stale expiry must still be ignored
            send(
                SafetyEvent.UiArmSafetyTimer(mainDurationMs = 60_000L, graceDurationMs = 90_000L, elapsedMs = 2_000L),
                SafetyEvent.UiCancelSafetyTimer(elapsedMs = 3_000L),
                SafetyEvent.SafetyTimerGraceExpired(elapsedMs = 4_000L),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Arm with custom 90s grace -> enter GracePeriod -> extend -> graceDurationMs stays 90_000L
            send(
                SafetyEvent.UiArmSafetyTimer(mainDurationMs = 60_000L, graceDurationMs = 90_000L, elapsedMs = 5_000L),
                SafetyEvent.SafetyTimerMainExpired(elapsedMs = 6_000L),
                SafetyEvent.UiExtendSafetyTimer(extensionMs = 900_000L, elapsedMs = 7_000L),
            )
            val rearmed = coordinator.snapshot.value.telemetry.safetyTimer as SafetyTimerStatus.Armed
            assertEquals(90_000L, rearmed.graceDurationMs)
        }
    }

    @Test
    fun `SosCountdown ignores mismatched sessionId, promotes on UiSendSosImmediately, and honors sosBypassCountdown`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(SafetyEvent.UiTriggerSos(bypassCountdown = false, elapsedMs = 1_000L))
            val countdown = coordinator.snapshot.value.state as SafetyState.SosCountdown

            // Mismatched tick & elapsed MUST be ignored
            send(
                SafetyEvent.SosCountdownTick(sessionId = "wrong-id", remainingSeconds = 1, elapsedMs = 1_500L),
                SafetyEvent.SosCountdownElapsed(sessionId = "wrong-id", elapsedMs = 2_000L),
            )
            assertEquals(countdown, coordinator.snapshot.value.state)

            // Matching tick updates remainingSeconds
            send(SafetyEvent.SosCountdownTick(sessionId = countdown.sessionId, remainingSeconds = 3, elapsedMs = 2_500L))
            assertEquals(3, (coordinator.snapshot.value.state as SafetyState.SosCountdown).remainingSeconds)

            // UiSendSosImmediately promotes immediately to SosActive
            send(SafetyEvent.UiSendSosImmediately(elapsedMs = 3_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)

            send(SafetyEvent.UiSafeStop(elapsedMs = 4_000L))

            // With sosBypassCountdown = true, WidgetSos3TapTriggered enters SosActive directly after cooldown
            config = config.copy(sosBypassCountdown = true)
            send(SafetyEvent.WidgetSos3TapTriggered(elapsedMs = 70_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
        }
    }

    @Test
    fun `SmsLockMessage reflects deviceAdminActive, dismisses overlay on sibling P3, and SmsCallbackCall settles audio after ManualSiren or ChargerAlarm`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true, deviceAdminActive = false))
        with(h) {
            send(SafetyEvent.SmsLockMessage("+201001112222", subscriptionId = 1, recoveryContact = "+201009998888", elapsedMs = 1_000L))
            val lockState = coordinator.snapshot.value.state as SafetyState.AntiTheftLockMessage
            assertFalse("screenLocked must be false when Device Admin is inactive", lockState.screenLocked)

            // Sibling P3 SmsCallbackCall dismisses lock overlay first
            effects.clear()
            send(SafetyEvent.SmsCallbackCall("+201001112222", subscriptionId = 1, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftCallbackCall)
            assertTrue(effects.any { it is SafetyEffect.DismissLockMessageOverlay })
            send(SafetyEvent.UiSafeStop(elapsedMs = 3_000L))

            // Preempting ManualSiren (P5 ALARM_AUDIO_STREAM) with SmsCallbackCall applies 200ms audio settle
            send(SafetyEvent.UiStartManualSiren(withTorch = true, elapsedMs = 4_000L))
            effects.clear()
            send(SafetyEvent.SmsCallbackCall("+201001112222", subscriptionId = 1, elapsedMs = 5_000L))
            assertEquals(
                listOf(
                    SafetyEffect.StopAlarmAndTorch(restoreVolumeAndDnd = true),
                    SafetyEffect.StartCallbackCall(
                        senderNumber = "+201001112222",
                        subscriptionId = 1,
                        audioSettleDelayMs = SafetyCoordinator.AUDIO_SETTLE_DELAY_MS,
                        safeSimulationEnabled = false,
                    ),
                ),
                effects,
            )
        }
    }

    @Test
    fun `ChargerAlarm dismiss and preemption plus IntruderCapture abort on higher priority`() = runTest {
        val h = TestHarness(this)
        with(h) {
            // Arm -> unplug -> ChargerAlarm -> authenticated dismiss
            send(
                SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_000L),
                SafetyEvent.ChargerDisconnected(elapsedMs = 2_000L),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)
            send(SafetyEvent.UiDismissChargerAlarmAuthenticated(elapsedMs = 3_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)

            // IntruderCapture (P5) preempted by P4 StealthRecord emits AbortIntruderCapture first
            send(SafetyEvent.PasswordFailed(consecutiveCount = 3, elapsedMs = 4_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.IntruderCapture)
            effects.clear()
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 5_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertEquals(
                listOf(SafetyEffect.AbortIntruderCapture::class, SafetyEffect.StartRecording::class),
                effects.map { it::class },
            )
        }
    }

    @Test
    fun `Play flavor rejects all direct-only events cleanly and escalates overdue boot timer to SafetyTimerAlarm`() = runTest {
        val now = 1_700_000_000_000L
        val h = TestHarness(
            testScope = this,
            initialConfig = SafetyCoordinatorConfig(isDirectFlavor = false),
            initialWallClockMs = now,
        )
        with(h) {
            val revBefore = coordinator.snapshot.value.revision
            send(
                SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 1_000L),
                SafetyEvent.WidgetSos3TapTriggered(elapsedMs = 1_500L),
                SafetyEvent.PowerButton4xTriggered(elapsedMs = 2_000L),
                SafetyEvent.SmsAlarmFlash("+2010", 1, elapsedMs = 2_500L),
                SafetyEvent.SmsLockMessage("+2010", 1, "+2011", elapsedMs = 3_000L),
                SafetyEvent.SmsCallbackCall("+2010", 1, elapsedMs = 3_500L),
                SafetyEvent.SmsRemoteWipe("+2010", 1, elapsedMs = 4_000L),
                SafetyEvent.SmsLocate("+2010", 1, elapsedMs = 4_500L),
                SafetyEvent.SmsTrackStart("+2010", 1, elapsedMs = 5_000L),
                SafetyEvent.SmsStatus("+2010", 1, elapsedMs = 5_500L),
                SafetyEvent.SimChangeDetected(1, "sim", elapsedMs = 6_000L),
                SafetyEvent.BatteryLowThresholdReached(10, elapsedMs = 6_500L),
                SafetyEvent.PasswordFailed(3, elapsedMs = 7_000L),
            )
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertEquals(revBefore, coordinator.snapshot.value.revision)
            assertTrue(effects.isEmpty())

            // Play ProcessRestartReconcile with <30m overdue timer -> SafetyTimerAlarm (zero SIM verify)
            val persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = now - 15L * 60_000L,
                safetyTimerGraceDeadlineEpochMs = now - 5L * 60_000L,
                chargerAlarmArmed = true,
            )
            send(
                SafetyEvent.ProcessRestartReconcile(
                    persisted = persisted,
                    isDevicePluggedIn = true,
                    elapsedMs = 8_000L,
                ),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.SafetyTimerAlarm)
            assertTrue(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
            assertTrue(effects.none { it is SafetyEffect.VerifyActiveSimsPostBoot })
        }
    }

    @Test
    fun `persistEffect preserves immutable 2h tracking deadline across unrelated state mutations`() = runTest {
        val startWall = 1_700_000_000_000L
        val h = TestHarness(this, initialWallClockMs = startWall)
        with(h) {
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 1_000L))
            val expectedEnd = startWall + SafetyCoordinator.MAX_TRACKING_DURATION_MS

            // Advance wall clock by 45 minutes and fire unrelated events that trigger persistEffect
            wallClock = startWall + 45L * 60_000L
            effects.clear()
            send(SafetyEvent.UiArmChargerAlarm(elapsedMs = 2_000L))
            val persistedSos = effects.filterIsInstance<SafetyEffect.PersistRuntimeState>().last().persisted
            assertEquals(
                "SOS 2h deadline must remain immutable and never drift forward",
                expectedEnd,
                persistedSos.activeSosTrackingEndEpochMs,
            )

            // Same immutability check for Anti-Theft SmsTrackStart
            val trackStartWall = wallClock
            val expectedAntiTheftEnd = trackStartWall + SafetyCoordinator.MAX_TRACKING_DURATION_MS
            send(SafetyEvent.SmsTrackStart("+201001112222", subscriptionId = 2, elapsedMs = 3_000L))
            wallClock = trackStartWall + 30L * 60_000L
            effects.clear()
            send(SafetyEvent.UiDisarmChargerAlarm(elapsedMs = 4_000L))
            val persistedAntiTheft = effects.filterIsInstance<SafetyEffect.PersistRuntimeState>().last().persisted
            assertEquals(expectedAntiTheftEnd, persistedAntiTheft.activeAntiTheftTrackingEndEpochMs)
        }
    }

    @Test
    fun `front lens blocks torch lease, PowerConnected emits safe-charging reassurance, and HardwareError routes cleanly`() = runTest {
        val h = TestHarness(
            this,
            initialConfig = SafetyCoordinatorConfig(
                isDirectFlavor = true,
                recordingLens = CameraLens.FRONT,
                recordingTorchDefault = true,
                safeChargingReassuranceEnabled = true,
            ),
        )
        with(h) {
            // Front lens must NOT lease CAMERA2_TORCH even if recordingTorchDefault = true
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            val rec = coordinator.snapshot.value.state as SafetyState.StealthRecord
            assertFalse(rec.torchEnabled)
            assertFalse(HardwareLease.CAMERA2_TORCH in coordinator.snapshot.value.activeLeases)

            // Non-fatal HardwareError sets health notice without interrupting StealthRecord
            send(SafetyEvent.HardwareError("Mic", "gain_warn", fatalToActiveMode = false, elapsedMs = 1_500L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertEquals("Mic: gain_warn", coordinator.snapshot.value.telemetry.activeHealthNotice)

            // Fatal HardwareError during StealthRecord enters FlushingMedia(HARDWARE_ERROR)
            send(SafetyEvent.HardwareError("Camera2", "disconnected", fatalToActiveMode = true, elapsedMs = 2_000L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertEquals(FlushReason.HARDWARE_ERROR, flushing.reason)
            send(SafetyEvent.MediaFlushCompleted(flushing.sessionId, null, null, elapsedMs = 2_500L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Fatal HardwareError during ManualSiren stops alarm & returns to Idle
            send(SafetyEvent.UiStartManualSiren(withTorch = true, elapsedMs = 3_000L))
            effects.clear()
            send(SafetyEvent.HardwareError("AudioTrack", "underrun", fatalToActiveMode = true, elapsedMs = 3_500L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(effects.any { it is SafetyEffect.StopAlarmAndTorch })

            // Low battery latch -> PowerConnected emits SendSafeChargingReassuranceSms when enabled
            send(SafetyEvent.BatteryLowThresholdReached(batteryPct = 10, elapsedMs = 4_000L))
            effects.clear()
            send(SafetyEvent.PowerConnected(elapsedMs = 5_000L))
            assertFalse(coordinator.snapshot.value.telemetry.lowBatteryAlertSentLatch)
            assertTrue(effects.any { it is SafetyEffect.SendSafeChargingReassuranceSms && !it.safeSimulationEnabled })
        }
    }

    @Test
    fun `direct flavor handles all 8 SMS commands with audio settle on callback call and SIM affinity on wipe`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true))
        with(h) {
            // 1. LOCATE
            send(SafetyEvent.SmsLocate("+201001", subscriptionId = 2, elapsedMs = 1_000L))
            assertTrue(effects.any { it is SafetyEffect.DispatchParallelLocate && it.subscriptionId == 2 })

            // 2. TRACK
            effects.clear()
            send(SafetyEvent.SmsTrackStart("+201001", subscriptionId = 2, elapsedMs = 1_100L))
            assertTrue(effects.any { it is SafetyEffect.StartAntiTheftTracking && it.subscriptionId == 2 })

            // 3. STATUS
            effects.clear()
            send(SafetyEvent.SmsStatus("+201001", subscriptionId = 2, elapsedMs = 1_200L))
            assertTrue(effects.any { it is SafetyEffect.DispatchParallelStatus && it.subscriptionId == 2 })

            // 4. ALARM
            effects.clear()
            send(SafetyEvent.SmsAlarmFlash("+201001", subscriptionId = 3, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftAlarmFlash)
            assertTrue(effects.any { it is SafetyEffect.StartAlarmFlash && it.subscriptionId == 3 })
            assertTrue(effects.any { it is SafetyEffect.ReplySmsAck && it.command == "ALARM" && it.subscriptionId == 3 })

            // 5. CALL preempting ALARM -> StopAlarmAndTorch FIRST, StartCallbackCall with 200ms settle SECOND
            effects.clear()
            send(SafetyEvent.SmsCallbackCall("+201002", subscriptionId = 4, elapsedMs = 3_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftCallbackCall)
            assertEquals(
                listOf(SafetyEffect.StopAlarmAndTorch::class, SafetyEffect.StartCallbackCall::class),
                effects.map { it::class },
            )
            val callEffect = effects.filterIsInstance<SafetyEffect.StartCallbackCall>().single()
            assertEquals(200L, callEffect.audioSettleDelayMs)
            assertEquals(4, callEffect.subscriptionId)

            // 6. LOCK preempting CALL
            effects.clear()
            send(SafetyEvent.SmsLockMessage("+201003", subscriptionId = 5, recoveryContact = "+201999", elapsedMs = 4_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftLockMessage)
            assertTrue(effects.any { it is SafetyEffect.StartLockMessage && it.recoveryContact == "+201999" })
            assertTrue(effects.any { it is SafetyEffect.ReplySmsAck && it.command == "LOCK" && it.subscriptionId == 5 })

            // 7. STOP tears down LOCK overlay and stops tracking
            effects.clear()
            send(SafetyEvent.SmsStopAll("+201003", subscriptionId = 5, elapsedMs = 5_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(effects.any { it is SafetyEffect.DismissLockMessageOverlay })
            assertTrue(effects.any { it is SafetyEffect.StopTracking })
            assertTrue(effects.any { it is SafetyEffect.ReplySmsAck && it.command == "STOP" && it.subscriptionId == 5 })

            // 8. WIPE (real vs simulated)
            effects.clear()
            send(SafetyEvent.SmsRemoteWipe("+201004", subscriptionId = 7, elapsedMs = 6_000L))
            val wipeEffect = effects.filterIsInstance<SafetyEffect.ExecuteRemoteWipe>().single()
            assertFalse(wipeEffect.simulatedOnly)
            assertEquals(7, wipeEffect.subscriptionId)
            effects.clear()
            send(SafetyEvent.RemoteWipeCompleted(success = true, filesDeleted = 4, simulatedOnly = false, elapsedMs = 6_500L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            val confirm = effects.filterIsInstance<SafetyEffect.SendRemoteWipeConfirmation>().single()
            assertEquals(7, confirm.subscriptionId)
            assertEquals(4, confirm.filesDeleted)
            assertFalse(confirm.simulatedOnly)

            // Simulated WIPE
            send(SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = 7_000L))
            effects.clear()
            send(SafetyEvent.SmsRemoteWipe("+201005", subscriptionId = 8, elapsedMs = 7_100L))
            val simWipeEffect = effects.filterIsInstance<SafetyEffect.ExecuteRemoteWipe>().single()
            assertTrue(simWipeEffect.simulatedOnly)
            effects.clear()
            send(SafetyEvent.RemoteWipeCompleted(success = true, filesDeleted = 0, simulatedOnly = true, elapsedMs = 7_200L))
            val simConfirm = effects.filterIsInstance<SafetyEffect.SendRemoteWipeConfirmation>().single()
            assertTrue(simConfirm.simulatedOnly)
            assertEquals(8, simConfirm.subscriptionId)
        }
    }

    @Test
    fun `play flavor strictly ignores all 8 SMS commands including SmsStopAll during active modes`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = false))
        with(h) {
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            effects.clear()

            send(
                SafetyEvent.SmsLocate("+2010", 1, 2_000L),
                SafetyEvent.SmsTrackStart("+2010", 1, 2_100L),
                SafetyEvent.SmsAlarmFlash("+2010", 1, 2_200L),
                SafetyEvent.SmsLockMessage("+2010", 1, "+2011", 2_300L),
                SafetyEvent.SmsCallbackCall("+2010", 1, 2_400L),
                SafetyEvent.SmsRemoteWipe("+2010", 1, 2_500L),
                SafetyEvent.SmsStatus("+2010", 1, 2_600L),
                SafetyEvent.SmsStopAll("+2010", 1, 2_700L),
            )

            assertTrue(
                "play flavor must never let any SMS command stop StealthRecord",
                coordinator.snapshot.value.state is SafetyState.StealthRecord,
            )
            assertTrue("play flavor must emit zero effects for SMS commands, got $effects", effects.isEmpty())
        }
    }

    @Test
    fun `cold start ProcessRestartReconcile preserves safeSimulationEnabled during overdue timer escalation`() = runTest {
        val wallNow = 1_700_000_000_000L
        val h = TestHarness(
            this,
            initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true),
            initialWallClockMs = wallNow,
        )
        with(h) {
            send(
                SafetyEvent.ProcessRestartReconcile(
                    persisted = PersistedRuntimeState(
                        safetyTimerMainDeadlineEpochMs = wallNow - 120_000L,
                        safetyTimerGraceDeadlineEpochMs = wallNow - 60_000L,
                    ),
                    isDevicePluggedIn = false,
                    elapsedMs = 1_000L,
                    safeSimulationEnabled = true,
                ),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            assertTrue(coordinator.snapshot.value.telemetry.safeSimulationEnabled)
            val startSos = effects.filterIsInstance<SafetyEffect.StartSosActive>().single()
            assertTrue(
                "Overdue cold-start timer escalation MUST preserve safeSimulationEnabled=true",
                startSos.safeSimulationEnabled,
            )
        }
    }

    @Test
    fun `preempting IntruderCapture emits AbortIntruderCapture before acquiring higher-priority hardware`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true))
        with(h) {
            send(SafetyEvent.PasswordFailed(consecutiveCount = 3, elapsedMs = 1_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.IntruderCapture)

            effects.clear()
            send(SafetyEvent.UiStartStealthRecord(elapsedMs = 1_500L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertEquals(
                listOf(SafetyEffect.AbortIntruderCapture::class, SafetyEffect.StartRecording::class),
                effects.map { it::class },
            )
        }
    }

    @Test
    fun `simulated RemoteWipe during StealthRecord keeps discardStaging false even if simulation toggles off mid-flush`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true))
        with(h) {
            send(
                SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = 500L),
                SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L),
            )
            val recSession = (coordinator.snapshot.value.state as SafetyState.StealthRecord).sessionId
            effects.clear()

            send(SafetyEvent.SmsRemoteWipe("+201001", subscriptionId = 3, elapsedMs = 1_500L))
            val flushing = coordinator.snapshot.value.state as SafetyState.FlushingMedia
            assertFalse("Simulated RemoteWipe MUST NOT discard live recording staging", flushing.discardStaging)
            val flushEffect = effects.filterIsInstance<SafetyEffect.FlushRecording>().single()
            assertFalse(flushEffect.discardStaging)

            // User turns simulation OFF mid-flush -> snapshot simulatedOnly MUST still protect vault!
            send(SafetyEvent.UiSetSafeSimulationMode(enabled = false, elapsedMs = 1_700L))
            effects.clear()
            send(SafetyEvent.MediaFlushCompleted(recSession, encryptedFileId = "saved-1", error = null, elapsedMs = 2_000L))
            val wipeState = coordinator.snapshot.value.state as SafetyState.RemoteWipe
            assertTrue(wipeState.simulatedOnly)
            val wipeEffect = effects.filterIsInstance<SafetyEffect.ExecuteRemoteWipe>().single()
            assertTrue(wipeEffect.simulatedOnly)
        }
    }

    @Test
    fun `P2 SosActive preempting ALARM_AUDIO_STREAM includes 200ms audio settle delay`() = runTest {
        val h = TestHarness(this, initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true, sosAutoCallEnabled = true))
        with(h) {
            send(SafetyEvent.SmsAlarmFlash("+201001", subscriptionId = 2, elapsedMs = 1_000L))
            effects.clear()
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 2_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
            val startSos = effects.filterIsInstance<SafetyEffect.StartSosActive>().single()
            assertEquals(200L, startSos.audioSettleDelayMs)
        }
    }

    @Test
    fun `effect failure invokes onEffectFailure diagnostic callback without breaking subsequent effects`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val executed = mutableListOf<SafetyEffect>()
        val reported = mutableListOf<Pair<SafetyEffect, Throwable>>()
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect ->
                if (effect is SafetyEffect.PersistRuntimeState) {
                    throw IllegalStateException("disk_full_persist_error")
                }
                executed += effect
            },
            onEffectFailure = { effect, t -> reported += effect to t },
        )

        // UiArmChargerAlarm emits PersistRuntimeState (throws) + UpdateChargerAlarmMonitoring (must still run!)
        coordinator.dispatch(SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_000L))
        runCurrent()

        assertEquals(1, reported.size)
        assertTrue(reported.single().first is SafetyEffect.PersistRuntimeState)
        assertTrue(executed.any { it is SafetyEffect.UpdateChargerAlarmMonitoring && it.armed })
    }

    @Test
    fun `ChargerDisconnected while busy disarms chargerAlarmArmed without preempting active state`() = runTest {
        val h = TestHarness(this)
        with(h) {
            send(
                SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_000L),
                SafetyEvent.UiStartStealthRecord(elapsedMs = 2_000L),
            )
            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertTrue(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
            effects.clear()

            send(SafetyEvent.ChargerDisconnected(elapsedMs = 3_000L))

            assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
            assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
            assertTrue(effects.none { it is SafetyEffect.StartChargerAlarm })
            assertTrue(effects.any { it is SafetyEffect.UpdateChargerAlarmMonitoring && !it.armed })
            assertTrue(effects.any { it is SafetyEffect.PersistRuntimeState && !it.persisted.chargerAlarmArmed })
        }
    }

    @Test
    fun `SosActive starts with 0 notified contacts and updates only from matching SosDeliveryOutcomeUpdated`() = runTest {
        val h = TestHarness(
            this,
            initialConfig = SafetyCoordinatorConfig(isDirectFlavor = true, emergencyContactsCount = 2),
        )
        with(h) {
            send(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 1_000L))
            val initial = coordinator.snapshot.value.state as SafetyState.SosActive
            assertEquals("SosActive must not falsely claim contacts notified before send completes", 0, initial.notifiedContactsCount)
            assertEquals(0, initial.failedContactsCount)

            // Stale sessionId must be ignored.
            send(
                SafetyEvent.SosDeliveryOutcomeUpdated(
                    sessionId = "stale-session",
                    deliveredContactsCount = 2,
                    failedContactsCount = 0,
                    elapsedMs = 2_000L,
                ),
            )
            assertEquals(0, (coordinator.snapshot.value.state as SafetyState.SosActive).notifiedContactsCount)

            // Matching sessionId updates real delivered and failed counts.
            send(
                SafetyEvent.SosDeliveryOutcomeUpdated(
                    sessionId = initial.sessionId,
                    deliveredContactsCount = 1,
                    failedContactsCount = 1,
                    elapsedMs = 3_000L,
                ),
            )
            val updated = coordinator.snapshot.value.state as SafetyState.SosActive
            assertEquals(1, updated.notifiedContactsCount)
            assertEquals(1, updated.failedContactsCount)
        }
    }
}
