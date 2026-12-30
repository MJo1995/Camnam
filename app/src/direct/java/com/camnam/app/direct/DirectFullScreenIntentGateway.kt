package com.camnam.app.direct

import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.NotificationPolicy
import com.camnam.app.gateway.FullScreenIntentGateway
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct-flavor [FullScreenIntentGateway] implementation (`src/direct` ONLY).
 *
 * Attaches `setFullScreenIntent(...)` strictly when `NotificationCompatExt.canUseFullScreenIntent`
 * is granted (always true on API 29–33; runtime-checked on API 34–36).
 */
@Singleton
class DirectFullScreenIntentGateway @Inject constructor(
    @ApplicationContext private val context: Context,
) : FullScreenIntentGateway {

    override fun attachFullScreenIntentIfSupported(
        builder: NotificationCompat.Builder,
        fullScreenIntent: PendingIntent,
        highPriority: Boolean,
    ): Boolean {
        val allowed = NotificationPolicy.shouldAttachChargerFullScreenIntent(
            isDirectFlavor = true,
            canUseFullScreenIntent = NotificationCompatExt.canUseFullScreenIntent(context),
        )
        if (!allowed) return false
        builder.setFullScreenIntent(fullScreenIntent, highPriority)
        return true
    }
}
