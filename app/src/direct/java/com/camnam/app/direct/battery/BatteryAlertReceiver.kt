package com.camnam.app.direct.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager

/**
 * Dynamic-only two-stage battery broadcast receiver (`src/direct` only).
 *
 * NEVER registered statically in `AndroidManifest.xml`.
 * - Stage 1 listens strictly to `ACTION_BATTERY_LOW`, `ACTION_BATTERY_OKAY`, and
 *   `ACTION_POWER_CONNECTED` in `IDLE` (`100%–16%`).
 * - Stage 2 attaches `ACTION_BATTERY_CHANGED` transiently ONLY while battery `<= 15%`
 *   and configured threshold is in `5%–14%`.
 */
class BatteryAlertReceiver(
    private val onBatteryLow: () -> Unit = {},
    private val onBatteryOkay: () -> Unit = {},
    private val onPowerConnected: () -> Unit = {},
    private val onBatteryChanged: (batteryPct: Int, isPluggedIn: Boolean) -> Unit = { _, _ -> },
) : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BATTERY_LOW -> onBatteryLow()
            Intent.ACTION_BATTERY_OKAY -> onBatteryOkay()
            Intent.ACTION_POWER_CONNECTED -> onPowerConnected()
            Intent.ACTION_BATTERY_CHANGED -> {
                val pct = extractBatteryPct(
                    level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                    scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
                ) ?: return
                val plugged = extractIsPluggedIn(
                    intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
                )
                onBatteryChanged(pct, plugged)
            }
        }
    }

    companion object {
        fun extractBatteryPct(level: Int, scale: Int): Int? {
            if (level < 0 || scale <= 0) return null
            return ((level * 100L) / scale).toInt().coerceIn(0, 100)
        }

        fun extractIsPluggedIn(plugged: Int): Boolean = plugged != 0
    }
}
