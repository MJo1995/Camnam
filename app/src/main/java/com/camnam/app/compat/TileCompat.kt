package com.camnam.app.compat

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Android 10–16 Quick Settings Tile compatibility helper.
 * - Uses `startActivityAndCollapse(PendingIntent)` on API 34+ (where the legacy `Intent`
 *   overload throws `UnsupportedOperationException`) and `startActivityAndCollapse(Intent)`
 *   on API 29–33.
 * - Isolates API 30+ `Tile.setContentDescription` and `TileService.requestListeningState`.
 */
object TileCompat {

    private const val DEFAULT_TILE_REQUEST_CODE = 4101

    @SuppressLint("StartActivityAndCollapseDeprecated")
    fun startActivityAndCollapseCompat(
        tileService: TileService,
        intent: Intent,
        requestCode: Int = DEFAULT_TILE_REQUEST_CODE,
    ) {
        BalCompat.assertNoNestedIntentExtras(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = BalCompat.createImmutableActivityPendingIntent(
                context = tileService,
                requestCode = requestCode,
                intent = intent,
                mode = BalStartMode.ALLOW_IF_VISIBLE,
            )
            tileService.startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            tileService.startActivityAndCollapse(intent)
        }
    }

    fun updateTile(
        tile: Tile?,
        state: Int,
        label: CharSequence,
        subtitle: CharSequence? = null,
        icon: Icon? = null,
        contentDescription: CharSequence? = null,
    ) {
        if (tile == null) return
        tile.state = state
        tile.label = label
        tile.subtitle = subtitle
        if (icon != null) {
            tile.icon = icon
        }
        if (contentDescription != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.contentDescription = contentDescription
        }
        tile.updateTile()
    }

    fun requestListeningState(
        context: Context,
        componentName: ComponentName,
    ) {
        runCatching {
            TileService.requestListeningState(context, componentName)
        }
    }
}
