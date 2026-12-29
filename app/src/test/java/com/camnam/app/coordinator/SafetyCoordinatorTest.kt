package com.camnam.app.coordinator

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
    ) {
        var config: SafetyCoordinatorConfig = initialConfig
        var wallClock: Long = initialWallClockMs
        val recents = FakeRecentsController()
        val effects = mutableListOf<SafetyEffect>()
        private val dispatcher = StandardTestDispatcher(testScope.testScheduler)

        val coordinator = SafetyCoordinator(
            scope = testScope.backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { config },
            recentsVisibilityController = recents,
            effectExecutor = SafetyEffectExecutor { effect -> effects += effect },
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

            // Manual re-trigger 5s later MUST be dropped by 60s cooldown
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
    fun `ProcessRestartReconcile escalates timer under 30m overdue and restores Recents first`() = runTest {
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

            // Recents was restored to false on startup before SosActive hid it
            assertEquals(false, recents.history.first())
            // Escalated immediately to SosActive in direct flavor
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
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
            assertFalse(recents.currentExcluded)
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
    fun `PowerButton4x toggles StealthRecord and respects 3s debounce and 60s cooldown in SOS mode`() = runTest {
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

            // Switch 4x Power to SOS and verify cooldown enforcement
            config = config.copy(powerButtonAction = PowerButtonAction.SOS)
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 20_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)

            send(SafetyEvent.UiCancelSosCountdown(elapsedMs = 21_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Within 3s local debounce -> dropped
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 22_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // Past 3s but within 60s global SOS cooldown -> dropped
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 50_000L))
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

            // At 60s after initial trigger -> allowed
            send(SafetyEvent.PowerButton4xTriggered(elapsedMs = 80_000L))
            assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)
        }
    }
}
