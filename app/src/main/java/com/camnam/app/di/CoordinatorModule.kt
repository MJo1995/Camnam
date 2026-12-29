package com.camnam.app.di

import android.content.Context
import android.os.SystemClock
import com.camnam.app.compat.AndroidRecentsVisibilityController
import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.VaultRepository
import com.camnam.app.engine.recording.RecordingEngine
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.receiver.AndroidChargingStateProvider
import com.camnam.app.receiver.AndroidWatchdogLauncher
import com.camnam.app.receiver.ChargingStateProvider
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.RecordingService
import com.camnam.app.service.WatchdogService
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi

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
    ): SafetyConfigProvider = SafetyConfigProvider {
        SafetyCoordinatorConfig(isDirectFlavor = capabilities.isDirectFlavor)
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
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
    ): SafetyEffectExecutor = SafetyEffectExecutor { effect ->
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
                // Remaining hardware/service effects (Alarm, SafetyTimer, SOS, SMS)
                // are wired sequentially in T-16 through T-23.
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
        effectDispatcher = ioDispatcher,
        configProvider = configProvider,
        recentsVisibilityController = recentsVisibilityController,
        effectExecutor = effectExecutor,
        cooldownGuard = cooldownGuard,
    )
}
