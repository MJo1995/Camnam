package com.camnam.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Dynamically registered receiver inside [com.camnam.app.service.WatchdogService] listening for
 * `Intent.ACTION_POWER_DISCONNECTED` (never declared statically in `AndroidManifest.xml`).
 */
class ChargerConnectionReceiver(
    private val onChargerDisconnected: () -> Unit,
) : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == Intent.ACTION_POWER_DISCONNECTED) {
            onChargerDisconnected()
        }
    }
}
