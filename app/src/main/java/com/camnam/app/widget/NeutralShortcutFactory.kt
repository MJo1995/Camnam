package com.camnam.app.widget

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import com.camnam.app.R
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ShortcutCompat
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.service.QsTilePolicy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Shared neutral-presence Quick Record [ShortcutInfoCompat] builder used by both
 * `direct` and `play` [com.camnam.app.gateway.ShortcutGateway] implementations.
 *
 * Maintains an atomic volatile in-memory snapshot of neutral title & icon updated on
 * `@IoDispatcher` so shortcut construction never blocks the Main thread or blocks on disk I/O.
 */
@Singleton
class NeutralShortcutFactory @Inject constructor(
    configPreferencesRepo: ConfigPreferencesRepo,
    @ApplicationScope applicationScope: CoroutineScope,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    private data class NeutralPresence(
        val title: String,
        val iconId: Int,
    )

    @Volatile
    private var cachedPresence: NeutralPresence = NeutralPresence(title = "", iconId = 0)

    init {
        applicationScope.launch(ioDispatcher) {
            configPreferencesRepo.data
                .map { NeutralPresence(it.neutralNotificationTitle, it.neutralNotificationIconId) }
                .distinctUntilChanged()
                .catch { emit(NeutralPresence(title = "", iconId = 0)) }
                .collect { presence ->
                    cachedPresence = presence
                }
        }
    }

    fun updateCachedNeutralPresence(
        neutralTitle: String,
        neutralIconId: Int,
    ) {
        cachedPresence = NeutralPresence(title = neutralTitle, iconId = neutralIconId)
    }

    fun buildQuickRecordShortcut(
        context: Context,
        localizedContext: Context = context,
    ): ShortcutInfoCompat {
        val presence = cachedPresence
        val defaultShortLabel = localizedContext.getString(R.string.shortcut_quick_record_short_label)
        val shortLabel = QsTilePolicy.resolveNeutralTileLabel(
            customTitle = presence.title,
            defaultRecordLabel = defaultShortLabel,
        )
        val longLabel = localizedContext.getString(R.string.shortcut_quick_record_long_label)
        val iconResId = NotificationCompatExt.resolveNeutralIconResId(presence.iconId)

        return ShortcutCompat.buildShortcutInfo(
            context = context,
            shortcutId = ShortcutPolicy.ID_QUICK_RECORD,
            shortLabel = shortLabel,
            longLabel = longLabel,
            iconResId = iconResId,
            target = ShortcutPolicy.TARGET_QUICK_RECORD,
        )
    }
}
