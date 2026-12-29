package com.camnam.app.crypto

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultAuthGateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    companion object {
        private lateinit var aead: Aead

        @JvmStatic
        @BeforeClass
        fun initTink() {
            AeadConfig.register()
            val handle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    @Test
    fun pinUnlockInactivityTimeoutAndBackgroundAutoLock() = runTest {
        var virtualClockMs = 1_000L
        val store = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_SEC".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "sec.pb") },
        )
        val repo = SecurityPreferencesRepo(store)
        val gate = VaultAuthGate(repo, PinHasher()) { virtualClockMs }

        assertFalse(gate.hasPinConfigured())
        assertFalse(gate.isUnlocked.value)

        gate.configureVaultPin("482910")
        assertTrue(gate.hasPinConfigured())

        // Wrong PIN rejected
        assertFalse(gate.verifyPinAndUnlock("000000"))
        assertFalse(gate.isUnlocked.value)

        // Valid PIN unlocks
        assertTrue(gate.verifyPinAndUnlock("482910"))
        assertTrue(gate.isUnlocked.value)
        assertTrue(gate.isSessionValid())

        // Activity touch after 100s extends the 2-minute window
        virtualClockMs += 100_000L
        assertTrue(gate.touchActivity())
        virtualClockMs += 100_000L
        assertTrue(gate.isSessionValid())

        // Crossing 120_000ms without touch expires and locks
        virtualClockMs += VaultAuthGate.INACTIVITY_TIMEOUT_MS
        assertFalse(gate.isSessionValid())
        assertFalse(gate.isUnlocked.value)

        // Unlock again and verify ON_STOP backgrounding locks immediately
        assertTrue(gate.verifyPinAndUnlock("482910"))
        assertTrue(gate.isUnlocked.value)
        gate.onProcessBackgrounded()
        assertFalse(gate.isUnlocked.value)
        assertFalse(gate.isSessionValid())
    }
}
