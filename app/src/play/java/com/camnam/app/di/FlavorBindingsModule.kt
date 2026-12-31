package com.camnam.app.di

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
import com.camnam.app.play.NoOpBatteryAlertGateway
import com.camnam.app.play.NoOpCallDispatchGateway
import com.camnam.app.play.NoOpDeviceAdminGateway
import com.camnam.app.play.NoOpFlavorSafetyEffectGateway
import com.camnam.app.play.NoOpFullScreenIntentGateway
import com.camnam.app.play.NoOpRemoteGpsGateway
import com.camnam.app.play.NoOpSimMonitorGateway
import com.camnam.app.play.NoOpSmsDispatchGateway
import com.camnam.app.play.NoOpTrampolineLaunchGateway
import com.camnam.app.play.PlayCapabilities
import com.camnam.app.play.widget.PlayShortcutGateway
import com.camnam.app.play.widget.PlayWidgetSyncGateway
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class FlavorBindingsModule {

    @Binds
    @Singleton
    abstract fun bindFlavorCapabilities(impl: PlayCapabilities): FlavorCapabilities

    @Binds
    @Singleton
    abstract fun bindSmsDispatchGateway(impl: NoOpSmsDispatchGateway): SmsDispatchGateway

    @Binds
    @Singleton
    abstract fun bindCallDispatchGateway(impl: NoOpCallDispatchGateway): CallDispatchGateway

    @Binds
    @Singleton
    abstract fun bindDeviceAdminGateway(impl: NoOpDeviceAdminGateway): DeviceAdminGateway

    @Binds
    @Singleton
    abstract fun bindSimMonitorGateway(impl: NoOpSimMonitorGateway): SimMonitorGateway

    @Binds
    @Singleton
    abstract fun bindTrampolineLaunchGateway(
        impl: NoOpTrampolineLaunchGateway,
    ): TrampolineLaunchGateway

    @Binds
    @Singleton
    abstract fun bindBatteryAlertGateway(impl: NoOpBatteryAlertGateway): BatteryAlertGateway

    @Binds
    @Singleton
    abstract fun bindRemoteGpsGateway(impl: NoOpRemoteGpsGateway): RemoteGpsGateway

    @Binds
    @Singleton
    abstract fun bindFlavorSafetyEffectGateway(
        impl: NoOpFlavorSafetyEffectGateway,
    ): FlavorSafetyEffectGateway

    @Binds
    @Singleton
    abstract fun bindFullScreenIntentGateway(
        impl: NoOpFullScreenIntentGateway,
    ): FullScreenIntentGateway

    @Binds
    @Singleton
    abstract fun bindWidgetSyncGateway(impl: PlayWidgetSyncGateway): WidgetSyncGateway

    @Binds
    @Singleton
    abstract fun bindShortcutGateway(impl: PlayShortcutGateway): ShortcutGateway

    @Binds
    @Singleton
    abstract fun bindFlavorNavContributor(
        impl: com.camnam.app.play.navigation.PlayFlavorNavContributor,
    ): com.camnam.app.ui.navigation.FlavorNavContributor
}
