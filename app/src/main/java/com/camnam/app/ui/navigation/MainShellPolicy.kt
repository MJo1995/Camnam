package com.camnam.app.ui.navigation

import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetySnapshot
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus

/**
 * Pure-Kotlin top-level tab identifiers (zero `android.*` imports).
 */
enum class MainNavTabId {
    RECORD,
    VAULT,
    SOS,
    TIMER,
    PROTECT,
}

/**
 * Traffic-light status rendered in the global Top App Bar Readiness Shield pill.
 */
enum class ReadinessBadgeLevel {
    READY,
    WARNING,
    ERROR,
}

/**
 * Non-idle, non-silent active `SafetyState` banner model mapped per `docs/UI_UX_SPEC.md §5.1`.
 */
sealed interface ActiveSafetyBanner {
    data object FlushingMedia : ActiveSafetyBanner
    data class StealthRecord(val startedAtElapsedMs: Long) : ActiveSafetyBanner
    data class SosCountdown(val remainingSeconds: Int) : ActiveSafetyBanner
    data class SosActive(val notifiedContactsCount: Int) : ActiveSafetyBanner
    data object SafetyTimerAlarm : ActiveSafetyBanner
    data object AntiTheftAlarmFlash : ActiveSafetyBanner
    data object AntiTheftLockMessage : ActiveSafetyBanner
    data object AntiTheftCallbackCall : ActiveSafetyBanner
    data object ChargerAlarm : ActiveSafetyBanner
    data object ManualSiren : ActiveSafetyBanner
    data class RemoteWipe(val simulatedOnly: Boolean) : ActiveSafetyBanner
}

/**
 * Non-exclusive parallel `SafetyTimerStatus` banner model mapped per `docs/UI_UX_SPEC.md §5.2`.
 */
sealed interface ParallelTimerBanner {
    data class Armed(val mainDeadlineEpochMs: Long) : ParallelTimerBanner
    data class GracePeriod(val graceDeadlineEpochMs: Long) : ParallelTimerBanner
}

/**
 * Typed health-notice banner model mapping internal `SafetyCoordinator.NOTICE_*` codes
 * to localized EN/AR strings (only unknown technical detail strings receive LTR isolation).
 */
sealed interface HealthNoticeBanner {
    data object BatteryEmergency3Pct : HealthNoticeBanner
    data object LowStorageCutoff : HealthNoticeBanner
    data object StaleSafetyTimerMissed : HealthNoticeBanner
    data object RecordingPreconditionsFailed : HealthNoticeBanner
    data class GenericDetail(val rawDetail: String) : HealthNoticeBanner
    data class DiagnosticAlert(val tag: String, val exceptionClass: String) : HealthNoticeBanner
}

/**
 * Immutable combined banner state pinned above `MainShell` routes.
 */
data class GlobalBannersState(
    val showSimulationBanner: Boolean = false,
    val safetyBanner: ActiveSafetyBanner? = null,
    val timerBanner: ParallelTimerBanner? = null,
    val healthNotice: HealthNoticeBanner? = null,
)

/**
 * Pure-Kotlin navigation & global-banner policy rules for `MainShell` (zero `android.*` imports).
 */
object MainShellPolicy {

    /**
     * Resolves the 4 top-level tabs for the active product flavor:
     * - `direct`: Record (`S04`), Vault (`S05`), SOS (`S06`), Protect (`S08`)
     * - `play`:   Record (`S04`), Vault (`S05`), Timer (`S07`), Protect (`S08`)
     */
    fun resolveTopLevelTabIds(isDirectFlavor: Boolean): List<MainNavTabId> =
        if (isDirectFlavor) {
            listOf(
                MainNavTabId.RECORD,
                MainNavTabId.VAULT,
                MainNavTabId.SOS,
                MainNavTabId.PROTECT,
            )
        } else {
            listOf(
                MainNavTabId.RECORD,
                MainNavTabId.VAULT,
                MainNavTabId.TIMER,
                MainNavTabId.PROTECT,
            )
        }

    /**
     * First-launch start-destination gate (`docs/UI_UX_SPEC.md §2.1`):
     * `Onboarding` -> `VaultPinSetup` (if onboarding done but PIN unset) -> `RecordDashboard`.
     */
    fun resolveStartDestination(
        onboardingCompleted: Boolean,
        hasVaultPin: Boolean,
    ): CamNamRoute = when {
        !onboardingCompleted -> CamNamRoute.Onboarding
        !hasVaultPin -> CamNamRoute.VaultPinSetup(isChangeFlow = false)
        else -> CamNamRoute.RecordDashboard
    }

    /**
     * Maps raw `SafetyCoordinator` health notice codes to typed UI models for EN/AR rendering.
     */
    fun parseHealthNotice(rawNotice: String?): HealthNoticeBanner? {
        val trimmed = rawNotice?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when (trimmed) {
            SafetyCoordinator.NOTICE_BATTERY_EMERGENCY_3PCT -> HealthNoticeBanner.BatteryEmergency3Pct
            SafetyCoordinator.NOTICE_LOW_STORAGE_CUTOFF -> HealthNoticeBanner.LowStorageCutoff
            SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED -> HealthNoticeBanner.StaleSafetyTimerMissed
            SafetyCoordinator.NOTICE_RECORDING_PRECONDITIONS_FAILED ->
                HealthNoticeBanner.RecordingPreconditionsFailed
            else -> HealthNoticeBanner.GenericDetail(trimmed)
        }
    }

    /**
     * Deterministically maps [SafetySnapshot] (plus persisted Safe Simulation flag prior to
     * initial coordinator reconciliation at `revision == 0`) to global pinned banner state.
     */
    fun evaluateGlobalBanners(
        snapshot: SafetySnapshot,
        persistedSimulationEnabled: Boolean,
    ): GlobalBannersState {
        val showSim = if (snapshot.revision == 0L) {
            persistedSimulationEnabled
        } else {
            snapshot.telemetry.safeSimulationEnabled
        }
        val safetyBanner = when (val state = snapshot.state) {
            SafetyState.Idle,
            is SafetyState.IntruderCapture, // Strictly silent transient capture (§5.1)
            -> null

            is SafetyState.FlushingMedia -> ActiveSafetyBanner.FlushingMedia
            is SafetyState.StealthRecord -> ActiveSafetyBanner.StealthRecord(
                startedAtElapsedMs = state.startedAtElapsedMs,
            )
            is SafetyState.SosCountdown -> ActiveSafetyBanner.SosCountdown(
                remainingSeconds = state.remainingSeconds,
            )
            is SafetyState.SosActive -> ActiveSafetyBanner.SosActive(
                notifiedContactsCount = state.notifiedContactsCount,
            )
            is SafetyState.SafetyTimerAlarm -> ActiveSafetyBanner.SafetyTimerAlarm
            is SafetyState.AntiTheftAlarmFlash -> ActiveSafetyBanner.AntiTheftAlarmFlash
            is SafetyState.AntiTheftLockMessage -> ActiveSafetyBanner.AntiTheftLockMessage
            is SafetyState.AntiTheftCallbackCall -> ActiveSafetyBanner.AntiTheftCallbackCall
            is SafetyState.ChargerAlarm -> ActiveSafetyBanner.ChargerAlarm
            is SafetyState.ManualSiren -> ActiveSafetyBanner.ManualSiren
            is SafetyState.RemoteWipe -> ActiveSafetyBanner.RemoteWipe(
                simulatedOnly = state.simulatedOnly,
            )
        }
        val timerBanner = when (val timer = snapshot.telemetry.safetyTimer) {
            SafetyTimerStatus.Inactive -> null
            is SafetyTimerStatus.Armed -> ParallelTimerBanner.Armed(
                mainDeadlineEpochMs = timer.mainDeadlineEpochMs,
            )
            is SafetyTimerStatus.GracePeriod -> ParallelTimerBanner.GracePeriod(
                graceDeadlineEpochMs = timer.graceDeadlineEpochMs,
            )
        }
        return GlobalBannersState(
            showSimulationBanner = showSim,
            safetyBanner = safetyBanner,
            timerBanner = timerBanner,
            healthNotice = parseHealthNotice(snapshot.telemetry.activeHealthNotice),
        )
    }

    /**
     * Formats elapsed milliseconds as `HH:MM:SS` using ASCII digits for LTR `tnum` display.
     */
    fun formatElapsedDuration(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs.coerceAtLeast(0L)) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    /**
     * Formats countdown milliseconds (rounded up to whole seconds) as `MM:SS`.
     */
    fun formatCountdownMmSs(remainingMs: Long): String {
        val clamped = remainingMs.coerceAtLeast(0L)
        val totalSeconds = if (clamped == 0L) 0L else (clamped + 999L) / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
    }

    /**
     * Formats remaining duration rounded up to whole minutes (minimum 0).
     */
    fun formatRemainingMinutesCeil(remainingMs: Long): Int {
        val clamped = remainingMs.coerceAtLeast(0L)
        if (clamped == 0L) return 0
        return ((clamped + 59_999L) / 60_000L).toInt()
    }
}
