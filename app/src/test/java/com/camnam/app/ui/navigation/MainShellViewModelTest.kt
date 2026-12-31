package com.camnam.app.ui.navigation

import androidx.datastore.core.DataStoreFactory
import androidx.navigation.NavDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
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
import kotlinx.coroutines.test.StandardTestDispatcher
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
class MainShellViewModelTest {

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

    private val fakeContributor = object : FlavorNavContributor {
        override val thirdTabRoute: Any = CamNamRoute.SafetyTimer
        override val thirdTabLabelResId: Int = 0
        override val thirdTabIsSos: Boolean = false
        override val batteryAlertsRoute: Any? = null
        override val sosCountdownRoute: Any? = null
        override val sosActiveRoute: Any? = null
        override fun registerFlavorRoutes(
            builder: NavGraphBuilder,
            navController: NavHostController,
            actions: MainShellNavActions,
        ) = Unit
        override fun navigateToThirdTab(navController: NavHostController, popUpToRoute: CamNamRoute) = Unit
        override fun isThirdTabDestination(destination: NavDestination?): Boolean = false
    }

    @Test
    fun `startGate resolves from encrypted prefs and stays latched when prefs update mid-session`() = runTest(testDispatcher) {
        val configRepo = ConfigPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_CFG".encodeToByteArray(),
                    kSerializer = ConfigPreferences.serializer(),
                    defaultValue = ConfigPreferences(),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "cfg.pb") },
            ),
        )
        val securityRepo = SecurityPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_SEC".encodeToByteArray(),
                    kSerializer = SecurityPreferences.serializer(),
                    defaultValue = SecurityPreferences(),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "sec.pb") },
            ),
        )
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = testDispatcher,
            effectDispatcher = testDispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = false) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { },
        )

        val vm = MainShellViewModel(
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            safetyCoordinator = coordinator,
            capabilities = fakeCapabilities(isDirect = false),
            flavorNavContributor = fakeContributor,
            readinessSummaryProvider = ReadinessSummaryProvider { ReadinessBadgeLevel.READY },
            elapsedClockMs = { 1_000L },
        )

        advanceUntilIdle()
        assertEquals(StartGateState.Ready(CamNamRoute.Onboarding), vm.uiState.value.startGate)
        assertEquals(ReadinessBadgeLevel.READY, vm.uiState.value.readinessLevel)

        // Updating persisted onboarding + PIN mid-session must NOT reset latched startRoute.
        configRepo.update { it.copy(onboardingCompleted = true, safeSimulationModeEnabled = true) }
        securityRepo.update { it.copy(vaultPinHashB64 = "hash", vaultPinSaltB64 = "salt") }
        advanceUntilIdle()

        assertEquals(StartGateState.Ready(CamNamRoute.Onboarding), vm.uiState.value.startGate)
        assertTrue(vm.uiState.value.banners.showSimulationBanner)

        // Live coordinator transition (advancing revision > 0) overrides cold-start persisted simulation flag.
        coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = 1_500L))
        runCurrent()
        assertEquals(1L, coordinator.snapshot.value.revision)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.banners.showSimulationBanner)

        coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(enabled = false, elapsedMs = 2_000L))
        runCurrent()
        assertEquals(2L, coordinator.snapshot.value.revision)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.banners.showSimulationBanner)
    }

    @Test
    fun `startGate opens RecordDashboard when onboarding and PIN are already persisted`() = runTest(testDispatcher) {
        val configRepo = ConfigPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_CFG2".encodeToByteArray(),
                    kSerializer = ConfigPreferences.serializer(),
                    defaultValue = ConfigPreferences(onboardingCompleted = true),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "cfg2.pb") },
            ),
        )
        val securityRepo = SecurityPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_SEC2".encodeToByteArray(),
                    kSerializer = SecurityPreferences.serializer(),
                    defaultValue = SecurityPreferences(vaultPinHashB64 = "h", vaultPinSaltB64 = "s"),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "sec2.pb") },
            ),
        )
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = testDispatcher,
            effectDispatcher = testDispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { },
        )

        val vm = MainShellViewModel(
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            safetyCoordinator = coordinator,
            capabilities = fakeCapabilities(isDirect = true),
            flavorNavContributor = fakeContributor,
            readinessSummaryProvider = ReadinessSummaryProvider { ReadinessBadgeLevel.ERROR },
            elapsedClockMs = { 10_000L },
        )

        advanceUntilIdle()
        assertEquals(StartGateState.Ready(CamNamRoute.RecordDashboard), vm.uiState.value.startGate)
        assertTrue(vm.uiState.value.isDirectFlavor)
        assertEquals(ReadinessBadgeLevel.ERROR, vm.uiState.value.readinessLevel)
    }

    @Test
    fun `refreshReadiness and banner actions update readiness and dispatch to SafetyCoordinator`() = runTest(testDispatcher) {
        var currentLevel = ReadinessBadgeLevel.WARNING
        val configRepo = ConfigPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_CFG3".encodeToByteArray(),
                    kSerializer = ConfigPreferences.serializer(),
                    defaultValue = ConfigPreferences(onboardingCompleted = true),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "cfg3.pb") },
            ),
        )
        val securityRepo = SecurityPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_SHELL_SEC3".encodeToByteArray(),
                    kSerializer = SecurityPreferences.serializer(),
                    defaultValue = SecurityPreferences(vaultPinHashB64 = "h", vaultPinSaltB64 = "s"),
                ),
                scope = backgroundScope,
                produceFile = { File(tempFolder.root, "sec3.pb") },
            ),
        )
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = testDispatcher,
            effectDispatcher = testDispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = false) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { },
        )

        configRepo.current()
        securityRepo.current()

        val vm = MainShellViewModel(
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            safetyCoordinator = coordinator,
            capabilities = fakeCapabilities(isDirect = false),
            flavorNavContributor = fakeContributor,
            readinessSummaryProvider = ReadinessSummaryProvider { currentLevel },
            elapsedClockMs = { 5_000L },
        )
        runCurrent()
        advanceUntilIdle()
        assertTrue(vm.uiState.first { it.startGate is StartGateState.Ready }.startGate is StartGateState.Ready)
        assertEquals(ReadinessBadgeLevel.WARNING, vm.uiState.value.readinessLevel)

        currentLevel = ReadinessBadgeLevel.READY
        vm.refreshReadiness()
        assertEquals(ReadinessBadgeLevel.READY, vm.uiState.value.readinessLevel)

        // Dispatch a manual siren, verify coordinator + banner update, then stop via ViewModel.
        coordinator.dispatch(SafetyEvent.UiStartManualSiren(withTorch = false, elapsedMs = 6_000L))
        runCurrent()
        assertTrue(coordinator.snapshot.first { it.state is SafetyState.ManualSiren }.state is SafetyState.ManualSiren)
        advanceUntilIdle()
        assertEquals(
            ActiveSafetyBanner.ManualSiren,
            vm.uiState.first { it.banners.safetyBanner == ActiveSafetyBanner.ManualSiren }.banners.safetyBanner,
        )

        vm.stopManualSiren()
        runCurrent()
        assertEquals(
            SafetyState.Idle,
            coordinator.snapshot.first { it.state == SafetyState.Idle }.state,
        )
        advanceUntilIdle()
        assertEquals(
            null,
            vm.uiState.first { it.banners.safetyBanner == null }.banners.safetyBanner,
        )
    }

    @Test
    fun `readinessLevel reacts to ConfigPreferences updates and refreshReadiness uses latestConfigPrefs`() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_READINESS_CFG".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(recAudioEnabled = true),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "cfg_readiness.pb") },
                ),
            )
            val securityRepo = SecurityPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_READINESS_SEC".encodeToByteArray(),
                        kSerializer = SecurityPreferences.serializer(),
                        defaultValue = SecurityPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sec_readiness.pb") },
                ),
            )
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = false) },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            var lastEvaluatedConfig: ConfigPreferences? = null
            val provider = object : ReadinessSummaryProvider {
                override fun evaluateBaselineReadiness(): ReadinessBadgeLevel = ReadinessBadgeLevel.ERROR
                override fun evaluateReadiness(configPrefs: ConfigPreferences): ReadinessBadgeLevel {
                    lastEvaluatedConfig = configPrefs
                    return if (configPrefs.recAudioEnabled) {
                        ReadinessBadgeLevel.ERROR
                    } else {
                        ReadinessBadgeLevel.READY
                    }
                }
            }

            val vm = MainShellViewModel(
                configPreferencesRepo = configRepo,
                securityPreferencesRepo = securityRepo,
                safetyCoordinator = coordinator,
                capabilities = fakeCapabilities(isDirect = false),
                flavorNavContributor = fakeContributor,
                readinessSummaryProvider = provider,
                elapsedClockMs = { 1_000L },
            )

            advanceUntilIdle()
            assertEquals(ReadinessBadgeLevel.ERROR, vm.uiState.value.readinessLevel)

            configRepo.update { it.copy(recAudioEnabled = false) }
            val updatedState = vm.uiState.first { it.readinessLevel == ReadinessBadgeLevel.READY }
            assertEquals(ReadinessBadgeLevel.READY, updatedState.readinessLevel)
            assertEquals(false, lastEvaluatedConfig?.recAudioEnabled)

            lastEvaluatedConfig = null
            vm.refreshReadiness()
            assertEquals(false, lastEvaluatedConfig?.recAudioEnabled)
            assertEquals(ReadinessBadgeLevel.READY, vm.uiState.value.readinessLevel)
        }

    @Test
    fun activeChargerAlarmTriggeredAtElapsedMsTracksChargerAlarmLifecycle() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_CHARGER_CFG".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "cfg_charger.pb") },
                ),
            )
            val securityRepo = SecurityPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_CHARGER_SEC".encodeToByteArray(),
                        kSerializer = SecurityPreferences.serializer(),
                        defaultValue = SecurityPreferences(),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sec_charger.pb") },
                ),
            )
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = false) },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            val vm = MainShellViewModel(
                configPreferencesRepo = configRepo,
                securityPreferencesRepo = securityRepo,
                safetyCoordinator = coordinator,
                capabilities = fakeCapabilities(isDirect = false),
                flavorNavContributor = fakeContributor,
                readinessSummaryProvider = object : ReadinessSummaryProvider {
                    override fun evaluateBaselineReadiness(): ReadinessBadgeLevel = ReadinessBadgeLevel.READY
                    override fun evaluateReadiness(configPrefs: ConfigPreferences): ReadinessBadgeLevel =
                        ReadinessBadgeLevel.READY
                },
                elapsedClockMs = { 5_000L },
            )
            val store = androidx.lifecycle.ViewModelStore().apply { put("vm", vm) }
            try {
                vm.uiState.first { it.startGate is StartGateState.Ready }
                assertEquals(null, vm.uiState.value.activeChargerAlarmTriggeredAtElapsedMs)

                coordinator.dispatch(SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_000L))
                advanceUntilIdle()
                coordinator.dispatch(SafetyEvent.ChargerDisconnected(elapsedMs = 2_500L))
                advanceUntilIdle()

                val activeState = vm.uiState.first {
                    it.activeChargerAlarmTriggeredAtElapsedMs == 2_500L
                }
                assertEquals(
                    2_500L,
                    activeState.activeChargerAlarmTriggeredAtElapsedMs,
                )

                coordinator.dispatch(SafetyEvent.UiDismissChargerAlarmAuthenticated(elapsedMs = 4_000L))
                advanceUntilIdle()

                val clearedState = vm.uiState.first {
                    it.activeChargerAlarmTriggeredAtElapsedMs == null
                }
                assertEquals(null, clearedState.activeChargerAlarmTriggeredAtElapsedMs)
            } finally {
                store.clear()
            }
        }

    @Test
    fun coldStartQuickRecordShortcutAwaitsReconciliationBeforeDispatchingToggle() =
        runTest(testDispatcher) {
            val configRepo = ConfigPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_SHORTCUT_CFG".encodeToByteArray(),
                        kSerializer = ConfigPreferences.serializer(),
                        defaultValue = ConfigPreferences(onboardingCompleted = true),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "cfg_shortcut.pb") },
                ),
            )
            val securityRepo = SecurityPreferencesRepo(
                DataStoreFactory.create(
                    serializer = EncryptedJsonSerializer(
                        aeadProvider = { aead },
                        associatedData = "TEST_SHELL_SHORTCUT_SEC".encodeToByteArray(),
                        kSerializer = SecurityPreferences.serializer(),
                        defaultValue = SecurityPreferences(
                            vaultPinHashB64 = "hash",
                            vaultPinSaltB64 = "salt",
                        ),
                    ),
                    scope = backgroundScope,
                    produceFile = { File(tempFolder.root, "sec_shortcut.pb") },
                ),
            )
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = testDispatcher,
                effectDispatcher = testDispatcher,
                configProvider = SafetyConfigProvider {
                    SafetyCoordinatorConfig(isDirectFlavor = false, canStartRecording = true)
                },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            val reconcileGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val vm = MainShellViewModel(
                configPreferencesRepo = configRepo,
                securityPreferencesRepo = securityRepo,
                safetyCoordinator = coordinator,
                capabilities = fakeCapabilities(isDirect = false),
                flavorNavContributor = fakeContributor,
                readinessSummaryProvider = object : ReadinessSummaryProvider {
                    override fun evaluateBaselineReadiness(): ReadinessBadgeLevel = ReadinessBadgeLevel.READY
                    override fun evaluateReadiness(configPrefs: ConfigPreferences): ReadinessBadgeLevel =
                        ReadinessBadgeLevel.READY
                },
                elapsedClockMs = { 10_000L },
                hasCameraPermission = { true },
                awaitReconciled = {
                    reconcileGate.await()
                    coordinator.dispatch(
                        SafetyEvent.ProcessRestartReconcile(
                            persisted = com.camnam.app.coordinator.PersistedRuntimeState(),
                            isDevicePluggedIn = false,
                            elapsedMs = 100L,
                            safeSimulationEnabled = true,
                        ),
                    )
                    coordinator.snapshot.first { it.revision > 0L }
                },
            )
            val store = androidx.lifecycle.ViewModelStore().apply { put("vm", vm) }
            try {
                vm.onShortcutTargetReceived(com.camnam.app.widget.ShortcutPolicy.TARGET_QUICK_RECORD)
                vm.uiState.first { it.startGate is StartGateState.Ready }
                val navEvent = vm.oneShotEvents.first()
                assertEquals(MainShellOneShotEvent.OpenRecordDashboard, navEvent)

                // Before reconciliation completes, revision MUST stay 0L so ProcessRestartReconcile is never skipped.
                runCurrent()
                assertEquals(0L, coordinator.snapshot.value.revision)
                assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

                reconcileGate.complete(Unit)
                val recordingSnapshot = coordinator.snapshot.first {
                    it.state is SafetyState.StealthRecord
                }
                assertTrue(recordingSnapshot.telemetry.safeSimulationEnabled)
            } finally {
                store.clear()
            }
        }
}
