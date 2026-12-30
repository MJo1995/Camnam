package com.camnam.app.ui.timer

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SafetyTimerViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private var virtualElapsedMs = 10_000L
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
        virtualElapsedMs = 10_000L
        virtualWallMs = 1_700_000_000_000L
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

    private fun createConfigRepo(
        scope: CoroutineScope,
        fileName: String,
        initial: ConfigPreferences = ConfigPreferences(),
    ): ConfigPreferencesRepo = ConfigPreferencesRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_TIMER:$fileName".encodeToByteArray(),
                kSerializer = ConfigPreferences.serializer(),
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
        wallClockMs = { virtualWallMs },
    )

    private fun TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    @Test
    fun durationClampingPresetsSteppersAndGraceOptions() = runTest(testDispatcher) {
        val vm = SafetyTimerViewModel(
            safetyCoordinator = createCoordinator(backgroundScope, isDirect = false),
            configPreferencesRepo = createConfigRepo(backgroundScope, "clamp.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(false, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        // Floor clamp at 5 min
        vm.selectDurationPreset(1)
        settle()
        assertEquals(SafetyTimerPolicy.MIN_DURATION_MINUTES, vm.uiState.value.selectedDurationMinutes)

        vm.adjustHours(-2)
        settle()
        assertEquals(SafetyTimerPolicy.MIN_DURATION_MINUTES, vm.uiState.value.selectedDurationMinutes)

        // Ceiling clamp at 720 min (12 hours)
        vm.selectDurationPreset(1_000)
        settle()
        assertEquals(SafetyTimerPolicy.MAX_DURATION_MINUTES, vm.uiState.value.selectedDurationMinutes)

        vm.adjustMinutes(15)
        settle()
        assertEquals(SafetyTimerPolicy.MAX_DURATION_MINUTES, vm.uiState.value.selectedDurationMinutes)

        // Valid preset and stepper
        vm.selectDurationPreset(60)
        vm.adjustHours(1)
        vm.adjustMinutes(-5)
        vm.selectGraceMinutes(5)
        settle()
        assertEquals(115, vm.uiState.value.selectedDurationMinutes)
        assertEquals(5, vm.uiState.value.selectedGraceMinutes)

        // Invalid grace clamps to default (2m)
        vm.selectGraceMinutes(99)
        settle()
        assertEquals(SafetyTimerPolicy.DEFAULT_GRACE_MINUTES, vm.uiState.value.selectedGraceMinutes)

        // Formatter checks
        assertEquals("00:00", SafetyTimerPolicy.formatRemainingDuration(0L))
        assertEquals("00:48", SafetyTimerPolicy.formatRemainingDuration(47_100L))
        assertEquals("01:02:05", SafetyTimerPolicy.formatRemainingDuration(3_724_100L))
    }

    @Test
    fun directZeroContactsShowsWarningDialogWhilePlayArmsDirectly() = runTest(testDispatcher) {
        // Direct flavor with 0 emergency contacts
        val directCoord = createCoordinator(backgroundScope, isDirect = true)
        val directVm = SafetyTimerViewModel(
            safetyCoordinator = directCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "direct_empty.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(true, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        directVm.requestArmTimer()
        settle()
        assertTrue(directVm.uiState.value.showMissingContactsDialog)
        assertEquals(SafetyTimerStatus.Inactive, directCoord.snapshot.value.telemetry.safetyTimer)

        directVm.dismissMissingContactsDialog()
        settle()
        assertFalse(directVm.uiState.value.showMissingContactsDialog)

        directVm.requestArmTimer()
        settle()
        directVm.confirmArmWithoutContacts()
        settle()
        assertFalse(directVm.uiState.value.showMissingContactsDialog)
        assertTrue(directCoord.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)

        // Play flavor with 0 emergency contacts MUST arm directly with no warning dialog
        val playCoord = createCoordinator(backgroundScope, isDirect = false)
        val playVm = SafetyTimerViewModel(
            safetyCoordinator = playCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "play_empty.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(true, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        playVm.requestArmTimer()
        settle()
        assertFalse(playVm.uiState.value.showMissingContactsDialog)
        assertTrue(playCoord.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)
    }

    @Test
    fun armedExtend15mGracePeriodConfirmAndPlaySafetyTimerAlarmStop() = runTest(testDispatcher) {
        val playCoord = createCoordinator(backgroundScope, isDirect = false)
        val playVm = SafetyTimerViewModel(
            safetyCoordinator = playCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "lifecycle.pb"),
            capabilities = fakeCapabilities(isDirect = false),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(true, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        // Arm 30m with 2m grace
        playVm.selectDurationPreset(30)
        playVm.selectGraceMinutes(2)
        playVm.requestArmTimer()
        settle()

        val armed = playVm.uiState.value.mode as SafetyTimerUiMode.Armed
        assertEquals(virtualWallMs + 30 * 60_000L, armed.mainDeadlineEpochMs)

        // Extend by +15m
        playVm.extendTimer()
        settle()
        val extended = playVm.uiState.value.mode as SafetyTimerUiMode.Armed
        assertEquals(armed.mainDeadlineEpochMs + 15 * 60_000L, extended.mainDeadlineEpochMs)

        // Disarm cleanly
        playVm.cancelTimer()
        settle()
        assertEquals(SafetyTimerUiMode.Inactive, playVm.uiState.value.mode)

        // Re-arm -> MainExpired -> GracePeriod -> Confirm Safe
        playVm.requestArmTimer()
        settle()
        playCoord.dispatch(SafetyEvent.SafetyTimerMainExpired(virtualElapsedMs))
        settle()
        assertTrue(playVm.uiState.value.mode is SafetyTimerUiMode.GracePeriod)

        playVm.cancelTimer()
        settle()
        assertEquals(SafetyTimerUiMode.Inactive, playVm.uiState.value.mode)

        // Re-arm -> MainExpired -> GraceExpired -> SafetyTimerAlarm (play P2) -> Stop Alarm
        playVm.requestArmTimer()
        settle()
        playCoord.dispatch(SafetyEvent.SafetyTimerMainExpired(virtualElapsedMs))
        playCoord.dispatch(SafetyEvent.SafetyTimerGraceExpired(virtualElapsedMs))
        settle()
        assertTrue(playCoord.snapshot.value.state is SafetyState.SafetyTimerAlarm)
        assertTrue(playVm.uiState.value.mode is SafetyTimerUiMode.AlarmActive)

        playVm.stopSafetyTimerAlarm()
        settle()
        assertEquals(SafetyState.Idle, playCoord.snapshot.value.state)
        assertEquals(SafetyTimerUiMode.Inactive, playVm.uiState.value.mode)
    }

    @Test
    fun exactAlarmCapabilityStaleNoticeAndSynchronousInitialSeeding() = runTest(testDispatcher) {
        var cap = ExactAlarmCapability(requiresCheck = true, canScheduleExact = false)
        val coord = createCoordinator(backgroundScope, isDirect = true)

        // Pre-arm and trigger stale notice via ProcessRestartReconcile before ViewModel construction
        coord.dispatch(
            SafetyEvent.UiArmSafetyTimer(
                mainDurationMs = 15 * 60_000L,
                graceDurationMs = 60_000L,
                elapsedMs = virtualElapsedMs,
            ),
        )
        runCurrent()
        assertTrue(coord.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)

        val vm = SafetyTimerViewModel(
            safetyCoordinator = coord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "cap.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = cap
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        // Frame-0 synchronous seeding must already reflect Armed & exact-alarm warning
        assertTrue(vm.uiState.value.mode is SafetyTimerUiMode.Armed)
        assertTrue(vm.uiState.value.showExactAlarmWarning)

        // Grant exact alarm and refresh (ON_RESUME)
        cap = ExactAlarmCapability(requiresCheck = true, canScheduleExact = true)
        vm.refreshExactAlarmCapability()
        settle()
        assertFalse(vm.uiState.value.showExactAlarmWarning)

        // API < 31 never shows warning
        cap = ExactAlarmCapability(requiresCheck = false, canScheduleExact = false)
        vm.refreshExactAlarmCapability()
        settle()
        assertFalse(vm.uiState.value.showExactAlarmWarning)

        // Dispatch cold-start ProcessRestartReconcile at revision == 0 BEFORE constructing ViewModel
        val staleCoord = createCoordinator(backgroundScope, isDirect = true)
        staleCoord.dispatch(
            SafetyEvent.ProcessRestartReconcile(
                persisted = com.camnam.app.coordinator.PersistedRuntimeState(
                    safetyTimerMainDeadlineEpochMs = virtualWallMs - 35 * 60_000L,
                ),
                isDevicePluggedIn = false,
                elapsedMs = virtualElapsedMs,
            ),
        )
        runCurrent()

        val staleVm = SafetyTimerViewModel(
            safetyCoordinator = staleCoord,
            configPreferencesRepo = createConfigRepo(backgroundScope, "stale.pb"),
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(true, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        // Frame-0 synchronous seeding must already reflect the stale-timer notice
        assertTrue(staleVm.uiState.value.showStaleTimerNotice)

        staleVm.dismissStaleTimerNotice()
        settle()
        assertFalse(staleVm.uiState.value.showStaleTimerNotice)
    }

    @Test
    fun policySteppersClampExactBoundsWithoutOverflow() {
        assertEquals(5, SafetyTimerPolicy.adjustHours(30, -1))
        assertEquals(5, SafetyTimerPolicy.adjustHours(62, -1))
        assertEquals(720, SafetyTimerPolicy.adjustHours(690, 1))
        assertEquals(720, SafetyTimerPolicy.adjustMinutes(718, 5))
        assertEquals(5, SafetyTimerPolicy.adjustMinutes(8, -5))
    }

    @Test
    fun directWithContactsArmsDirectlyAndColdOpenDoesNotFalselyWarn() = runTest(testDispatcher) {
        val populatedRepo = createConfigRepo(
            backgroundScope,
            "direct_with_contact.pb",
            initial = ConfigPreferences(
                emergencyContact1Name = "Primary",
                emergencyContact1Phone = "+201001234567",
            ),
        )
        val populatedCoord = createCoordinator(backgroundScope, isDirect = true)
        val vm = SafetyTimerViewModel(
            safetyCoordinator = populatedCoord,
            configPreferencesRepo = populatedRepo,
            capabilities = fakeCapabilities(isDirect = true),
            environmentProvider = object : SafetyTimerEnvironmentProvider {
                override fun readExactAlarmCapability() = ExactAlarmCapability(true, true)
            },
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        // Before first DataStore emission (contactsLoaded == false), must NOT falsely pop dialog
        assertFalse(vm.uiState.value.contactsLoaded)
        vm.requestArmTimer()
        assertFalse(vm.uiState.value.showMissingContactsDialog)
        settle()
        assertTrue(populatedCoord.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)

        // With contacts loaded (>= 1), disarming and re-arming proceeds without dialog
        vm.cancelTimer()
        settle()
        assertTrue(vm.uiState.value.contactsLoaded)
        assertEquals(1, vm.uiState.value.emergencyContactsCount)
        vm.requestArmTimer()
        settle()
        assertFalse(vm.uiState.value.showMissingContactsDialog)
        assertTrue(populatedCoord.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)
    }
}
