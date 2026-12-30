package com.camnam.app.ui.antitheft

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.camnam.app.gateway.BatteryAlertGateway
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct-flavor environment bridge for `S09` Battery & Safe-Charging Alerts so
 * [BatteryAlertsViewModel] remains pure-JVM testable with zero `Context` references.
 */
interface BatteryAlertsEnvironmentProvider {
    fun hasSendSmsPermission(): Boolean
    fun registerBatteryAlerts()
    fun unregisterBatteryAlerts()
}

@Singleton
class AndroidBatteryAlertsEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val batteryAlertGateway: BatteryAlertGateway,
) : BatteryAlertsEnvironmentProvider {

    override fun hasSendSmsPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun registerBatteryAlerts() {
        runCatching { batteryAlertGateway.register(context) }
    }

    override fun unregisterBatteryAlerts() {
        runCatching { batteryAlertGateway.unregister(context) }
    }
}
