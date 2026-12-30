package com.camnam.app.ui.theme

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.camnam.app.R

/**
 * Canonical catalog mapping persisted `ConfigPreferences.neutralNotificationIconId` (`0..3`)
 * to pure-white monochrome notification vector masks and localized labels used by `S12`
 * and foreground service notifications.
 */
data class NeutralPresenceIconOption(
    val id: Int,
    @DrawableRes val iconResId: Int,
    @StringRes val labelResId: Int,
)

object NeutralPresenceIcons {
    const val ICON_SYNC = 0
    const val ICON_GEAR = 1
    const val ICON_SHIELD = 2
    const val ICON_NOTE = 3

    val options: List<NeutralPresenceIconOption> = listOf(
        NeutralPresenceIconOption(
            id = ICON_SYNC,
            iconResId = R.drawable.ic_neutral_sync,
            labelResId = R.string.neutral_icon_sync,
        ),
        NeutralPresenceIconOption(
            id = ICON_GEAR,
            iconResId = R.drawable.ic_neutral_gear,
            labelResId = R.string.neutral_icon_gear,
        ),
        NeutralPresenceIconOption(
            id = ICON_SHIELD,
            iconResId = R.drawable.ic_neutral_shield,
            labelResId = R.string.neutral_icon_shield,
        ),
        NeutralPresenceIconOption(
            id = ICON_NOTE,
            iconResId = R.drawable.ic_neutral_note,
            labelResId = R.string.neutral_icon_note,
        ),
    )

    fun resolve(iconId: Int): NeutralPresenceIconOption =
        options.firstOrNull { it.id == iconId } ?: options.first()
}
