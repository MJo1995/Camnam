package com.camnam.app.crypto

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import com.camnam.app.di.IoDispatcher
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Pure-Kotlin Tink AEAD serializer for Jetpack DataStore storing encrypted JSON payloads
 * with per-file Associated Authenticated Data (AAD) to prevent cross-file ciphertext swaps.
 */
class EncryptedJsonSerializer<T>(
    private val aeadProvider: () -> Aead,
    private val associatedData: ByteArray,
    private val kSerializer: KSerializer<T>,
    override val defaultValue: T,
    private val json: Json = DEFAULT_JSON,
) : Serializer<T> {

    override suspend fun readFrom(input: InputStream): T {
        val ciphertext = input.readBytes()
        if (ciphertext.isEmpty()) return defaultValue
        return try {
            val plaintextBytes = aeadProvider().decrypt(ciphertext, associatedData)
            json.decodeFromString(kSerializer, plaintextBytes.decodeToString())
        } catch (e: GeneralSecurityException) {
            throw CorruptionException("Failed to decrypt Tink AEAD DataStore payload", e)
        } catch (e: SerializationException) {
            throw CorruptionException("Failed to decode DataStore JSON payload", e)
        }
    }

    override suspend fun writeTo(t: T, output: OutputStream) {
        val plaintextBytes = json.encodeToString(kSerializer, t).encodeToByteArray()
        val ciphertext = aeadProvider().encrypt(plaintextBytes, associatedData)
        output.write(ciphertext)
    }

    companion object {
        val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

/**
 * Creates Tink AEAD-encrypted Jetpack DataStore instances backed by Android Keystore
 * master key `android-keystore://camnam_datastore_kek_v1` under `context.filesDir/datastore/`.
 *
 * Strictly replaces deprecated `androidx.security:security-crypto`.
 */
@Singleton
class EncryptedDataStoreFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val aeadLock = Any()

    @Volatile
    private var cachedAead: Aead? = null

    /**
     * Lazily initializes and caches the hardware-backed Tink AES256_GCM [Aead] primitive.
     */
    fun getAead(): Aead {
        cachedAead?.let { return it }
        return synchronized(aeadLock) {
            cachedAead?.let { return@synchronized it }
            AeadConfig.register()
            val keysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(context, TINK_KEYSET_NAME, TINK_KEYSET_PREF_FILE)
                .withKeyTemplate(KeyTemplates.get(KEY_TEMPLATE_AES256_GCM))
                .withMasterKeyUri(KeystoreManager.DATASTORE_MASTER_KEY_URI)
                .build()
                .keysetHandle
            keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java).also {
                cachedAead = it
            }
        }
    }

    /**
     * Creates an encrypted [DataStore] stored strictly under `context.filesDir/datastore/<fileName>`.
     *
     * Directory creation and `.nomedia` setup run lazily inside `produceFile` on [ioDispatcher]
     * (never synchronously on the main thread during DI construction).
     *
     * @param failClosedOnCorruption When `true` (used for `camnam_security_prefs.pb`), disables
     *   destructive default-value replacement so transient Keystore/AEAD errors never wipe
     *   Vault PIN, SMS secret PIN, or offline license state.
     */
    fun <T> create(
        fileName: String,
        kSerializer: KSerializer<T>,
        defaultValue: T,
        failClosedOnCorruption: Boolean = false,
    ): DataStore<T> {
        val serializer = EncryptedJsonSerializer(
            aeadProvider = ::getAead,
            associatedData = "CAMNAM_DS_V1:$fileName".encodeToByteArray(),
            kSerializer = kSerializer,
            defaultValue = defaultValue,
        )
        return DataStoreFactory.create(
            serializer = serializer,
            corruptionHandler = if (failClosedOnCorruption) {
                null
            } else {
                ReplaceFileCorruptionHandler { defaultValue }
            },
            scope = CoroutineScope(SupervisorJob() + ioDispatcher),
            produceFile = {
                val datastoreDir = ensureDataStoreDirectory()
                File(datastoreDir, fileName)
            },
        )
    }

    private fun ensureDataStoreDirectory(): File {
        val filesDir = context.filesDir
        filesDir.mkdirs()
        val rootNoMedia = File(filesDir, ".nomedia")
        if (!rootNoMedia.exists()) {
            rootNoMedia.createNewFile()
        }
        return File(filesDir, DATASTORE_SUBDIR).apply { mkdirs() }
    }

    companion object {
        const val DATASTORE_SUBDIR = "datastore"
        const val TINK_KEYSET_PREF_FILE = "camnam_tink_keyset_prefs"
        const val TINK_KEYSET_NAME = "camnam_datastore_aead_keyset"
        const val KEY_TEMPLATE_AES256_GCM = "AES256_GCM"
    }
}
