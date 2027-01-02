package com.camnam.app.compat

import com.camnam.app.service.WatchdogService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests covering Slice 4 platform compat & service policies:
 * - `ISS-12`: Background-safe `HapticCompat` API 29-32 vs API 33-36 branching, distinct patterns,
 *   alarm usage routing, and `WatchdogService` 4x Power haptic selection.
 * - `ISS-09`: `LocaleCompat` API 29-32 vs API 33-36 branching and `WatchdogService` live notification
 *   refresh gating (never spawns Watchdog in Play idle).
 * - `ISS-06` / `DEC-01`: Legacy shortcut IDs retained for startup cleanup.
 */
class HapticAndLocaleSlice4Test {

    @Test
    fun hapticCompatSelectsBackgroundSafeAttributesPerApiTierAndPattern() {
        // API 29-32 use AudioAttributes fallback; API 33-36 use VibrationAttributes.
        for (sdk in 29..32) {
            assertFalse("API $sdk must use AudioAttributes fallback", HapticCompat.usesVibrationAttributes(sdk))
        }
        for (sdk in 33..36) {
            assertTrue("API $sdk must use VibrationAttributes", HapticCompat.usesVibrationAttributes(sdk))
        }

        // API 29-30 use Vibrator; API 31-36 use VibratorManager.
        assertFalse(HapticCompat.usesVibratorManager(29))
        assertFalse(HapticCompat.usesVibratorManager(30))
        assertTrue(HapticCompat.usesVibratorManager(31))
        assertTrue(HapticCompat.usesVibratorManager(36))

        // Only EMERGENCY_CONFIRM escalates to alarm vibration usage.
        assertFalse(HapticCompat.usesAlarmUsage(HapticPattern.LIGHT_TICK))
        assertFalse(HapticCompat.usesAlarmUsage(HapticPattern.CONFIRM_CLICK))
        assertTrue(HapticCompat.usesAlarmUsage(HapticPattern.EMERGENCY_CONFIRM))

        // Double-pulse emergency waveform has matching timings & valid amplitudes.
        assertEquals(
            HapticCompat.EMERGENCY_WAVEFORM_TIMINGS_MS.size,
            HapticCompat.EMERGENCY_WAVEFORM_AMPLITUDES.size,
        )
        assertEquals(4, HapticCompat.EMERGENCY_WAVEFORM_TIMINGS_MS.size)
        assertTrue(HapticCompat.EMERGENCY_WAVEFORM_AMPLITUDES.all { it in 0..255 })
    }

    @Test
    fun watchdog4xPowerHapticPatternMapsSosRecordAndOffAccurately() {
        assertEquals(
            HapticPattern.EMERGENCY_CONFIRM,
            WatchdogService.resolvePower4xHapticPattern("SOS"),
        )
        assertEquals(
            HapticPattern.EMERGENCY_CONFIRM,
            WatchdogService.resolvePower4xHapticPattern("  sos  "),
        )
        assertEquals(
            HapticPattern.CONFIRM_CLICK,
            WatchdogService.resolvePower4xHapticPattern("STEALTH_RECORD"),
        )
        assertEquals(
            HapticPattern.CONFIRM_CLICK,
            WatchdogService.resolvePower4xHapticPattern("unknown_fallback"),
        )
        assertNull(WatchdogService.resolvePower4xHapticPattern("OFF"))
        assertNull(WatchdogService.resolvePower4xHapticPattern("DISABLED"))
    }

    @Test
    fun watchdogLocaleRefreshNeverSpawnsServiceWhenIdle() {
        assertNull(
            WatchdogService.resolveControlActionWhenRunning(
                running = false,
                action = WatchdogService.ACTION_REFRESH_NOTIFICATION,
            ),
        )
        assertEquals(
            WatchdogService.ACTION_REFRESH_NOTIFICATION,
            WatchdogService.resolveControlActionWhenRunning(
                running = true,
                action = WatchdogService.ACTION_REFRESH_NOTIFICATION,
            ),
        )
    }

    @Test
    fun localeCompatUsesPlatformManagerOnlyOnApi33Plus() {
        assertFalse(LocaleCompat.usesPlatformLocaleManager(29))
        assertFalse(LocaleCompat.usesPlatformLocaleManager(32))
        assertTrue(LocaleCompat.usesPlatformLocaleManager(33))
        assertTrue(LocaleCompat.usesPlatformLocaleManager(36))
    }

    @Test
    fun shortcutCompatRetainsBothLegacyIdsForUpgradeCleanup() {
        assertEquals(
            listOf("camnam_quick_record", "camnam_sos_direct"),
            ShortcutCompat.LEGACY_SHORTCUT_IDS,
        )
    }
}
