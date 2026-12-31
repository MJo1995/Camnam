package com.camnam.app.play.widget

import android.content.Context
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.WidgetSyncGateway
import com.camnam.app.widget.QuickRecordWidgetProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/**
 * Play-flavor [WidgetSyncGateway] syncing `QuickRecordWidgetProvider` only (zero SOS widget).
 */
@Singleton
class PlayWidgetSyncGateway @Inject constructor(
    private val safetyCoordinator: SafetyCoordinator,
    private val configPreferencesRepo: ConfigPreferencesRepo,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : WidgetSyncGateway {

    override fun syncAllWidgets(context: Context) {
        QuickRecordWidgetProvider.syncAll(
            context = context,
            safetyCoordinator = safetyCoordinator,
            configPreferencesRepo = configPreferencesRepo,
            scope = applicationScope,
            ioDispatcher = ioDispatcher,
        )
    }
}
