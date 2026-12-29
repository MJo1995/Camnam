package com.camnam.app.coordinator

/**
 * Pure-Kotlin contract controlling Android Recents task visibility (`setExcludeFromRecents`).
 * Triggered directly by `SafetyCoordinator` on every state transition so Recents visibility
 * never depends on an open Activity.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §3.4`.
 */
interface RecentsVisibilityController {
    fun setExcludedFromRecents(excluded: Boolean)

    fun hideFromRecents() = setExcludedFromRecents(true)

    fun restoreVisible() = setExcludedFromRecents(false)
}
