package com.camnam.app.ui.onboarding

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.crypto.DeviceIdentityProvider
import com.camnam.app.crypto.DeviceIdentitySeed
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.crypto.LicenseEngine
import com.camnam.app.crypto.LicenseStatus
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingLicenseViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    companion object {
        private lateinit var aead: Aead
        private val DEVICE_CODE_REGEX = Regex(
            "^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$",
        )

        @JvmStatic
        @BeforeClass
        fun initTink() {
            AeadConfig.register()
            val handle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createRepo(
        scope: kotlinx.coroutines.CoroutineScope,
        fileName: String,
    ): SecurityPreferencesRepo = SecurityPreferencesRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_ONB_LIC:$fileName".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        ),
    )

    private fun createEngine(
        seed: DeviceIdentitySeed = DeviceIdentitySeed("com.camnam.app", "device-seed-001"),
        publicKey: ByteArray,
        repo: SecurityPreferencesRepo,
    ): LicenseEngine = LicenseEngine(
        deviceIdentityProvider = object : DeviceIdentityProvider {
            override fun getDeviceIdentitySeed(): DeviceIdentitySeed = seed
        },
        securityPreferencesRepo = repo,
        publicKeyBytes = publicKey,
    )

    private fun kotlinx.coroutines.test.TestScope.awaitSettled(vm: OnboardingLicenseViewModel) {
        val deadlineNanos = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadlineNanos) {
            runCurrent()
            advanceUntilIdle()
            val s = vm.uiState.value
            if (!s.isLoading && !s.isVerifying) return
            Thread.sleep(5L)
        }
        val s = vm.uiState.value
        throw AssertionError("Timed out waiting for VM to settle: isLoading=${s.isLoading}, isVerifying=${s.isVerifying}, status=${s.licenseStatus}, err=${s.inputError}")
    }

    @Test
    fun `init loads deterministic Crockford Base32 device code with Unverified status`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val repo = createRepo(backgroundScope, "init.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        awaitSettled(vm)

        val state = vm.uiState.value
        assertFalse(state.isLoading)
        assertTrue(DEVICE_CODE_REGEX.matches(state.deviceCode))
        assertEquals(engine.currentDeviceCode(), state.deviceCode)
        assertEquals(LicenseUiStatus.Unverified, state.licenseStatus)
        assertFalse(state.isAlreadyActivated)
    }

    @Test
    fun `valid Base64Url signature activates persists and clears input`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "b64.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)
        val deviceCode = engine.currentDeviceCode()
        val sig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine.buildLicensePayload(deviceCode, "PRO")))

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        awaitSettled(vm)

        vm.onPasteActivationCode("  $sig \n ")
        vm.verifyOffline()
        awaitSettled(vm)

        val state = vm.uiState.value
        assertEquals(LicenseUiStatus.Activated("PRO"), state.licenseStatus)
        assertTrue(state.isAlreadyActivated)
        assertEquals("", state.activationInput)
        assertNull(state.inputError)
        assertEquals(LicenseStatus.Licensed(deviceCode, "PRO"), engine.verifyPersistedLicense())
    }

    @Test
    fun `Crockford Base32 and explicit tier prefix formats activate while preserving Base64 case`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)

        // 1. Bare Crockford Base32 (lowercase accepted)
        val repo1 = createRepo(backgroundScope, "c32.pb")
        val engine1 = createEngine(publicKey = keyPair.publicKey, repo = repo1)
        val code1 = engine1.currentDeviceCode()
        val sig32 = LicenseEngine.encodeCrockfordBase32(signer.sign(engine1.buildLicensePayload(code1, "PRO")))
        val vm1 = OnboardingLicenseViewModel(engine1, testDispatcher)
        awaitSettled(vm1)
        vm1.onActivationInputChanged(sig32.lowercase())
        vm1.verifyOffline()
        awaitSettled(vm1)
        assertEquals(LicenseUiStatus.Activated("PRO"), vm1.uiState.value.licenseStatus)

        // 2. Explicit colon prefix with mixed-case Base64Url signature
        val repo2 = createRepo(backgroundScope, "prefix_colon.pb")
        val engine2 = createEngine(publicKey = keyPair.publicKey, repo = repo2)
        val sigB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine2.buildLicensePayload(engine2.currentDeviceCode(), "PLUS")))
        val parsed = ActivationCodeParser.parse(" plus:\n$sigB64 ")
        assertEquals(ParsedActivationInput("PLUS", sigB64), parsed)
        val vm2 = OnboardingLicenseViewModel(engine2, testDispatcher)
        awaitSettled(vm2)
        vm2.onActivationInputChanged("plus:$sigB64")
        vm2.verifyOffline()
        awaitSettled(vm2)
        assertEquals(LicenseUiStatus.Activated("PLUS"), vm2.uiState.value.licenseStatus)

        // 3. Explicit pipe prefix
        val repo3 = createRepo(backgroundScope, "prefix_pipe.pb")
        val engine3 = createEngine(publicKey = keyPair.publicKey, repo = repo3)
        val sigPipe = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine3.buildLicensePayload(engine3.currentDeviceCode(), "TEAM")))
        val vm3 = OnboardingLicenseViewModel(engine3, testDispatcher)
        awaitSettled(vm3)
        vm3.onActivationInputChanged("TEAM|$sigPipe")
        vm3.verifyOffline()
        awaitSettled(vm3)
        assertEquals(LicenseUiStatus.Activated("TEAM"), vm3.uiState.value.licenseStatus)
    }

    @Test
    fun `malformed code sets MALFORMED_FORMAT without persisting`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val repo = createRepo(backgroundScope, "malformed.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)
        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        advanceUntilIdle()

        vm.onActivationInputChanged("not-a-valid-code")
        vm.verifyOffline()
        advanceUntilIdle()
        assertEquals(LicenseInputError.MALFORMED_FORMAT, vm.uiState.value.inputError)
        assertEquals(LicenseUiStatus.Unverified, vm.uiState.value.licenseStatus)
        assertTrue(engine.verifyPersistedLicense() is LicenseStatus.Unlicensed)

        // Empty remainder after tier prefix must also fail as malformed
        vm.onActivationInputChanged("PRO:")
        vm.verifyOffline()
        advanceUntilIdle()
        assertEquals(LicenseInputError.MALFORMED_FORMAT, vm.uiState.value.inputError)
    }

    @Test
    fun `tampered and wrong-device signatures fail with InvalidSignature and reset on edit`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "invalid.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)
        val deviceCode = engine.currentDeviceCode()
        val validSigBytes = signer.sign(engine.buildLicensePayload(deviceCode, "PRO"))
        val tampered = validSigBytes.copyOf().also { it[5] = (it[5].toInt() xor 0x01).toByte() }
        val tamperedB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(tampered)

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        advanceUntilIdle()

        vm.onActivationInputChanged(tamperedB64)
        vm.verifyOffline()
        advanceUntilIdle()
        assertEquals(LicenseUiStatus.InvalidSignature, vm.uiState.value.licenseStatus)
        assertEquals(LicenseInputError.SIGNATURE_MISMATCH, vm.uiState.value.inputError)
        assertTrue(engine.verifyPersistedLicense() is LicenseStatus.Unlicensed)

        // Editing input clears stale error and resets InvalidSignature badge to Unverified
        vm.onActivationInputChanged("X")
        assertNull(vm.uiState.value.inputError)
        assertEquals(LicenseUiStatus.Unverified, vm.uiState.value.licenseStatus)

        // Wrong-device signature fails verification cleanly
        val otherCode = engine.generateDeviceCode("com.camnam.app", "other-device-999")
        val wrongDeviceSig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine.buildLicensePayload(otherCode, "PRO")))
        vm.onPasteActivationCode(wrongDeviceSig)
        vm.verifyOffline()
        advanceUntilIdle()
        assertEquals(LicenseUiStatus.InvalidSignature, vm.uiState.value.licenseStatus)
        assertEquals(LicenseInputError.SIGNATURE_MISMATCH, vm.uiState.value.inputError)
        assertTrue(engine.verifyPersistedLicense() is LicenseStatus.Unlicensed)
    }

    @Test
    fun `already activated persisted license initializes directly as Activated`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "preactivated.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)
        val sig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine.buildLicensePayload(engine.currentDeviceCode(), "PRO")))
        engine.activateForCurrentDevice("PRO", sig)

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        advanceUntilIdle()

        assertEquals(LicenseUiStatus.Activated("PRO"), vm.uiState.value.licenseStatus)
        assertTrue(vm.uiState.value.isAlreadyActivated)
    }

    @Test
    fun `skipping in basic mode leaves persisted license Unlicensed`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val repo = createRepo(backgroundScope, "skip.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isAlreadyActivated)
        assertEquals(LicenseStatus.Unlicensed(engine.currentDeviceCode()), engine.verifyPersistedLicense())
    }

    @Test
    fun `standard Base64, NBSP and BiDi stripping, wrong tier, case sensitivity, and Turkish locale`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "edges.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)
        val deviceCode = engine.currentDeviceCode()
        val rawProSig = signer.sign(engine.buildLicensePayload(deviceCode, "PRO"))
        val stdBase64 = Base64.getEncoder().encodeToString(rawProSig)
        val base64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(rawProSig)

        // 1. Standard Base64 with NBSP and BiDi isolate markers + whitespace
        val noisyStd = "\u2066 PRO\u00A0|\n${stdBase64.chunked(20).joinToString("\u200B \n")} \u2069"
        assertEquals(ParsedActivationInput("PRO", stdBase64), ActivationCodeParser.parse(noisyStd))

        // 2. Parser edge cases: invalid/empty prefixes
        assertNull(ActivationCodeParser.parse("   \u00A0\u2066\u2069  "))
        assertNull(ActivationCodeParser.parse("PRO|"))
        assertEquals(
            ParsedActivationInput("PRO", ":$base64Url"),
            ActivationCodeParser.parse(":$base64Url"),
        )
        assertEquals(
            ParsedActivationInput("PRO", "|$base64Url"),
            ActivationCodeParser.parse("|$base64Url"),
        )
        assertEquals(
            ParsedActivationInput("PRO", "PRO!:$base64Url"),
            ActivationCodeParser.parse("PRO!:$base64Url"),
        )
        val longPrefix = "A".repeat(25)
        assertEquals(
            ParsedActivationInput("PRO", "$longPrefix:$base64Url"),
            ActivationCodeParser.parse("$longPrefix:$base64Url"),
        )

        // 3. Turkish locale must not produce dotted capital I when uppercasing tierCode ("elite" -> "ELITE")
        val originalLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals("ELITE", ActivationCodeParser.parse("elite:$base64Url")?.tierCode)
        } finally {
            java.util.Locale.setDefault(originalLocale)
        }

        val vm = OnboardingLicenseViewModel(engine, testDispatcher)
        awaitSettled(vm)

        // 4. Blank verifyOffline is a safe no-op
        vm.onActivationInputChanged("   ")
        vm.verifyOffline()
        assertNull(vm.uiState.value.inputError)
        assertEquals(LicenseUiStatus.Unverified, vm.uiState.value.licenseStatus)

        // 5. Wrong tier ("PRO" signature submitted as "TEAM") fails verification
        vm.onActivationInputChanged("TEAM:$base64Url")
        vm.verifyOffline()
        awaitSettled(vm)
        assertEquals(LicenseUiStatus.InvalidSignature, vm.uiState.value.licenseStatus)
        assertEquals(LicenseInputError.SIGNATURE_MISMATCH, vm.uiState.value.inputError)

        // 6. Uppercasing a mixed-case Base64Url signature fails (proves case preservation matters)
        val uppercased = base64Url.uppercase(java.util.Locale.ROOT)
        if (uppercased != base64Url) {
            vm.onActivationInputChanged(uppercased)
            vm.verifyOffline()
            awaitSettled(vm)
            assertEquals(LicenseUiStatus.InvalidSignature, vm.uiState.value.licenseStatus)
        }

        // 7. Noisy standard Base64 activates cleanly
        vm.onPasteActivationCode(noisyStd)
        vm.verifyOffline()
        awaitSettled(vm)
        assertEquals(LicenseUiStatus.Activated("PRO"), vm.uiState.value.licenseStatus)
    }

    @Test
    fun `refreshStatus picks up activation performed by another screen and storage fault reports STORAGE_ERROR`() = runTest(testDispatcher) {
        val keyPair = Ed25519Sign.KeyPair.newKeyPair()
        val signer = Ed25519Sign(keyPair.privateKey)
        val repo = createRepo(backgroundScope, "refresh.pb")
        val engine = createEngine(publicKey = keyPair.publicKey, repo = repo)

        val s01Vm = OnboardingLicenseViewModel(engine, testDispatcher)
        awaitSettled(s01Vm)
        assertFalse(s01Vm.uiState.value.isAlreadyActivated)

        // Simulate activation happening in S02, then user presses Back to S01 (ON_RESUME -> refreshStatus)
        val sig = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign(engine.buildLicensePayload(engine.currentDeviceCode(), "PRO")))
        engine.activateForCurrentDevice("PRO", sig)
        s01Vm.refreshStatus()
        awaitSettled(s01Vm)
        assertTrue(s01Vm.uiState.value.isAlreadyActivated)

        // Failing DataStore write after valid Ed25519 check must surface STORAGE_ERROR (not SIGNATURE_MISMATCH)
        val failingStore = object : androidx.datastore.core.DataStore<SecurityPreferences> {
            override val data: kotlinx.coroutines.flow.Flow<SecurityPreferences> =
                kotlinx.coroutines.flow.flowOf(SecurityPreferences())
            override suspend fun updateData(
                transform: suspend (SecurityPreferences) -> SecurityPreferences,
            ): SecurityPreferences = throw java.io.IOException("Simulated disk full")
        }
        val failingRepo = SecurityPreferencesRepo(failingStore)
        val failingEngine = createEngine(publicKey = keyPair.publicKey, repo = failingRepo)
        val failingVm = OnboardingLicenseViewModel(failingEngine, testDispatcher)
        awaitSettled(failingVm)
        failingVm.onActivationInputChanged(sig)
        failingVm.verifyOffline()
        awaitSettled(failingVm)
        assertEquals(LicenseInputError.STORAGE_ERROR, failingVm.uiState.value.inputError)
        assertEquals(LicenseUiStatus.Unverified, failingVm.uiState.value.licenseStatus)
    }
}
