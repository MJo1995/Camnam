package com.camnam.app.ui.navigation

import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.coordinator.TelemetryState
import com.camnam.app.coordinator.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainShellPolicyTest {

    @Test
    fun `resolveTopLevelTabIds swaps Tab 3 between SOS (direct) and Timer (play)`() {
        assertEquals(
            listOf(
                MainNavTabId.RECORD,
                MainNavTabId.VAULT,
                MainNavTabId.SOS,
                MainNavTabId.PROTECT,
            ),
            MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = true),
        )
        assertEquals(
            listOf(
                MainNavTabId.RECORD,
                MainNavTabId.VAULT,
                MainNavTabId.TIMER,
                MainNavTabId.PROTECT,
            ),
            MainShellPolicy.resolveTopLevelTabIds(isDirectFlavor = false),
        )
    }

    @Test
    fun `resolveStartDestination enforces onboarding then Vault PIN gate`() {
        assertEquals(
            CamNamRoute.Onboarding,
            MainShellPolicy.resolveStartDestination(onboardingCompleted = false, hasVaultPin = false),
        )
        assertEquals(
            CamNamRoute.Onboarding,
            MainShellPolicy.resolveStartDestination(onboardingCompleted = false, hasVaultPin = true),
        )
        assertEquals(
            CamNamRoute.VaultPinSetup(isChangeFlow = false),
            MainShellPolicy.resolveStartDestination(onboardingCompleted = true, hasVaultPin = false),
        )
        assertEquals(
            CamNamRoute.RecordDashboard,
            MainShellPolicy.resolveStartDestination(onboardingCompleted = true, hasVaultPin = true),
        )
    }

    @Test
    fun `evaluateGlobalBanners honors cold-start persisted simulation flag before revision 1`() {
        val coldStart = MainShellPolicy.evaluateGlobalBanners(
            snapshot = SafetySnapshot(revision = 0L, telemetry = TelemetryState(safeSimulationEnabled = false)),
            persistedSimulationEnabled = true,
        )
        assertTrue(coldStart.showSimulationBanner)
        assertNull(coldStart.safetyBanner)

        val liveDisabled = MainShellPolicy.evaluateGlobalBanners(
            snapshot = SafetySnapshot(revision = 2L, telemetry = TelemetryState(safeSimulationEnabled = false)),
            persistedSimulationEnabled = true,
        )
        assertFalse(liveDisabled.showSimulationBanner)

        val liveEnabled = MainShellPolicy.evaluateGlobalBanners(
            snapshot = SafetySnapshot(revision = 3L, telemetry = TelemetryState(safeSimulationEnabled = true)),
            persistedSimulationEnabled = false,
        )
        assertTrue(liveEnabled.showSimulationBanner)
    }

    @Test
    fun `evaluateGlobalBanners maps every SafetyState accurately and hides IntruderCapture`() {
        assertNull(
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(state = SafetyState.Idle, revision = 1L),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertNull(
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.IntruderCapture(failedAttemptCount = 3, startedAtElapsedMs = 100L),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.FlushingMedia,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.FlushingMedia(
                        sessionId = "s1",
                        reason = com.camnam.app.coordinator.FlushReason.USER_STOP,
                        discardStaging = false,
                        postFlushAction = com.camnam.app.coordinator.PostFlushAction.ReturnToIdle,
                        previousLeases = emptySet(),
                    ),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.StealthRecord(startedAtElapsedMs = 5_000L),
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.StealthRecord(
                        sessionId = "rec1",
                        startedAtElapsedMs = 5_000L,
                        lensFacing = CameraLens.BACK,
                        audioEnabled = true,
                        torchEnabled = false,
                        source = TriggerSource.UI_TAP,
                    ),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.SosCountdown(remainingSeconds = 4),
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.SosCountdown(
                        sessionId = "sos1",
                        remainingSeconds = 4,
                        totalSeconds = 5,
                        source = TriggerSource.UI_TAP,
                    ),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.SosActive(notifiedContactsCount = 3),
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.SosActive(
                        sessionId = "sos1",
                        startedAtElapsedMs = 9_000L,
                        source = TriggerSource.UI_TAP,
                        autoCallPlaced = true,
                        notifiedContactsCount = 3,
                    ),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.SafetyTimerAlarm,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.SafetyTimerAlarm(startedAtElapsedMs = 1L, dndOverridden = false),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.AntiTheftAlarmFlash,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.AntiTheftAlarmFlash("+2010", 1, 1L, true),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.AntiTheftLockMessage,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.AntiTheftLockMessage("+2010", 1, "+2011", true),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.AntiTheftCallbackCall,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.AntiTheftCallbackCall("+2010", 1, 1L),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.ChargerAlarm,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.ChargerAlarm(triggeredAtElapsedMs = 1L, dndOverridden = false),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.ManualSiren,
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.ManualSiren(1L, torchEnabled = true, dndOverridden = false),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
        assertEquals(
            ActiveSafetyBanner.RemoteWipe(simulatedOnly = true),
            MainShellPolicy.evaluateGlobalBanners(
                snapshot = SafetySnapshot(
                    state = SafetyState.RemoteWipe("+2010", 1, simulatedOnly = true, startedAtElapsedMs = 1L),
                    revision = 1L,
                ),
                persistedSimulationEnabled = false,
            ).safetyBanner,
        )
    }

    @Test
    fun `evaluateGlobalBanners maps parallel SafetyTimer and typed healthNotice independently`() {
        val armed = MainShellPolicy.evaluateGlobalBanners(
            snapshot = SafetySnapshot(
                state = SafetyState.StealthRecord("r1", 10L, CameraLens.BACK, true, false, TriggerSource.UI_TAP),
                telemetry = TelemetryState(
                    safetyTimer = SafetyTimerStatus.Armed(mainDeadlineEpochMs = 120_000L, graceDurationMs = 60_000L),
                    activeHealthNotice = com.camnam.app.coordinator.SafetyCoordinator.NOTICE_BATTERY_EMERGENCY_3PCT,
                ),
                revision = 4L,
            ),
            persistedSimulationEnabled = false,
        )
        assertTrue(armed.safetyBanner is ActiveSafetyBanner.StealthRecord)
        assertEquals(ParallelTimerBanner.Armed(120_000L), armed.timerBanner)
        assertEquals(HealthNoticeBanner.BatteryEmergency3Pct, armed.healthNotice)

        val grace = MainShellPolicy.evaluateGlobalBanners(
            snapshot = SafetySnapshot(
                telemetry = TelemetryState(
                    safetyTimer = SafetyTimerStatus.GracePeriod(graceDeadlineEpochMs = 45_000L),
                    activeHealthNotice = "   ",
                ),
                revision = 5L,
            ),
            persistedSimulationEnabled = false,
        )
        assertEquals(ParallelTimerBanner.GracePeriod(45_000L), grace.timerBanner)
        assertNull(grace.healthNotice)

        assertEquals(
            HealthNoticeBanner.LowStorageCutoff,
            MainShellPolicy.parseHealthNotice(com.camnam.app.coordinator.SafetyCoordinator.NOTICE_LOW_STORAGE_CUTOFF),
        )
        assertEquals(
            HealthNoticeBanner.StaleSafetyTimerMissed,
            MainShellPolicy.parseHealthNotice(com.camnam.app.coordinator.SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED),
        )
        assertEquals(
            HealthNoticeBanner.RecordingPreconditionsFailed,
            MainShellPolicy.parseHealthNotice(com.camnam.app.coordinator.SafetyCoordinator.NOTICE_RECORDING_PRECONDITIONS_FAILED),
        )
        assertEquals(
            HealthNoticeBanner.GenericDetail("RecordingService: blocked"),
            MainShellPolicy.parseHealthNotice("RecordingService: blocked"),
        )
    }

    @Test
    fun `duration and countdown formatters clamp negative values and output ASCII digits`() {
        assertEquals("00:00:00", MainShellPolicy.formatElapsedDuration(-500L))
        assertEquals("01:02:05", MainShellPolicy.formatElapsedDuration(3_725_999L))
        assertEquals("00:00", MainShellPolicy.formatCountdownMmSs(-10L))
        assertEquals("00:01", MainShellPolicy.formatCountdownMmSs(1L))
        assertEquals("01:30", MainShellPolicy.formatCountdownMmSs(89_100L))
        assertEquals(0, MainShellPolicy.formatRemainingMinutesCeil(0L))
        assertEquals(1, MainShellPolicy.formatRemainingMinutesCeil(1_000L))
        assertEquals(2, MainShellPolicy.formatRemainingMinutesCeil(60_001L))
    }
}
