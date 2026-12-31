package com.camnam.app.widget

import android.content.ComponentName
import android.content.Context
import com.camnam.app.compat.TileCompat
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.gateway.WidgetSyncGateway
import com.camnam.app.service.CamNamTileService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Coordinates off-Main-thread refreshes across all external surfaces (home widgets,
 * Quick Settings Tile listening state, and dynamic launcher shortcuts) so permission
 * grants/revocations and EN/AR locale switches never leave stale state or labels.
 *
 * Each surface runs inside its own `runCatching` block so a transient failure in one
 * surface never blocks the others, and execution always happens on `@IoDispatcher`
 * to stay StrictMode-clean on API 29–36.
 */
@Singleton
class ExternalSurfaceSyncCoordinator internal constructor(
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val syncWidgetsAction: () -> Unit,
    private val requestTileSyncAction: () -> Unit,
    private val syncShortcutsAction: () -> Unit,
) {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        widgetSyncGateway: WidgetSyncGateway,
        shortcutGateway: ShortcutGateway,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
        syncWidgetsAction = { widgetSyncGateway.syncAllWidgets(appContext) },
        requestTileSyncAction = {
            TileCompat.requestListeningState(
                context = appContext,
                componentName = ComponentName(appContext, CamNamTileService::class.java),
            )
        },
        syncShortcutsAction = { shortcutGateway.syncDynamicShortcuts(appContext) },
    )

    fun syncAll(includeShortcuts: Boolean = true): Job =
        applicationScope.launch(ioDispatcher) {
            runCatching { syncWidgetsAction() }
            runCatching { requestTileSyncAction() }
            if (includeShortcuts) {
                runCatching { syncShortcutsAction() }
            }
        }
}
