package com.camnam.app.ui.settings

import androidx.datastore.core.DataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.camnam.app.crypto.BiometricAuthResult
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.crypto.LicenseStatus
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.camnam.app.ui.settings.SettingsPolicy.LicenseBadgeState
import com.camnam.app.ui.settings.SettingsPolicy.NeutralTitlePreset
import com.camnam.app.ui.settings.SettingsPolicy.Power4xActionOption
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private lateinit var aead: Aead

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        AeadConfig.register()
        aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).getPrimitive(Aead::class.java)
        tempDir = createTempDirectory("settings_vm_test_").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    private fun createConfigRepo(scope: CoroutineScope): ConfigPreferencesRepo {
        val file = File(tempDir, "config_${System.nanoTime()}.pb")
        val dataStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                kSerializer = ConfigPreferences.serializer(),
                defaultValue = ConfigPreferences(),
                associatedData = "config".toByteArray(),
            ),
            scope = scope,
            produceFile = { file },
        )
        return ConfigPreferencesRepo(dataStore)
    }

    private fun createSecurityRepo(scope: CoroutineScope): SecurityPreferencesRepo {
        val file = File(tempDir, "security_${System.nanoTime()}.pb")
        val dataStore = DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                kSerializer = SecurityPreferences.serializer(),
                defaultValue = SecurityPreferences(),
                associatedData = "security".toByteArray(),
            ),
            scope = scope,
            produceFile = { file },
        )
        return SecurityPreferencesRepo(dataStore)
    }

    private fun createVm(
        configRepo: ConfigPreferencesRepo,
        securityRepo: SecurityPreferencesRepo,
        capabilityProvider: MutableBiometricCapabilityProvider = MutableBiometricCapabilityProvider(
            BiometricCapability.AVAILABLE,
        ),
        capabilities: FlavorCapabilities = DirectTestCapabilities,
        verifyLicense: suspend () -> LicenseStatus = {
            val prefs = securityRepo.current()
            if (prefs.licenseVerifiedTier.isNotBlank() && prefs.licenseSignatureB64 == "VALID_SIG") {
                LicenseStatus.Licensed(prefs.licenseDeviceCode, prefs.licenseVerifiedTier)
            } else {
                LicenseStatus.Unlicensed(prefs.licenseDeviceCode)
            }
        },
        fieldDiagnosticStore: FieldDiagnosticStore? = null,
    ): Pair<SettingsViewModel, ViewModelStore> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    configPreferencesRepo = configRepo,
                    securityPreferencesRepo = securityRepo,
                    biometricCapabilityProvider = capabilityProvider,
                    flavorCapabilities = capabilities,
                    verifyPersistedLicense = verifyLicense,
                    unitTestMode = true,
                    fieldDiagnosticStore = fieldDiagnosticStore,
                ) as T
            }
        }
        val vm = ViewModelProvider(store, factory)[SettingsViewModel::class.java]
        return vm to store
    }

    @Test
    fun flavorCapabilities_gatePower4xCardVisibilityAndPersistence() = runTest(testDispatcher) {
        val directConfig = createConfigRepo(backgroundScope)
        val directSecurity = createSecurityRepo(backgroundScope)
        val (directVm, directStore) = createVm(directConfig, directSecurity, capabilities = DirectTestCapabilities)

        assertTrue(directVm.uiState.value.isDirectFlavor)
        assertTrue(directVm.uiState.value.showPower4xCard)

        directVm.selectPower4xAction(Power4xActionOption.SOS)
        directConfig.data.first { it.power4xAction == "SOS" }
        directVm.uiState.first { it.power4xAction == Power4xActionOption.SOS }

        directVm.selectPower4xAction(Power4xActionOption.OFF)
        directConfig.data.first { it.power4xAction == "OFF" }
        directVm.uiState.first { it.power4xAction == Power4xActionOption.OFF }

        directVm.selectPower4xAction(Power4xActionOption.STEALTH_RECORD)
        directConfig.data.first { it.power4xAction == "STEALTH_RECORD" }
        directStore.clear()

        val playConfig = createConfigRepo(backgroundScope)
        val playSecurity = createSecurityRepo(backgroundScope)
        val (playVm, playStore) = createVm(playConfig, playSecurity, capabilities = PlayTestCapabilities)

        assertFalse(playVm.uiState.value.isDirectFlavor)
        assertFalse(playVm.uiState.value.showPower4xCard)

        // Defense-in-depth: play flavor ignores 4x power mutations
        playVm.selectPower4xAction(Power4xActionOption.SOS)
        testScheduler.advanceUntilIdle()
        assertEquals("STEALTH_RECORD", playConfig.current().power4xAction)
        playStore.clear()
    }

    @Test
    fun neutralPresence_presetCustomFallbackClampWarningAndIconPersistence() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope)
        val securityRepo = createSecurityRepo(backgroundScope)
        val (vm, store) = createVm(configRepo, securityRepo)

        // Preset selection
        vm.selectNeutralTitlePreset(NeutralTitlePreset.DEVICE_CARE)
        configRepo.data.first { it.neutralNotificationTitle == "Device Care" }
        vm.uiState.first { it.effectiveNeutralTitle == "Device Care" }
        assertFalse(vm.uiState.value.showEmptyCustomFallbackNote)

        // Select Custom with empty draft -> keeps CUSTOM selected, shows fallback note, persists System Sync
        vm.selectNeutralTitlePreset(NeutralTitlePreset.CUSTOM)
        configRepo.data.first { it.neutralNotificationTitle == SettingsPolicy.DEFAULT_NEUTRAL_TITLE }
        assertEquals(NeutralTitlePreset.CUSTOM, vm.uiState.value.selectedPreset)
        assertEquals(SettingsPolicy.DEFAULT_NEUTRAL_TITLE, vm.uiState.value.effectiveNeutralTitle)
        assertTrue(vm.uiState.value.showEmptyCustomFallbackNote)

        // Obvious word warning + 32-code-point clamp
        vm.onCustomNeutralTitleChanged("Spy CamNam 123456789012345678901234567890")
        val clamped = "Spy CamNam 123456789012345678901234567890".take(32)
        configRepo.data.first { it.neutralNotificationTitle == clamped }
        vm.uiState.first { it.effectiveNeutralTitle == clamped }
        assertEquals(32, SettingsPolicy.codePointLength(vm.uiState.value.customTitleInput))
        assertTrue(vm.uiState.value.showObviousWordWarning)
        assertFalse(vm.uiState.value.showEmptyCustomFallbackNote)

        // Rapid custom typing followed immediately by preset tap -> preset wins cleanly
        vm.onCustomNeutralTitleChanged("Temp Draft")
        vm.selectNeutralTitlePreset(NeutralTitlePreset.AUDIO_SERVICE)
        configRepo.data.first { it.neutralNotificationTitle == "Audio Service" }
        val finalPresetState = vm.uiState.first { it.selectedPreset == NeutralTitlePreset.AUDIO_SERVICE }
        assertEquals("Audio Service", finalPresetState.effectiveNeutralTitle)

        // Icon persistence + out-of-range clamp
        vm.selectNeutralIcon(2)
        configRepo.data.first { it.neutralNotificationIconId == 2 }
        vm.uiState.first { it.selectedIconId == 2 }

        vm.selectNeutralIcon(99)
        configRepo.data.first { it.neutralNotificationIconId == 0 }
        vm.uiState.first { it.selectedIconId == 0 }

        store.clear()
    }

    @Test
    fun initialHydration_loadsExistingPersistedCustomTitle() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope)
        val securityRepo = createSecurityRepo(backgroundScope)
        configRepo.update { it.copy(neutralNotificationTitle = "Calendar Sync", neutralNotificationIconId = 3) }

        val (vm, store) = createVm(configRepo, securityRepo)
        val hydrated = vm.uiState.first { it.effectiveNeutralTitle == "Calendar Sync" }
        assertEquals(NeutralTitlePreset.CUSTOM, hydrated.selectedPreset)
        assertEquals("Calendar Sync", hydrated.customTitleInput)
        assertEquals(3, hydrated.selectedIconId)
        store.clear()
    }

    @Test
    fun biometricToggle_requiresVerificationHandlesAllOutcomesAndBlocksWhenUnavailable() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope)
        val securityRepo = createSecurityRepo(backgroundScope)
        val provider = MutableBiometricCapabilityProvider(BiometricCapability.AVAILABLE)
        val (vm, store) = createVm(configRepo, securityRepo, capabilityProvider = provider)

        val events = mutableListOf<SettingsFeedback>()
        val promptRequests = mutableListOf<Unit>()
        val feedbackJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.feedback.collect { events.add(it) }
        }
        val promptJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.biometricPromptRequests.collect { promptRequests.add(it) }
        }

        // Stale result when not awaiting is ignored
        vm.onBiometricVerificationResult(BiometricAuthResult.Succeeded)
        testScheduler.advanceUntilIdle()
        assertFalse(securityRepo.current().biometricEnabled)

        // Requesting enable emits prompt request; duplicate request while awaiting is ignored
        vm.onBiometricToggleRequested(true)
        vm.onBiometricToggleRequested(true)
        assertTrue(vm.uiState.value.awaitingBiometricVerification)
        assertEquals(1, promptRequests.size)
        assertFalse(securityRepo.current().biometricEnabled)

        // Prompt unavailable resets awaiting flag and reports unavailable
        vm.onBiometricPromptUnavailable()
        assertFalse(vm.uiState.value.awaitingBiometricVerification)
        assertEquals(SettingsFeedback.BiometricUnavailable, events.last())

        // Cancel keeps it false
        vm.onBiometricToggleRequested(true)
        vm.onBiometricVerificationResult(BiometricAuthResult.FallbackToPin)
        assertFalse(vm.uiState.value.awaitingBiometricVerification)
        assertFalse(securityRepo.current().biometricEnabled)
        assertEquals(SettingsFeedback.BiometricVerificationCanceled, events.last())

        // Failed keeps it false and surfaces detail
        vm.onBiometricToggleRequested(true)
        vm.onBiometricVerificationResult(BiometricAuthResult.Failed(7, "Too many attempts"))
        assertFalse(vm.uiState.value.awaitingBiometricVerification)
        assertFalse(securityRepo.current().biometricEnabled)
        assertEquals(SettingsFeedback.BiometricVerificationFailed("Too many attempts"), events.last())

        // Succeed persists true
        vm.onBiometricToggleRequested(true)
        vm.onBiometricVerificationResult(BiometricAuthResult.Succeeded)
        securityRepo.data.first { it.biometricEnabled }
        vm.uiState.first { it.biometricEnabled }
        assertEquals(SettingsFeedback.BiometricEnabled, events.last())

        // Disable persists false immediately without prompt
        val requestsBeforeDisable = promptRequests.size
        vm.onBiometricToggleRequested(false)
        securityRepo.data.first { !it.biometricEnabled }
        vm.uiState.first { !it.biometricEnabled }
        assertEquals(requestsBeforeDisable, promptRequests.size)
        assertEquals(SettingsFeedback.BiometricDisabled, events.last())

        // None enrolled blocks enable
        provider.capability = BiometricCapability.NONE_ENROLLED
        vm.refreshOnResume()
        assertEquals(BiometricCapability.NONE_ENROLLED, vm.uiState.value.biometricCapability)
        vm.onBiometricToggleRequested(true)
        assertEquals(SettingsFeedback.BiometricNoneEnrolled, events.last())

        // Hardware unavailable blocks enable
        provider.capability = BiometricCapability.UNAVAILABLE
        vm.refreshOnResume()
        assertEquals(BiometricCapability.UNAVAILABLE, vm.uiState.value.biometricCapability)
        vm.onBiometricToggleRequested(true)
        assertEquals(SettingsFeedback.BiometricUnavailable, events.last())

        feedbackJob.cancel()
        promptJob.cancel()
        store.clear()
    }

    @Test
    fun licenseBadgeState_rejectsForgedSignatureAndReflectsVerifiedStatus() = runTest(testDispatcher) {
        val configRepo = createConfigRepo(backgroundScope)
        val securityRepo = createSecurityRepo(backgroundScope)
        val (vm, store) = createVm(configRepo, securityRepo)

        // Forged/tampered signature fails cryptographic verification -> stays BASIC_MODE
        securityRepo.saveLicense(
            deviceCode = "ABCD-EFGH-JKLM-NPQR",
            signatureB64 = "FORGED_SIG",
            verifiedTier = "PRO",
        )
        testScheduler.advanceUntilIdle()
        assertEquals(LicenseBadgeState.BASIC_MODE, vm.uiState.value.licenseBadgeState)
        assertEquals("", vm.uiState.value.licenseTierCode)

        // Valid signature passes verification -> VERIFIED + tier
        securityRepo.saveLicense(
            deviceCode = "ABCD-EFGH-JKLM-NPQR",
            signatureB64 = "VALID_SIG",
            verifiedTier = "PRO",
        )
        val verifiedState = vm.uiState.first { it.licenseBadgeState == LicenseBadgeState.VERIFIED }
        assertEquals("PRO", verifiedState.licenseTierCode)

        store.clear()
    }

    @Test
    fun diagnosticsOpened_marksUnseenEntriesSeen_andClearWipesEntries() = runTest(testDispatcher) {
        val diagTempDir = Files.createTempDirectory("camnam_settings_diag").toFile()
        val configRepo = createConfigRepo(backgroundScope)
        val securityRepo = createSecurityRepo(backgroundScope)
        val diagStore = FieldDiagnosticStore(
            diagnosticsFile = File(diagTempDir, "diagnostics/last_events.json"),
            applicationScope = backgroundScope,
            ioDispatcher = testDispatcher,
            clockEpochMs = { 1_700_000_000_000L },
        )
        val (vm, store) = createVm(
            configRepo = configRepo,
            securityRepo = securityRepo,
            fieldDiagnosticStore = diagStore,
        )
        val feedbackEvents = mutableListOf<SettingsFeedback>()
        val feedbackJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.feedback.collect { feedbackEvents += it }
        }
        try {
            diagStore.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = "RECORDING_FGS",
                throwable = IllegalStateException("blocked"),
            )
            assertNotNull(diagStore.latestUnseenBannerEntry.first { it != null })

            val loadedState = vm.uiState.first { it.diagnosticEntries.size == 1 }
            assertEquals(1, loadedState.diagnosticEntries.size)

            vm.onDiagnosticsOpened()
            assertNull(diagStore.latestUnseenBannerEntry.first { it == null })
            assertEquals(1, vm.uiState.value.diagnosticEntries.size)

            vm.clearDiagnostics()
            val clearedState = vm.uiState.first { it.diagnosticEntries.isEmpty() }
            assertTrue(clearedState.diagnosticEntries.isEmpty())
            assertTrue(feedbackEvents.contains(SettingsFeedback.DiagnosticsCleared))
        } finally {
            feedbackJob.cancel()
            store.clear()
            diagTempDir.deleteRecursively()
        }
    }

    private class MutableBiometricCapabilityProvider(
        var capability: BiometricCapability,
    ) : BiometricCapabilityProvider {
        override fun checkCapability(): BiometricCapability = capability
    }

    private object DirectTestCapabilities : FlavorCapabilities {
        override val isDirectFlavor: Boolean = true
        override val supportsSms: Boolean = true
        override val supportsCall: Boolean = true
        override val supportsLocation: Boolean = true
        override val supportsDeviceAdmin: Boolean = true
        override val supportsSimMonitor: Boolean = true
        override val supportsTrampoline: Boolean = true
        override val supportsPowerTrigger: Boolean = true
        override val supportsBatteryAlerts: Boolean = true
        override val supportsShizuku: Boolean = true
        override val runsPersistentWatchdog: Boolean = true
    }

    private object PlayTestCapabilities : FlavorCapabilities {
        override val isDirectFlavor: Boolean = false
        override val supportsSms: Boolean = false
        override val supportsCall: Boolean = false
        override val supportsLocation: Boolean = false
        override val supportsDeviceAdmin: Boolean = false
        override val supportsSimMonitor: Boolean = false
        override val supportsTrampoline: Boolean = false
        override val supportsPowerTrigger: Boolean = false
        override val supportsBatteryAlerts: Boolean = false
        override val supportsShizuku: Boolean = false
        override val runsPersistentWatchdog: Boolean = false
    }
}
