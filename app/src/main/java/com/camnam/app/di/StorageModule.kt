package com.camnam.app.di

import com.camnam.app.crypto.KeystoreManager
import com.camnam.app.crypto.VaultKeyProvider
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class StorageModule {

    @Binds
    @Singleton
    abstract fun bindVaultKeyProvider(impl: KeystoreManager): VaultKeyProvider
}
