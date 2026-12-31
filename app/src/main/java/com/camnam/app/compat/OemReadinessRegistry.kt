package com.camnam.app.compat

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import java.util.Locale

enum class OemFamily {
    SAMSUNG,
    XIAOMI,
    ONEPLUS_OPPO,
    REALME,
    MOTOROLA,
    GOOGLE_AOSP,
}

/**
 * Stable checklist identifiers mapped to localized EN/AR Readiness Shield cards in Phase 4.
 */
enum class OemCheckId {
    // Samsung One UI
    SAMSUNG_BATTERY_UNRESTRICTED,
    SAMSUNG_NEVER_AUTO_SLEEP,
    SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS,
    SAMSUNG_LOCK_IN_RECENTS,

    // Xiaomi / Redmi / Poco (HyperOS / MIUI)
    XIAOMI_AUTOSTART,
    XIAOMI_BATTERY_NO_RESTRICTIONS,
    XIAOMI_BACKGROUND_POPUPS,
    XIAOMI_DISABLE_POWER_DOUBLE_PRESS,
    XIAOMI_LOCK_IN_RECENTS,

    // OnePlus / Oppo (OxygenOS / ColorOS)
    OPLUS_ALLOW_BACKGROUND_ACTIVITY,
    OPLUS_ALLOW_AUTO_LAUNCH,
    OPLUS_DISABLE_PAUSE_UNUSED,
    OPLUS_DISABLE_POWER_DOUBLE_CLICK,
    OPLUS_LOCK_IN_RECENTS,

    // Realme UI
    REALME_BACKGROUND_AND_AUTOLAUNCH,
    REALME_DISABLE_PAUSE_UNUSED,
    REALME_DISABLE_POWER_DOUBLE_PRESS,
    REALME_LOCK_IN_RECENTS,

    // Motorola (My UX / Hello UI)
    MOTOROLA_BATTERY_UNRESTRICTED,
    MOTOROLA_DISABLE_POWER_DOUBLE_PRESS,
    MOTOROLA_DISABLE_MANAGE_UNUSED,

    // Google Pixel / Stock AOSP
    GOOGLE_BATTERY_UNRESTRICTED,
    GOOGLE_DISABLE_PAUSE_UNUSED,
    GOOGLE_DISABLE_QUICKLY_OPEN_CAMERA,
    GOOGLE_EMERGENCY_SOS_TIMING_NOTE,
}

/**
 * Describes a candidate OEM settings activity or action to deep-link before falling back
 * to `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`.
 */
data class OemIntentTarget(
    val action: String? = null,
    val packageName: String? = null,
    val className: String? = null,
) {
    fun toIntent(): Intent = Intent().apply {
        if (!action.isNullOrBlank()) {
            this.action = action
        }
        if (!packageName.isNullOrBlank() && !className.isNullOrBlank()) {
            component = ComponentName(packageName, className)
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

data class OemChecklistItem(
    val id: OemCheckId,
    val priority: Int,
    val directPowerTriggerOnly: Boolean = false,
    val directOverlayOnly: Boolean = false,
    val deepLinkCandidates: List<OemIntentTarget> = emptyList(),
)

data class OemReadinessProfile(
    val family: OemFamily,
    val skinId: String,
    val items: List<OemChecklistItem>,
) {
    /**
     * Filters checklist items according to flavor capabilities so Play builds never show
     * direct-only 4x Power trigger or background overlay instructions.
     */
    fun itemsForFlavor(
        supportsPowerTrigger: Boolean,
        supportsTrampoline: Boolean,
    ): List<OemChecklistItem> = items.filter { item ->
        (!item.directPowerTriggerOnly || supportsPowerTrigger) &&
            (!item.directOverlayOnly || supportsTrampoline)
    }
}

/**
 * Maps `Build.MANUFACTURER` to prioritized OEM persistence & hardware-button conflict
 * checklists per `docs/ARCHITECTURE.md §4.2`, resolving deep-link intents safely with
 * fallback to standard App Info (`ACTION_APPLICATION_DETAILS_SETTINGS`).
 */
object OemReadinessRegistry {

    fun resolveFamily(manufacturer: String = Build.MANUFACTURER): OemFamily {
        val normalized = manufacturer.trim().lowercase(Locale.ROOT)
        return when {
            normalized == "samsung" -> OemFamily.SAMSUNG
            normalized == "xiaomi" || normalized == "redmi" || normalized == "poco" -> OemFamily.XIAOMI
            normalized == "oneplus" || normalized == "oppo" -> OemFamily.ONEPLUS_OPPO
            normalized == "realme" -> OemFamily.REALME
            normalized == "motorola" -> OemFamily.MOTOROLA
            else -> OemFamily.GOOGLE_AOSP
        }
    }

    fun profileForFamily(family: OemFamily): OemReadinessProfile =
        when (family) {
            OemFamily.SAMSUNG -> samsungProfile()
            OemFamily.XIAOMI -> xiaomiProfile()
            OemFamily.ONEPLUS_OPPO -> onePlusOppoProfile()
            OemFamily.REALME -> realmeProfile()
            OemFamily.MOTOROLA -> motorolaProfile()
            OemFamily.GOOGLE_AOSP -> googleAospProfile()
        }

    fun resolveProfile(manufacturer: String = Build.MANUFACTURER): OemReadinessProfile =
        profileForFamily(resolveFamily(manufacturer))

    /**
     * Returns all OEM deep-link candidate intents in priority order followed by App Info fallback,
     * allowing callers to attempt `startActivity` sequentially without Android 11–16 Package
     * Visibility (`resolveActivity`) filtering out working exported OEM activities.
     */
    fun candidateIntents(
        context: Context,
        item: OemChecklistItem,
    ): List<Intent> = buildList {
        item.deepLinkCandidates.forEach { add(it.toIntent()) }
        add(CompatLayer.createAppDetailsIntent(context.packageName))
    }

    /**
     * Picks the first resolvable exported, unguarded OEM settings activity from
     * [item.deepLinkCandidates], falling back gracefully to App Info.
     */
    fun resolveBestIntent(
        context: Context,
        item: OemChecklistItem,
    ): Intent {
        val pm = context.packageManager
        for (candidate in item.deepLinkCandidates) {
            val intent = candidate.toIntent()
            val resolved = runCatching { pm.resolveActivity(intent, 0) }.getOrNull()
            val info = resolved?.activityInfo
            if (info != null && info.exported && info.permission == null) {
                return intent
            }
        }
        return CompatLayer.createAppDetailsIntent(context.packageName)
    }

    private fun samsungProfile() = OemReadinessProfile(
        family = OemFamily.SAMSUNG,
        skinId = "one_ui",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.SAMSUNG_BATTERY_UNRESTRICTED,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.SAMSUNG_NEVER_AUTO_SLEEP,
                priority = 2,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.samsung.android.lool",
                        className = "com.samsung.android.sm.battery.ui.BatteryActivity",
                    ),
                    OemIntentTarget(
                        packageName = "com.samsung.android.sm_cn",
                        className = "com.samsung.android.sm.battery.ui.BatteryActivity",
                    ),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS,
                priority = 3,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.SAMSUNG_LOCK_IN_RECENTS,
                priority = 4,
            ),
        ),
    )

    private fun xiaomiProfile() = OemReadinessProfile(
        family = OemFamily.XIAOMI,
        skinId = "hyperos_miui",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.XIAOMI_AUTOSTART,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.miui.securitycenter",
                        className = "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    ),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.XIAOMI_BATTERY_NO_RESTRICTIONS,
                priority = 2,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.miui.powerkeeper",
                        className = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                    ),
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.XIAOMI_BACKGROUND_POPUPS,
                priority = 3,
                directOverlayOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.miui.securitycenter",
                        className = "com.miui.permcenter.permissions.PermissionsEditorActivity",
                    ),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.XIAOMI_DISABLE_POWER_DOUBLE_PRESS,
                priority = 4,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.XIAOMI_LOCK_IN_RECENTS,
                priority = 5,
            ),
        ),
    )

    private fun onePlusOppoProfile() = OemReadinessProfile(
        family = OemFamily.ONEPLUS_OPPO,
        skinId = "oxygenos_coloros",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.OPLUS_ALLOW_BACKGROUND_ACTIVITY,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.OPLUS_ALLOW_AUTO_LAUNCH,
                priority = 2,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.oplus.battery",
                        className = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                    ),
                    OemIntentTarget(
                        packageName = "com.coloros.safecenter",
                        className = "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    ),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.OPLUS_DISABLE_PAUSE_UNUSED,
                priority = 3,
            ),
            OemChecklistItem(
                id = OemCheckId.OPLUS_DISABLE_POWER_DOUBLE_CLICK,
                priority = 4,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.OPLUS_LOCK_IN_RECENTS,
                priority = 5,
            ),
        ),
    )

    private fun realmeProfile() = OemReadinessProfile(
        family = OemFamily.REALME,
        skinId = "realme_ui",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.REALME_BACKGROUND_AND_AUTOLAUNCH,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(
                        packageName = "com.oplus.battery",
                        className = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                    ),
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.REALME_DISABLE_PAUSE_UNUSED,
                priority = 2,
            ),
            OemChecklistItem(
                id = OemCheckId.REALME_DISABLE_POWER_DOUBLE_PRESS,
                priority = 3,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.REALME_LOCK_IN_RECENTS,
                priority = 4,
            ),
        ),
    )

    private fun motorolaProfile() = OemReadinessProfile(
        family = OemFamily.MOTOROLA,
        skinId = "my_ux_hello_ui",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.MOTOROLA_BATTERY_UNRESTRICTED,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.MOTOROLA_DISABLE_POWER_DOUBLE_PRESS,
                priority = 2,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.MOTOROLA_DISABLE_MANAGE_UNUSED,
                priority = 3,
            ),
        ),
    )

    private fun googleAospProfile() = OemReadinessProfile(
        family = OemFamily.GOOGLE_AOSP,
        skinId = "pixel_aosp",
        items = listOf(
            OemChecklistItem(
                id = OemCheckId.GOOGLE_BATTERY_UNRESTRICTED,
                priority = 1,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.GOOGLE_DISABLE_PAUSE_UNUSED,
                priority = 2,
            ),
            OemChecklistItem(
                id = OemCheckId.GOOGLE_DISABLE_QUICKLY_OPEN_CAMERA,
                priority = 3,
                directPowerTriggerOnly = true,
                deepLinkCandidates = listOf(
                    OemIntentTarget(action = Settings.ACTION_SETTINGS),
                ),
            ),
            OemChecklistItem(
                id = OemCheckId.GOOGLE_EMERGENCY_SOS_TIMING_NOTE,
                priority = 4,
                directPowerTriggerOnly = true,
            ),
        ),
    )
}
