package com.camnam.app.gateway

import android.app.PendingIntent
import androidx.core.app.NotificationCompat

/**
 * Flavor-isolated Full-Screen Intent (FSI) decorator (`src/main` contract).
 *
 * - `direct`: Checks `NotificationCompatExt.canUseFullScreenIntent(context)` and attaches
 *   `setFullScreenIntent(fullScreenIntent, highPriority)` when permitted.
 * - `play`: Strict no-op that never references `setFullScreenIntent(...)`, guaranteeing zero
 *   FSI API calls compile into `play` flavor bytecode.
 */
interface FullScreenIntentGateway {
    fun attachFullScreenIntentIfSupported(
        builder: NotificationCompat.Builder,
        fullScreenIntent: PendingIntent,
        highPriority: Boolean = true,
    ): Boolean
}
