package com.camnam.app.di

import com.camnam.app.engine.location.AndroidCellTowerReader
import com.camnam.app.engine.location.AndroidPlatformLocationSource
import com.camnam.app.engine.location.CellTowerReader
import com.camnam.app.engine.location.FixQualityScorer
import com.camnam.app.engine.location.LocationClock
import com.camnam.app.engine.location.PlatformLocationSource
import com.camnam.app.engine.location.SystemLocationClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class LocationBindingsModule {

    @Binds
    @Singleton
    abstract fun bindPlatformLocationSource(
        impl: AndroidPlatformLocationSource,
    ): PlatformLocationSource

    @Binds
    @Singleton
    abstract fun bindCellTowerReader(
        impl: AndroidCellTowerReader,
    ): CellTowerReader
}

@Module
@InstallIn(SingletonComponent::class)
object LocationModule {

    @Provides
    @Singleton
    fun provideFixQualityScorer(): FixQualityScorer = FixQualityScorer()

    @Provides
    @Singleton
    fun provideLocationClock(): LocationClock = SystemLocationClock
}
