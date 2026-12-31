package com.camnam.app.direct.widget

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import com.camnam.app.R
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.ShortcutCompat
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.widget.NeutralShortcutFactory
import com.camnam.app.widget.ShortcutPolicy
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `direct`-flavor [ShortcutGateway] exposing both:
 * 1. Neutral Quick Record shortcut (`ID_QUICK_RECORD`).
 * 2. `direct`-only SOS Dashboard shortcut (`ID_SOS`), which opens `S06` cleanly
 *    (never fires a 1-tap pocket instant SOS).
 */
@Singleton
class DirectShortcutGateway @Inject constructor(
    private val neutralShortcutFactory: NeutralShortcutFactory,
) : ShortcutGateway {

    override val pinSosButtonLabelResId: Int = R.string.shortcut_sos_pin_button

    override fun syncDynamicShortcuts(context: Context) {
        val localizedContext = LocaleCompat.wrapContextForLocale(context)
        val shortcuts = listOf(
            neutralShortcutFactory.buildQuickRecordShortcut(
                context = context,
                localizedContext = localizedContext,
            ),
            buildSosShortcut(
                context = context,
                localizedContext = localizedContext,
            ),
        )
        ShortcutCompat.setDynamicShortcuts(context, shortcuts)
    }

    override fun isPinShortcutSupported(context: Context): Boolean =
        ShortcutCompat.isRequestPinShortcutSupported(context)

    override fun requestPinQuickRecordShortcut(context: Context): Boolean {
        val shortcut = neutralShortcutFactory.buildQuickRecordShortcut(
            context = context,
            localizedContext = context,
        )
        return ShortcutCompat.requestPinShortcut(context, shortcut)
    }

    override fun requestPinSosShortcut(context: Context): Boolean {
        val shortcut = buildSosShortcut(
            context = context,
            localizedContext = context,
        )
        return ShortcutCompat.requestPinShortcut(context, shortcut)
    }

    private fun buildSosShortcut(
        context: Context,
        localizedContext: Context,
    ): ShortcutInfoCompat = ShortcutCompat.buildShortcutInfo(
        context = context,
        shortcutId = ShortcutPolicy.ID_SOS,
        shortLabel = localizedContext.getString(R.string.shortcut_sos_short_label),
        longLabel = localizedContext.getString(R.string.shortcut_sos_long_label),
        iconResId = R.drawable.ic_neutral_shield,
        target = ShortcutPolicy.TARGET_SOS,
    )
}
