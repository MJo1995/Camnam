package com.camnam.app.gateway

import android.content.Context

/**
 * Flavor-bound gateway for refreshing all active CamNam home screen widgets.
 *
 * - `direct`: refreshes all direct-flavor home widgets.
 * - `play`: refreshes Play-safe home widgets only.
 */
interface WidgetSyncGateway {
    fun syncAllWidgets(context: Context)
}
