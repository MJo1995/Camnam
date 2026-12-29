package com.camnam.app.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedDataStoreTest {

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
    fun tinkEncryptedRepositoriesRoundTripAndHidePlaintextOnDisk() = runTest {
        val secFile = File(tempFolder.root, SecurityPreferencesRepo.FILE_NAME)
        val secStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "CAMNAM_DS_V1:${SecurityPreferencesRepo.FILE_NAME}".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = backgroundScope,
            produceFile = { secFile },
        )
        val secRepo = SecurityPreferencesRepo(secStore)
        secRepo.setSmsSecretPin("994411")
        secRepo.setBiometricEnabled(true)

        val loadedSec = secRepo.current()
        assertEquals("994411", loadedSec.smsSecretPin)
        assertTrue(loadedSec.biometricEnabled)
        assertFalse(
            "Plaintext secret PIN must never appear on disk",
            secFile.readText(Charsets.ISO_8859_1).contains("994411"),
        )

        val cfgFile = File(tempFolder.root, ConfigPreferencesRepo.FILE_NAME)
        val cfgStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "CAMNAM_DS_V1:${ConfigPreferencesRepo.FILE_NAME}".encodeToByteArray(),
                kSerializer = ConfigPreferences.serializer(),
                defaultValue = ConfigPreferences(),
            ),
            scope = backgroundScope,
            produceFile = { cfgFile },
        )
        val cfgRepo = ConfigPreferencesRepo(cfgStore)
        cfgRepo.update {
            it.copy(
                onboardingCompleted = true,
                emergencyContact1Name = "Mom",
                emergencyContact1Phone = "+201001112222",
                safeSimulationModeEnabled = true,
            )
        }
        val loadedCfg = cfgRepo.current()
        assertTrue(loadedCfg.onboardingCompleted)
        assertEquals(1, loadedCfg.emergencyContacts().size)
        assertEquals("+201001112222", loadedCfg.emergencyContacts().first().phone)
        assertTrue(loadedCfg.safeSimulationModeEnabled)

        val rtFile = File(tempFolder.root, RuntimeStateRepo.FILE_NAME)
        val rtStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "CAMNAM_DS_V1:${RuntimeStateRepo.FILE_NAME}".encodeToByteArray(),
                kSerializer = RuntimeStatePreferences.serializer(),
                defaultValue = RuntimeStatePreferences(),
            ),
            scope = backgroundScope,
            produceFile = { rtFile },
        )
        val rtRepo = RuntimeStateRepo(rtStore)
        rtRepo.setChargerAlarmArmed(true)
        assertTrue(rtRepo.current().chargerAlarmArmed)
    }

    @Test(expected = CorruptionException::class)
    fun crossFileCiphertextSwapRejectedByPerFileAad() = runTest {
        val securitySerializer = EncryptedJsonSerializer(
            aeadProvider = { aead },
            associatedData = "CAMNAM_DS_V1:${SecurityPreferencesRepo.FILE_NAME}".encodeToByteArray(),
            kSerializer = SecurityPreferences.serializer(),
            defaultValue = SecurityPreferences(),
        )
        val configSerializer = EncryptedJsonSerializer(
            aeadProvider = { aead },
            associatedData = "CAMNAM_DS_V1:${ConfigPreferencesRepo.FILE_NAME}".encodeToByteArray(),
            kSerializer = ConfigPreferences.serializer(),
            defaultValue = ConfigPreferences(),
        )
        val out = ByteArrayOutputStream()
        securitySerializer.writeTo(SecurityPreferences(smsSecretPin = "123456"), out)
        configSerializer.readFrom(ByteArrayInputStream(out.toByteArray()))
    }

    @Test(expected = CorruptionException::class)
    fun corruptedSecurityPreferencesFailsClosedWithoutResettingDefaults() = runTest {
        val secFile = File(tempFolder.root, "corrupted_${SecurityPreferencesRepo.FILE_NAME}").apply {
            writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
        }
        val secStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "CAMNAM_DS_V1:${SecurityPreferencesRepo.FILE_NAME}".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            corruptionHandler = null, // Matches SecurityPreferencesRepo failClosedOnCorruption = true
            scope = backgroundScope,
            produceFile = { secFile },
        )
        SecurityPreferencesRepo(secStore).current()
    }
}
