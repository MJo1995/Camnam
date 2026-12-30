package com.camnam.app.di

import com.camnam.app.ui.antitheft.AndroidAntiTheftEnvironmentProvider
import com.camnam.app.ui.antitheft.AntiTheftEnvironmentProvider
import com.camnam.app.ui.components.AndroidBiometricCapabilityProvider
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.navigation.AndroidReadinessSummaryProvider
import com.camnam.app.ui.navigation.ReadinessSummaryProvider
import com.camnam.app.ui.readiness.AndroidReadinessEnvironmentProvider
import com.camnam.app.ui.readiness.ReadinessEnvironmentProvider
import com.camnam.app.ui.record.AndroidRecordEnvironmentProvider
import com.camnam.app.ui.record.RecordEnvironmentProvider
import com.camnam.app.ui.timer.AndroidSafetyTimerEnvironmentProvider
import com.camnam.app.ui.timer.SafetyTimerEnvironmentProvider
import com.camnam.app.ui.vault.AndroidVaultMediaPreviewPort
import com.camnam.app.ui.vault.VaultMediaPreviewPort
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class UiModule {

    @Binds
    @Singleton
    abstract fun bindReadinessEnvironmentProvider(
        impl: AndroidReadinessEnvironmentProvider,
    ): ReadinessEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindReadinessSummaryProvider(
        impl: AndroidReadinessSummaryProvider,
    ): ReadinessSummaryProvider

    @Binds
    @Singleton
    abstract fun bindBiometricCapabilityProvider(
        impl: AndroidBiometricCapabilityProvider,
    ): BiometricCapabilityProvider

    @Binds
    @Singleton
    abstract fun bindRecordEnvironmentProvider(
        impl: AndroidRecordEnvironmentProvider,
    ): RecordEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindSafetyTimerEnvironmentProvider(
        impl: AndroidSafetyTimerEnvironmentProvider,
    ): SafetyTimerEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindAntiTheftEnvironmentProvider(
        impl: AndroidAntiTheftEnvironmentProvider,
    ): AntiTheftEnvironmentProvider

    @Binds
    @Singleton
    abstract fun bindVaultMediaPreviewPort(
        impl: AndroidVaultMediaPreviewPort,
    ): VaultMediaPreviewPort
}
