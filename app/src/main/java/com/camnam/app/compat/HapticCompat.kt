package com.camnam.app.compat

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * API 29–36 haptic feedback helper isolating all `VibratorManager` / `Vibrator` version checks
 * inside `com.camnam.app.compat.*`.
 */
object HapticCompat {

    private const val LIGHT_TICK_FALLBACK_DURATION_MS = 18L

    /**
     * Triggers a short, discreet haptic tick (e.g., 3-tap SOS widget progress feedback).
     * Safely no-ops on devices without vibration hardware or if the vibrator service is unavailable.
     */
    fun performLightTick(context: Context) {
        val vibrator = resolveVibrator(context) ?: return
        if (!runCatching { vibrator.hasVibrator() }.getOrDefault(false)) {
            return
        }
        val effect = runCatching {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        }.getOrElse {
            VibrationEffect.createOneShot(
                LIGHT_TICK_FALLBACK_DURATION_MS,
                VibrationEffect.DEFAULT_AMPLITUDE,
            )
        }
        runCatching { vibrator.vibrate(effect) }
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
