package com.camnam.app.compat

import android.content.Context
import androidx.core.content.pm.ShortcutManagerCompat

/**
 * Compatibility helper isolating [ShortcutManagerCompat] cleanup inside `com.camnam.app.compat.*`.
 *
 * Per `DEC-01` / `ISS-06`, CamNam exposes home-screen widgets (`1x1` Quick Record and `direct`-only
 * `1x1` 3-Tap SOS) and Quick Settings Tile only — dynamic & pinned launcher shortcuts are
 * permanently removed. Calling [clearLegacyShortcuts] on process start clears any previously
 * registered dynamic shortcuts and disables legacy pinned shortcut IDs from prior installs.
 */
object ShortcutCompat {

    internal val LEGACY_SHORTCUT_IDS: List<String> = listOf(
        "camnam_quick_record",
        "camnam_sos_direct",
    )

    fun clearLegacyShortcuts(context: Context) {
        runCatching {
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        }
        runCatching {
            ShortcutManagerCompat.disableShortcuts(context, LEGACY_SHORTCUT_IDS, null)
        }
    }
}
