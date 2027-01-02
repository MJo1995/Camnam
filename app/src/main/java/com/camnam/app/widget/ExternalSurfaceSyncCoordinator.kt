package com.camnam.app.widget

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.compat.TileCompat
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.gateway.WidgetSyncGateway
import com.camnam.app.service.CamNamTileService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Immutable snapshot of all external-surface-visible state (`ISS-16`).
 * Any change in coordinator state, Safe Simulation flag, camera permission, active app locale,
 * or neutral presence triggers a single off-Main-thread widget & QS Tile sync; unchanged
 * consecutive foreground resumes are skipped cleanly.
 */
data class ExternalSurfaceFingerprint(
    val state: SafetyState,
    val safeSimulationEnabled: Boolean,
    val hasCameraPermission: Boolean,
    val languageTag: String,
    val neutralTitle: String,
    val neutralIconId: Int,
)

/**
 * Coordinates diff-gated, off-Main-thread refreshes across home-screen widgets and the
 * Quick Settings Tile (`ISS-16`, `DEC-01` — launcher shortcuts permanently removed).
 *
 * - Serializes sync checks via [syncMutex] on `@IoDispatcher` (StrictMode-clean on API 29–36).
 * - Skips redundant widget & QS Tile IPCs on `MainActivity.onResume()` whenever state,
 *   camera permission, locale, Safe Simulation, and neutral presence are unchanged.
 * - Isolates widget vs tile failures so one transient error never blocks the other, and only
 *   advances [lastSyncedFingerprint] when both surfaces succeed so the next resume can recover.
 */
@Singleton
class ExternalSurfaceSyncCoordinator internal constructor(
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val fingerprintProvider: suspend () -> ExternalSurfaceFingerprint,
    private val syncWidgetsAction: () -> Unit,
    private val requestTileSyncAction: () -> Unit,
) {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        safetyCoordinator: SafetyCoordinator,
        configPreferencesRepo: ConfigPreferencesRepo,
        widgetSyncGateway: WidgetSyncGateway,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        applicationScope = applicationScope,
        ioDispatcher = ioDispatcher,
        fingerprintProvider = {
            captureFingerprint(
                appContext = appContext,
                safetyCoordinator = safetyCoordinator,
                configPreferencesRepo = configPreferencesRepo,
            )
        },
        syncWidgetsAction = { widgetSyncGateway.syncAllWidgets(appContext) },
        requestTileSyncAction = {
            TileCompat.requestListeningState(
                context = appContext,
                componentName = ComponentName(appContext, CamNamTileService::class.java),
            )
        },
    )

    private val syncMutex = Mutex()
    private var lastSyncedFingerprint: ExternalSurfaceFingerprint? = null

    /**
     * Syncs widgets and QS Tile ONLY when the current [ExternalSurfaceFingerprint] differs from
     * the last successfully synced fingerprint (or when [force] is `true`, e.g., after an explicit
     * live locale switch).
     */
    fun syncIfChanged(
        fingerprintOverride: ExternalSurfaceFingerprint? = null,
        force: Boolean = false,
    ): Job = applicationScope.launch(ioDispatcher) {
        syncMutex.withLock {
            val currentFingerprint = try {
                fingerprintOverride ?: fingerprintProvider()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }

            if (!force && currentFingerprint != null && currentFingerprint == lastSyncedFingerprint) {
                return@withLock
            }

            val widgetsOk = runCatching { syncWidgetsAction() }.isSuccess
            val tileOk = runCatching { requestTileSyncAction() }.isSuccess
            if (widgetsOk && tileOk && currentFingerprint != null) {
                lastSyncedFingerprint = currentFingerprint
            }
        }
    }

    /**
     * Unconditionally syncs widgets and QS Tile (used on explicit locale switches).
     */
    fun syncAll(): Job = syncIfChanged(force = true)

    companion object {
        private suspend fun captureFingerprint(
            appContext: Context,
            safetyCoordinator: SafetyCoordinator,
            configPreferencesRepo: ConfigPreferencesRepo,
        ): ExternalSurfaceFingerprint {
            val snapshot = safetyCoordinator.snapshot.value
            val prefs = try {
                configPreferencesRepo.current()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ConfigPreferences()
            }
            val hasCamera = runCatching {
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            val languageTag = runCatching {
                LocaleCompat.getCurrentLanguageTag(appContext)
            }.getOrDefault(LocaleCompat.LANG_EN)

            return ExternalSurfaceFingerprint(
                state = snapshot.state,
                safeSimulationEnabled = snapshot.telemetry.safeSimulationEnabled,
                hasCameraPermission = hasCamera,
                languageTag = languageTag,
                neutralTitle = prefs.neutralNotificationTitle,
                neutralIconId = prefs.neutralNotificationIconId,
            )
        }
    }
}
