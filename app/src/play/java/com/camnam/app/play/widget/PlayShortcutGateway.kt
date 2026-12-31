package com.camnam.app.play.widget

import android.content.Context
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.ShortcutCompat
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.widget.NeutralShortcutFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `play`-flavor [ShortcutGateway] exposing ONLY the neutral Quick Record shortcut.
 * Zero SOS shortcuts, strings, or actions exist in `play`.
 */
@Singleton
class PlayShortcutGateway @Inject constructor(
    private val neutralShortcutFactory: NeutralShortcutFactory,
) : ShortcutGateway {

    override val pinSosButtonLabelResId: Int? = null

    override fun syncDynamicShortcuts(context: Context) {
        val localizedContext = LocaleCompat.wrapContextForLocale(context)
        val quickRecord = neutralShortcutFactory.buildQuickRecordShortcut(
            context = context,
            localizedContext = localizedContext,
        )
        ShortcutCompat.setDynamicShortcuts(context, listOf(quickRecord))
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

    override fun requestPinSosShortcut(context: Context): Boolean = false
}
