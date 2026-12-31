package com.camnam.app.widget

/**
 * Pure-Kotlin resolution outcomes for pinned and dynamic launcher shortcuts.
 */
enum class ShortcutResolution {
    NONE,
    DISPATCH_QUICK_RECORD,
    OPEN_RECORD_SETUP,
    OPEN_SOS_DASHBOARD,
}

/**
 * Pure-Kotlin policy for launcher pinned & dynamic shortcuts (zero `android.*` imports).
 *
 * Security & Safety Invariants:
 * - Only primitive String target extras are accepted (`EXTRA_SHORTCUT_TARGET`) — zero nested Intents.
 * - Shortcuts never bypass first-launch onboarding or Vault PIN setup.
 * - `TARGET_SOS` is accepted strictly in `direct` flavor and opens `S06` SOS Dashboard safely
 *   (NEVER fires a 1-tap pocket instant SOS).
 */
object ShortcutPolicy {

    const val EXTRA_SHORTCUT_TARGET = "camnam_shortcut_target"
    const val TARGET_QUICK_RECORD = "quick_record"
    const val TARGET_SOS = "sos"

    const val ID_QUICK_RECORD = "camnam_quick_record"
    const val ID_SOS = "camnam_sos_direct"

    fun resolveTarget(
        target: String?,
        isDirectFlavor: Boolean,
        onboardingCompleted: Boolean,
        hasVaultPin: Boolean,
        hasCameraPermission: Boolean,
    ): ShortcutResolution {
        val normalized = target?.trim().orEmpty()
        if (normalized.isEmpty()) return ShortcutResolution.NONE
        if (!onboardingCompleted || !hasVaultPin) return ShortcutResolution.NONE

        return when (normalized) {
            TARGET_QUICK_RECORD -> {
                if (hasCameraPermission) {
                    ShortcutResolution.DISPATCH_QUICK_RECORD
                } else {
                    ShortcutResolution.OPEN_RECORD_SETUP
                }
            }

            TARGET_SOS -> {
                if (isDirectFlavor) {
                    ShortcutResolution.OPEN_SOS_DASHBOARD
                } else {
                    ShortcutResolution.NONE
                }
            }

            else -> ShortcutResolution.NONE
        }
    }
}
