package com.camnam.app.coordinator

/**
 * Canonical origin of a safety trigger or system event.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.1`.
 */
enum class TriggerSource {
    UI_TAP,
    POWER_BUTTON_4X,
    HOME_WIDGET,
    QS_TILE,
    INCOMING_SMS,
    SAFETY_TIMER,
    DEVICE_ADMIN_AUTH_FAIL,
    SIM_CHANGE,
    CHARGER_UNPLUG,
    BATTERY_MONITOR,
    STORAGE_MONITOR,
    PROCESS_RECOVERY,
}
