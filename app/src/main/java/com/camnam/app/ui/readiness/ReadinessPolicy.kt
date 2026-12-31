package com.camnam.app.ui.readiness

import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.OemCheckId
import com.camnam.app.compat.OemChecklistItem
import com.camnam.app.compat.OemFamily
import com.camnam.app.compat.OemReadinessRegistry
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.navigation.ReadinessBadgeLevel

/**
 * Per-item traffic-light status rendered in `S10` Readiness Shield.
 */
enum class ReadinessCheckStatus {
    READY,
    WARNING,
    BLOCKER,
}

/**
 * Two-step Location permission state (`direct` only):
 * foreground (`FINE` + `COARSE`) must always be granted before requesting `ACCESS_BACKGROUND_LOCATION`.
 */
enum class LocationPermissionStep {
    NEEDS_FOREGROUND,
    NEEDS_BACKGROUND,
    GRANTED,
}

/**
 * Stable identifiers for Group 1 (Runtime Permissions) and Group 2 (Security & Special OS Access).
 */
enum class ReadinessCheckId {
    // Group 1 — Runtime Permissions
    CAMERA,
    MICROPHONE,
    NOTIFICATIONS,
    LOCATION,
    SMS,
    PHONE_CALL,

    // Group 2 — Security & Special OS Access
    SECURE_LOCK_SCREEN,
    EXACT_ALARMS,
    DND_OVERRIDE,
    DEVICE_ADMIN,
    DISPLAY_OVER_OTHER_APPS,
    FULL_SCREEN_INTENT,
}

data class ReadinessCheckItem(
    val id: ReadinessCheckId,
    val status: ReadinessCheckStatus,
    val locationStep: LocationPermissionStep? = null,
)

data class ReadinessOemStepItem(
    val item: OemChecklistItem,
    val confirmed: Boolean,
)

/**
 * Pure-Kotlin snapshot of current OS permissions, special-access grants, and device identity.
 * Restricted `direct`-only flags are short-circuited to `false` by `ReadinessEnvironmentProvider`
 * in the `play` flavor.
 */
data class ReadinessEnvironmentSnapshot(
    val sdkInt: Int,
    val androidVersionRelease: String = "",
    val manufacturer: String = "",
    val detectedOemFamily: OemFamily = OemFamily.GOOGLE_AOSP,
    // Group 1 — Shared runtime permissions
    val hasCameraPermission: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val hasPostNotificationsPermission: Boolean = false,
    // Group 1 — Direct-only runtime permissions
    val hasFineLocationPermission: Boolean = false,
    val hasBackgroundLocationPermission: Boolean = false,
    val hasSendSmsPermission: Boolean = false,
    val hasReceiveSmsPermission: Boolean = false,
    val hasCallPhonePermission: Boolean = false,
    val hasReadPhoneStatePermission: Boolean = false,
    // Group 2 — Shared security & special OS access
    val isDeviceSecure: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val hasDndPolicyAccess: Boolean = false,
    // Group 2 — Direct-only special OS access
    val isDeviceAdminActive: Boolean = false,
    val canDrawOverlays: Boolean = false,
    val canUseFullScreenIntent: Boolean = true,
)

/**
 * Immutable UI state consumed by `S10` Readiness Shield and single-source summary scoring.
 */
data class ReadinessUiState(
    val badgeLevel: ReadinessBadgeLevel = ReadinessBadgeLevel.WARNING,
    val readyCount: Int = 0,
    val totalCount: Int = 0,
    val blockerCount: Int = 0,
    val warningCount: Int = 0,
    val progressFraction: Float = 0f,
    val sdkInt: Int = CompatLayer.SDK_ANDROID_10,
    val androidVersionRelease: String = "",
    val manufacturer: String = "",
    val detectedOemFamily: OemFamily = OemFamily.GOOGLE_AOSP,
    val selectedOemFamily: OemFamily = OemFamily.GOOGLE_AOSP,
    val isDirectFlavor: Boolean = false,
    val recAudioEnabled: Boolean = true,
    val requiresPostNotificationsRuntimePermission: Boolean = false,
    val runtimeChecks: List<ReadinessCheckItem> = emptyList(),
    val specialAccessChecks: List<ReadinessCheckItem> = emptyList(),
    val showRestrictedSettingsGuide: Boolean = false,
    val locksSmsBehindRestrictedSettings: Boolean = false,
    val showPowerConflictGuide: Boolean = false,
    val powerConflictGuideConfirmed: Boolean = false,
    val oemItems: List<ReadinessOemStepItem> = emptyList(),
    val locationPermissionStep: LocationPermissionStep = LocationPermissionStep.NEEDS_FOREGROUND,
)

/**
 * Pure-Kotlin evaluation engine for `S10` Readiness Shield and the global TopAppBar pill
 * (zero `android.*` imports; deterministically unit-testable across API 29–36 and both flavors).
 */
object ReadinessPolicy {

    /**
     * Explicit deterministic bit index (`0..24`) for every [OemCheckId] stored inside
     * [ConfigPreferences.oemStepsConfirmedMask]. Never relies on `.ordinal`.
     */
    fun oemCheckBitIndex(id: OemCheckId): Int = when (id) {
        // Samsung One UI (0..3)
        OemCheckId.SAMSUNG_BATTERY_UNRESTRICTED -> 0
        OemCheckId.SAMSUNG_NEVER_AUTO_SLEEP -> 1
        OemCheckId.SAMSUNG_DISABLE_SIDE_BUTTON_DOUBLE_PRESS -> 2
        OemCheckId.SAMSUNG_LOCK_IN_RECENTS -> 3

        // Xiaomi / Redmi / Poco — HyperOS / MIUI (4..8)
        OemCheckId.XIAOMI_AUTOSTART -> 4
        OemCheckId.XIAOMI_BATTERY_NO_RESTRICTIONS -> 5
        OemCheckId.XIAOMI_BACKGROUND_POPUPS -> 6
        OemCheckId.XIAOMI_DISABLE_POWER_DOUBLE_PRESS -> 7
        OemCheckId.XIAOMI_LOCK_IN_RECENTS -> 8

        // OnePlus / Oppo — OxygenOS / ColorOS (9..13)
        OemCheckId.OPLUS_ALLOW_BACKGROUND_ACTIVITY -> 9
        OemCheckId.OPLUS_ALLOW_AUTO_LAUNCH -> 10
        OemCheckId.OPLUS_DISABLE_PAUSE_UNUSED -> 11
        OemCheckId.OPLUS_DISABLE_POWER_DOUBLE_CLICK -> 12
        OemCheckId.OPLUS_LOCK_IN_RECENTS -> 13

        // Realme UI (14..17)
        OemCheckId.REALME_BACKGROUND_AND_AUTOLAUNCH -> 14
        OemCheckId.REALME_DISABLE_PAUSE_UNUSED -> 15
        OemCheckId.REALME_DISABLE_POWER_DOUBLE_PRESS -> 16
        OemCheckId.REALME_LOCK_IN_RECENTS -> 17

        // Motorola — My UX / Hello UI (18..20)
        OemCheckId.MOTOROLA_BATTERY_UNRESTRICTED -> 18
        OemCheckId.MOTOROLA_DISABLE_POWER_DOUBLE_PRESS -> 19
        OemCheckId.MOTOROLA_DISABLE_MANAGE_UNUSED -> 20

        // Google Pixel / Stock AOSP (21..24)
        OemCheckId.GOOGLE_BATTERY_UNRESTRICTED -> 21
        OemCheckId.GOOGLE_DISABLE_PAUSE_UNUSED -> 22
        OemCheckId.GOOGLE_DISABLE_QUICKLY_OPEN_CAMERA -> 23
        OemCheckId.GOOGLE_EMERGENCY_SOS_TIMING_NOTE -> 24
    }

    fun isOemCheckConfirmed(mask: Long, id: OemCheckId): Boolean {
        val bit = 1L shl oemCheckBitIndex(id)
        return (mask and bit) != 0L
    }

    fun toggleOemCheckConfirmed(mask: Long, id: OemCheckId, confirmed: Boolean): Long {
        val bit = 1L shl oemCheckBitIndex(id)
        return if (confirmed) mask or bit else mask and bit.inv()
    }

    /**
     * Verifies whether [id] is permitted under [capabilities] so `play` builds cannot mutate
     * `direct`-only power-trigger or overlay OEM bits.
     */
    fun isOemCheckAllowed(id: OemCheckId, capabilities: FlavorCapabilities): Boolean {
        for (family in OemFamily.entries) {
            val item = OemReadinessRegistry.profileForFamily(family).items.firstOrNull { it.id == id }
            if (item != null) {
                return (!item.directPowerTriggerOnly || capabilities.supportsPowerTrigger) &&
                    (!item.directOverlayOnly || capabilities.supportsTrampoline)
            }
        }
        return false
    }

    const val INSTANT_OS_DENIAL_THRESHOLD_MS = 350L

    enum class PermissionBlockedDialog {
        NONE,
        LOCATION_PRECISE,
        SMS_RESTRICTED,
        GENERIC,
    }

    /**
     * Resolves the effective OEM profile family from persisted sub-brand override (falling back
     * cleanly to [detectedFamily] when null, blank, or unrecognized).
     */
    fun resolveEffectiveOemFamily(
        detectedFamily: OemFamily,
        overrideName: String?,
    ): OemFamily {
        val cleaned = overrideName?.trim().orEmpty()
        if (cleaned.isEmpty()) return detectedFamily
        return OemFamily.entries.firstOrNull { it.name == cleaned } ?: detectedFamily
    }

    /**
     * Pure-Kotlin classifier for `RequestMultiplePermissions` results preventing false
     * "Android blocked permission" dialogs on empty interrupted results, double-tap races,
     * and API 30–36 first-time Back / tap-outside dismissals.
     */
    fun evaluatePermissionCallback(
        results: Map<String, Boolean>,
        checkId: ReadinessCheckId?,
        locksSmsBehindRestrictedSettings: Boolean,
        rationaleBeforeRequest: Map<String, Boolean>,
        rationaleAfterRequest: Map<String, Boolean>,
        elapsedSinceLaunchMs: Long,
        coarsePermissionName: String = "android.permission.ACCESS_COARSE_LOCATION",
        finePermissionName: String = "android.permission.ACCESS_FINE_LOCATION",
    ): PermissionBlockedDialog {
        if (results.isEmpty()) return PermissionBlockedDialog.NONE
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) return PermissionBlockedDialog.NONE

        val approximateOnlyGranted = checkId == ReadinessCheckId.LOCATION &&
            results[coarsePermissionName] == true &&
            results[finePermissionName] != true
        if (approximateOnlyGranted) return PermissionBlockedDialog.LOCATION_PRECISE

        val canShowRationaleAfter = denied.any { perm -> rationaleAfterRequest[perm] == true }
        if (canShowRationaleAfter) return PermissionBlockedDialog.NONE

        val hadRationaleBefore = denied.any { perm -> rationaleBeforeRequest[perm] == true }
        val instantOsAutoDenial = elapsedSinceLaunchMs in 0L until INSTANT_OS_DENIAL_THRESHOLD_MS
        if (!hadRationaleBefore && !instantOsAutoDenial) {
            return PermissionBlockedDialog.NONE
        }
        return if (checkId == ReadinessCheckId.SMS && locksSmsBehindRestrictedSettings) {
            PermissionBlockedDialog.SMS_RESTRICTED
        } else {
            PermissionBlockedDialog.GENERIC
        }
    }

    fun resolveLocationStep(
        hasFineLocation: Boolean,
        hasBackgroundLocation: Boolean,
    ): LocationPermissionStep = when {
        !hasFineLocation -> LocationPermissionStep.NEEDS_FOREGROUND
        !hasBackgroundLocation -> LocationPermissionStep.NEEDS_BACKGROUND
        else -> LocationPermissionStep.GRANTED
    }

    /**
     * Evaluates the complete flavor- and API-filtered `S10` Readiness Shield state and its
     * traffic-light [ReadinessBadgeLevel] from [snapshot], [capabilities], and [config].
     */
    fun evaluate(
        snapshot: ReadinessEnvironmentSnapshot,
        capabilities: FlavorCapabilities,
        config: ConfigPreferences,
        selectedOemFamily: OemFamily = resolveEffectiveOemFamily(
            detectedFamily = snapshot.detectedOemFamily,
            overrideName = config.selectedOemFamilyOverride,
        ),
    ): ReadinessUiState {
        val locationStep = if (capabilities.supportsLocation) {
            resolveLocationStep(
                hasFineLocation = snapshot.hasFineLocationPermission,
                hasBackgroundLocation = snapshot.hasBackgroundLocationPermission,
            )
        } else {
            LocationPermissionStep.GRANTED
        }

        val runtimeChecks = buildList {
            // Camera — always required for Stealth Recording
            add(
                ReadinessCheckItem(
                    id = ReadinessCheckId.CAMERA,
                    status = if (snapshot.hasCameraPermission) {
                        ReadinessCheckStatus.READY
                    } else {
                        ReadinessCheckStatus.BLOCKER
                    },
                ),
            )
            // Microphone — BLOCKER iff audio recording is enabled, else WARNING
            add(
                ReadinessCheckItem(
                    id = ReadinessCheckId.MICROPHONE,
                    status = when {
                        snapshot.hasRecordAudioPermission -> ReadinessCheckStatus.READY
                        config.recAudioEnabled -> ReadinessCheckStatus.BLOCKER
                        else -> ReadinessCheckStatus.WARNING
                    },
                ),
            )
            // Notifications (runtime on API 33+, channel/app enabled on API 29–32)
            add(
                ReadinessCheckItem(
                    id = ReadinessCheckId.NOTIFICATIONS,
                    status = if (snapshot.hasPostNotificationsPermission) {
                        ReadinessCheckStatus.READY
                    } else {
                        ReadinessCheckStatus.WARNING
                    },
                ),
            )
            // Direct-only: Two-step Location (Fine -> Background)
            if (capabilities.supportsLocation) {
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.LOCATION,
                        status = when (locationStep) {
                            LocationPermissionStep.GRANTED -> ReadinessCheckStatus.READY
                            LocationPermissionStep.NEEDS_BACKGROUND -> ReadinessCheckStatus.WARNING
                            LocationPermissionStep.NEEDS_FOREGROUND -> ReadinessCheckStatus.BLOCKER
                        },
                        locationStep = locationStep,
                    ),
                )
            }
            // Direct-only: SMS (SEND_SMS + RECEIVE_SMS; never READ_SMS)
            if (capabilities.supportsSms) {
                val smsGranted = snapshot.hasSendSmsPermission && snapshot.hasReceiveSmsPermission
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.SMS,
                        status = if (smsGranted) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.BLOCKER
                        },
                    ),
                )
            }
            // Direct-only: Phone Call (CALL_PHONE + READ_PHONE_STATE)
            if (capabilities.supportsCall) {
                val phoneGranted = snapshot.hasCallPhonePermission && snapshot.hasReadPhoneStatePermission
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.PHONE_CALL,
                        status = if (phoneGranted) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.WARNING
                        },
                    ),
                )
            }
        }

        val specialAccessChecks = buildList {
            // Secure Lock Screen (shared)
            add(
                ReadinessCheckItem(
                    id = ReadinessCheckId.SECURE_LOCK_SCREEN,
                    status = if (snapshot.isDeviceSecure) {
                        ReadinessCheckStatus.READY
                    } else {
                        ReadinessCheckStatus.WARNING
                    },
                ),
            )
            // Exact Alarms (shared, API 31+ only)
            if (CompatLayer.requiresExactAlarmCapabilityCheck(snapshot.sdkInt)) {
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.EXACT_ALARMS,
                        status = if (snapshot.canScheduleExactAlarms) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.WARNING
                        },
                    ),
                )
            }
            // DND Override (shared)
            add(
                ReadinessCheckItem(
                    id = ReadinessCheckId.DND_OVERRIDE,
                    status = if (snapshot.hasDndPolicyAccess) {
                        ReadinessCheckStatus.READY
                    } else {
                        ReadinessCheckStatus.WARNING
                    },
                ),
            )
            // Direct-only: Device Admin
            if (capabilities.supportsDeviceAdmin) {
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.DEVICE_ADMIN,
                        status = if (snapshot.isDeviceAdminActive) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.WARNING
                        },
                    ),
                )
            }
            // Direct-only: Display Over Other Apps (SYSTEM_ALERT_WINDOW)
            if (capabilities.supportsTrampoline) {
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.DISPLAY_OVER_OTHER_APPS,
                        status = if (snapshot.canDrawOverlays) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.WARNING
                        },
                    ),
                )
            }
            // Direct-only, API 34+: Full-Screen Intent (USE_FULL_SCREEN_INTENT)
            if (capabilities.supportsTrampoline &&
                CompatLayer.requiresFullScreenIntentGrant(snapshot.sdkInt)
            ) {
                add(
                    ReadinessCheckItem(
                        id = ReadinessCheckId.FULL_SCREEN_INTENT,
                        status = if (snapshot.canUseFullScreenIntent) {
                            ReadinessCheckStatus.READY
                        } else {
                            ReadinessCheckStatus.WARNING
                        },
                    ),
                )
            }
        }

        val showRestrictedGuide = capabilities.isDirectFlavor &&
            CompatLayer.requiresRestrictedSettingsGuide(snapshot.sdkInt)
        val locksSmsRestricted = capabilities.supportsSms &&
            CompatLayer.locksSmsBehindRestrictedSettings(snapshot.sdkInt)

        val showPowerGuide = capabilities.supportsPowerTrigger
        val powerConfirmed = showPowerGuide && config.powerConflictGuideConfirmed

        val oemProfile = OemReadinessRegistry.profileForFamily(selectedOemFamily)
        val filteredOemItems = oemProfile.itemsForFlavor(
            supportsPowerTrigger = capabilities.supportsPowerTrigger,
            supportsTrampoline = capabilities.supportsTrampoline,
        ).sortedBy { it.priority }

        val oemStepItems = filteredOemItems.map { item ->
            ReadinessOemStepItem(
                item = item,
                confirmed = isOemCheckConfirmed(config.oemStepsConfirmedMask, item.id),
            )
        }

        val allStatuses = buildList {
            runtimeChecks.forEach { add(it.status) }
            specialAccessChecks.forEach { add(it.status) }
            if (showPowerGuide) {
                add(if (powerConfirmed) ReadinessCheckStatus.READY else ReadinessCheckStatus.WARNING)
            }
            oemStepItems.forEach { step ->
                add(if (step.confirmed) ReadinessCheckStatus.READY else ReadinessCheckStatus.WARNING)
            }
        }

        val blockerCount = allStatuses.count { it == ReadinessCheckStatus.BLOCKER }
        val warningCount = allStatuses.count { it == ReadinessCheckStatus.WARNING }
        val readyCount = allStatuses.count { it == ReadinessCheckStatus.READY }
        val totalCount = allStatuses.size
        val progressFraction = if (totalCount == 0) 1f else readyCount.toFloat() / totalCount.toFloat()

        val badgeLevel = when {
            blockerCount > 0 -> ReadinessBadgeLevel.ERROR
            warningCount > 0 -> ReadinessBadgeLevel.WARNING
            else -> ReadinessBadgeLevel.READY
        }

        return ReadinessUiState(
            badgeLevel = badgeLevel,
            readyCount = readyCount,
            totalCount = totalCount,
            blockerCount = blockerCount,
            warningCount = warningCount,
            progressFraction = progressFraction,
            sdkInt = snapshot.sdkInt,
            androidVersionRelease = snapshot.androidVersionRelease,
            manufacturer = snapshot.manufacturer,
            detectedOemFamily = snapshot.detectedOemFamily,
            selectedOemFamily = selectedOemFamily,
            isDirectFlavor = capabilities.isDirectFlavor,
            recAudioEnabled = config.recAudioEnabled,
            requiresPostNotificationsRuntimePermission =
                CompatLayer.requiresPostNotificationsPermission(snapshot.sdkInt),
            runtimeChecks = runtimeChecks,
            specialAccessChecks = specialAccessChecks,
            showRestrictedSettingsGuide = showRestrictedGuide,
            locksSmsBehindRestrictedSettings = locksSmsRestricted,
            showPowerConflictGuide = showPowerGuide,
            powerConflictGuideConfirmed = powerConfirmed,
            oemItems = oemStepItems,
            locationPermissionStep = locationStep,
        )
    }

    /**
     * Formats an LTR device identity line (e.g. `Samsung • Android 15 (API 35)`).
     */
    fun formatDeviceSummary(
        manufacturer: String,
        androidVersionRelease: String,
        sdkInt: Int,
    ): String {
        val cleanManufacturer = manufacturer.trim().replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.uppercaseChar() else ch
        }
        val cleanRelease = androidVersionRelease.trim()
        val apiPart = if (cleanRelease.isNotEmpty()) {
            "Android $cleanRelease (API $sdkInt)"
        } else {
            "API $sdkInt"
        }
        return if (cleanManufacturer.isNotEmpty()) {
            "$cleanManufacturer • $apiPart"
        } else {
            apiPart
        }
    }
}
