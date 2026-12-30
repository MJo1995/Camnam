package com.camnam.app.ui.simulation

import android.content.Intent
import androidx.datastore.core.DataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.camnam.app.coordinator.PowerButtonAction
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.FlavorCapabilities
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
class SafeSimulationViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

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
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun fakeCapabilities(isDirect: Boolean): FlavorCapabilities = object : FlavorCapabilities {
        override val isDirectFlavor = isDirect
        override val supportsSms = isDirect
        override val supportsCall = isDirect
        override val supportsLocation = isDirect
        override val supportsDeviceAdmin = isDirect
        override val supportsSimMonitor = isDirect
        override val supportsTrampoline = isDirect
        override val supportsPowerTrigger = isDirect
        override val supportsBatteryAlerts = isDirect
        override val supportsShizuku = isDirect
        override val runsPersistentWatchdog = isDirect
    }

    private fun fakeDeviceAdmin(active: Boolean): DeviceAdminGateway = object : DeviceAdminGateway {
        override fun isAdminActive(): Boolean = active
        override suspend fun lockDeviceNow(): DeviceAdminResult = DeviceAdminResult.Simulated
        override suspend fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult =
            DeviceAdminResult.Simulated
        override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult = DeviceAdminResult.Simulated
        override fun createActivateAdminIntent(explanation: String): Intent? = null
    }

    private fun clearVm(vm: SafeSimulationViewModel) {
        val store = ViewModelStore()
        ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )[SafeSimulationViewModel::class.java]
        store.clear()
    }

    @Test
    fun `direct ViewModel enforces fail-closed toggle persistence, blocks when OFF, and executes triggers + SMS + clearLog`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SIM_DIRECT".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sim_direct.pb") },
                ),
            )
            val recordedEffects = mutableListOf<SafetyEffect>()
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider {
                    SafetyCoordinatorConfig(
                        isDirectFlavor = true,
                        powerButtonAction = PowerButtonAction.STEALTH_RECORD,
                        deviceAdminActive = true,
                        canStartRecording = true,
                        emergencyContactsCount = 2,
                    )
                },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { recordedEffects += it },
            )
            val logStore = SimulationLogStore(clockEpochMs = { 1_700_000_000_000L })
            var nowElapsed = 10_000L
            val vm = SafeSimulationViewModel(
                safetyCoordinator = coordinator,
                configPreferencesRepo = configRepo,
                simulationLogStore = logStore,
                capabilities = fakeCapabilities(isDirect = true),
                deviceAdminGateway = fakeDeviceAdmin(active = true),
                elapsedClockMs = { nowElapsed },
            )

            val feedbackEvents = mutableListOf<SimulationFeedback>()
            val feedbackJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.feedback.collect { feedbackEvents += it } }

            try {
                advanceUntilIdle()
                assertFalse(vm.uiState.value.isSimulationActive)
                assertEquals(7, vm.uiState.value.triggers.size)

                // Trigger while OFF is blocked fail-closed
                vm.onTriggerClicked(SimulationTriggerId.SAFETY_TIMER_EXPIRY)
                advanceUntilIdle()
                assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
                assertEquals(SimulationFeedback.EnableSimulationFirst, feedbackEvents.last())

                // Enable Safe Simulation Mode -> BOTH persisted DataStore and coordinator telemetry become true
                vm.setSafeSimulationEnabled(true)
                val activeState = vm.uiState.first { it.isSimulationActive && !it.isToggleBusy }
                assertTrue(activeState.isSimulationActive)
                assertTrue(configRepo.current().safeSimulationModeEnabled)
                assertTrue(coordinator.snapshot.value.telemetry.safeSimulationEnabled)

                // Open SMS command picker & dispatch WIPE -> enters RemoteWipe with simulatedOnly = true
                vm.onTriggerClicked(SimulationTriggerId.SIMULATED_SMS_COMMAND)
                assertTrue(vm.uiState.first { it.showSmsPickerSheet }.showSmsPickerSheet)

                vm.onSmsCommandSelected(SimulatedSmsCommand.WIPE)
                val wipeSnapshot = coordinator.snapshot.first { it.state is SafetyState.RemoteWipe }
                assertFalse(vm.uiState.first { !it.showSmsPickerSheet }.showSmsPickerSheet)
                val wipeState = wipeSnapshot.state as SafetyState.RemoteWipe
                assertTrue(wipeState.simulatedOnly)
                assertEquals("+10000000000", wipeState.senderNumber)
                assertEquals(-1, wipeState.subscriptionId)

                // Complete simulated wipe back to Idle, then test Safety Timer Expiry -> SosActive (direct)
                coordinator.dispatch(
                    SafetyEvent.RemoteWipeCompleted(
                        success = true,
                        filesDeleted = 0,
                        simulatedOnly = true,
                        elapsedMs = nowElapsed,
                    ),
                )
                coordinator.snapshot.first { it.state is SafetyState.Idle }

                nowElapsed += 5_000L
                vm.onTriggerClicked(SimulationTriggerId.SAFETY_TIMER_EXPIRY)
                val sosSnapshot = coordinator.snapshot.first { it.state is SafetyState.SosActive }
                assertTrue(sosSnapshot.state is SafetyState.SosActive)

                // Test log feed & clearLog
                logStore.append(SimulationCategory.REMOTE_WIPE, "Keystore & vault files preserved")
                assertEquals(1, vm.uiState.first { it.logEntries.size == 1 }.logEntries.size)

                vm.clearLog()
                assertTrue(vm.uiState.first { it.logEntries.isEmpty() }.logEntries.isEmpty())
                advanceUntilIdle()
                assertEquals(SimulationFeedback.LogCleared, feedbackEvents.last())

                // Disable Safe Simulation Mode -> BOTH coordinator and persisted DataStore become false
                vm.setSafeSimulationEnabled(false)
                val disabledState = vm.uiState.first { !it.isSimulationActive && !it.isToggleBusy }
                assertFalse(disabledState.isSimulationActive)
                assertFalse(coordinator.snapshot.value.telemetry.safeSimulationEnabled)
                assertFalse(configRepo.current().safeSimulationModeEnabled)
            } finally {
                feedbackJob.cancel()
                clearVm(vm)
            }
        }

    @Test
    fun `play ViewModel exposes only 2 shared triggers and escalates timer to SafetyTimerAlarm and charger to ChargerAlarm`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SIM_PLAY".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sim_play.pb") },
                ),
            )
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider {
                    SafetyCoordinatorConfig(isDirectFlavor = false)
                },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            val logStore = SimulationLogStore(clockEpochMs = { 1_700_000_000_000L })
            val vm = SafeSimulationViewModel(
                safetyCoordinator = coordinator,
                configPreferencesRepo = configRepo,
                simulationLogStore = logStore,
                capabilities = fakeCapabilities(isDirect = false),
                deviceAdminGateway = fakeDeviceAdmin(active = false),
                elapsedClockMs = { 20_000L },
            )

            try {
                advanceUntilIdle()
                assertFalse(vm.uiState.value.isDirectFlavor)
                assertEquals(
                    listOf(
                        SimulationTriggerId.SAFETY_TIMER_EXPIRY,
                        SimulationTriggerId.CHARGER_UNPLUG_ALARM,
                    ),
                    vm.uiState.value.triggers,
                )

                vm.setSafeSimulationEnabled(true)
                assertTrue(vm.uiState.first { it.isSimulationActive && !it.isToggleBusy }.isSimulationActive)

                // Charger unplug auto-arms and triggers ChargerAlarm while Idle
                vm.onTriggerClicked(SimulationTriggerId.CHARGER_UNPLUG_ALARM)
                assertTrue(coordinator.snapshot.first { it.state is SafetyState.ChargerAlarm }.state is SafetyState.ChargerAlarm)

                // Safety timer expiry preempts P5 ChargerAlarm and escalates to P2 SafetyTimerAlarm in play
                vm.onTriggerClicked(SimulationTriggerId.SAFETY_TIMER_EXPIRY)
                assertTrue(
                    coordinator.snapshot.first { it.state is SafetyState.SafetyTimerAlarm }.state is SafetyState.SafetyTimerAlarm,
                )
            } finally {
                clearVm(vm)
            }
        }

    @Test
    fun `cold-start mismatch stays fail-closed, play blocks direct-only triggers with UnavailableInFlavor, and charger auto-disarms on exit`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SIM_MISMATCH".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(
                            safeSimulationModeEnabled = true,
                            power4xAction = "OFF",
                        ),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sim_mismatch.pb") },
                ),
            )
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider {
                    SafetyCoordinatorConfig(isDirectFlavor = false)
                },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            val logStore = SimulationLogStore(clockEpochMs = { 1_700_000_000_000L })
            val vm = SafeSimulationViewModel(
                safetyCoordinator = coordinator,
                configPreferencesRepo = configRepo,
                simulationLogStore = logStore,
                capabilities = fakeCapabilities(isDirect = false),
                deviceAdminGateway = fakeDeviceAdmin(active = false),
                elapsedClockMs = { 30_000L },
            )
            val feedbackEvents = mutableListOf<SimulationFeedback>()
            val feedbackJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.feedback.collect { feedbackEvents += it }
            }

            try {
                advanceUntilIdle()
                // Persisted is true, coordinator is false -> fail-closed!
                assertFalse(vm.uiState.value.isSimulationActive)
                vm.onTriggerClicked(SimulationTriggerId.SAFETY_TIMER_EXPIRY)
                assertEquals(SimulationFeedback.EnableSimulationFirst, feedbackEvents.last())

                // Play flavor defense-in-depth rejects direct-only trigger & SMS command
                vm.setSafeSimulationEnabled(true)
                assertTrue(vm.uiState.first { it.isSimulationActive && !it.isToggleBusy }.isSimulationActive)

                vm.onTriggerClicked(SimulationTriggerId.POWER_4X)
                assertEquals(SimulationFeedback.UnavailableInFlavor, feedbackEvents.last())

                vm.onSmsCommandSelected(SimulatedSmsCommand.LOCATE)
                assertEquals(SimulationFeedback.UnavailableInFlavor, feedbackEvents.last())

                // Auto-arm charger alarm, preempt with SafetyTimerAlarm, then exit simulation -> auto-disarms charger!
                vm.onTriggerClicked(SimulationTriggerId.CHARGER_UNPLUG_ALARM)
                coordinator.snapshot.first { it.state is SafetyState.ChargerAlarm }
                assertTrue(coordinator.snapshot.value.telemetry.chargerAlarmArmed)

                vm.onTriggerClicked(SimulationTriggerId.SAFETY_TIMER_EXPIRY)
                coordinator.snapshot.first { it.state is SafetyState.SafetyTimerAlarm }

                vm.setSafeSimulationEnabled(false)
                assertFalse(vm.uiState.first { !it.isSimulationActive && !it.isToggleBusy }.isSimulationActive)
                assertFalse(coordinator.snapshot.first { !it.telemetry.chargerAlarmArmed }.telemetry.chargerAlarmArmed)
            } finally {
                feedbackJob.cancel()
                clearVm(vm)
            }
        }

    @Test
    fun `direct ViewModel surfaces Power4xDisabledInSettings, DeviceAdminRequired, and LowBattery latch reset`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SIM_GUARDS".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(
                            power4xAction = "OFF",
                            lowBatteryThresholdPct = 9,
                        ),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sim_guards.pb") },
                ),
            )
            val effects = mutableListOf<SafetyEffect>()
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider {
                    SafetyCoordinatorConfig(
                        isDirectFlavor = true,
                        powerButtonAction = PowerButtonAction.DISABLED,
                        deviceAdminActive = false,
                    )
                },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { effects += it },
            )
            val logStore = SimulationLogStore(clockEpochMs = { 1_700_000_000_000L })
            val vm = SafeSimulationViewModel(
                safetyCoordinator = coordinator,
                configPreferencesRepo = configRepo,
                simulationLogStore = logStore,
                capabilities = fakeCapabilities(isDirect = true),
                deviceAdminGateway = fakeDeviceAdmin(active = false),
                elapsedClockMs = { 40_000L },
            )
            val feedbackEvents = mutableListOf<SimulationFeedback>()
            val feedbackJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.feedback.collect { feedbackEvents += it }
            }

            try {
                vm.setSafeSimulationEnabled(true)
                assertTrue(vm.uiState.first { it.isSimulationActive && !it.isToggleBusy }.isSimulationActive)

                vm.onTriggerClicked(SimulationTriggerId.POWER_4X)
                assertEquals(SimulationFeedback.Power4xDisabledInSettings, feedbackEvents.last())

                vm.onTriggerClicked(SimulationTriggerId.INTRUDER_ALERT_3X)
                assertEquals(SimulationFeedback.DeviceAdminRequired, feedbackEvents.last())

                // First low-battery alert sets latch; second resets latch and re-dispatches
                vm.onTriggerClicked(SimulationTriggerId.LOW_BATTERY_ALERT)
                assertTrue(coordinator.snapshot.first { it.telemetry.lowBatteryAlertSentLatch }.telemetry.lowBatteryAlertSentLatch)

                val revBeforeSecond = coordinator.snapshot.value.revision
                vm.onTriggerClicked(SimulationTriggerId.LOW_BATTERY_ALERT)
                coordinator.snapshot.first { it.revision >= revBeforeSecond + 2L }
                coordinator.awaitEffectsIdle()
                advanceUntilIdle()
                val lowBatEffects = effects.filterIsInstance<SafetyEffect.DispatchParallelLowBatteryAlert>()
                assertEquals(2, lowBatEffects.size)
                assertEquals(9, lowBatEffects.last().batteryPct)
            } finally {
                feedbackJob.cancel()
                clearVm(vm)
            }
        }
}
