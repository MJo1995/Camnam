package com.camnam.app.coordinator

/**
 * Strict hardware preemption priority ranks (lower rank dominates higher rank).
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.1`.
 */
enum class ModePriority(val rank: Int) {
    P1_WIPE_OR_SAFE_STOP(1),
    P2_SOS(2),
    P3_ANTI_THEFT(3),
    P4_STEALTH_RECORD(4),
    P5_STANDALONE(5),
    IDLE(99),
    ;

    fun dominates(other: ModePriority): Boolean = rank < other.rank

    fun dominatesOrEquals(other: ModePriority): Boolean = rank <= other.rank
}
