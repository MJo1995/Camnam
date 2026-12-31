package com.camnam.app.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class ShortcutPolicyTest {

    @Test
    fun `quick record shortcut dispatches toggle only when setup and camera permission are ready`() {
        for (isDirect in listOf(true, false)) {
            assertEquals(
                ShortcutResolution.DISPATCH_QUICK_RECORD,
                ShortcutPolicy.resolveTarget(
                    target = ShortcutPolicy.TARGET_QUICK_RECORD,
                    isDirectFlavor = isDirect,
                    onboardingCompleted = true,
                    hasVaultPin = true,
                    hasCameraPermission = true,
                ),
            )
            assertEquals(
                ShortcutResolution.OPEN_RECORD_SETUP,
                ShortcutPolicy.resolveTarget(
                    target = ShortcutPolicy.TARGET_QUICK_RECORD,
                    isDirectFlavor = isDirect,
                    onboardingCompleted = true,
                    hasVaultPin = true,
                    hasCameraPermission = false,
                ),
            )
        }
    }

    @Test
    fun `shortcuts never bypass onboarding or Vault PIN gate`() {
        val gateStates = listOf(
            false to false,
            false to true,
            true to false,
        )
        for ((onboardingDone, hasPin) in gateStates) {
            for (target in listOf(ShortcutPolicy.TARGET_QUICK_RECORD, ShortcutPolicy.TARGET_SOS)) {
                for (isDirect in listOf(true, false)) {
                    assertEquals(
                        ShortcutResolution.NONE,
                        ShortcutPolicy.resolveTarget(
                            target = target,
                            isDirectFlavor = isDirect,
                            onboardingCompleted = onboardingDone,
                            hasVaultPin = hasPin,
                            hasCameraPermission = true,
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun `sos shortcut opens S06 dashboard in direct flavor and is ignored in play flavor`() {
        assertEquals(
            ShortcutResolution.OPEN_SOS_DASHBOARD,
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = true,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = false,
            ),
        )
        assertEquals(
            ShortcutResolution.NONE,
            ShortcutPolicy.resolveTarget(
                target = ShortcutPolicy.TARGET_SOS,
                isDirectFlavor = false,
                onboardingCompleted = true,
                hasVaultPin = true,
                hasCameraPermission = true,
            ),
        )
    }

    @Test
    fun `null, blank, and unknown shortcut targets return NONE`() {
        val badTargets = listOf(null, "", "   ", "unknown", "instant_sos", "wipe")
        for (target in badTargets) {
            assertEquals(
                ShortcutResolution.NONE,
                ShortcutPolicy.resolveTarget(
                    target = target,
                    isDirectFlavor = true,
                    onboardingCompleted = true,
                    hasVaultPin = true,
                    hasCameraPermission = true,
                ),
            )
        }
    }
}
