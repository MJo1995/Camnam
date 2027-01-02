package com.camnam.app.di

import android.os.SystemClock
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.direct.AndroidDirectTelemetryPort
import com.camnam.app.direct.AndroidDirectTrackingServicePort
import com.camnam.app.direct.DirectCapabilities
import com.camnam.app.direct.DirectFullScreenIntentGateway
import com.camnam.app.direct.DirectSafetyEffectGateway
import com.camnam.app.direct.DirectTelemetryPort
import com.camnam.app.direct.DirectTrackingServicePort
import com.camnam.app.direct.admin.AndroidDevicePolicyPort
import com.camnam.app.direct.admin.AndroidIntruderCameraPort
import com.camnam.app.direct.admin.AndroidRecoveryLockLauncher
import com.camnam.app.direct.admin.AndroidRecoveryOverlayPlatformPort
import com.camnam.app.direct.admin.DevicePolicyPort
import com.camnam.app.direct.admin.DirectDeviceAdminGateway
import com.camnam.app.direct.admin.IntruderCameraPort
import com.camnam.app.direct.admin.RecoveryLockLauncher
import com.camnam.app.direct.admin.RecoveryOverlayPlatformPort
import com.camnam.app.direct.battery.AndroidBatteryReceiverPort
import com.camnam.app.direct.battery.BatteryReceiverPort
import com.camnam.app.direct.battery.DirectBatteryAlertGateway
import com.camnam.app.direct.call.AndroidPlatformCallPlacer
import com.camnam.app.direct.call.DirectCallDispatchGateway
import com.camnam.app.direct.call.PlatformCallPlacer
import com.camnam.app.direct.shizuku.AndroidRemoteGpsPlatformPort
import com.camnam.app.direct.shizuku.RemoteGpsPlatformPort
import com.camnam.app.direct.shizuku.ShizukuRemoteGpsGateway
import com.camnam.app.direct.sim.AndroidSimSubscriptionPort
import com.camnam.app.direct.sim.DirectSimMonitorGateway
import com.camnam.app.direct.sim.SimSubscriptionPort
import com.camnam.app.direct.sms.AndroidPlatformSmsSender
import com.camnam.app.direct.sms.PlatformSmsSender
import com.camnam.app.direct.sms.SimulationSmsDecorator
import com.camnam.app.direct.sms.SmsEngine
import com.camnam.app.direct.sms.SmsRateLimiter
import com.camnam.app.direct.sos.AndroidTrackingWakeLockPort
import com.camnam.app.direct.sos.TrackingWakeLockPort
import com.camnam.app.direct.trampoline.AndroidTrampolinePlatformPort
import com.camnam.app.direct.trampoline.DirectTrampolineLaunchGateway
import com.camnam.app.direct.trampoline.TrampolinePlatformPort
import com.camnam.app.direct.widget.DirectShortcutGateway
import com.camnam.app.direct.widget.DirectWidgetSyncGateway
import com.camnam.app.gateway.BatteryAlertGateway
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.FlavorSafetyEffectGateway
import com.camnam.app.gateway.FullScreenIntentGateway
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.ShortcutGateway
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.WidgetSyncGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class FlavorBindingsModule {

    @Binds
    @Singleton
    abstract fun bindFlavorCapabilities(impl: DirectCapabilities): FlavorCapabilities

    @Binds
    @Singleton
    abstract fun bindSmsDispatchGateway(impl: SimulationSmsDecorator): SmsDispatchGateway

    @Binds
    @Singleton
    abstract fun bindPlatformSmsSender(impl: AndroidPlatformSmsSender): PlatformSmsSender

    @Binds
    @Singleton
    abstract fun bindCallDispatchGateway(impl: DirectCallDispatchGateway): CallDispatchGateway

    @Binds
    @Singleton
    abstract fun bindPlatformCallPlacer(impl: AndroidPlatformCallPlacer): PlatformCallPlacer

    @Binds
    @Singleton
    abstract fun bindTrackingWakeLockPort(impl: AndroidTrackingWakeLockPort): TrackingWakeLockPort

    @Binds
    @Singleton
    abstract fun bindTrackingAlarmScheduler(
        impl: com.camnam.app.direct.sos.AndroidTrackingAlarmScheduler,
    ): com.camnam.app.direct.sos.TrackingAlarmScheduler

    @Binds
    @Singleton
    abstract fun bindDeviceAdminGateway(impl: DirectDeviceAdminGateway): DeviceAdminGateway

    @Binds
    @Singleton
    abstract fun bindDevicePolicyPort(impl: AndroidDevicePolicyPort): DevicePolicyPort

    @Binds
    @Singleton
    abstract fun bindIntruderCameraPort(impl: AndroidIntruderCameraPort): IntruderCameraPort

    @Binds
    @Singleton
    abstract fun bindRecoveryOverlayPlatformPort(
        impl: AndroidRecoveryOverlayPlatformPort,
    ): RecoveryOverlayPlatformPort

    @Binds
    @Singleton
    abstract fun bindRecoveryLockLauncher(
        impl: AndroidRecoveryLockLauncher,
    ): RecoveryLockLauncher

    @Binds
    @Singleton
    abstract fun bindFullScreenIntentGateway(
        impl: DirectFullScreenIntentGateway,
    ): FullScreenIntentGateway

    @Binds
    @Singleton
    abstract fun bindFlavorSafetyEffectGateway(
        impl: DirectSafetyEffectGateway,
    ): FlavorSafetyEffectGateway

    @Binds
    @Singleton
    abstract fun bindDirectTelemetryPort(impl: AndroidDirectTelemetryPort): DirectTelemetryPort

    @Binds
    @Singleton
    abstract fun bindDirectTrackingServicePort(
        impl: AndroidDirectTrackingServicePort,
    ): DirectTrackingServicePort

    @Binds
    @Singleton
    abstract fun bindSimSubscriptionPort(impl: AndroidSimSubscriptionPort): SimSubscriptionPort

    @Binds
    @Singleton
    abstract fun bindSimMonitorGateway(impl: DirectSimMonitorGateway): SimMonitorGateway

    @Binds
    @Singleton
    abstract fun bindBatteryReceiverPort(impl: AndroidBatteryReceiverPort): BatteryReceiverPort

    @Binds
    @Singleton
    abstract fun bindBatteryAlertGateway(impl: DirectBatteryAlertGateway): BatteryAlertGateway

    @Binds
    @Singleton
    abstract fun bindTrampolinePlatformPort(
        impl: AndroidTrampolinePlatformPort,
    ): TrampolinePlatformPort

    @Binds
    @Singleton
    abstract fun bindTrampolineLaunchGateway(
        impl: DirectTrampolineLaunchGateway,
    ): TrampolineLaunchGateway

    @Binds
    @Singleton
    abstract fun bindRemoteGpsPlatformPort(
        impl: AndroidRemoteGpsPlatformPort,
    ): RemoteGpsPlatformPort

    @Binds
    @Singleton
    abstract fun bindRemoteGpsGateway(impl: ShizukuRemoteGpsGateway): RemoteGpsGateway

    @Binds
    @Singleton
    abstract fun bindWidgetSyncGateway(impl: DirectWidgetSyncGateway): WidgetSyncGateway

    @Binds
    @Singleton
    abstract fun bindShortcutGateway(impl: DirectShortcutGateway): ShortcutGateway

    @Binds
    @Singleton
    abstract fun bindFlavorNavContributor(
        impl: com.camnam.app.direct.navigation.DirectFlavorNavContributor,
    ): com.camnam.app.ui.navigation.FlavorNavContributor

    @Binds
    @Singleton
    abstract fun bindSosEnvironmentProvider(
        impl: com.camnam.app.ui.sos.AndroidSosEnvironmentProvider,
    ): com.camnam.app.ui.sos.SosEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindBatteryAlertsEnvironmentProvider(
        impl: com.camnam.app.ui.antitheft.AndroidBatteryAlertsEnvironmentProvider,
    ): com.camnam.app.ui.antitheft.BatteryAlertsEnvironmentProvider
}

@Module
@InstallIn(SingletonComponent::class)
object DirectSmsModule {

    @Provides
    @Singleton
    fun provideSmsRateLimiter(): SmsRateLimiter =
        SmsRateLimiter(clockElapsedMs = SystemClock::elapsedRealtime)

    @Provides
    @Singleton
    fun provideTrampolineTokenStore(): com.camnam.app.direct.trampoline.TrampolineTokenStore =
        com.camnam.app.direct.trampoline.TrampolineTokenStore(
            elapsedClockMs = SystemClock::elapsedRealtime,
        )

    @Provides
    @Singleton
    fun provideSimulationSmsDecorator(
        platformSmsSender: PlatformSmsSender,
        rateLimiter: SmsRateLimiter,
        simulationLogStore: SimulationLogStore,
        configPreferencesRepo: ConfigPreferencesRepo,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        fieldDiagnosticStore: com.camnam.app.data.FieldDiagnosticStore,
    ): SimulationSmsDecorator {
        val smsEngine = SmsEngine(
            platformSmsSender = platformSmsSender,
            rateLimiter = rateLimiter,
            preferredOutboundSubIdProvider = {
                configPreferencesRepo.current().preferredSmsSubscriptionId
                    .takeIf(SmsEngine::isConcreteSubscriptionId)
            },
            onDiagnosticError = { tag, throwable ->
                fieldDiagnosticStore.recordAsync(
                    severity = com.camnam.app.data.DiagnosticSeverity.ENGINE_ERROR,
                    tag = tag,
                    throwable = throwable,
                )
            },
        )
        return SimulationSmsDecorator(
            delegate = smsEngine,
            simulationLogStore = simulationLogStore,
            isSimulationEnabled = SimulationSmsDecorator.buildFailSafePredicate(
                readLiveFlag = { safetyCoordinatorProvider.get().snapshot.value.telemetry.safeSimulationEnabled },
                readPersistedFlag = { configPreferencesRepo.current().safeSimulationModeEnabled },
            ),
        )
    }
}
