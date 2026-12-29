package com.camnam.app.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wrapped per-file Data Encryption Key (DEK) stored in a `.cnv` header.
 */
data class WrappedDek(
    val iv: ByteArray,
    val ciphertextWithTag: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WrappedDek) return false
        return iv.contentEquals(other.iv) && ciphertextWithTag.contentEquals(other.ciphertextWithTag)
    }

    override fun hashCode(): Int = 31 * iv.contentHashCode() + ciphertextWithTag.contentHashCode()
}

/**
 * Key-wrapping boundary separating pure-JVM streaming crypto from Android Keystore hardware APIs.
 */
interface VaultKeyProvider {
    fun wrapDek(dekBytes: ByteArray): WrappedDek
    fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray
    fun hasVaultKek(): Boolean
    fun destroyVaultKek()
}

/**
 * Manages CamNam's hardware-backed Android Keystore KEK (`camnam_vault_kek_v1`).
 *
 * Security invariants:
 * - Prefers StrongBox (`setIsStrongBoxBacked(true)`) with clean fallback to TEE.
 * - Keeps `setInvalidatedByBiometricEnrollment(false)` so enrolling a new fingerprint never
 *   permanently bricks existing encrypted vault media; interactive access is gated by VaultAuthGate.
 * - Deleting `camnam_vault_kek_v1` via [destroyVaultKek] provides instant cryptographic erasure
 *   for P1 RemoteWipe.
 */
@Singleton
class KeystoreManager @Inject constructor() : VaultKeyProvider {

    private val lock = Any()

    override fun wrapDek(dekBytes: ByteArray): WrappedDek {
        require(dekBytes.size == VaultStreamFormat.DEK_SIZE_BYTES) {
            "DEK must be ${VaultStreamFormat.DEK_SIZE_BYTES} bytes"
        }
        val kek = getOrCreateVaultKek()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, kek)
        val iv = cipher.iv
        require(iv.size == VaultStreamFormat.KEK_WRAP_IV_SIZE) {
            "Unexpected Keystore GCM IV length: ${iv.size}"
        }
        val wrapped = cipher.doFinal(dekBytes)
        require(wrapped.size == VaultStreamFormat.WRAPPED_DEK_SIZE) {
            "Unexpected wrapped DEK length: ${wrapped.size}"
        }
        return WrappedDek(iv = iv, ciphertextWithTag = wrapped)
    }

    override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
        require(iv.size == VaultStreamFormat.KEK_WRAP_IV_SIZE) {
            "Invalid KEK wrap IV length: ${iv.size}"
        }
        require(wrappedDekWithTag.size == VaultStreamFormat.WRAPPED_DEK_SIZE) {
            "Invalid wrapped DEK length: ${wrappedDekWithTag.size}"
        }
        val kek = synchronized(lock) { getExistingVaultKek() }
            ?: throw IllegalStateException("Vault KEK '$VAULT_KEK_ALIAS' is missing or destroyed")
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val spec = GCMParameterSpec(VaultStreamFormat.GCM_TAG_SIZE_BITS, iv)
        cipher.init(Cipher.DECRYPT_MODE, kek, spec)
        return cipher.doFinal(wrappedDekWithTag)
    }

    override fun hasVaultKek(): Boolean = synchronized(lock) {
        loadKeyStore().containsAlias(VAULT_KEK_ALIAS)
    }

    override fun destroyVaultKek() {
        synchronized(lock) {
            val keyStore = loadKeyStore()
            if (keyStore.containsAlias(VAULT_KEK_ALIAS)) {
                keyStore.deleteEntry(VAULT_KEK_ALIAS)
            }
        }
    }

    fun getOrCreateVaultKek(): SecretKey = synchronized(lock) {
        val existing = getExistingVaultKek()
        if (existing != null) return existing
        return generateVaultKek(preferStrongBox = true)
    }

    private fun getExistingVaultKek(): SecretKey? {
        val keyStore = loadKeyStore()
        if (!keyStore.containsAlias(VAULT_KEK_ALIAS)) return null
        return keyStore.getKey(VAULT_KEK_ALIAS, null) as? SecretKey
    }

    private fun generateVaultKek(preferStrongBox: Boolean): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER,
        )
        if (preferStrongBox) {
            try {
                keyGenerator.init(buildKeyGenSpec(useStrongBox = true))
                return keyGenerator.generateKey()
            } catch (_: StrongBoxUnavailableException) {
                // Fall back to TEE when hardware StrongBox is unavailable.
            } catch (_: ProviderException) {
                // Some OEM Keymaster implementations throw ProviderException for StrongBox.
            }
        }
        keyGenerator.init(buildKeyGenSpec(useStrongBox = false))
        return keyGenerator.generateKey()
    }

    private fun buildKeyGenSpec(useStrongBox: Boolean): KeyGenParameterSpec =
        KeyGenParameterSpec.Builder(
            VAULT_KEK_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setInvalidatedByBiometricEnrollment(false)
            .setIsStrongBoxBacked(useStrongBox)
            .build()

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }

    companion object {
        const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val VAULT_KEK_ALIAS = "camnam_vault_kek_v1"
        const val DATASTORE_KEK_ALIAS = "camnam_datastore_kek_v1"
        const val DATASTORE_MASTER_KEY_URI = "android-keystore://$DATASTORE_KEK_ALIAS"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
