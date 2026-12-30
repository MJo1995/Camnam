package com.camnam.app.ui.navigation

import kotlinx.serialization.Serializable

/**
 * Shared type-safe Kotlin Serialization navigation routes available in both `direct` and `play`.
 * Flavor-exclusive routes (`SosDashboard`, `SosCountdown`, `SosActive`, `BatteryAlerts`) live
 * strictly in `src/direct` and plug in via [FlavorNavContributor].
 */
sealed interface CamNamRoute {
    @Serializable
    data object Onboarding : CamNamRoute

    @Serializable
    data class LicenseActivation(val fromSettings: Boolean = false) : CamNamRoute

    @Serializable
    data class VaultPinSetup(val isChangeFlow: Boolean = false) : CamNamRoute

    @Serializable
    data object RecordDashboard : CamNamRoute

    @Serializable
    data object Vault : CamNamRoute

    @Serializable
    data class VaultPlayer(val fileId: String) : CamNamRoute

    @Serializable
    data object SafetyTimer : CamNamRoute

    @Serializable
    data object AntiTheftCenter : CamNamRoute

    @Serializable
    data object ReadinessShield : CamNamRoute

    @Serializable
    data object SafeSimulation : CamNamRoute

    @Serializable
    data object Settings : CamNamRoute
}
