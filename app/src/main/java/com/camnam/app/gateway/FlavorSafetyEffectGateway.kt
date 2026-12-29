package com.camnam.app.gateway

import com.camnam.app.coordinator.SafetyEffect

/**
 * Flavor-isolated executor for direct-only [SafetyEffect] commands (SOS, SMS anti-theft,
 * Device Admin lock/overlay, intruder capture, and RemoteWipe).
 *
 * `src/main` depends strictly on this contract and never imports `com.camnam.app.direct.*`.
 */
interface FlavorSafetyEffectGateway {
    suspend fun execute(effect: SafetyEffect)
}
