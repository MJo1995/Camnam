package com.camnam.app.gateway

import android.content.Context
import androidx.annotation.StringRes

/**
 * Flavor-isolated contract for managing dynamic & pinned launcher shortcuts.
 *
 * - `direct`: manages neutral Quick Record shortcut AND `direct`-only SOS Dashboard shortcut.
 * - `play`: manages neutral Quick Record shortcut ONLY; SOS pinning always returns `false`
 *   and [pinSosButtonLabelResId] is `null`.
 */
interface ShortcutGateway {

    /**
     * Optional string resource for the `S12` "Pin SOS Shortcut" button (`direct` only; `null` in `play`).
     */
    @get:StringRes
    val pinSosButtonLabelResId: Int?
        get() = null

    fun syncDynamicShortcuts(context: Context)

    fun isPinShortcutSupported(context: Context): Boolean

    fun requestPinQuickRecordShortcut(context: Context): Boolean

    fun requestPinSosShortcut(context: Context): Boolean
}
