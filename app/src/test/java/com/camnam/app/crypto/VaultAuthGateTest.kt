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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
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

    private fun createRepo(
        scope: kotlinx.coroutines.CoroutineScope,
        fileName: String,
    ): SecurityPreferencesRepo {
        val store = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_SEC:$fileName".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        )
        return SecurityPreferencesRepo(store)
    }

    @Test
    fun pinUnlockReactiveForegroundAutoLockAndBackgroundLock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = createRepo(backgroundScope, "sec.pb")
        val gate = VaultAuthGate(
            securityPreferencesRepo = repo,
            pinHasher = PinHasher(),
            scope = backgroundScope,
            defaultDispatcher = dispatcher,
            clockElapsedMs = { testScheduler.currentTime + 1_000L },
        )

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

        // Activity touch after 100s resets the reactive 2-minute timer
        advanceTimeBy(100_000L)
        runCurrent()
        assertTrue(gate.isUnlocked.value)
        assertTrue(gate.touchActivity())

        advanceTimeBy(100_000L)
        runCurrent()
        assertTrue("Expected unlocked state after touchActivity reset", gate.isUnlocked.value)

        // Advancing another 20s reaches 120s since last touch -> auto-locks REACTIVELY without calling isSessionValid()
        advanceTimeBy(20_000L)
        runCurrent()
        assertFalse("Expected reactive foreground auto-lock at 120s", gate.isUnlocked.value)
        assertFalse(gate.isSessionValid())

        // Unlock again and verify ON_STOP backgrounding locks immediately
        assertTrue(gate.verifyPinAndUnlock("482910"))
        assertTrue(gate.isUnlocked.value)
        gate.onProcessBackgrounded()
        assertFalse(gate.isUnlocked.value)
        assertFalse(gate.isSessionValid())
    }

    @Test(expected = IllegalArgumentException::class)
    fun configureVaultPinRejectsArabicIndicNonAsciiDigits() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = createRepo(backgroundScope, "sec_non_ascii.pb")
        val gate = VaultAuthGate(
            securityPreferencesRepo = repo,
            pinHasher = PinHasher(),
            scope = backgroundScope,
            defaultDispatcher = dispatcher,
            clockElapsedMs = { testScheduler.currentTime + 1_000L },
        )
        gate.configureVaultPin("١٢٣٤٥٦")
    }
}
