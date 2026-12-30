package com.camnam.app.ui.record

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.coordinator.CameraLens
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
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.engine.recording.StorageBatteryGuard
import com.camnam.app.gateway.FlavorCapabilities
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RecordDashboardViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private var virtualElapsedMs = 5_000L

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
        virtualElapsedMs = 5_000L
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

    private fun createConfigRepo(scope: CoroutineScope, fileName: String): ConfigPreferencesRepo =
        ConfigPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_REC:$fileName".encodeToByteArray(),
                    kSerializer = ConfigPreferences.serializer(),
                    defaultValue = ConfigPreferences(),
                ),
                scope = scope,
                produceFile = { File(tempFolder.root, fileName) },
            ),
        )

    private fun createCoordinator(
        scope: CoroutineScope,
        isDirect: Boolean = true,
        configRef: () -> SafetyCoordinatorConfig,
        executedEffects: MutableList<SafetyEffect> = mutableListOf(),
    ): SafetyCoordinator = SafetyCoordinator(
        scope = scope,
        reducerDispatcher = testDispatcher,
        effectDispatcher = testDispatcher,
        configProvider = SafetyConfigProvider { configRef() },
        recentsVisibilityController = object : RecentsVisibilityController {
            override fun setExcludedFromRecents(excluded: Boolean) = Unit
        },
        effectExecutor = SafetyEffectExecutor { effect -> executedEffects += effect },
    )

    private fun TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    private fun healthyEnv(
        hasCamera: Boolean = true,
        hasMic: Boolean = true,
        freeBytes: Long = 2L * 1024L * 1024L * 1024L,
        batteryPct: Int? = 65,
        backFlash: Boolean = true,
    ) = RecordEnvironmentSnapshot(
        hasCameraPermission = hasCamera,
        hasRecordAudioPermission = hasMic,
        availableStorageBytes = freeBytes,
        batteryPct = batteryPct,
        backCapabilities = LensHardwareCapabilities(
            supportedResolutions = setOf(
                RecordingResolution.P720,
                RecordingResolution.P1080,
                RecordingResolution.P2160,
            ),
            hasFlash = backFlash,
        ),
        frontCapabilities = LensHardwareCapabilities(
            supportedResolutions = setOf(RecordingResolution.P720, RecordingResolution.P1080),
            hasFlash = false,
        ),
    )

    @Test
    fun `start record torch toggle flushing and return to Ready flow strictly through SafetyCoordinator`() = runTest(testDispatcher) {
        val effects = mutableListOf<SafetyEffect>()
        var lens = CameraLens.BACK
        val coordinator = createCoordinator(
            scope = backgroundScope,
            configRef = {
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    canStartRecording = true,
                    recordingLens = lens,
                )
            },
            executedEffects = effects,
        )
        val env = healthyEnv()
        val vm = RecordDashboardViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_happy.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = env
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        assertTrue(vm.uiState.value.heroMode is RecordHeroMode.Ready)
        assertTrue(vm.uiState.value.showPower4xHint)

        // Start recording through SafetyCoordinator
        vm.startStealthRecord()
        settle()
        val rec = vm.uiState.value.heroMode as RecordHeroMode.Recording
        assertEquals(virtualElapsedMs, rec.startedAtElapsedMs)
        assertTrue(rec.torchToggleSupported)
        assertFalse(rec.torchEnabled)
        assertTrue(vm.uiState.value.settingsLocked)
        assertTrue(effects.any { it is SafetyEffect.StartRecording })

        // Toggle Camera2 torch while recording
        vm.toggleRecordingTorch(true)
        settle()
        val recTorch = vm.uiState.value.heroMode as RecordHeroMode.Recording
        assertTrue(recTorch.torchEnabled)
        assertTrue(effects.any { it is SafetyEffect.ToggleRecordingTorch && it.enabled })

        // Stop recording enters FlushingMedia and keeps settings locked
        vm.stopStealthRecord()
        settle()
        assertEquals(RecordHeroMode.FlushingMedia, vm.uiState.value.heroMode)
        assertTrue(vm.uiState.value.settingsLocked)

        val flushEffect = effects.filterIsInstance<SafetyEffect.FlushRecording>().single()
        coordinator.dispatch(
            SafetyEvent.MediaFlushCompleted(
                sessionId = flushEffect.sessionId,
                encryptedFileId = "enc-1",
                error = null,
                elapsedMs = virtualElapsedMs + 1_000L,
            ),
        )
        settle()
        assertEquals(RecordHeroMode.Ready, vm.uiState.value.heroMode)
        assertFalse(vm.uiState.value.settingsLocked)

        // Front lens recording disables torch toggle support
        lens = CameraLens.FRONT
        vm.startStealthRecord()
        settle()
        val frontRec = vm.uiState.value.heroMode as RecordHeroMode.Recording
        assertFalse(frontRec.torchToggleSupported)
        effects.clear()
        vm.toggleRecordingTorch(true)
        settle()
        assertTrue(effects.none { it is SafetyEffect.ToggleRecordingTorch })
    }

    @Test
    fun `higher priority P1 to P3 modes lock out recording while P5 allows P4 start`() = runTest(testDispatcher) {
        val coordinator = createCoordinator(
            scope = backgroundScope,
            configRef = {
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    emergencyContactsCount = 1,
                    canStartRecording = true,
                )
            },
        )
        val env = healthyEnv()
        val vm = RecordDashboardViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_prio.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = env
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // P5 ManualSiren stays Ready (P4 preempts P5)
        coordinator.dispatch(SafetyEvent.UiStartManualSiren(withTorch = false, elapsedMs = virtualElapsedMs))
        settle()
        assertEquals(RecordHeroMode.Ready, vm.uiState.value.heroMode)

        // P3 AntiTheftAlarmFlash blocks P4
        coordinator.dispatch(SafetyEvent.SmsAlarmFlash("+201000000001", 1, virtualElapsedMs))
        settle()
        assertEquals(RecordHeroMode.HigherPriorityBlocked, vm.uiState.value.heroMode)
        vm.startStealthRecord()
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.AntiTheftAlarmFlash)

        // P2 SosCountdown blocks P4
        coordinator.dispatch(SafetyEvent.UiTriggerSos(bypassCountdown = false, elapsedMs = virtualElapsedMs))
        settle()
        assertEquals(RecordHeroMode.HigherPriorityBlocked, vm.uiState.value.heroMode)

        // P1 RemoteWipe blocks P4
        coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201000000001", 1, virtualElapsedMs))
        settle()
        assertEquals(RecordHeroMode.HigherPriorityBlocked, vm.uiState.value.heroMode)
    }

    @Test
    fun `low storage below 250MB and battery at or below 3pct block recording with red flags`() = runTest(testDispatcher) {
        val coordinator = createCoordinator(
            scope = backgroundScope,
            configRef = { SafetyCoordinatorConfig(isDirectFlavor = false, canStartRecording = true) },
        )
        var currentEnv = healthyEnv(freeBytes = StorageBatteryGuard.MIN_FREE_STORAGE_BYTES - 1L, batteryPct = 45)
        val vm = RecordDashboardViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_guard.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = currentEnv
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        assertFalse(vm.uiState.value.showPower4xHint)
        val lowStoreMode = vm.uiState.value.heroMode as RecordHeroMode.GuardrailBlocked
        assertTrue(lowStoreMode.lowStorage)
        assertFalse(lowStoreMode.lowBattery)
        assertTrue(vm.uiState.value.isLowStorage)
        vm.startStealthRecord()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

        // 3% battery blocks recording
        currentEnv = healthyEnv(freeBytes = StorageBatteryGuard.MIN_FREE_STORAGE_BYTES + 1_000_000L, batteryPct = 3)
        vm.refreshEnvironment()
        settle()
        val lowBattMode = vm.uiState.value.heroMode as RecordHeroMode.GuardrailBlocked
        assertFalse(lowBattMode.lowStorage)
        assertTrue(lowBattMode.lowBattery)
        assertTrue(vm.uiState.value.isLowBattery)
        vm.startStealthRecord()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

        // 4% battery and >= 250 MB allow recording
        currentEnv = healthyEnv(freeBytes = StorageBatteryGuard.MIN_FREE_STORAGE_BYTES, batteryPct = 4)
        vm.refreshEnvironment()
        settle()
        assertEquals(RecordHeroMode.Ready, vm.uiState.value.heroMode)
    }

    @Test
    fun `missing permissions and config locking clamp resolution cleanly`() = runTest(testDispatcher) {
        val cfgRepo = createConfigRepo(backgroundScope, "rec_cfg.pb")
        val coordinator = createCoordinator(
            scope = backgroundScope,
            configRef = { SafetyCoordinatorConfig(isDirectFlavor = true, canStartRecording = true) },
        )
        var currentEnv = healthyEnv(hasCamera = false, hasMic = true)
        val vm = RecordDashboardViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = cfgRepo,
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = currentEnv
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()
        val missCam = vm.uiState.value.heroMode as RecordHeroMode.MissingPermission
        assertTrue(missCam.missingCamera)

        currentEnv = healthyEnv(hasCamera = true, hasMic = false)
        vm.refreshEnvironment()
        settle()
        val missMic = vm.uiState.value.heroMode as RecordHeroMode.MissingPermission
        assertTrue(missMic.missingMicrophone)

        // Disabling audio clears microphone blocker
        vm.setAudioEnabled(false)
        settle()
        assertEquals(RecordHeroMode.Ready, vm.uiState.value.heroMode)

        // Select 4K on Back, then switch to Front (no 4K) -> clamps to 1080P
        vm.selectResolution(RecordingResolution.P2160)
        settle()
        assertEquals(RecordingResolution.P2160, vm.uiState.value.selectedResolution)
        vm.selectLens(CameraLens.FRONT)
        settle()
        assertEquals(CameraLens.FRONT, vm.uiState.value.selectedLens)
        assertEquals(RecordingResolution.P1080, vm.uiState.value.selectedResolution)

        // Ignore config mutations while recording
        vm.selectChunkMinutes(5)
        settle()
        assertEquals(5, vm.uiState.value.chunkMinutes)
        vm.startStealthRecord()
        settle()
        vm.selectChunkMinutes(2)
        vm.selectLens(CameraLens.BACK)
        settle()
        assertEquals(5, vm.uiState.value.chunkMinutes)
        assertEquals(CameraLens.FRONT, vm.uiState.value.selectedLens)
    }

    @Test
    fun `health notice dismissal, flavor FGS separation, and readEnvironment failure fail closed`() = runTest(testDispatcher) {
        val directCoord = createCoordinator(
            scope = backgroundScope,
            configRef = { SafetyCoordinatorConfig(isDirectFlavor = true, canStartRecording = true) },
        )
        val directVm = RecordDashboardViewModel(
            safetyCoordinator = directCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_notice_d.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = healthyEnv()
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        directCoord.dispatch(
            SafetyEvent.FgsStartNotAllowed("RecordingService", "Background blocked", virtualElapsedMs),
        )
        settle()
        val directNotice = directVm.uiState.value.healthNotice as RecordHealthNoticeUi.FgsBlocked
        assertTrue(directNotice.isDirectFlavor)
        assertTrue(directNotice.showsFixCta)

        // Non-recording FGS notices must NOT be misclassified as recording overlay errors.
        directCoord.dispatch(
            SafetyEvent.FgsStartNotAllowed("SosTrackingService", "location_fgs_start_blocked", virtualElapsedMs),
        )
        settle()
        assertTrue(directVm.uiState.value.healthNotice is RecordHealthNoticeUi.Generic)

        directCoord.dispatch(
            SafetyEvent.FgsStartNotAllowed("WatchdogService", "boot_fgs_start_not_allowed", virtualElapsedMs),
        )
        settle()
        assertTrue(directVm.uiState.value.healthNotice is RecordHealthNoticeUi.Generic)

        directVm.dismissHealthNotice()
        settle()
        assertNull(directVm.uiState.value.healthNotice)

        // LowStorageCutoff should not send users to S10 Readiness Shield.
        assertFalse(RecordHealthNoticeUi.LowStorageCutoff.showsFixCta)

        // Play-flavor FgsBlocked tested via ViewModel (no Fix CTA, isDirectFlavor = false).
        val playCoord = createCoordinator(
            scope = backgroundScope,
            isDirect = false,
            configRef = { SafetyCoordinatorConfig(isDirectFlavor = false, canStartRecording = true) },
        )
        val playVm = RecordDashboardViewModel(
            safetyCoordinator = playCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_notice_p.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = throw IllegalStateException("CameraManager unavailable")
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        playCoord.dispatch(
            SafetyEvent.FgsStartNotAllowed("RecordingService", "Background blocked", virtualElapsedMs),
        )
        settle()
        assertTrue(playVm.uiState.value.environmentLoaded)
        assertTrue(playVm.uiState.value.heroMode is RecordHeroMode.MissingPermission)
        val playNotice = playVm.uiState.value.healthNotice as RecordHealthNoticeUi.FgsBlocked
        assertFalse(playNotice.isDirectFlavor)
        assertFalse(playNotice.showsFixCta)
    }

    @Test
    fun `SafetyTimerAlarm and AntiTheft states block recording while ChargerAlarm allows preemption`() = runTest(testDispatcher) {
        val playCoord = createCoordinator(
            scope = backgroundScope,
            isDirect = false,
            configRef = { SafetyCoordinatorConfig(isDirectFlavor = false, canStartRecording = true) },
        )
        val env = healthyEnv()
        val vm = RecordDashboardViewModel(
            safetyCoordinator = playCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "rec_play_states.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : RecordEnvironmentProvider {
                override suspend fun readEnvironment() = env
            },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()

        // P5 ChargerAlarm allows P4 StealthRecord to preempt it.
        playCoord.dispatch(SafetyEvent.UiArmChargerAlarm(virtualElapsedMs))
        playCoord.dispatch(SafetyEvent.ChargerDisconnected(virtualElapsedMs + 10L))
        settle()
        assertEquals(RecordHeroMode.Ready, vm.uiState.value.heroMode)

        // P2 SafetyTimerAlarm blocks P4 StealthRecord in play flavor.
        playCoord.dispatch(SafetyEvent.UiArmSafetyTimer(60_000L, 60_000L, virtualElapsedMs))
        playCoord.dispatch(SafetyEvent.SafetyTimerMainExpired(virtualElapsedMs + 60_000L))
        playCoord.dispatch(SafetyEvent.SafetyTimerGraceExpired(virtualElapsedMs + 120_000L))
        settle()
        assertTrue(playCoord.snapshot.value.state is SafetyState.SafetyTimerAlarm)
        assertEquals(RecordHeroMode.HigherPriorityBlocked, vm.uiState.value.heroMode)
    }
}
