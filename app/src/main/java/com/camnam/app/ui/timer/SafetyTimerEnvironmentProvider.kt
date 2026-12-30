package com.camnam.app.ui.timer

import android.content.Context
import com.camnam.app.compat.CompatLayer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class ExactAlarmCapability(
    val requiresCheck: Boolean = false,
    val canScheduleExact: Boolean = true,
) {
    val showWarning: Boolean
        get() = requiresCheck && !canScheduleExact
}

interface SafetyTimerEnvironmentProvider {
    fun readExactAlarmCapability(): ExactAlarmCapability
}

/**
 * Android implementation isolating exact-alarm capability queries strictly through [CompatLayer]
 * (zero raw `Build.VERSION.SDK_INT` checks inside UI or ViewModel).
 */
@Singleton
class AndroidSafetyTimerEnvironmentProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : SafetyTimerEnvironmentProvider {

    override fun readExactAlarmCapability(): ExactAlarmCapability = ExactAlarmCapability(
        requiresCheck = CompatLayer.requiresExactAlarmCapabilityCheck(),
        canScheduleExact = runCatching { CompatLayer.canScheduleExactAlarms(context) }
            .getOrDefault(false),
    )
}
