package com.camnam.app.ui.antitheft

import android.content.Context
import android.content.Intent
import androidx.datastore.core.DataStoreFactory
import com.camnam.app.compat.SimFingerprint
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
import com.camnam.app.data.RuntimeStatePreferences
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.SimMonitorGateway
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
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
class AntiTheftViewModelTest {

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

    private fun createConfigRepo(
        scope: CoroutineScope,
        fileName: String,
        initial: ConfigPreferences = ConfigPreferences(),
    ): ConfigPreferencesRepo = ConfigPreferencesRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_AT_CFG:$fileName".encodeToByteArray(),
                kSerializer = ConfigPreferences.serializer(),
                defaultValue = initial,
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        ),
    )

    private fun createSecurityRepo(
        scope: CoroutineScope,
        fileName: String,
        initial: SecurityPreferences = SecurityPreferences(),
    ): SecurityPreferencesRepo = SecurityPreferencesRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_AT_SEC:$fileName".encodeToByteArray(),
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = initial,
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        ),
    )

    private fun createRuntimeRepo(
        scope: CoroutineScope,
        fileName: String,
        initial: RuntimeStatePreferences = RuntimeStatePreferences(),
    ): RuntimeStateRepo = RuntimeStateRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_AT_RT:$fileName".encodeToByteArray(),
                kSerializer = RuntimeStatePreferences.serializer(),
                defaultValue = initial,
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        ),
    )

    private fun createCoordinator(
        scope: CoroutineScope,
        isDirect: Boolean,
    ): SafetyCoordinator = SafetyCoordinator(
        scope = scope,
        reducerDispatcher = testDispatcher,
        effectDispatcher = testDispatcher,
        configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = isDirect) },
        recentsVisibilityController = object : RecentsVisibilityController {
            override fun setExcludedFromRecents(excluded: Boolean) = Unit
        },
        effectExecutor = SafetyEffectExecutor { },
        wallClockMs = { 1_700_000_000_000L },
    )

    private class FakeDeviceAdminGateway(
        var adminActive: Boolean = false,
        var removeSucceeds: Boolean = true,
    ) : DeviceAdminGateway {
        var removeCalls = 0
        var activateIntentCalls = 0

        override fun isAdminActive(): Boolean = adminActive
        override suspend fun lockDeviceNow(): DeviceAdminResult = DeviceAdminResult.Success
        override suspend fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult =
            DeviceAdminResult.Success
        override suspend fun captureIntruderPhoto(sessionId: String): DeviceAdminResult = DeviceAdminResult.Success
        override fun createActivateAdminIntent(explanation: String): Intent? {
            activateIntentCalls++
            return Intent()
        }
        override fun removeAdmin(): Boolean {
            removeCalls++
            if (removeSucceeds) {
                adminActive = false
            }
            return removeSucceeds
        }
    }

    private class FakeSimMonitorGateway(
        var simsToEnroll: List<SimFingerprint> = emptyList(),
        private val onTrusted: (suspend (List<SimFingerprint>) -> Unit)? = null,
    ) : SimMonitorGateway {
        var trustCalls = 0

        override fun startMonitoring(context: Context) = Unit
        override fun stopMonitoring() = Unit
        override suspend fun verifyActiveSims(): Boolean = true
        override suspend fun trustCurrentSims(): List<SimFingerprint> {
            trustCalls++
            if (simsToEnroll.isNotEmpty()) {
                onTrusted?.invoke(simsToEnroll)
            }
            return simsToEnroll
        }
    }

    private class FakeRemoteGpsGateway(var available: Boolean = false) : RemoteGpsGateway {
        override fun isAvailable(): Boolean = available
        override suspend fun ensureLocationEnabled(): RemoteGpsResult = RemoteGpsResult.Enabled
    }

    private class FakeAntiTheftEnvironmentProvider(
        var pluggedIn: Boolean = false,
    ) : AntiTheftEnvironmentProvider {
        var startSimMonitorCalls = 0
        var stopSimMonitorCalls = 0

        override fun isDevicePluggedIn(): Boolean = pluggedIn
        override fun startSimMonitoring() {
            startSimMonitorCalls++
        }
        override fun stopSimMonitoring() {
            stopSimMonitorCalls++
        }
    }

    // -------------------------------------------------------------------------
    // 1. SMS Keyword Validation & Persistence (direct)
    // -------------------------------------------------------------------------

    @Test
    fun smsKeywordValidation_rejectsShortLongWhitespaceAndNonAlphanumeric_andPersistsValid() =
        runTest(testDispatcher) {
            val configRepo = createConfigRepo(backgroundScope, "sms_cfg.pb")
            val securityRepo = createSecurityRepo(backgroundScope, "sms_sec.pb")
            val runtimeRepo = createRuntimeRepo(backgroundScope, "sms_rt.pb")
            val coordinator = createCoordinator(backgroundScope, isDirect = true)
            val vm = AntiTheftViewModel(
                safetyCoordinator = coordinator,
                configPreferencesRepo = configRepo,
                securityPreferencesRepo = securityRepo,
                runtimeStateRepo = runtimeRepo,
                capabilities = fakeCapabilities(isDirect = true),
                deviceAdminGateway = FakeDeviceAdminGateway(),
                simMonitorGateway = FakeSimMonitorGateway(),
                remoteGpsGateway = FakeRemoteGpsGateway(),
                environmentProvider = FakeAntiTheftEnvironmentProvider(),
                elapsedClockMs = { virtualElapsedMs },
            )
            settle()

            assertFalse(vm.uiState.value.isSmsCommandsActive)

            // Too short (< 4)
            vm.onSmsKeywordChanged("abc")
            vm.saveSmsKeyword()
            settle()
            assertEquals(SmsKeywordValidationError.TOO_SHORT, vm.uiState.value.smsKeywordError)
            assertEquals("", securityRepo.current().smsSecretPin)
            assertFalse(vm.uiState.value.isSmsCommandsActive)

            // Contains spaces
            vm.onSmsKeywordChanged("ab 12")
            vm.saveSmsKeyword()
            settle()
            assertEquals(SmsKeywordValidationError.CONTAINS_WHITESPACE, vm.uiState.value.smsKeywordError)
            assertEquals("", securityRepo.current().smsSecretPin)

            // Too long (> 16)
            vm.onSmsKeywordChanged("ABCDEFGHIJKLMNOPQ")
            vm.saveSmsKeyword()
            settle()
            assertEquals(SmsKeywordValidationError.TOO_LONG, vm.uiState.value.smsKeywordError)
            assertEquals("", securityRepo.current().smsSecretPin)

            // Non-alphanumeric
            vm.onSmsKeywordChanged("Key#123")
            vm.saveSmsKeyword()
            settle()
            assertEquals(SmsKeywordValidationError.NON_ALPHANUMERIC, vm.uiState.value.smsKeywordError)
            assertEquals("", securityRepo.current().smsSecretPin)

            // Valid 4-16 alphanumeric
            vm.onSmsKeywordChanged("SafeKey2026")
            vm.saveSmsKeyword()
            settle()
            assertNull(vm.uiState.value.smsKeywordError)
            assertEquals("SafeKey2026", securityRepo.current().smsSecretPin)
            assertTrue(vm.uiState.value.isSmsCommandsActive)
            assertFalse(vm.uiState.value.hasUnsavedKeywordChanges)
            assertEquals(AntiTheftUiEvent.SmsKeywordSaved, vm.events.first())

            // Command reference examples ALWAYS use <KEY> placeholder (never saved PIN)
            assertEquals(8, AntiTheftPolicy.SMS_COMMAND_REFERENCES.size)
            assertTrue(AntiTheftPolicy.SMS_COMMAND_REFERENCES.all { it.syntax.startsWith("<KEY> ") })
            assertTrue(AntiTheftPolicy.SMS_COMMAND_REFERENCES.none { it.syntax.contains("SafeKey2026") })
        }

    // -------------------------------------------------------------------------
    // 2. Charger Unplug Alarm Arm/Disarm Gating (Unplugged vs Plugged vs P1-P4)
    // -------------------------------------------------------------------------

    @Test
    fun chargerAlarm_gatingEnforcesPluggedInAndPriorityRules() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "chg_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "chg_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "chg_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = false)
        val env = FakeAntiTheftEnvironmentProvider(pluggedIn = false)
        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = false),
            deviceAdminGateway = FakeDeviceAdminGateway(),
            simMonitorGateway = FakeSimMonitorGateway(),
            remoteGpsGateway = FakeRemoteGpsGateway(),
            environmentProvider = env,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // Unplugged -> cannot arm
        assertFalse(vm.uiState.value.isPluggedIn)
        assertFalse(vm.uiState.value.canInteractWithChargerAlarm)
        assertEquals(ChargerAlarmBlockReason.CONNECT_CHARGER_FIRST, vm.uiState.value.chargerAlarmBlockReason)
        vm.onToggleChargerAlarm()
        settle()
        assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)

        // Plug in -> can arm
        vm.onPowerConnectionChanged(true)
        settle()
        assertTrue(vm.uiState.value.isPluggedIn)
        assertTrue(vm.uiState.value.canInteractWithChargerAlarm)
        vm.onToggleChargerAlarm()
        settle()
        assertTrue(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
        assertTrue(vm.uiState.value.isChargerAlarmArmed)

        // Disarm -> disarms cleanly
        vm.onToggleChargerAlarm()
        settle()
        assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
        assertFalse(vm.uiState.value.isChargerAlarmArmed)

        // P4 StealthRecord active -> arming blocked with HIGHER_PRIORITY_ACTIVE
        coordinator.dispatch(SafetyEvent.UiStartStealthRecord(elapsedMs = virtualElapsedMs))
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
        assertFalse(vm.uiState.value.canInteractWithChargerAlarm)
        assertEquals(ChargerAlarmBlockReason.HIGHER_PRIORITY_ACTIVE, vm.uiState.value.chargerAlarmBlockReason)
        vm.onToggleChargerAlarm()
        settle()
        assertFalse(coordinator.snapshot.value.telemetry.chargerAlarmArmed)
    }

    // -------------------------------------------------------------------------
    // 3. Manual Siren Start/Stop, Torch Toggle & P1-P4 / ChargerAlarm Lockout
    // -------------------------------------------------------------------------

    @Test
    fun manualSiren_startStopTorchAndHigherPriorityLockout() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "sir_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "sir_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "sir_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = false)
        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = false),
            deviceAdminGateway = FakeDeviceAdminGateway(),
            simMonitorGateway = FakeSimMonitorGateway(),
            remoteGpsGateway = FakeRemoteGpsGateway(),
            environmentProvider = FakeAntiTheftEnvironmentProvider(pluggedIn = true),
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // Toggle torch off then start siren
        vm.onToggleManualSirenTorch(false)
        settle()
        assertFalse(vm.uiState.value.manualSirenWithTorch)

        vm.onToggleManualSiren()
        settle()
        val sirenState = coordinator.snapshot.value.state as SafetyState.ManualSiren
        assertFalse(sirenState.torchEnabled)
        assertTrue(vm.uiState.value.isManualSirenActive)
        assertTrue(vm.uiState.value.canToggleManualSiren)

        // Stop siren
        vm.onToggleManualSiren()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        assertFalse(vm.uiState.value.isManualSirenActive)

        // P4 StealthRecord active -> Manual Siren locked out
        coordinator.dispatch(SafetyEvent.UiStartStealthRecord(elapsedMs = virtualElapsedMs))
        settle()
        assertFalse(vm.uiState.value.canToggleManualSiren)
        vm.onToggleManualSiren()
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.StealthRecord)
    }

    // -------------------------------------------------------------------------
    // 4. Play vs Direct Capability Gating (Zero Direct Execution in Play)
    // -------------------------------------------------------------------------

    @Test
    fun playFlavor_hidesAllDirectSectionsAndBlocksAllDirectActions() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "play_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "play_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "play_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = false)
        val adminGateway = FakeDeviceAdminGateway(adminActive = true)
        val simGateway = FakeSimMonitorGateway(
            simsToEnroll = listOf(SimFingerprint(1, 100, 0, "602", "01")),
        )
        val remoteGps = FakeRemoteGpsGateway(available = true)
        val env = FakeAntiTheftEnvironmentProvider(pluggedIn = true)

        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = false),
            deviceAdminGateway = adminGateway,
            simMonitorGateway = simGateway,
            remoteGpsGateway = remoteGps,
            environmentProvider = env,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        val state = vm.uiState.value
        assertFalse(state.supportsSms)
        assertFalse(state.supportsDeviceAdmin)
        assertFalse(state.supportsSimMonitor)
        assertFalse(state.supportsShizuku)
        assertFalse(state.supportsBatteryAlerts)
        assertFalse(state.showAutonomousDefensesSection)
        assertFalse(state.isDeviceAdminActive)
        assertFalse(state.isRemoteGpsAvailable)

        // Attempt direct-only actions in play -> all must be strict no-ops
        vm.onSmsKeywordChanged("Test1234")
        vm.saveSmsKeyword()
        vm.onToggleIntruderAlert(true)
        vm.onToggleUninstallHardening(false)
        vm.onToggleSimChangeAlert(true)
        vm.trustCurrentSims()
        assertNull(vm.createActivateAdminIntent("explanation"))
        settle()

        assertEquals("", securityRepo.current().smsSecretPin)
        assertFalse(configRepo.current().intruderAlertEnabled)
        assertFalse(configRepo.current().simChangeAlertEnabled)
        assertEquals(0, adminGateway.removeCalls)
        assertEquals(0, adminGateway.activateIntentCalls)
        assertEquals(0, simGateway.trustCalls)
        assertEquals(0, env.startSimMonitorCalls)
    }

    // -------------------------------------------------------------------------
    // 5. SIM Baseline Enrollment & Monitoring Sync
    // -------------------------------------------------------------------------

    @Test
    fun simChangeDetection_enrollsTrustedSimsAndSyncsMonitoring() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "sim_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "sim_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "sim_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = true)
        val env = FakeAntiTheftEnvironmentProvider()
        val json = Json { ignoreUnknownKeys = true }
        val serializer = ListSerializer(SimFingerprint.serializer())
        val sims = listOf(
            SimFingerprint(subscriptionId = 1, carrierId = 10, simSlotIndex = 0, mccString = "602", mncString = "01"),
            SimFingerprint(subscriptionId = 2, carrierId = 20, simSlotIndex = 1, mccString = "602", mncString = "02"),
        )
        val simGateway = FakeSimMonitorGateway(
            simsToEnroll = sims,
            onTrusted = { enrolled ->
                runtimeRepo.update { it.copy(knownSimFingerprintsJson = json.encodeToString(serializer, enrolled)) }
            },
        )

        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = true),
            deviceAdminGateway = FakeDeviceAdminGateway(),
            simMonitorGateway = simGateway,
            remoteGpsGateway = FakeRemoteGpsGateway(),
            environmentProvider = env,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // Toggle SIM monitoring ON -> starts monitor
        vm.onToggleSimChangeAlert(true)
        settle()
        assertTrue(configRepo.current().simChangeAlertEnabled)
        assertEquals(1, env.startSimMonitorCalls)

        // Trust current SIMs -> updates RuntimeStateRepo & displays slot + MCC/MNC
        vm.trustCurrentSims()
        settle()
        assertEquals(1, simGateway.trustCalls)
        assertEquals(2, vm.uiState.value.trustedSims.size)
        assertEquals(1, vm.uiState.value.trustedSims[0].slotNumber)
        assertEquals("MCC:602 MNC:01", vm.uiState.value.trustedSims[0].mccMncCode())
        assertEquals(2, vm.uiState.value.trustedSims[1].slotNumber)
        assertEquals("MCC:602 MNC:02", vm.uiState.value.trustedSims[1].mccMncCode())
        assertEquals(AntiTheftUiEvent.SimsTrusted(2), vm.events.first())

        // Toggle SIM monitoring OFF -> stops monitor
        vm.onToggleSimChangeAlert(false)
        settle()
        assertFalse(configRepo.current().simChangeAlertEnabled)
        assertEquals(1, env.stopSimMonitorCalls)
    }

    // -------------------------------------------------------------------------
    // 6. Device Admin Activation (Intruder Alert) & Deactivation Confirmation
    // -------------------------------------------------------------------------

    @Test
    fun deviceAdmin_activationOnIntruderToggleAndConfirmDisableFlow() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "adm_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "adm_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "adm_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = true)
        val adminGateway = FakeDeviceAdminGateway(adminActive = false)

        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = true),
            deviceAdminGateway = adminGateway,
            simMonitorGateway = FakeSimMonitorGateway(),
            remoteGpsGateway = FakeRemoteGpsGateway(),
            environmentProvider = FakeAntiTheftEnvironmentProvider(),
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // Toggling Intruder Alert ON without Device Admin launches admin prompt and does not enable yet
        vm.onToggleIntruderAlert(true)
        settle()
        assertEquals(AntiTheftUiEvent.LaunchDeviceAdminActivation, vm.events.first())
        assertFalse(configRepo.current().intruderAlertEnabled)

        // User activates Device Admin and returns (ON_RESUME -> refreshEnvironment)
        adminGateway.adminActive = true
        vm.refreshEnvironment()
        settle()
        assertTrue(vm.uiState.value.isDeviceAdminActive)
        assertTrue(configRepo.current().intruderAlertEnabled)
        assertTrue(vm.uiState.value.intruderAlertEnabled)

        // Toggling Uninstall Hardening OFF while Intruder Alert is ON asks confirmation first
        vm.onToggleUninstallHardening(false)
        settle()
        assertTrue(vm.uiState.value.showDisableAdminDialog)
        assertEquals(0, adminGateway.removeCalls)

        // Confirm deactivation -> removes admin & disables Intruder Alert
        vm.confirmDisableDeviceAdmin()
        settle()
        assertFalse(vm.uiState.value.showDisableAdminDialog)
        assertEquals(1, adminGateway.removeCalls)
        assertFalse(vm.uiState.value.isDeviceAdminActive)
        assertFalse(configRepo.current().intruderAlertEnabled)
        assertEquals(AntiTheftUiEvent.DeviceAdminDeactivated, vm.events.first())
    }

    // -------------------------------------------------------------------------
    // 7. Frame-0 Synchronous Seeding (No Stale Flash)
    // -------------------------------------------------------------------------

    @Test
    fun initialUiState_synchronouslySeedsPluggedInAndArmedStateOnFrameZero() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope, "seed_cfg.pb")
        val securityRepo = createSecurityRepo(backgroundScope, "seed_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "seed_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = true)
        coordinator.dispatch(SafetyEvent.UiArmChargerAlarm(elapsedMs = virtualElapsedMs))
        settle()

        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = true),
            deviceAdminGateway = FakeDeviceAdminGateway(adminActive = true),
            simMonitorGateway = FakeSimMonitorGateway(),
            remoteGpsGateway = FakeRemoteGpsGateway(available = true),
            environmentProvider = FakeAntiTheftEnvironmentProvider(pluggedIn = true),
            elapsedClockMs = { virtualElapsedMs },
        )

        // Checked immediately on frame-0 BEFORE settle()!
        assertTrue(vm.uiState.value.isPluggedIn)
        assertTrue(vm.uiState.value.isChargerAlarmArmed)
        assertTrue(vm.uiState.value.isDeviceAdminActive)
        assertTrue(vm.uiState.value.isRemoteGpsAvailable)
    }

    // -------------------------------------------------------------------------
    // 8. Edge Cases: Empty SIM Enroll, Remove Admin Failure, Cold-Start Toggle
    // -------------------------------------------------------------------------

    @Test
    fun edgeCases_emptySimsRemoveAdminFailureAndColdStartUninstallConfirm() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(
            scope = backgroundScope,
            fileName = "edge_cfg.pb",
            initial = ConfigPreferences(intruderAlertEnabled = true),
        )
        val securityRepo = createSecurityRepo(backgroundScope, "edge_sec.pb")
        val runtimeRepo = createRuntimeRepo(backgroundScope, "edge_rt.pb")
        val coordinator = createCoordinator(backgroundScope, isDirect = true)
        val failingAdminGateway = FakeDeviceAdminGateway(adminActive = true, removeSucceeds = false)
        val emptySimGateway = FakeSimMonitorGateway(simsToEnroll = emptyList())

        val vm = AntiTheftViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = configRepo,
            securityPreferencesRepo = securityRepo,
            runtimeStateRepo = runtimeRepo,
            capabilities = fakeCapabilities(isDirect = true),
            deviceAdminGateway = failingAdminGateway,
            simMonitorGateway = emptySimGateway,
            remoteGpsGateway = FakeRemoteGpsGateway(),
            environmentProvider = FakeAntiTheftEnvironmentProvider(),
            elapsedClockMs = { virtualElapsedMs },
        )

        // Cold-start toggle BEFORE settle() must still read persisted intruderAlertEnabled == true
        vm.onToggleUninstallHardening(false)
        settle()
        assertTrue(vm.uiState.value.showDisableAdminDialog)
        assertEquals(0, failingAdminGateway.removeCalls)

        // Confirm deactivation when removeAdmin() fails -> emits DeviceAdminDeactivateFailed
        vm.confirmDisableDeviceAdmin()
        settle()
        assertEquals(1, failingAdminGateway.removeCalls)
        assertTrue(vm.uiState.value.isDeviceAdminActive)
        assertTrue(configRepo.current().intruderAlertEnabled)
        assertEquals(AntiTheftUiEvent.DeviceAdminDeactivateFailed, vm.events.first())

        // Trust current SIMs when none detected -> emits SimsNoneDetected
        vm.trustCurrentSims()
        settle()
        assertEquals(AntiTheftUiEvent.SimsNoneDetected, vm.events.first())
    }
}
