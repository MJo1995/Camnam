package com.camnam.app.compat

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.camnam.app.ui.MainActivity
import com.camnam.app.widget.ShortcutPolicy

/**
 * Compatibility helper isolating all [ShortcutManagerCompat] & [ShortcutInfoCompat] calls
 * inside `com.camnam.app.compat.*`.
 *
 * API 36 Safer Intents (`android:intentMatchingFlags="enforceIntentFilter"`):
 * Builds explicit `MainActivity` intents matching `ACTION_MAIN` with a single primitive
 * [ShortcutPolicy.EXTRA_SHORTCUT_TARGET] string extra and validates via [BalCompat.assertNoNestedIntentExtras].
 */
object ShortcutCompat {

    fun buildMainShortcutIntent(
        context: Context,
        target: String,
    ): Intent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(ShortcutPolicy.EXTRA_SHORTCUT_TARGET, target)
        }
        BalCompat.assertNoNestedIntentExtras(intent)
        return intent
    }

    fun buildShortcutInfo(
        context: Context,
        shortcutId: String,
        shortLabel: CharSequence,
        longLabel: CharSequence,
        @DrawableRes iconResId: Int,
        target: String,
    ): ShortcutInfoCompat {
        val launchIntent = buildMainShortcutIntent(context, target)
        return ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(shortLabel)
            .setLongLabel(longLabel)
            .setIcon(IconCompat.createWithResource(context, iconResId))
            .setIntent(launchIntent)
            .build()
    }

    fun setDynamicShortcuts(
        context: Context,
        shortcuts: List<ShortcutInfoCompat>,
    ): Boolean = runCatching {
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }.getOrDefault(false)

    fun isRequestPinShortcutSupported(context: Context): Boolean = runCatching {
        ShortcutManagerCompat.isRequestPinShortcutSupported(context)
    }.getOrDefault(false)

    fun requestPinShortcut(
        context: Context,
        shortcut: ShortcutInfoCompat,
    ): Boolean {
        if (!isRequestPinShortcutSupported(context)) return false
        return runCatching {
            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        }.getOrDefault(false)
    }
}
