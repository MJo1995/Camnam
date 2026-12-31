package com.camnam.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.camnam.app.R
import com.camnam.app.ui.navigation.GlobalBannersState
import com.camnam.app.ui.navigation.GlobalPinnedBanners
import com.camnam.app.ui.settings.QuickShortcutsCard
import com.camnam.app.ui.theme.CamNamTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compiled Compose instrumented UI smoke test (`docs/BUILD_AND_TEST_PLAN.md §1 Phase 4 Exit Gates`):
 * - Verifies Safe Simulation amber banner renders cleanly under both LTR and RTL layout directions.
 * - Verifies flavor-gated `QuickShortcutsCard` omits restricted controls when `pinSosLabelResId == null`.
 */
@RunWith(AndroidJUnit4::class)
class Phase4UiSmokeInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun globalSafeSimulationBannerRendersInLtrAndRtlWithoutCrash() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val bannerText = targetContext.getString(R.string.banner_simulation_active)
        val exitText = targetContext.getString(R.string.action_exit)

        composeRule.setContent {
            CamNamTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    GlobalPinnedBanners(
                        banners = GlobalBannersState(showSimulationBanner = true),
                        applyTopInset = false,
                        showSafetyBanner = true,
                        showTimerBanner = true,
                        showHealthNoticeBanner = true,
                        currentElapsedMsProvider = { 0L },
                        onOpenSafeSimulation = {},
                        onOpenSafetyTimer = {},
                        onOpenSosCountdown = {},
                        onOpenSosActive = {},
                        onOpenChargerAlarm = {},
                        onStopRecording = {},
                        onCancelSosCountdown = {},
                        onSafeStop = {},
                        onStopManualSiren = {},
                        onConfirmTimerSafe = {},
                        onDismissHealthNotice = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText(bannerText).assertIsDisplayed()
        composeRule.onNodeWithText(exitText).assertIsDisplayed()
    }

    @Test
    fun globalSafeSimulationBannerRendersInLtr() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val bannerText = targetContext.getString(R.string.banner_simulation_active)

        composeRule.setContent {
            CamNamTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    GlobalPinnedBanners(
                        banners = GlobalBannersState(showSimulationBanner = true),
                        applyTopInset = false,
                        showSafetyBanner = true,
                        showTimerBanner = true,
                        showHealthNoticeBanner = true,
                        currentElapsedMsProvider = { 0L },
                        onOpenSafeSimulation = {},
                        onOpenSafetyTimer = {},
                        onOpenSosCountdown = {},
                        onOpenSosActive = {},
                        onOpenChargerAlarm = {},
                        onStopRecording = {},
                        onCancelSosCountdown = {},
                        onSafeStop = {},
                        onStopManualSiren = {},
                        onConfirmTimerSafe = {},
                        onDismissHealthNotice = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText(bannerText).assertIsDisplayed()
    }

    @Test
    fun quickShortcutsCardOmitsDirectOnlyButtonWhenPinSosResIdIsNull() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val quickRecordPinLabel = targetContext.getString(R.string.settings_shortcuts_pin_record)
        val settingsShortcutsTitle = targetContext.getString(R.string.settings_shortcuts_title)

        composeRule.setContent {
            CamNamTheme {
                QuickShortcutsCard(
                    pinSosLabelResId = null,
                    onPinQuickRecord = {},
                    onPinSos = {},
                )
            }
        }

        composeRule.onNodeWithText(settingsShortcutsTitle).assertIsDisplayed()
        composeRule.onNodeWithText(quickRecordPinLabel).assertIsDisplayed()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
    }
}
