package com.camnam.app.data

import androidx.datastore.core.DataStore
import com.camnam.app.crypto.EncryptedDataStoreFactory
import com.camnam.app.crypto.PinHashResult
import com.camnam.app.crypto.PinHasher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

/**
 * Schema for `camnam_security_prefs.pb` (Tink AEAD encrypted) per `ARCHITECTURE.md §5.2`.
 */
@Serializable
data class SecurityPreferences(
    val vaultPinHashB64: String = "",
    val vaultPinSaltB64: String = "",
    val vaultPinIterations: Int = PinHasher.DEFAULT_ITERATIONS,
    val smsSecretPin: String = "",
    val biometricEnabled: Boolean = false,
    val licenseDeviceCode: String = "",
    val licenseSignatureB64: String = "",
    val licenseVerifiedTier: String = "",
    val vaultPinFailedAttempts: Int = 0,
    val vaultPinLockoutUntilEpochMs: Long = 0L,
) {
    val hasVaultPin: Boolean
        get() = vaultPinHashB64.isNotBlank() && vaultPinSaltB64.isNotBlank()
}

@Singleton
class SecurityPreferencesRepo internal constructor(
    private val dataStore: DataStore<SecurityPreferences>,
) {
    @Inject
    constructor(factory: EncryptedDataStoreFactory) : this(
        dataStore = factory.create(
            fileName = FILE_NAME,
            kSerializer = SecurityPreferences.serializer(),
            defaultValue = SecurityPreferences(),
            failClosedOnCorruption = true,
        ),
    )

    val data: Flow<SecurityPreferences> = dataStore.data

    suspend fun current(): SecurityPreferences = dataStore.data.first()

    suspend fun update(
        transform: (SecurityPreferences) -> SecurityPreferences,
    ): SecurityPreferences = dataStore.updateData(transform)

    suspend fun saveVaultPinHash(result: PinHashResult): SecurityPreferences = update { prefs ->
        prefs.copy(
            vaultPinHashB64 = result.hashBase64,
            vaultPinSaltB64 = result.saltBase64,
            vaultPinIterations = result.iterations,
        )
    }

    suspend fun setSmsSecretPin(pin: String): SecurityPreferences = update { prefs ->
        prefs.copy(smsSecretPin = pin)
    }

    suspend fun setBiometricEnabled(enabled: Boolean): SecurityPreferences = update { prefs ->
        prefs.copy(biometricEnabled = enabled)
    }

    suspend fun saveLicense(
        deviceCode: String,
        signatureB64: String,
        verifiedTier: String,
    ): SecurityPreferences = update { prefs ->
        prefs.copy(
            licenseDeviceCode = deviceCode,
            licenseSignatureB64 = signatureB64,
            licenseVerifiedTier = verifiedTier,
        )
    }

    companion object {
        const val FILE_NAME = "camnam_security_prefs.pb"
    }
}
