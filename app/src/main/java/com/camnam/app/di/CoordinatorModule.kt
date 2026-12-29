package com.camnam.app.di

import android.content.Context
import android.os.SystemClock
import com.camnam.app.compat.AndroidRecentsVisibilityController
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.PowerButtonAction
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.VaultRepository
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.engine.recording.RecordingEngine
import com.camnam.app.engine.timer.SafetyTimerEngine
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.receiver.AndroidChargingStateProvider
import com.camnam.app.receiver.AndroidWatchdogLauncher
import com.camnam.app.receiver.ChargingStateProvider
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.AlarmMode
import com.camnam.app.service.AlarmService
import com.camnam.app.service.RecordingService
import com.camnam.app.service.WatchdogService
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

@Module
@InstallIn(SingletonComponent::class)
abstract class CoordinatorBindingsModule {

    @Binds
    @Singleton
    abstract fun bindRecentsVisibilityController(
        impl: AndroidRecentsVisibilityController,
    ): RecentsVisibilityController

    @Binds
    @Singleton
    abstract fun bindWatchdogLauncher(
        impl: AndroidWatchdogLauncher,
    ): WatchdogLauncher

    @Binds
    @Singleton
    abstract fun bindChargingStateProvider(
        impl: AndroidChargingStateProvider,
    ): ChargingStateProvider
}

@Module
@InstallIn(SingletonComponent::class)
object CoordinatorModule {

    @Provides
    @Singleton
    fun provideSafetyConfigProvider(
        capabilities: FlavorCapabilities,
        configPreferencesRepo: ConfigPreferencesRepo,
        deviceAdminGateway: DeviceAdminGateway,
        @ApplicationScope applicationScope: CoroutineScope,
    ): SafetyConfigProvider {
        // Non-blocking in-memory mirror of encrypted ConfigPreferences so the reducer
        // reads current user settings synchronously without ever calling runBlocking.
        val cachedPrefs = configPreferencesRepo.data.stateIn(
            scope = applicationScope,
            started = SharingStarted.Eagerly,
            initialValue = ConfigPreferences(),
        )
        return SafetyConfigProvider {
            val prefs = cachedPrefs.value
            val powerAction = when (prefs.power4xAction.trim().uppercase(Locale.ROOT)) {
                "STEALTH_RECORD" -> PowerButtonAction.STEALTH_RECORD
                "SOS" -> PowerButtonAction.SOS
                else -> PowerButtonAction.DISABLED
            }
            val lens = if (prefs.recLens.trim().equals("FRONT", ignoreCase = true)) {
                CameraLens.FRONT
            } else {
                CameraLens.BACK
            }
            SafetyCoordinatorConfig(
                isDirectFlavor = capabilities.isDirectFlavor,
                powerButtonAction = powerAction,
                sosCountdownSeconds = prefs.sosCountdownSec,
                sosBypassCountdown = prefs.sosBypassCountdown,
                sosAutoCallEnabled = prefs.sosAutoCallEnabled,
                emergencyContactsCount = prefs.emergencyContacts().size,
                sosTrackingIntervalMinutes = prefs.sosTrackingIntervalMin.coerceAtLeast(1),
                antiTheftTrackingIntervalMinutes = prefs.sosTrackingIntervalMin.coerceAtLeast(1),
                recordingLens = lens,
                recordingAudioEnabled = prefs.recAudioEnabled,
                recordingTorchDefault = prefs.recTorchEnabled,
                deviceAdminActive = deviceAdminGateway.isAdminActive(),
                safeChargingReassuranceEnabled = prefs.safeChargingReassuranceEnabled,
            )
        }
    }

    @Provides
    @Singleton
    fun provideSafetyEffectExecutor(
        @ApplicationContext context: Context,
        capabilities: FlavorCapabilities,
        runtimeStateRepo: RuntimeStateRepo,
        vaultRepository: VaultRepository,
        simMonitorGateway: SimMonitorGateway,
        watchdogLauncher: WatchdogLauncher,
        recordingEngine: RecordingEngine,
        sirenStrobeEngine: SirenStrobeEngine,
        safetyTimerEngine: SafetyTimerEngine,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
    ): SafetyEffectExecutor = SafetyEffectExecutor { effect ->
        fun startAlarmWithWatchdogFallback(
            mode: AlarmMode,
            withTorch: Boolean,
            overrideDnd: Boolean,
        ) {
            val started = AlarmService.start(
                context = context,
                mode = mode,
                withTorch = withTorch,
                overrideDnd = overrideDnd,
            )
            if (!started) {
                val hostedInWatchdog = WatchdogService.startFallbackAlarm(
                    context = context,
                    mode = mode,
                    withTorch = withTorch,
                    overrideDnd = overrideDnd,
                )
                if (!hostedInWatchdog) {
                    // Last-resort direct playback + high-priority notification so alarm never silently fails.
                    sirenStrobeEngine.start(withTorch = withTorch, overrideDnd = overrideDnd)
                    val notification = AlarmService.buildAlarmNotification(context, mode)
                    val manager = context.getSystemService(android.app.NotificationManager::class.java)
                    runCatching {
                        manager?.notify(AlarmService.FALLBACK_NOTIFICATION_ID, notification)
                    }
                }
            }
        }

        when (effect) {
            is SafetyEffect.StartRecording -> {
                val started = RecordingService.start(
                    context = context,
                    sessionId = effect.sessionId,
                    lensFacing = effect.lensFacing,
                    audioEnabled = effect.audioEnabled,
                    torchEnabled = effect.torchEnabled,
                )
                if (!started) {
                    safetyCoordinatorProvider.get().dispatch(
                        SafetyEvent.FgsStartNotAllowed(
                            targetService = RecordingService.SERVICE_NAME,
                            reason = "Background camera/microphone FGS start blocked",
                            elapsedMs = SystemClock.elapsedRealtime(),
                        ),
                    )
                }
            }

            is SafetyEffect.ToggleRecordingTorch -> {
                recordingEngine.setTorchEnabled(effect.sessionId, effect.enabled)
            }

            is SafetyEffect.FlushRecording -> {
                val result = recordingEngine.stopAndFinalizeAtomic(
                    sessionId = effect.sessionId,
                    discardStaging = effect.discardStaging,
                )
                RecordingService.stop(context)
                safetyCoordinatorProvider.get().dispatch(
                    SafetyEvent.MediaFlushCompleted(
                        sessionId = result.sessionId,
                        encryptedFileId = result.encryptedFileId,
                        error = result.error,
                        elapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
            }

            is SafetyEffect.StartSafetyTimerAlarm -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.SAFETY_TIMER_ALARM,
                    withTorch = false,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartAlarmFlash -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.ANTI_THEFT_ALARM_FLASH,
                    withTorch = true,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartManualSiren -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.MANUAL_SIREN,
                    withTorch = effect.withTorch,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartChargerAlarm -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.CHARGER_ALARM,
                    withTorch = false,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StopAlarmAndTorch -> {
                sirenStrobeEngine.stop(restoreVolumeAndDnd = effect.restoreVolumeAndDnd)
                AlarmService.stop(context)
                WatchdogService.stopFallbackAlarm(
                    context = context,
                    restoreVolumeAndDnd = effect.restoreVolumeAndDnd,
                )
            }

            is SafetyEffect.ScheduleSafetyTimer -> {
                safetyTimerEngine.scheduleMainExpiry(effect.mainDeadlineEpochMs)
            }

            is SafetyEffect.ScheduleSafetyTimerGrace -> {
                safetyTimerEngine.scheduleGraceExpiry(effect.graceDeadlineEpochMs)
            }

            SafetyEffect.CancelSafetyTimerAlarms -> {
                safetyTimerEngine.cancelAll()
            }

            SafetyEffect.NotifySafetyTimerGraceCheckIn -> {
                safetyTimerEngine.postGraceCheckInNotification()
            }

            is SafetyEffect.PersistRuntimeState -> {
                runCatching { runtimeStateRepo.persist(effect.persisted) }
            }

            SafetyEffect.SweepOrphanedStagingFiles -> {
                runCatching { vaultRepository.recoverOrphanedStagingFiles() }
            }

            SafetyEffect.VerifyActiveSimsPostBoot -> {
                if (capabilities.supportsSimMonitor) {
                    runCatching { simMonitorGateway.verifyActiveSims() }
                }
            }

            is SafetyEffect.UpdateChargerAlarmMonitoring -> {
                if (effect.armed) {
                    watchdogLauncher.startWatchdog()
                } else if (!capabilities.runsPersistentWatchdog) {
                    WatchdogService.stopIfIdle(context)
                }
            }

            else -> {
                // Remaining direct-flavor effects (SOS, SMS, DeviceAdmin, RemoteWipe)
                // are wired sequentially in Phase 3 (T-17 through T-23).
            }
        }
    }

    @Provides
    @Singleton
    fun provideCooldownGuard(): CooldownGuard = CooldownGuard()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideSafetyCoordinator(
        @ApplicationScope applicationScope: CoroutineScope,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        configProvider: SafetyConfigProvider,
        recentsVisibilityController: RecentsVisibilityController,
        effectExecutor: SafetyEffectExecutor,
        cooldownGuard: CooldownGuard,
    ): SafetyCoordinator = SafetyCoordinator(
        scope = applicationScope,
        reducerDispatcher = defaultDispatcher.limitedParallelism(1),
        effectDispatcher = ioDispatcher.limitedParallelism(1),
        configProvider = configProvider,
        recentsVisibilityController = recentsVisibilityController,
        effectExecutor = effectExecutor,
        cooldownGuard = cooldownGuard,
    )
}
