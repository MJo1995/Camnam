package com.camnam.app.ui.antitheft

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.RuntimeStatePreferences
import com.camnam.app.data.RuntimeStateRepo
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
class BatteryAlertsViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private var virtualElapsedMs = 20_000L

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
        virtualElapsedMs = 20_000L
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    private class FakeBatteryAlertsEnvironmentProvider(
        var sendSmsGranted: Boolean = true,
        var throwOnPermissionCheck: Boolean = false,
    ) : BatteryAlertsEnvironmentProvider {
        var registerCalls = 0
        var unregisterCalls = 0
        val gatewayHistory = mutableListOf<String>()

        override fun hasSendSmsPermission(): Boolean {
            if (throwOnPermissionCheck) throw SecurityException("simulated permission probe failure")
            return sendSmsGranted
        }

        override fun registerBatteryAlerts() {
            registerCalls++
            gatewayHistory += "REGISTER"
        }

        override fun unregisterBatteryAlerts() {
            unregisterCalls++
            gatewayHistory += "UNREGISTER"
        }
    }

    private fun createRepos(
        scope: CoroutineScope,
    ): Pair<ConfigPreferencesRepo, RuntimeStateRepo> {
        val dir = tempFolder.newFolder()
        val configStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "config_prefs_test".encodeToByteArray(),
                kSerializer = ConfigPreferences.serializer(),
                defaultValue = ConfigPreferences(),
            ),
            scope = scope,
            produceFile = { File(dir, "config.pb") },
        )
        val runtimeStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "runtime_prefs_test".encodeToByteArray(),
                kSerializer = RuntimeStatePreferences.serializer(),
                defaultValue = RuntimeStatePreferences(),
            ),
            scope = scope,
            produceFile = { File(dir, "runtime.pb") },
        )
        return ConfigPreferencesRepo(configStore) to RuntimeStateRepo(runtimeStore)
    }

    private fun createCoordinator(
        scope: CoroutineScope,
        safeChargingEnabled: Boolean = true,
    ): SafetyCoordinator = SafetyCoordinator(
        scope = scope,
        reducerDispatcher = testDispatcher,
        effectDispatcher = testDispatcher,
        configProvider = SafetyConfigProvider {
            SafetyCoordinatorConfig(
                isDirectFlavor = true,
                safeChargingReassuranceEnabled = safeChargingEnabled,
            )
        },
        recentsVisibilityController = object : RecentsVisibilityController {
            override fun setExcludedFromRecents(excluded: Boolean) = Unit
        },
        effectExecutor = SafetyEffectExecutor { },
        wallClockMs = { 1_700_000_000_000L },
    )

    @Test
    fun thresholdClampingAndPersistence_enforces5To15PercentRange() = runTest(testDispatcher) {
        assertEquals(5, BatteryAlertsPolicy.clampThresholdPct(0))
        assertEquals(5, BatteryAlertsPolicy.clampThresholdPct(4))
        assertEquals(5, BatteryAlertsPolicy.clampThresholdPct(5))
        assertEquals(10, BatteryAlertsPolicy.clampThresholdPct(10))
        assertEquals(15, BatteryAlertsPolicy.clampThresholdPct(15))
        assertEquals(15, BatteryAlertsPolicy.clampThresholdPct(16))
        assertEquals(15, BatteryAlertsPolicy.clampThresholdPct(99))
        assertEquals(9, BatteryAlertsPolicy.SLIDER_INTERIOR_STEPS)

        val (configRepo, runtimeRepo) = createRepos(backgroundScope)
        val coordinator = createCoordinator(backgroundScope)
        val env = FakeBatteryAlertsEnvironmentProvider()
        val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)
        settle()

        // Preview updates UI immediately; no-arg commit persists the previewed value.
        vm.onThresholdPreview(12)
        settle()
        assertEquals(12, vm.uiState.value.thresholdPct)

        vm.onThresholdCommitted()
        settle()
        assertEquals(12, configRepo.current().lowBatteryThresholdPct)
        assertEquals(12, vm.uiState.value.thresholdPct)

        // Out-of-bounds commits clamp strictly to [5, 15].
        vm.onThresholdCommitted(25)
        settle()
        assertEquals(15, configRepo.current().lowBatteryThresholdPct)
        assertEquals(15, vm.uiState.value.thresholdPct)

        vm.onThresholdCommitted(1)
        settle()
        assertEquals(5, configRepo.current().lowBatteryThresholdPct)
        assertEquals(5, vm.uiState.value.thresholdPct)
    }

    @Test
    fun thresholdConcurrentDrag_newerPreviewSurvivesInFlightCommit() = runTest(testDispatcher) {
        val (configRepo, runtimeRepo) = createRepos(backgroundScope)
        val coordinator = createCoordinator(backgroundScope)
        val env = FakeBatteryAlertsEnvironmentProvider()
        val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)
        settle()

        vm.onThresholdPreview(12)
        vm.onThresholdCommitted()
        // User starts dragging again before the previous commit settles.
        vm.onThresholdPreview(8)
        settle()

        // Commit of 12 must not overwrite the newer in-flight preview 8.
        assertEquals(8, vm.uiState.value.thresholdPct)

        vm.onThresholdCommitted()
        settle()
        assertEquals(8, configRepo.current().lowBatteryThresholdPct)
        assertEquals(8, vm.uiState.value.thresholdPct)
    }

    @Test
    fun safeChargingSwitchGating_disabledWhenLowBatteryOff_andRestoresWhenReEnabled() =
        runTest(testDispatcher) {
            val (configRepo, runtimeRepo) = createRepos(backgroundScope)
            val coordinator = createCoordinator(backgroundScope)
            val env = FakeBatteryAlertsEnvironmentProvider()

            configRepo.update {
                it.copy(
                    lowBatteryAlertEnabled = false,
                    safeChargingReassuranceEnabled = false,
                )
            }

            val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)
            settle()

            assertFalse(vm.uiState.value.lowBatteryAlertEnabled)
            assertFalse(vm.uiState.value.safeChargingSwitchEnabled)
            assertFalse(vm.uiState.value.safeChargingReassuranceEnabled)

            // Attempting to toggle safe-charging while low-battery is OFF must be rejected atomically.
            vm.onToggleSafeChargingReassurance(true)
            settle()
            assertFalse(configRepo.current().safeChargingReassuranceEnabled)
            assertFalse(vm.uiState.value.safeChargingReassuranceEnabled)

            // Turning low-battery ON registers gateway and unlocks safe-charging switch.
            vm.onToggleLowBatteryAlert(true)
            settle()
            assertEquals(1, env.registerCalls)
            assertTrue(vm.uiState.value.lowBatteryAlertEnabled)
            assertTrue(vm.uiState.value.safeChargingSwitchEnabled)

            vm.onToggleSafeChargingReassurance(true)
            settle()
            assertTrue(configRepo.current().safeChargingReassuranceEnabled)
            assertTrue(vm.uiState.value.safeChargingReassuranceEnabled)

            // Turning low-battery OFF unregisters gateway, disables switch, and displays unchecked.
            vm.onToggleLowBatteryAlert(false)
            settle()
            assertEquals(1, env.unregisterCalls)
            assertFalse(vm.uiState.value.lowBatteryAlertEnabled)
            assertFalse(vm.uiState.value.safeChargingSwitchEnabled)
            assertFalse(vm.uiState.value.safeChargingReassuranceEnabled)

            // Re-enabling low-battery restores the preserved safe-charging preference cleanly.
            vm.onToggleLowBatteryAlert(true)
            settle()
            assertEquals(2, env.registerCalls)
            assertTrue(vm.uiState.value.safeChargingSwitchEnabled)
            assertTrue(vm.uiState.value.safeChargingReassuranceEnabled)
        }

    @Test
    fun rapidToggleLowBatteryAlert_serializesPersistenceAndGatewayRegistration() =
        runTest(testDispatcher) {
            val (configRepo, runtimeRepo) = createRepos(backgroundScope)
            val coordinator = createCoordinator(backgroundScope)
            val env = FakeBatteryAlertsEnvironmentProvider()
            val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)
            settle()

            vm.onToggleLowBatteryAlert(true)
            vm.onToggleLowBatteryAlert(false)
            settle()

            assertFalse(configRepo.current().lowBatteryAlertEnabled)
            assertFalse(vm.uiState.value.lowBatteryAlertEnabled)
            assertEquals(listOf("REGISTER", "UNREGISTER"), env.gatewayHistory)
        }

    @Test
    fun lowBatteryLatchStatus_reflectsRuntimeFallbackAndLiveCoordinatorEvents() =
        runTest(testDispatcher) {
            val (configRepo, runtimeRepo) = createRepos(backgroundScope)
            runtimeRepo.update { it.copy(lowBatteryAlertSentLatch = true) }

            val coordinator = createCoordinator(
                scope = backgroundScope,
                safeChargingEnabled = true,
            )
            val env = FakeBatteryAlertsEnvironmentProvider()
            val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)
            settle()

            // Before any live coordinator revision, persisted runtime latch is honored.
            assertTrue(vm.uiState.value.lowBatteryAlertSentLatch)

            // Live coordinator BatteryLowThresholdReached advances revision > 0 and latches true.
            coordinator.dispatch(
                SafetyEvent.BatteryLowThresholdReached(
                    batteryPct = 8,
                    elapsedMs = virtualElapsedMs,
                ),
            )
            settle()
            assertTrue(vm.uiState.value.lowBatteryAlertSentLatch)

            // Recharging resets the live latch to Standby, overriding the stale persisted latch.
            virtualElapsedMs += 5_000L
            coordinator.dispatch(SafetyEvent.PowerConnected(elapsedMs = virtualElapsedMs))
            settle()
            assertFalse(vm.uiState.value.lowBatteryAlertSentLatch)
        }

    @Test
    fun zeroContactsWarning_guardedByContactsLoadedAndClearsWhenContactAdded() =
        runTest(testDispatcher) {
            val (configRepo, runtimeRepo) = createRepos(backgroundScope)
            val coordinator = createCoordinator(backgroundScope)
            val env = FakeBatteryAlertsEnvironmentProvider()
            val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)

            // Frame-0 before DataStore emits: never falsely flashes 0-contacts warning.
            assertFalse(vm.uiState.value.contactsLoaded)
            assertFalse(vm.uiState.value.showZeroContactsWarning)

            settle()
            assertTrue(vm.uiState.value.contactsLoaded)
            assertEquals(0, vm.uiState.value.emergencyContactsCount)
            assertTrue(vm.uiState.value.showZeroContactsWarning)

            configRepo.update {
                it.copy(
                    emergencyContact1Name = "Mom",
                    emergencyContact1Phone = "+201001234567",
                )
            }
            settle()
            assertEquals(1, vm.uiState.value.emergencyContactsCount)
            assertFalse(vm.uiState.value.showZeroContactsWarning)
        }

    @Test
    fun missingSendSmsPermission_seedsSynchronouslyRefreshesAndFailsClosedOnException() =
        runTest(testDispatcher) {
            val (configRepo, runtimeRepo) = createRepos(backgroundScope)
            val coordinator = createCoordinator(backgroundScope)
            val env = FakeBatteryAlertsEnvironmentProvider(sendSmsGranted = false)
            val vm = BatteryAlertsViewModel(coordinator, configRepo, runtimeRepo, env)

            // Frame-0 synchronous seed reflects missing SEND_SMS immediately.
            assertFalse(vm.uiState.value.hasSendSmsPermission)

            settle()
            assertFalse(vm.uiState.value.hasSendSmsPermission)

            // Grant permission and simulate ON_RESUME refresh.
            env.sendSmsGranted = true
            vm.refreshPermissions()
            settle()
            assertTrue(vm.uiState.value.hasSendSmsPermission)

            // Exception during permission check must fail closed to false.
            env.throwOnPermissionCheck = true
            vm.refreshPermissions()
            settle()
            assertFalse(vm.uiState.value.hasSendSmsPermission)
        }
}
