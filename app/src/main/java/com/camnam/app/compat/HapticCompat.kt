package com.camnam.app.compat

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Distinct tactile confirmation profiles for CamNam external & hardware safety triggers (`ISS-12`).
 */
enum class HapticPattern {
    /** Discreet progress tick (e.g., 3-Tap SOS widget taps 1 & 2). */
    LIGHT_TICK,

    /** Crisp confirmation click (e.g., Quick Record widget toggle, 4x Power Stealth Record). */
    CONFIRM_CLICK,

    /** Unmistakable double-pulse alarm-usage confirmation (e.g., 3-Tap SOS tap 3, 4x Power SOS). */
    EMERGENCY_CONFIRM,
}

/**
 * API 29–36 background-safe haptic feedback helper isolating all `VibratorManager`,
 * `VibrationAttributes`, and `AudioAttributes` version checks strictly inside
 * `com.camnam.app.compat.*` (`ISS-12`).
 */
object HapticCompat {

    private const val LIGHT_TICK_FALLBACK_DURATION_MS = 18L
    private const val CONFIRM_CLICK_FALLBACK_DURATION_MS = 30L

    internal val EMERGENCY_WAVEFORM_TIMINGS_MS: LongArray = longArrayOf(0L, 65L, 55L, 110L)
    internal val EMERGENCY_WAVEFORM_AMPLITUDES: IntArray = intArrayOf(0, 220, 0, 255)

    /**
     * Returns `true` on Android 13+ (API 33+) where background-safe [VibrationAttributes]
     * must be supplied so screen-off / widget / FGS vibrations are not suppressed.
     */
    fun usesVibrationAttributes(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU

    /**
     * Returns `true` on Android 12+ (API 31+) where [VibratorManager] replaces the legacy
     * `Vibrator` system service lookup.
     */
    fun usesVibratorManager(sdkInt: Int = Build.VERSION_CODES.S): Boolean =
        sdkInt >= Build.VERSION_CODES.S

    /**
     * Returns `true` when [pattern] requires high-priority alarm vibration usage so
     * emergency confirmations survive background / screen-off / DND suppression.
     */
    fun usesAlarmUsage(pattern: HapticPattern): Boolean =
        pattern == HapticPattern.EMERGENCY_CONFIRM

    /**
     * Triggers a short, discreet haptic tick (e.g., 3-tap SOS widget taps 1–2).
     */
    fun performLightTick(context: Context) {
        performPattern(context, HapticPattern.LIGHT_TICK)
    }

    /**
     * Triggers a crisp confirmation click (e.g., Quick Record widget toggle or 4x Power Record).
     */
    fun performConfirmClick(context: Context) {
        performPattern(context, HapticPattern.CONFIRM_CLICK)
    }

    /**
     * Triggers a strong double-pulse confirmation using alarm vibration attributes so
     * background / screen-off SOS triggers (3-Tap SOS tap 3, 4x Power SOS) are unmistakably felt.
     */
    fun performEmergencyConfirm(context: Context) {
        performPattern(context, HapticPattern.EMERGENCY_CONFIRM)
    }

    fun performPattern(
        context: Context,
        pattern: HapticPattern,
    ) {
        val vibrator = resolveVibrator(context) ?: return
        if (!runCatching { vibrator.hasVibrator() }.getOrDefault(false)) {
            return
        }
        val effect = buildVibrationEffect(pattern)
        vibrateWithBackgroundSafeAttributes(vibrator, effect, pattern)
    }

    private fun buildVibrationEffect(pattern: HapticPattern): VibrationEffect = when (pattern) {
        HapticPattern.LIGHT_TICK -> runCatching {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        }.getOrElse {
            VibrationEffect.createOneShot(
                LIGHT_TICK_FALLBACK_DURATION_MS,
                VibrationEffect.DEFAULT_AMPLITUDE,
            )
        }

        HapticPattern.CONFIRM_CLICK -> runCatching {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        }.getOrElse {
            VibrationEffect.createOneShot(
                CONFIRM_CLICK_FALLBACK_DURATION_MS,
                VibrationEffect.DEFAULT_AMPLITUDE,
            )
        }

        HapticPattern.EMERGENCY_CONFIRM -> runCatching {
            VibrationEffect.createWaveform(
                EMERGENCY_WAVEFORM_TIMINGS_MS,
                EMERGENCY_WAVEFORM_AMPLITUDES,
                -1,
            )
        }.getOrElse {
            VibrationEffect.createOneShot(
                110L,
                VibrationEffect.DEFAULT_AMPLITUDE,
            )
        }
    }

    private fun vibrateWithBackgroundSafeAttributes(
        vibrator: Vibrator,
        effect: VibrationEffect,
        pattern: HapticPattern,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val usage = if (usesAlarmUsage(pattern)) {
                VibrationAttributes.USAGE_ALARM
            } else {
                VibrationAttributes.USAGE_HARDWARE_FEEDBACK
            }
            val attrs = VibrationAttributes.Builder()
                .setUsage(usage)
                .build()
            runCatching { vibrator.vibrate(effect, attrs) }
        } else {
            val audioAttrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(
                    if (usesAlarmUsage(pattern)) {
                        AudioAttributes.USAGE_ALARM
                    } else {
                        AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                    },
                )
                .build()
            @Suppress("DEPRECATION")
            runCatching { vibrator.vibrate(effect, audioAttrs) }
        }
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                context.getSystemService(Vibrator::class.java)
            }.getOrNull()
        }
    }
}
