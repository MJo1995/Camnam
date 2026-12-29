package com.camnam.app.di

import com.camnam.app.compat.AndroidRecentsVisibilityController
import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.gateway.FlavorCapabilities
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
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
    fun provideSafetyEffectExecutor(): SafetyEffectExecutor = SafetyEffectExecutor {
        // Wired to concrete Recording, Alarm, Location, SOS, and SMS engines in Phases 2–3.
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
