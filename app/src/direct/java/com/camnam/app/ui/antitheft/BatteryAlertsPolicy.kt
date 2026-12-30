package com.camnam.app.ui.antitheft

/**
 * Pure-Kotlin policy rules for `S09` Battery & Safe-Charging Alerts (`src/direct` only).
 * Zero `android.*` imports.
 */
object BatteryAlertsPolicy {
    const val MIN_THRESHOLD_PCT = 5
    const val MAX_THRESHOLD_PCT = 15
    const val DEFAULT_THRESHOLD_PCT = 10

    /**
     * Material 3 `Slider` `steps` counts interior discrete ticks strictly between
     * `MIN_THRESHOLD_PCT` (5) and `MAX_THRESHOLD_PCT` (15), yielding exact 1% steps
     * (`5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15`).
     */
    const val SLIDER_INTERIOR_STEPS = (MAX_THRESHOLD_PCT - MIN_THRESHOLD_PCT) - 1 // 9

    fun clampThresholdPct(value: Int): Int = value.coerceIn(MIN_THRESHOLD_PCT, MAX_THRESHOLD_PCT)

    fun isSafeChargingSwitchEnabled(lowBatteryAlertEnabled: Boolean): Boolean =
        lowBatteryAlertEnabled

    fun effectiveSafeChargingChecked(
        lowBatteryAlertEnabled: Boolean,
        safeChargingReassuranceEnabled: Boolean,
    ): Boolean = lowBatteryAlertEnabled && safeChargingReassuranceEnabled

    fun shouldShowZeroContactsWarning(
        contactsLoaded: Boolean,
        emergencyContactsCount: Int,
    ): Boolean = contactsLoaded && emergencyContactsCount == 0

    fun resolveLowBatteryLatch(
        coordinatorRevision: Long,
        coordinatorLatch: Boolean,
        persistedLatch: Boolean,
    ): Boolean = if (coordinatorRevision > 0L) coordinatorLatch else persistedLatch
}
