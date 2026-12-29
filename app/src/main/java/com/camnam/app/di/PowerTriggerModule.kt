package com.camnam.app.di

import android.os.SystemClock
import com.camnam.app.engine.power.PowerTriggerEngine
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PowerTriggerModule {

    @Provides
    @Singleton
    fun providePowerTriggerEngine(): PowerTriggerEngine = PowerTriggerEngine(
        clockElapsedMs = SystemClock::elapsedRealtime,
    )
}
