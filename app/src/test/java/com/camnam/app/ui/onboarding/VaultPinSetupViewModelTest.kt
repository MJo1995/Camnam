package com.camnam.app.ui.onboarding

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.crypto.PinHasher
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.components.SecureFlagRefCounter
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
class VaultPinSetupViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val pinHasher = PinHasher()
    private var virtualWallMs = 1_700_000_000_000L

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

    @Before
    fun setUp() {
        virtualWallMs = 1_700_000_000_000L
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createSecurityRepo(scope: CoroutineScope, fileName: String): SecurityPreferencesRepo =
        SecurityPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SEC:$fileName".encodeToByteArray(),
                    kSerializer = SecurityPreferences.serializer(),
                    defaultValue = SecurityPreferences(),
                ),
                scope = scope,
                produceFile = { File(tempFolder.root, fileName) },
            ),
        )

    private fun createConfigRepo(scope: CoroutineScope, fileName: String): ConfigPreferencesRepo =
        ConfigPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_CFG:$fileName".encodeToByteArray(),
                    kSerializer = ConfigPreferences.serializer(),
                    defaultValue = ConfigPreferences(),
                ),
                scope = scope,
                produceFile = { File(tempFolder.root, fileName) },
            ),
        )

    private fun fakeBiometric(capability: BiometricCapability): BiometricCapabilityProvider =
        object : BiometricCapabilityProvider {
            override fun checkCapability(): BiometricCapability = capability
        }

    private fun enterPin(vm: VaultPinSetupViewModel, pin: String) {
        pin.forEach { vm.onDigitEntered(it) }
    }

    private fun TestScope.awaitIdle(vm: VaultPinSetupViewModel) {
        val deadlineNanos = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadlineNanos) {
            runCurrent()
            advanceUntilIdle()
            val s = vm.uiState.value
            if (!s.isInitializing && !s.isBusy) return
            Thread.sleep(5L)
        }
        val s = vm.uiState.value
        throw AssertionError("VM timed out: isInit=${s.isInitializing}, isBusy=${s.isBusy}, step=${s.step}")
    }

    @Test
    fun `rejects all identical digit PINs from 000000 to 999999 with shake`() = runTest(testDispatcher) {
        val vm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = createSecurityRepo(backgroundScope, "weak_sec.pb"),
            configPreferencesRepo = createConfigRepo(backgroundScope, "weak_cfg.pb"),
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)

        var expectedShakes = 0
        for (digit in '0'..'9') {
            enterPin(vm, digit.toString().repeat(6))
            expectedShakes += 1
            val s = vm.uiState.value
            assertEquals(VaultPinSetupStep.CREATE_PIN, s.step)
            assertEquals(0, s.enteredLength)
            assertEquals(VaultPinError.PIN_TOO_PREDICTABLE, s.error)
            assertEquals(expectedShakes, s.shakeTrigger)
        }
    }

    @Test
    fun `confirm mismatch shakes clears dots and matching confirm advances to biometric step`() = runTest(testDispatcher) {
        val vm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = createSecurityRepo(backgroundScope, "confirm_sec.pb"),
            configPreferencesRepo = createConfigRepo(backgroundScope, "confirm_cfg.pb"),
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)

        enterPin(vm, "135790")
        assertEquals(VaultPinSetupStep.CONFIRM_PIN, vm.uiState.value.step)
        assertEquals(0, vm.uiState.value.enteredLength)

        enterPin(vm, "135791")
        assertEquals(VaultPinSetupStep.CONFIRM_PIN, vm.uiState.value.step)
        assertEquals(0, vm.uiState.value.enteredLength)
        assertEquals(VaultPinError.CONFIRMATION_MISMATCH, vm.uiState.value.error)
        assertEquals(1, vm.uiState.value.shakeTrigger)

        vm.onDigitEntered('1')
        vm.onDigitEntered('3')
        assertEquals(2, vm.uiState.value.enteredLength)
        vm.onBackspace()
        assertEquals(1, vm.uiState.value.enteredLength)
        vm.onBackspace()

        enterPin(vm, "135790")
        awaitIdle(vm)
        assertEquals(VaultPinSetupStep.BIOMETRIC_ENROLLMENT, vm.uiState.value.step)
        assertNull(vm.uiState.value.error)
        assertTrue(vm.stepBackFromConfirmOrBiometric())
        assertEquals(VaultPinSetupStep.CREATE_PIN, vm.uiState.value.step)
    }

    @Test
    fun `biometric toggle requires live prompt success and persists hashed PIN plus onboarding flag`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "save_sec.pb")
        val cfgRepo = createConfigRepo(backgroundScope, "save_cfg.pb")
        val vm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)

        enterPin(vm, "246810")
        enterPin(vm, "246810")
        awaitIdle(vm)
        assertEquals(VaultPinSetupStep.BIOMETRIC_ENROLLMENT, vm.uiState.value.step)
        assertFalse(vm.uiState.value.biometricEnabled)

        vm.onBiometricToggleChanged(true)
        assertFalse(vm.uiState.value.biometricEnabled)

        vm.onBiometricEnrollmentResult(BiometricAuthResult.Failed(7, "Failed"))
        awaitIdle(vm)
        assertFalse(vm.uiState.value.biometricEnabled)
        assertEquals(VaultPinError.BIOMETRIC_FAILED, vm.uiState.value.error)

        vm.onBiometricEnrollmentResult(BiometricAuthResult.FallbackToPin)
        awaitIdle(vm)
        assertFalse(vm.uiState.value.biometricEnabled)
        assertNull(vm.uiState.value.error)

        vm.onBiometricEnrollmentResult(BiometricAuthResult.Succeeded)
        awaitIdle(vm)
        assertTrue(vm.uiState.value.biometricEnabled)

        vm.saveAndFinish()
        awaitIdle(vm)

        assertTrue(vm.uiState.value.isCompleted)
        val savedSec = secRepo.current()
        assertTrue(savedSec.hasVaultPin)
        assertTrue(savedSec.biometricEnabled)
        assertTrue(
            pinHasher.verify(
                candidatePin = "246810",
                expectedHashBase64 = savedSec.vaultPinHashB64,
                saltBase64 = savedSec.vaultPinSaltB64,
                iterations = savedSec.vaultPinIterations,
            ),
        )
        assertFalse(
            pinHasher.verify(
                candidatePin = "246811",
                expectedHashBase64 = savedSec.vaultPinHashB64,
                saltBase64 = savedSec.vaultPinSaltB64,
                iterations = savedSec.vaultPinIterations,
            ),
        )
        assertTrue(cfgRepo.current().onboardingCompleted)
    }

    @Test
    fun `none enrolled biometric capability keeps biometricEnabled false even after callback`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "nobio_sec.pb")
        val cfgRepo = createConfigRepo(backgroundScope, "nobio_cfg.pb")
        var currentCap = BiometricCapability.AVAILABLE
        val dynamicCap = object : BiometricCapabilityProvider {
            override fun checkCapability(): BiometricCapability = currentCap
        }
        val vm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = dynamicCap,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)
        enterPin(vm, "314159")
        enterPin(vm, "314159")
        awaitIdle(vm)

        vm.onBiometricEnrollmentResult(BiometricAuthResult.Succeeded)
        awaitIdle(vm)
        assertTrue(vm.uiState.value.biometricEnabled)

        // Removing enrollment in Android Settings clears biometricEnabled on refresh and save.
        currentCap = BiometricCapability.NONE_ENROLLED
        vm.refreshBiometricCapability()
        awaitIdle(vm)
        assertFalse(vm.uiState.value.biometricEnabled)

        vm.saveAndFinish()
        awaitIdle(vm)
        assertFalse(secRepo.current().biometricEnabled)
    }

    @Test
    fun `fail closed on storage read error and require VERIFY_CURRENT whenever PIN already exists`() = runTest(testDispatcher) {
        // 1. Read failure must fail closed (initFailed = true, keypad blocked, step = VERIFY_CURRENT).
        val readFailStore = object : DataStore<SecurityPreferences> {
            override val data: Flow<SecurityPreferences> = flow { throw IOException("Keystore error") }
            override suspend fun updateData(
                transform: suspend (SecurityPreferences) -> SecurityPreferences,
            ): SecurityPreferences = throw IOException("Keystore error")
        }
        val failVm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = SecurityPreferencesRepo(readFailStore),
            configPreferencesRepo = createConfigRepo(backgroundScope, "rd_fail_cfg.pb"),
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(failVm)
        assertTrue(failVm.uiState.value.initFailed)
        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, failVm.uiState.value.step)
        assertEquals(VaultPinError.STORAGE_ERROR, failVm.uiState.value.error)
        failVm.onDigitEntered('1')
        assertEquals(0, failVm.uiState.value.enteredLength)

        // 2. Existing PIN with isChangeFlow = false must STILL require VERIFY_CURRENT.
        val secRepo = createSecurityRepo(backgroundScope, "bypass_sec.pb")
        val cfgRepo = createConfigRepo(backgroundScope, "bypass_cfg.pb")
        secRepo.saveVaultPinHash(pinHasher.hash("741852", iterations = PinHasher.MIN_ITERATIONS))
        val guardedVm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(guardedVm)
        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, guardedVm.uiState.value.step)
        assertTrue(guardedVm.uiState.value.isChangeFlow)
        assertFalse(guardedVm.uiState.value.canVerifyCurrentWithBiometric)

        // Forged biometric callback when canVerifyCurrentWithBiometric == false is ignored.
        guardedVm.onCurrentBiometricVerified(BiometricAuthResult.Succeeded)
        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, guardedVm.uiState.value.step)
    }

    @Test
    fun `change flow persists 5-fail 30s lockout across recreation and requires live biometric before enabling`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "chg_sec.pb")
        val cfgRepo = createConfigRepo(backgroundScope, "chg_cfg.pb")
        secRepo.saveVaultPinHash(pinHasher.hash("482917", iterations = PinHasher.MIN_ITERATIONS))
        secRepo.setBiometricEnabled(true)
        cfgRepo.update { it.copy(onboardingCompleted = true) }

        val vm1 = VaultPinSetupViewModel(
            isChangeFlow = true,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm1)

        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, vm1.uiState.value.step)
        assertTrue(vm1.uiState.value.canVerifyCurrentWithBiometric)

        repeat(4) {
            enterPin(vm1, "998877")
            awaitIdle(vm1)
            assertEquals(VaultPinError.CURRENT_PIN_INCORRECT, vm1.uiState.value.error)
            assertEquals(0, vm1.uiState.value.verifyLockoutRemainingSec)
        }

        // 5th incorrect attempt persists 30s lockout in encrypted prefs.
        enterPin(vm1, "998877")
        runCurrent()
        assertEquals(VaultPinError.CURRENT_PIN_LOCKED_OUT, vm1.uiState.value.error)
        assertEquals(30, vm1.uiState.value.verifyLockoutRemainingSec)

        // Recreating a brand-new ViewModel (simulating Back/re-enter/force-stop) retains lockout.
        val vm2 = VaultPinSetupViewModel(
            isChangeFlow = true,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        runCurrent()
        assertEquals(VaultPinError.CURRENT_PIN_LOCKED_OUT, vm2.uiState.value.error)
        assertEquals(30, vm2.uiState.value.verifyLockoutRemainingSec)

        // Biometric verification cannot bypass active lockout.
        vm2.onCurrentBiometricVerified(BiometricAuthResult.Succeeded)
        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, vm2.uiState.value.step)

        // Advance 30s virtual clock to expire lockout.
        virtualWallMs += 30_000L
        advanceTimeBy(30_250L)
        runCurrent()
        assertEquals(0, vm2.uiState.value.verifyLockoutRemainingSec)
        assertNull(vm2.uiState.value.error)

        // Valid current PIN advances to CREATE_PIN.
        enterPin(vm2, "482917")
        awaitIdle(vm2)
        assertEquals(VaultPinSetupStep.CREATE_PIN, vm2.uiState.value.step)

        enterPin(vm2, "759204")
        enterPin(vm2, "759204")
        awaitIdle(vm2)
        assertEquals(VaultPinSetupStep.BIOMETRIC_ENROLLMENT, vm2.uiState.value.step)
        // Must NOT auto-enable biometricEnabled without live verification in this session.
        assertFalse(vm2.uiState.value.biometricEnabled)

        vm2.saveAndFinish()
        awaitIdle(vm2)
        assertTrue(vm2.uiState.value.isCompleted)

        val updated = secRepo.current()
        assertTrue(
            pinHasher.verify("759204", updated.vaultPinHashB64, updated.vaultPinSaltB64, updated.vaultPinIterations),
        )
        assertFalse(
            pinHasher.verify("482917", updated.vaultPinHashB64, updated.vaultPinSaltB64, updated.vaultPinIterations),
        )
        assertFalse(updated.biometricEnabled)
        assertTrue(cfgRepo.current().onboardingCompleted)
    }

    @Test
    fun `change flow allows biometric verification to skip current PIN`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "chgbio_sec.pb")
        val cfgRepo = createConfigRepo(backgroundScope, "chgbio_cfg.pb")
        secRepo.saveVaultPinHash(pinHasher.hash("391827", iterations = PinHasher.MIN_ITERATIONS))
        secRepo.setBiometricEnabled(true)

        val vm = VaultPinSetupViewModel(
            isChangeFlow = true,
            securityPreferencesRepo = secRepo,
            configPreferencesRepo = cfgRepo,
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)
        assertEquals(VaultPinSetupStep.VERIFY_CURRENT, vm.uiState.value.step)

        vm.onCurrentBiometricVerified(BiometricAuthResult.Succeeded)
        awaitIdle(vm)
        assertEquals(VaultPinSetupStep.CREATE_PIN, vm.uiState.value.step)
    }

    @Test
    fun `storage failure during saveAndFinish reports STORAGE_ERROR without completing`() = runTest(testDispatcher) {
        val failingSecStore = object : DataStore<SecurityPreferences> {
            override val data: Flow<SecurityPreferences> = flowOf(SecurityPreferences())
            override suspend fun updateData(
                transform: suspend (SecurityPreferences) -> SecurityPreferences,
            ): SecurityPreferences = throw IOException("Disk full")
        }
        val vm = VaultPinSetupViewModel(
            isChangeFlow = false,
            securityPreferencesRepo = SecurityPreferencesRepo(failingSecStore),
            configPreferencesRepo = createConfigRepo(backgroundScope, "fail_cfg.pb"),
            pinHasher = pinHasher,
            biometricCapabilityProvider = fakeBiometric(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        awaitIdle(vm)

        enterPin(vm, "654321")
        enterPin(vm, "654321")
        awaitIdle(vm)
        vm.saveAndFinish()
        awaitIdle(vm)

        assertFalse(vm.uiState.value.isCompleted)
        assertEquals(VaultPinError.STORAGE_ERROR, vm.uiState.value.error)
    }

    @Test
    fun `PinHasher constantTimeEquals CharArray overload matches and rejects differences`() {
        assertTrue(pinHasher.constantTimeEquals("246810".toCharArray(), "246810".toCharArray()))
        assertFalse(pinHasher.constantTimeEquals("246810".toCharArray(), "246811".toCharArray()))
        assertFalse(pinHasher.constantTimeEquals("24681".toCharArray(), "246810".toCharArray()))
    }

    @Test
    fun `SecureFlagRefCounter keeps flag enabled across overlapping routes and preserves initial flag`() {
        val target = Any()
        var flagSet = false
        val counter = SecureFlagRefCounter<Any>()

        counter.acquire(target, hasFlag = { flagSet }, addFlag = { flagSet = true })
        assertTrue(flagSet)
        assertEquals(1, counter.activeCount(target))

        counter.acquire(target, hasFlag = { flagSet }, addFlag = { flagSet = true })
        assertEquals(2, counter.activeCount(target))
        counter.release(target, clearFlag = { flagSet = false })
        assertTrue(flagSet)
        assertEquals(1, counter.activeCount(target))

        counter.release(target, clearFlag = { flagSet = false })
        assertFalse(flagSet)
        assertEquals(0, counter.activeCount(target))

        // Preserves pre-existing FLAG_SECURE set by caller/Activity.
        var preExistingFlag = true
        counter.acquire(target, hasFlag = { preExistingFlag }, addFlag = { preExistingFlag = true })
        counter.release(target, clearFlag = { preExistingFlag = false })
        assertTrue(preExistingFlag)
    }
}
