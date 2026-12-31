package com.camnam.app.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.camnam.app.R
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.TileCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.receiver.BootReconcileOrchestrator
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared (`direct` + `play`) neutral Quick Settings Tile (`docs/UI_UX_SPEC.md §4.3`,
 * `docs/ARCHITECTURE.md §3.1, §6.1`).
 *
 * Lifecycle & Battery Invariants:
 * - Observes coordinator & preferences ONLY between [onStartListening] and [onStopListening].
 * - Cancels its listener coroutine immediately in [onStopListening] and [onDestroy] (zero idle drain).
 * - Dispatches [SafetyEvent.QsTileRecordToggle] on `@ApplicationScope` so shade collapse
 *   (which triggers [onStopListening] immediately) never cancels the toggle dispatch.
 * - Isolates all API-versioned `Tile` / `TileService` calls inside [TileCompat].
 */
@AndroidEntryPoint
class CamNamTileService : TileService() {

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    lateinit var bootReconcileOrchestrator: BootReconcileOrchestrator

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private var listenerJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listenerJob?.cancel()

        // Immediate synchronous render from current in-memory coordinator state (no disk I/O on Main).
        renderTile(
            state = safetyCoordinator.snapshot.value.state,
            customTitle = null,
            neutralIconId = 0,
            hasCameraPermission = hasCameraPermission(),
            localizedContext = this,
        )

        listenerJob = applicationScope.launch(ioDispatcher) {
            combine(
                safetyCoordinator.snapshot.map { it.state },
                configPreferencesRepo.data
                    .map { it.neutralNotificationTitle to it.neutralNotificationIconId }
                    .catch { emit("" to 0) },
            ) { state, (customTitle, iconId) ->
                TileRenderModel(
                    state = state,
                    customTitle = customTitle,
                    neutralIconId = iconId,
                    hasCameraPermission = hasCameraPermission(),
                )
            }
                .distinctUntilChanged()
                .collect { model ->
                    val localizedContext = LocaleCompat.wrapContextForLocale(this@CamNamTileService)
                    withContext(Dispatchers.Main.immediate) {
                        renderTile(
                            state = model.state,
                            customTitle = model.customTitle,
                            neutralIconId = model.neutralIconId,
                            hasCameraPermission = model.hasCameraPermission,
                            localizedContext = localizedContext,
                        )
                    }
                }
        }
    }

    override fun onStopListening() {
        listenerJob?.cancel()
        listenerJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listenerJob?.cancel()
        listenerJob = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val action = QsTilePolicy.resolveClickAction(
            state = safetyCoordinator.snapshot.value.state,
            hasCameraPermission = hasCameraPermission(),
        )
        when (action) {
            QsTileClickAction.DISPATCH_TOGGLE -> {
                val elapsedMs = SystemClock.elapsedRealtime()
                // Run on @ApplicationScope so shade collapse (onStopListening) never cancels dispatch.
                applicationScope.launch(ioDispatcher) {
                    runCatching { bootReconcileOrchestrator.ensureReconciledAndAwaitSettled() }
                    safetyCoordinator.dispatch(
                        SafetyEvent.QsTileRecordToggle(elapsedMs = elapsedMs),
                    )
                }
            }

            QsTileClickAction.OPEN_SETUP -> {
                val intent = Intent(this, MainActivity::class.java).apply {
                    this.action = Intent.ACTION_MAIN
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                }
                runCatching { TileCompat.startActivityAndCollapseCompat(this, intent) }
            }

            QsTileClickAction.IGNORE -> Unit
        }
    }

    private fun renderTile(
        state: SafetyState,
        customTitle: String?,
        neutralIconId: Int,
        hasCameraPermission: Boolean,
        localizedContext: android.content.Context,
    ) {
        val tile = qsTile ?: return
        val visualState = QsTilePolicy.resolveVisualState(state, hasCameraPermission)
        val defaultRecordLabel = localizedContext.getString(R.string.qs_tile_label)
        val neutralLabel = QsTilePolicy.resolveNeutralTileLabel(
            customTitle = customTitle,
            defaultRecordLabel = defaultRecordLabel,
        )
        val iconResId = NotificationCompatExt.resolveNeutralIconResId(neutralIconId)
        val tileIcon = runCatching { Icon.createWithResource(this, iconResId) }.getOrNull()

        val tileState: Int
        val label: CharSequence
        val subtitle: CharSequence
        val contentDescription: CharSequence

        when (visualState) {
            QsTileVisualState.INACTIVE_READY -> {
                tileState = Tile.STATE_INACTIVE
                label = neutralLabel
                subtitle = localizedContext.getString(R.string.qs_tile_subtitle_ready)
                contentDescription = localizedContext.getString(
                    R.string.qs_tile_cd_ready,
                    neutralLabel,
                )
            }

            QsTileVisualState.ACTIVE_RECORDING -> {
                tileState = Tile.STATE_ACTIVE
                label = localizedContext.getString(R.string.qs_tile_label_recording)
                subtitle = localizedContext.getString(R.string.qs_tile_subtitle_tap_to_stop)
                contentDescription = localizedContext.getString(
                    R.string.qs_tile_cd_recording,
                    neutralLabel,
                )
            }

            QsTileVisualState.UNAVAILABLE_SAVING -> {
                tileState = Tile.STATE_UNAVAILABLE
                label = neutralLabel
                subtitle = localizedContext.getString(R.string.qs_tile_subtitle_saving)
                contentDescription = localizedContext.getString(
                    R.string.qs_tile_cd_saving,
                    neutralLabel,
                )
            }

            QsTileVisualState.UNAVAILABLE_EMERGENCY -> {
                tileState = Tile.STATE_UNAVAILABLE
                label = neutralLabel
                subtitle = localizedContext.getString(R.string.qs_tile_subtitle_emergency)
                contentDescription = localizedContext.getString(
                    R.string.qs_tile_cd_emergency,
                    neutralLabel,
                )
            }

            QsTileVisualState.UNAVAILABLE_SETUP -> {
                tileState = Tile.STATE_UNAVAILABLE
                label = neutralLabel
                subtitle = localizedContext.getString(R.string.qs_tile_subtitle_setup_required)
                contentDescription = localizedContext.getString(
                    R.string.qs_tile_cd_setup_required,
                    neutralLabel,
                )
            }
        }

        TileCompat.updateTile(
            tile = tile,
            state = tileState,
            label = label,
            subtitle = subtitle,
            icon = tileIcon,
            contentDescription = contentDescription,
        )
    }

    private fun hasCameraPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private data class TileRenderModel(
        val state: SafetyState,
        val customTitle: String,
        val neutralIconId: Int,
        val hasCameraPermission: Boolean,
    )
}
