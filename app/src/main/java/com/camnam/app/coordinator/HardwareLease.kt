package com.camnam.app.coordinator

/**
 * Exclusive hardware resources arbitrated strictly by `SafetyCoordinator`.
 * Canonical source: `docs/STATE_AND_INTERACTIONS.md §1.1`.
 */
enum class HardwareLease {
    CAMERA_BACK,
    CAMERA_FRONT,
    MICROPHONE,
    CAMERA2_TORCH,
    STANDALONE_TORCH,
    ALARM_AUDIO_STREAM,
    TELEPHONY_VOICE_CALL,
}
