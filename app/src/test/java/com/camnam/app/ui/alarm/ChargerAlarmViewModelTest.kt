package com.camnam.app.ui.alarm

import androidx.datastore.core.DataStoreFactory
import androidx.lifecycle.ViewModelStore
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.crypto.PinHasher
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.vault.VaultPinLockoutTracker
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ChargerAlarmViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val pinHasher = PinHasher()
    private var virtualWallMs = 1_700_000_000_000L
    private var virtualElapsedMs = 10_000L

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
        virtualElapsedMs = 10_000L
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createCoordinator(scope: TestScope): SafetyCoordinator {
        return SafetyCoordinator(
            scope = scope.backgroundScope,
            reducerDispatcher = testDispatcher,
            effectDispatcher = testDispatcher,
            configProvider = SafetyConfigProvider {
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    emergencyContactsCount = 1,
                )
            },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor {},
        )
    }

    private fun fakeBiometricProvider(capability: BiometricCapability): BiometricCapabilityProvider =
        object : BiometricCapabilityProvider {
            override fun checkCapability(): BiometricCapability = capability
        }

    private suspend fun createSecurityRepo(
        scope: TestScope,
        pin: String? = "248613",
        biometricEnabled: Boolean = true,
    ): SecurityPreferencesRepo {
        val file = tempFolder.newFile("sec_prefs_${System.nanoTime()}.enc")
        val ds = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "test_sec".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
            ),
            scope = scope.backgroundScope,
            produceFile = { file },
        )
        val repo = SecurityPreferencesRepo(ds)
        if (pin != null) {
            val hashed = pinHasher.hash(pin.toCharArray(), iterations = PinHasher.MIN_ITERATIONS)
            repo.update {
                it.copy(
                    vaultPinHashB64 = hashed.hashBase64,
                    vaultPinSaltB64 = hashed.saltBase64,
                    vaultPinIterations = hashed.iterations,
                    biometricEnabled = biometricEnabled,
                )
            }
        } else {
            repo.update { it.copy(biometricEnabled = biometricEnabled) }
        }
        return repo
    }

    private fun TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    private fun TestScope.triggerChargerAlarm(coordinator: SafetyCoordinator) {
        runCurrent()
        coordinator.dispatch(SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_000L))
        runCurrent()
        coordinator.dispatch(SafetyEvent.ChargerDisconnected(elapsedMs = 2_000L))
        settle()
    }

    @Test
    fun validVaultPinSilencesChargerAlarmAndSetsShouldFinish() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()
        assertTrue("Expected ChargerAlarm but got: " + coordinator.snapshot.value, coordinator.snapshot.value.state is SafetyState.ChargerAlarm)

        val repo = createSecurityRepo(this, pin = "248613", biometricEnabled = false)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.UNAVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { kotlinx.coroutines.delay(it) },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            settle()
            assertTrue(vm.uiState.value.isAlarmActive)
            assertFalse(vm.uiState.value.shouldFinish)
            assertTrue(vm.uiState.value.showPinPad)

            "248613".forEach { vm.onPinDigit(it) }
            settle()

            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(vm.uiState.value.shouldFinish)
            assertFalse(vm.uiState.value.isAlarmActive)
        } finally {
            store.clear()
        }
    }

    @Test
    fun wrongPinFiveTimesTriggers30SecondLockoutAndKeepsAlarmActive() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()

        val repo = createSecurityRepo(this, pin = "248613", biometricEnabled = false)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.UNAVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { ms ->
                kotlinx.coroutines.delay(ms)
                virtualWallMs += ms
                virtualElapsedMs += ms
            },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            runCurrent()
            repeat(4) {
                "999999".forEach { vm.onPinDigit(it) }
                runCurrent()
                assertEquals(ChargerAlarmError.INCORRECT_PIN, vm.uiState.value.error)
                assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)
            }

            // 5th failed attempt triggers 30s lockout
            "999999".forEach { vm.onPinDigit(it) }
            runCurrent()
            assertEquals(ChargerAlarmError.LOCKED_OUT, vm.uiState.value.error)
            assertTrue(vm.uiState.value.isLockedOut)
            assertTrue(vm.uiState.value.lockoutRemainingSeconds in 29..30)
            assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)

            // Digits ignored during lockout
            vm.onPinDigit('2')
            assertEquals(0, vm.uiState.value.enteredPinLength)

            // Advance past 30s lockout
            advanceTimeBy(31_000L)
            runCurrent()
            assertFalse(vm.uiState.value.isLockedOut)
            assertEquals(ChargerAlarmError.NONE, vm.uiState.value.error)
        } finally {
            store.clear()
        }
    }

    @Test
    fun biometricSuccessSilencesChargerAlarm() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()

        val repo = createSecurityRepo(this, pin = "248613", biometricEnabled = true)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { kotlinx.coroutines.delay(it) },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            settle()
            assertTrue(vm.uiState.value.canUseBiometric)
            assertFalse(vm.uiState.value.showPinPad)

            vm.onBiometricResult(BiometricAuthResult.Succeeded)
            settle()

            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
            assertTrue(vm.uiState.value.shouldFinish)
        } finally {
            store.clear()
        }
    }

    @Test
    fun coordinatorPreemptionAutoFinishesChargerAlarmOverlay() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()

        val repo = createSecurityRepo(this, pin = "248613", biometricEnabled = true)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { kotlinx.coroutines.delay(it) },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            settle()
            assertFalse(vm.uiState.value.shouldFinish)

            // P2 SOS preempts P5 ChargerAlarm
            coordinator.dispatch(
                SafetyEvent.UiTriggerSos(
                    bypassCountdown = true,
                    elapsedMs = 20_000L,
                ),
            )
            settle()

            assertTrue(vm.uiState.value.shouldFinish)
            assertFalse(vm.uiState.value.isAlarmActive)
        } finally {
            store.clear()
        }
    }

    @Test
    fun biometricFallbackAndFailureRevealInlinePinPadWithoutSilencingAlarm() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()

        val repo = createSecurityRepo(this, pin = "248613", biometricEnabled = true)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.AVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { kotlinx.coroutines.delay(it) },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            settle()
            assertFalse(vm.uiState.value.showPinPad)

            vm.onBiometricResult(BiometricAuthResult.FallbackToPin)
            assertTrue(vm.uiState.value.showPinPad)
            assertEquals(ChargerAlarmError.NONE, vm.uiState.value.error)
            assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)

            vm.onBiometricResult(BiometricAuthResult.Failed(errorCode = 11, message = "No match"))
            assertTrue(vm.uiState.value.showPinPad)
            assertEquals(ChargerAlarmError.BIOMETRIC_FAILED, vm.uiState.value.error)
            assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)
        } finally {
            store.clear()
        }
    }

    @Test
    fun missingVaultPinAndNoBiometricReportsPinNotConfigured() = runTest(testDispatcher) {
        val coordinator = createCoordinator(this)
        triggerChargerAlarm(coordinator)
        settle()

        val repo = createSecurityRepo(this, pin = null, biometricEnabled = false)
        val lockout = VaultPinLockoutTracker(
            securityPreferencesRepo = repo,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val vm = ChargerAlarmViewModel(
            safetyCoordinator = coordinator,
            securityPreferencesRepo = repo,
            pinHasher = pinHasher,
            lockoutTracker = lockout,
            biometricCapabilityProvider = fakeBiometricProvider(BiometricCapability.UNAVAILABLE),
            defaultDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            delayMs = { kotlinx.coroutines.delay(it) },
        )
        val store = ViewModelStore().apply { put("vm", vm) }
        try {
            settle()
            assertFalse(vm.uiState.value.canUseBiometric)
            assertFalse(vm.uiState.value.hasVaultPin)
            assertTrue(vm.uiState.value.showPinPad)
            assertEquals(ChargerAlarmError.PIN_NOT_CONFIGURED, vm.uiState.value.error)
            assertTrue(coordinator.snapshot.value.state is SafetyState.ChargerAlarm)
        } finally {
            store.clear()
        }
    }
}
