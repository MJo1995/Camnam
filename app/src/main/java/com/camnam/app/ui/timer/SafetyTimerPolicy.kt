package com.camnam.app.ui.timer

import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import java.util.Locale

sealed interface SafetyTimerUiMode {
    data object Inactive : SafetyTimerUiMode
    data class Armed(
        val mainDeadlineEpochMs: Long,
        val graceDurationMs: Long,
    ) : SafetyTimerUiMode
    data class GracePeriod(
        val graceDeadlineEpochMs: Long,
        val graceDurationMs: Long,
    ) : SafetyTimerUiMode
    data class AlarmActive(
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean,
    ) : SafetyTimerUiMode
}

/**
 * Pure-Kotlin policy helpers for `S07` Automatic Safety Timer (`docs/UI_UX_SPEC.md §3 S07`,
 * zero `android.*` imports). Shared cleanly across `direct` and `play` flavors.
 */
object SafetyTimerPolicy {

    const val MIN_DURATION_MINUTES = 5
    const val MAX_DURATION_MINUTES = 720 // 12 hours
    const val DEFAULT_DURATION_MINUTES = 30

    val QUICK_DURATION_PRESETS_MIN: List<Int> = listOf(15, 30, 60, 120)
    val GRACE_OPTIONS_MIN: List<Int> = listOf(1, 2, 5)
    const val DEFAULT_GRACE_MINUTES = 2

    const val EXTENSION_MINUTES = 15
    const val EXTENSION_MS = EXTENSION_MINUTES * 60_000L

    private const val MINUTES_PER_HOUR = 60
    private const val MS_PER_MINUTE = 60_000L
    private const val SECONDS_PER_HOUR = 3_600L

    fun clampDurationMinutes(minutes: Int): Int =
        minutes.coerceIn(MIN_DURATION_MINUTES, MAX_DURATION_MINUTES)

    fun adjustHours(currentMinutes: Int, deltaHours: Int): Int =
        clampDurationMinutes(currentMinutes + deltaHours * MINUTES_PER_HOUR)

    fun adjustMinutes(currentMinutes: Int, deltaMinutes: Int): Int =
        clampDurationMinutes(currentMinutes + deltaMinutes)

    fun clampGraceMinutes(minutes: Int): Int =
        if (minutes in GRACE_OPTIONS_MIN) minutes else DEFAULT_GRACE_MINUTES

    fun durationMinutesToMs(minutes: Int): Long =
        clampDurationMinutes(minutes) * MS_PER_MINUTE

    fun graceMinutesToMs(minutes: Int): Long =
        clampGraceMinutes(minutes) * MS_PER_MINUTE

    fun hoursPart(totalMinutes: Int): Int = clampDurationMinutes(totalMinutes) / MINUTES_PER_HOUR

    fun minutesPart(totalMinutes: Int): Int = clampDurationMinutes(totalMinutes) % MINUTES_PER_HOUR

    fun resolveMode(
        safetyState: SafetyState,
        timerStatus: SafetyTimerStatus,
    ): SafetyTimerUiMode {
        if (safetyState is SafetyState.SafetyTimerAlarm) {
            return SafetyTimerUiMode.AlarmActive(
                startedAtElapsedMs = safetyState.startedAtElapsedMs,
                dndOverridden = safetyState.dndOverridden,
            )
        }
        return when (timerStatus) {
            SafetyTimerStatus.Inactive -> SafetyTimerUiMode.Inactive
            is SafetyTimerStatus.Armed -> SafetyTimerUiMode.Armed(
                mainDeadlineEpochMs = timerStatus.mainDeadlineEpochMs,
                graceDurationMs = timerStatus.graceDurationMs,
            )
            is SafetyTimerStatus.GracePeriod -> SafetyTimerUiMode.GracePeriod(
                graceDeadlineEpochMs = timerStatus.graceDeadlineEpochMs,
                graceDurationMs = timerStatus.graceDurationMs,
            )
        }
    }

    /**
     * In `direct`, arming with 0 emergency contacts displays a warning dialog before arming.
     * In `play`, emergency contacts do not exist — never warn.
     */
    fun shouldWarnMissingContacts(
        isDirectFlavor: Boolean,
        emergencyContactsCount: Int,
    ): Boolean = isDirectFlavor && emergencyContactsCount == 0

    fun isStaleTimerNoticeActive(rawHealthNotice: String?): Boolean =
        rawHealthNotice?.trim() == SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED

    /**
     * Formats remaining milliseconds rounded up to whole seconds using ASCII digits:
     * `HH:MM:SS` when `>= 1 hour`, otherwise `MM:SS`.
     */
    fun formatRemainingDuration(remainingMs: Long): String {
        val clamped = remainingMs.coerceAtLeast(0L)
        val totalSeconds = if (clamped == 0L) 0L else (clamped + 999L) / 1_000L
        return if (totalSeconds >= SECONDS_PER_HOUR) {
            val hours = totalSeconds / SECONDS_PER_HOUR
            val minutes = (totalSeconds % SECONDS_PER_HOUR) / 60L
            val seconds = totalSeconds % 60L
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
