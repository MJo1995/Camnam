package com.camnam.app.di

import com.camnam.app.ui.navigation.AndroidReadinessSummaryProvider
import com.camnam.app.ui.navigation.ReadinessSummaryProvider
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
    abstract fun bindReadinessSummaryProvider(
        impl: AndroidReadinessSummaryProvider,
    ): ReadinessSummaryProvider
}
