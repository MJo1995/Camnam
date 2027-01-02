package com.camnam.app.crypto

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.subtle.Ed25519Sign
import java.io.File
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LicenseEngineTest {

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

    private fun createEngine(
        seed: DeviceIdentitySeed = DeviceIdentitySeed("com.camnam.app", "android-id-9f8e7d6c5b4a"),
        publicKey: ByteArray = LicenseEngine.REPLACEABLE_DEV_ED25519_PUBLIC_KEY,
        repo: SecurityPreferencesRepo,
    ): LicenseEngine = LicenseEngine(
        deviceIdentityProvider = object : DeviceIdentityProvider {
            override fun getDeviceIdentitySeed(): DeviceIdentitySeed = seed
        },
        securityPreferencesRepo = repo,
        publicKeyBytes = publicKey,
    )

    private fun createRepo(
        scope: kotlinx.coroutines.CoroutineScope,
        fileName: String = "sec_lic.pb",
    ): SecurityPreferencesRepo {
        val store = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_LIC:$fileName".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        )
        return SecurityPreferencesRepo(store)
    }

    @Test
    fun deviceCodeIsDeterministicAndFormattedAsCrockfordBase32() = runTest {
        val engine = createEngine(repo = createRepo(backgroundScope, "det.pb"))

        val codeA1 = engine.generateDeviceCode("com.camnam.app", "deadbeef01234567")
        val codeA2 = engine.generateDeviceCode("com.camnam.app", "deadbeef01234567")
        val codeB = engine.generateDeviceCode("com.camnam.app", "deadbeef01234568")

        assertEquals(codeA1, codeA2)
        assertNotEquals(codeA1, codeB)
        assertTrue(
            "Expected XXXX-XXXX-XXXX-XXXX Crockford Base32, got $codeA1",
            Regex("^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$")
                .matches(codeA1),
        )
        // Confirm excluded Crockford characters never appear
        for (forbidden in listOf('I', 'L', 'O', 'U')) {
            assertTrue(!codeA1.contains(forbidden))
        }
    }

    @Test
    fun validEd25519SignaturePassesInBase64UrlAndCrockfordBase32AndPersists() = runTest {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "valid.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

        val deviceCode = engine.currentDeviceCode()
        val payload = engine.buildLicensePayload(deviceCode, "PRO")
        assertEquals("CAMNAM_LIC_V1|$deviceCode|PRO", payload.decodeToString())

        val signatureBytes = signer.sign(payload)
        val sigBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes)
        val sigCrockford32 = LicenseEngine.encodeCrockfordBase32(signatureBytes)

        assertEquals(
            LicenseVerificationResult.Valid(deviceCode, "PRO"),
            engine.verifyActivation(deviceCode, "PRO", sigBase64Url),
        )
        assertEquals(
            LicenseVerificationResult.Valid(deviceCode, "PRO"),
            engine.verifyActivation(deviceCode, "pro", sigCrockford32),
        )

        // Activate and verify persisted reload
        val activation = engine.activateForCurrentDevice("PRO", sigBase64Url)
        assertTrue(activation is LicenseVerificationResult.Valid)
        assertEquals(
            LicenseStatus.Licensed(deviceCode, "PRO"),
            engine.verifyPersistedLicense(),
        )
    }

    @Test
    fun tamperedTierWrongDeviceOrBitFlippedSignatureFailsVerification() = runTest {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "tamper.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

        val deviceCode = engine.currentDeviceCode()
        val payload = engine.buildLicensePayload(deviceCode, "PRO")
        val signatureBytes = signer.sign(payload)
        val validSigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes)

        // 1. Tampered tier
        assertTrue(
            engine.verifyActivation(deviceCode, "ENTERPRISE", validSigB64)
                is LicenseVerificationResult.Invalid,
        )

        // 2. Wrong device code
        val otherDeviceCode = engine.generateDeviceCode("com.camnam.app", "different-device-id")
        assertTrue(
            engine.verifyActivation(otherDeviceCode, "PRO", validSigB64)
                is LicenseVerificationResult.Invalid,
        )

        // 3. 1-bit flipped signature
        val flipped = signatureBytes.copyOf()
        flipped[17] = (flipped[17].toInt() xor 0x04).toByte()
        val flippedSigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(flipped)
        assertTrue(
            engine.verifyActivation(deviceCode, "PRO", flippedSigB64)
                is LicenseVerificationResult.Invalid,
        )

        // 4. Garbage input
        assertTrue(
            engine.verifyActivation(deviceCode, "PRO", "not-a-valid-signature")
                is LicenseVerificationResult.Invalid,
        )

        // 5. Pipe delimiter injection in tierCode
        assertTrue(
            engine.verifyActivation(deviceCode, "PRO|ADMIN", validSigB64)
                is LicenseVerificationResult.Invalid,
        )
    }

    @Test
    fun persistedLicenseCopiedToDifferentDeviceOrTamperedReturnsUnlicensed() = runTest {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "cross_device.pb")

        val deviceA = createEngine(
            seed = DeviceIdentitySeed("com.camnam.app", "device-alpha"),
            publicKey = keyPair.publicKey,
            repo = repo,
        )
        val sig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(deviceA.buildLicensePayload(deviceA.currentDeviceCode(), "PRO")))
        assertTrue(deviceA.activateForCurrentDevice("PRO", sig) is LicenseVerificationResult.Valid)
        assertTrue(deviceA.verifyPersistedLicense() is LicenseStatus.Licensed)

        // Loading the same encrypted prefs on a different device must reject
        val deviceB = createEngine(
            seed = DeviceIdentitySeed("com.camnam.app", "device-beta"),
            publicKey = keyPair.publicKey,
            repo = repo,
        )
        assertEquals(
            LicenseStatus.Unlicensed(deviceB.currentDeviceCode()),
            deviceB.verifyPersistedLicense(),
        )

        // Tampering the persisted tier in DataStore must fail re-verification on deviceA too
        repo.saveLicense(deviceA.currentDeviceCode(), sig, "ULTIMATE")
        assertEquals(
            LicenseStatus.Unlicensed(deviceA.currentDeviceCode()),
            deviceA.verifyPersistedLicense(),
        )

        // Tampering persisted licenseDeviceCode must reject even when signature+tier belong to deviceA
        repo.saveLicense(deviceB.currentDeviceCode(), sig, "PRO")
        assertEquals(
            LicenseStatus.Unlicensed(deviceA.currentDeviceCode()),
            deviceA.verifyPersistedLicense(),
        )
    }

    @Test
    fun turkishLocaleLowercaseNormalizationUsesLocaleRoot() = runTest {
        val previousLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            val keyPair = Ed25519Sign.KeyPair.newKeyPair()
            val signer = Ed25519Sign(keyPair.privateKey)
            val repo = createRepo(backgroundScope, "turkish_locale.pb")
            val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

            val deviceCode = engine.currentDeviceCode()
            val payload = engine.buildLicensePayload(deviceCode.lowercase(), "basic_pro")
            assertEquals("CAMNAM_LIC_V1|$deviceCode|BASIC_PRO", payload.decodeToString())

            val sigCrockford = LicenseEngine.encodeCrockfordBase32(signer.sign(payload)).lowercase()
            assertEquals(
                LicenseVerificationResult.Valid(deviceCode, "BASIC_PRO"),
                engine.verifyActivation(deviceCode.lowercase(), "basic_pro", sigCrockford),
            )
        } finally {
            java.util.Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun releaseKeyResolverAcceptsValidNonDevHexKey() {
        // RFC 8032 test vector #2 public key (distinct from vector #1 dev key)
        val nonDevHexUpper = "  3D4017C3E843895A92B70AA74D1B7EBC9C982CCF2EC4968CC0CD55F12AF4660C  "
        val resolved = LicensePublicKeyResolver.resolve(nonDevHexUpper, isDebugBuild = false)
        assertEquals(LicensePublicKeyResolver.ED25519_PUBLIC_KEY_BYTE_LENGTH, resolved.size)
        assertEquals(0x3d.toByte(), resolved[0])
        assertEquals(0x0c.toByte(), resolved[31])
    }

    @Test
    fun releaseKeyResolverRejectsDevKeyInReleaseBuild() {
        assertThrows(IllegalStateException::class.java) {
            LicensePublicKeyResolver.resolve(
                hex = LicensePublicKeyResolver.DEV_ED25519_PUBLIC_KEY_HEX,
                isDebugBuild = false,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            LicensePublicKeyResolver.resolve(
                hex = LicensePublicKeyResolver.DEV_ED25519_PUBLIC_KEY_HEX.uppercase(),
                isDebugBuild = false,
            )
        }
    }

    @Test
    fun releaseKeyResolverRejectsBlankMalformedOrWrongLengthHex() {
        val invalidInputs = listOf(
            "",
            "   ",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af466", // 62 chars
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660caa", // 66 chars
            "zz4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", // non-hex
        )
        for (input in invalidInputs) {
            assertThrows(IllegalStateException::class.java) {
                LicensePublicKeyResolver.resolve(input, isDebugBuild = false)
            }
            assertThrows(IllegalStateException::class.java) {
                LicensePublicKeyResolver.resolve(input, isDebugBuild = true)
            }
        }
    }

    @Test
    fun debugKeyResolverAcceptsDevKeyAndMatchesConstant() {
        val resolved = LicensePublicKeyResolver.resolve(
            hex = LicensePublicKeyResolver.DEV_ED25519_PUBLIC_KEY_HEX,
            isDebugBuild = true,
        )
        assertArrayEquals(LicenseEngine.REPLACEABLE_DEV_ED25519_PUBLIC_KEY, resolved)
    }
}
