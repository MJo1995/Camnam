package com.camnam.app.ui.sos

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.EmergencyContact
import com.camnam.app.engine.location.CellTowerReader
import com.camnam.app.engine.location.FixQualityScorer
import com.camnam.app.engine.location.LocationClock
import com.camnam.app.engine.location.LocationEngine
import com.camnam.app.engine.location.LocationFix
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.engine.location.PlatformLocationSource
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
class SosViewModelTest {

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

    private fun directCapabilities(): FlavorCapabilities = object : FlavorCapabilities {
        override val isDirectFlavor = true
        override val supportsSms = true
        override val supportsCall = true
        override val supportsLocation = true
        override val supportsDeviceAdmin = true
        override val supportsSimMonitor = true
        override val supportsTrampoline = true
        override val supportsPowerTrigger = true
        override val supportsBatteryAlerts = true
        override val supportsShizuku = true
        override val runsPersistentWatchdog = true
    }

    private fun createConfigRepo(
        scope: CoroutineScope,
        fileName: String,
        initial: ConfigPreferences = ConfigPreferences(),
    ): ConfigPreferencesRepo = ConfigPreferencesRepo(
        DataStoreFactory.create(
            serializer = EncryptedJsonSerializer(
                aeadProvider = { aead },
                associatedData = "TEST_SOS:$fileName".encodeToByteArray(),
                kSerializer = ConfigPreferences.serializer(),
                defaultValue = initial,
            ),
            scope = scope,
            produceFile = { File(tempFolder.root, fileName) },
        ),
    )

    private fun createCoordinator(
        scope: CoroutineScope,
        configRepo: ConfigPreferencesRepo,
        initial: ConfigPreferences = ConfigPreferences(),
        dispatchedEffects: MutableList<SafetyEffect> = mutableListOf(),
    ): SafetyCoordinator {
        val latestPrefs = kotlinx.coroutines.flow.MutableStateFlow(initial)
        scope.launch {
            configRepo.data.collect { latestPrefs.value = it }
        }
        return SafetyCoordinator(
            scope = scope,
            reducerDispatcher = testDispatcher,
            effectDispatcher = testDispatcher,
            configProvider = SafetyConfigProvider {
                val prefs = latestPrefs.value
                SafetyCoordinatorConfig(
                    isDirectFlavor = true,
                    sosCountdownSeconds = prefs.sosCountdownSec,
                    sosBypassCountdown = prefs.sosBypassCountdown,
                    sosAutoCallEnabled = prefs.sosAutoCallEnabled,
                    emergencyContactsCount = prefs.emergencyContacts().size,
                    sosTrackingIntervalMinutes = prefs.sosTrackingIntervalMin,
                )
            },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect -> dispatchedEffects += effect },
            wallClockMs = { virtualWallMs },
        )
    }

    private class FakeLocationSource(
        var hasPerm: Boolean = true,
        var cachedFixes: List<LocationFix> = emptyList(),
    ) : PlatformLocationSource {
        var liveCalls = 0
        override fun hasLocationPermission(): Boolean = hasPerm
        override fun availableRaceProviders(): List<String> = listOf("gps")
        override fun liveLocationFlow(providers: List<String>): Flow<LocationFix> {
            liveCalls++
            return emptyFlow()
        }
        override fun getLastKnownFixes(): List<LocationFix> = cachedFixes
    }

    private fun createLocationEngine(source: FakeLocationSource): LocationEngine = LocationEngine(
        capabilities = directCapabilities(),
        locationSource = source,
        cellTowerReader = object : CellTowerReader {
            override suspend fun readServingCell(timeoutMs: Long): LocationOutcome.CellTowerFallback? = null
        },
        scorer = FixQualityScorer(),
        clock = object : LocationClock {
            override fun elapsedRealtimeMs(): Long = virtualElapsedMs
            override fun elapsedRealtimeNanos(): Long = virtualElapsedMs * 1_000_000L
        },
        wallClockMs = { virtualWallMs },
    )

    private class FakeSosEnv(
        var permissions: SosPermissionSnapshot = SosPermissionSnapshot(true, true, true),
        var pickedResult: PickedContactResult = PickedContactResult.Failed,
    ) : SosEnvironmentProvider {
        override fun readPermissions(): SosPermissionSnapshot = permissions
        override suspend fun resolvePickedContact(uriString: String): PickedContactResult = pickedResult
    }

    private fun kotlinx.coroutines.test.TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    @Test
    fun contactNormalizationValidationMax3DedupReorderAndDelete() = runTest(testDispatcher) {
        val repo = createConfigRepo(backgroundScope, "contacts.pb")
        val coordinator = createCoordinator(backgroundScope, repo)
        val env = FakeSosEnv()
        val locEngine = createLocationEngine(FakeLocationSource())
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = locEngine,
            environmentProvider = env,
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        // Empty & invalid phone rejection
        vm.addManualContact("Alice", "   ")
        settle()
        assertEquals(
            "state=${vm.uiState.value}",
            PhoneValidationError.EMPTY,
            vm.uiState.value.manualDialogError,
        )

        vm.addManualContact("Alice", "12345") // Too short
        settle()
        assertEquals(PhoneValidationError.INVALID_FORMAT, vm.uiState.value.manualDialogError)

        vm.addManualContact("Alice", "+20 100 ABC 4567") // Letters rejected
        settle()
        assertEquals(PhoneValidationError.INVALID_FORMAT, vm.uiState.value.manualDialogError)

        // Valid contact #1 with spaces/dashes + Arabic-Indic digits normalized cleanly
        vm.addManualContact("Alice", "\u2066+20 100-123-4567\u2069")
        settle()
        assertNull(vm.uiState.value.manualDialogError)
        assertEquals(listOf(EmergencyContact("Alice", "+201001234567")), vm.uiState.value.contacts)
        assertEquals(1, vm.uiState.value.closeManualDialogCounter)

        // Duplicate rejection across 00 prefix and Arabic-Indic numerals
        vm.addManualContact("Alice Dup", "00٢٠١٠٠١٢٣٤٥٦٧")
        settle()
        assertEquals(PhoneValidationError.DUPLICATE, vm.uiState.value.manualDialogError)
        assertEquals(1, vm.uiState.value.contacts.size)

        // Picked contact import #2
        env.pickedResult = PickedContactResult.Success(name = "Bob", phone = "+20 101 222 3333")
        vm.importPickedContact("content://contacts/phone/42")
        settle()
        assertEquals(2, vm.uiState.value.contacts.size)
        assertEquals(SosFeedback.ContactAdded, vm.uiState.value.feedback)
        vm.consumeFeedback()

        // Max-2 enforcement (DEC-02)
        vm.addManualContact("Carol", "+201023334444")
        settle()
        assertEquals(PhoneValidationError.MAX_CONTACTS_REACHED, vm.uiState.value.manualDialogError)
        assertEquals(2, vm.uiState.value.contacts.size)

        // Reorder #2 up -> becomes Primary (#1)
        vm.moveContactUp(1)
        settle()
        assertEquals("Bob", vm.uiState.value.contacts[0].name)
        assertEquals("Alice", vm.uiState.value.contacts[1].name)

        // Reorder #1 down -> Bob moves back to index 1
        vm.moveContactDown(0)
        settle()
        assertEquals("Alice", vm.uiState.value.contacts[0].name)

        // Remove contact #2 (Bob)
        vm.removeContact(1)
        settle()
        assertEquals(listOf("Alice"), vm.uiState.value.contacts.map { it.name })

        // Preferred Dual-SIM outbound writer persists concrete subId and clears sentinel to -1 (ISS-04)
        vm.setPreferredSmsSubscriptionId(7)
        settle()
        assertEquals(7, repo.current().preferredSmsSubscriptionId)
        vm.setPreferredSmsSubscriptionId(-5)
        settle()
        assertEquals(-1, repo.current().preferredSmsSubscriptionId)
    }

    @Test
    fun zeroContactsAndGlobal60sCooldownEnforceLockouts() = runTest(testDispatcher) {
        val repo = createConfigRepo(backgroundScope, "cooldown.pb")
        val coordinator = createCoordinator(backgroundScope, repo)
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = createLocationEngine(FakeLocationSource()),
            environmentProvider = FakeSosEnv(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        // 0 contacts -> trigger ignored
        vm.triggerSos()
        runCurrent()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

        // Add contact and enable bypass so SOS activates directly and arms 60s cooldown
        vm.addManualContact("Mom", "+201001112222")
        vm.setBypassCountdown(true)
        settle()

        virtualElapsedMs = 20_000L
        vm.triggerSos()
        runCurrent()
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
        assertEquals(20_000L, vm.uiState.value.lastSosTriggeredAtElapsedMs)

        // Stop SOS cleanly
        vm.safeStop()
        runCurrent()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

        // Within 60s cooldown (elapsed 10s -> 50s left): trigger MUST be blocked
        virtualElapsedMs = 30_000L
        assertEquals(
            50,
            SosPolicy.remainingCooldownSeconds(vm.uiState.value.lastSosTriggeredAtElapsedMs, virtualElapsedMs),
        )
        vm.triggerSos()
        runCurrent()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)

        // After 60s cooldown expires -> allowed again
        virtualElapsedMs = 80_000L
        assertEquals(
            0,
            SosPolicy.remainingCooldownSeconds(vm.uiState.value.lastSosTriggeredAtElapsedMs, virtualElapsedMs),
        )
        vm.triggerSos()
        runCurrent()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
    }

    @Test
    fun countdownCancelSendImmediatelyAndBehaviorSettingsLockDuringActiveSos() = runTest(testDispatcher) {
        val initialPrefs = ConfigPreferences(
            emergencyContact1Name = "Primary",
            emergencyContact1Phone = "+201001234567",
            sosCountdownSec = 5,
            sosBypassCountdown = false,
            sosAutoCallEnabled = false,
            sosSpeakerphoneEnabled = false,
        )
        val repo = createConfigRepo(
            backgroundScope,
            "flow.pb",
            initial = initialPrefs,
        )
        val coordinator = createCoordinator(backgroundScope, repo, initial = initialPrefs)
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = createLocationEngine(FakeLocationSource()),
            environmentProvider = FakeSosEnv(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        // Speakerphone sub-switch cannot flip ON while Auto-Call is OFF
        vm.setSpeakerphoneEnabled(true)
        settle()
        assertFalse(vm.uiState.value.speakerphoneEnabled)

        vm.setAutoCallEnabled(true)
        vm.setSpeakerphoneEnabled(true)
        vm.setCountdownSeconds(10)
        vm.setTrackingIntervalMinutes(15)
        settle()
        assertTrue(vm.uiState.value.autoCallEnabled)
        assertTrue(vm.uiState.value.speakerphoneEnabled)
        assertEquals(10, vm.uiState.value.countdownSec)
        assertEquals(15, vm.uiState.value.trackingIntervalMin)

        // Start countdown -> controls lock
        vm.triggerSos()
        runCurrent()
        settle()
        val countdown = coordinator.snapshot.value.state as? SafetyState.SosCountdown
        assertNotNull(countdown)
        assertEquals(10, countdown!!.totalSeconds)
        assertTrue(vm.uiState.value.controlsLocked)

        // Editing blocked while locked
        vm.setCountdownSeconds(3)
        settle()
        assertEquals(10, vm.uiState.value.countdownSec)
        assertEquals(SosFeedback.ControlsLocked, vm.uiState.value.feedback)
        vm.consumeFeedback()

        // Cancel returns to Idle and does NOT trigger 60s cooldown
        vm.cancelSosCountdown()
        runCurrent()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        assertNull(vm.uiState.value.lastSosTriggeredAtElapsedMs)
        assertFalse(vm.uiState.value.controlsLocked)

        // Re-trigger after 3s local debounce, then Send Immediately -> SosActive -> Safe Stop
        virtualElapsedMs += 4_000L
        vm.triggerSos()
        runCurrent()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)

        vm.sendSosImmediately()
        runCurrent()
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
        assertTrue(vm.uiState.value.controlsLocked)

        vm.safeStop()
        runCurrent()
        settle()
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
    }

    @Test
    fun missingPermissionsRefreshAndWhatsAppReadsCachedLocationWithoutLiveGps() = runTest(testDispatcher) {
        val repo = createConfigRepo(backgroundScope, "perms.pb")
        val coordinator = createCoordinator(backgroundScope, repo)
        val env = FakeSosEnv(
            permissions = SosPermissionSnapshot(hasSendSms = false, hasCallPhone = false, hasLocation = true),
        )
        val source = FakeLocationSource(
            hasPerm = true,
            cachedFixes = listOf(
                LocationFix(
                    latitude = 30.044420,
                    longitude = 31.235712,
                    accuracyMeters = 14f,
                    provider = "gps",
                    elapsedRealtimeNanos = (virtualElapsedMs - 5_000L) * 1_000_000L,
                ),
            ),
        )
        val locEngine = createLocationEngine(source)
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = locEngine,
            environmentProvider = env,
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()

        assertFalse(vm.uiState.value.hasSendSmsPermission)
        assertFalse(vm.uiState.value.hasCallPhonePermission)

        env.permissions = SosPermissionSnapshot(hasSendSms = true, hasCallPhone = false, hasLocation = true)
        vm.refreshPermissions()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.hasSendSmsPermission)
        assertFalse(vm.uiState.value.hasCallPhonePermission)

        val cached = vm.readCachedLocationForWhatsApp()
        assertTrue(cached is LocationOutcome.Coordinates)
        assertEquals(0, source.liveCalls)

        val msg = SosPolicy.formatWhatsAppMessage(
            header = "SOS",
            location = cached,
            coordinatesLineBuilder = { coords, acc -> "$coords (Acc ${acc}m)" },
            cellLineBuilder = { "CELL $it" },
            unavailableLine = "N/A",
        )
        assertTrue(msg.contains("30.044420, 31.235712"))
        assertFalse(msg.contains("http://"))
        assertFalse(msg.contains("https://"))
    }

    @Test
    fun initialUiStateSeedsSynchronouslyFromActiveSosSnapshot() = runTest(testDispatcher) {
        val initialPrefs = ConfigPreferences(
            emergencyContact1Name = "Primary",
            emergencyContact1Phone = "+201001234567",
            sosBypassCountdown = false,
        )
        val repo = createConfigRepo(backgroundScope, "seed.pb", initial = initialPrefs)
        val coordinator = createCoordinator(backgroundScope, repo, initial = initialPrefs)
        coordinator.dispatch(
            com.camnam.app.coordinator.SafetyEvent.UiTriggerSos(
                bypassCountdown = false,
                elapsedMs = virtualElapsedMs,
            ),
        )
        runCurrent()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosCountdown)

        // Construct a FRESH SosViewModel AFTER countdown is already active (simulating modal nav).
        // Without calling settle()/advanceUntilIdle(), frame-0 uiState MUST already hold SosCountdown.
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = createLocationEngine(FakeLocationSource()),
            environmentProvider = FakeSosEnv(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        assertTrue(vm.uiState.value.safetyState is SafetyState.SosCountdown)
        assertTrue(vm.uiState.value.controlsLocked)

        // Promote to SosActive and construct another fresh modal ViewModel.
        vm.sendSosImmediately()
        runCurrent()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)
        val activeVm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = createLocationEngine(FakeLocationSource()),
            environmentProvider = FakeSosEnv(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        assertTrue(activeVm.uiState.value.safetyState is SafetyState.SosActive)
        assertTrue(activeVm.uiState.value.controlsLocked)
    }

    @Test
    fun nbspNormalizationAndCanonicalPhoneKeyDeduplicateAcrossPrefixes() = runTest(testDispatcher) {
        // Non-breaking space (\u00A0) and narrow NBSP (\u202F) from Arabic/European Contacts pickers
        assertEquals("+201001234567", SosPolicy.normalizePhoneNumber("+20\u00A0100\u202F123\u00A04567"))
        assertEquals("201001234567", SosPolicy.canonicalPhoneKey("+20 100-123-4567"))
        assertEquals("201001234567", SosPolicy.canonicalPhoneKey("00201001234567"))
        assertEquals("201001234567", SosPolicy.canonicalPhoneKey("٢٠١٠٠١٢٣٤٥٦٧"))
        assertEquals("201001234567", SosPolicy.canonicalPhoneKey("201001234567"))

        // Unnormalized Arabic-Indic strings with invalid punctuation must NOT collide with empty string
        assertEquals("123", SosPolicy.canonicalPhoneKey("١٢٣!"))
        assertEquals("456", SosPolicy.canonicalPhoneKey("٤٥٦!"))

        val existing = listOf(EmergencyContact("Alice", "+201001234567"))
        assertEquals(
            ContactValidationResult.Invalid(PhoneValidationError.DUPLICATE),
            SosPolicy.validateAddContact(existing, "Dup", "20\u00A0100\u00A0123\u00A04567"),
        )
    }

    @Test
    fun contactAddRemoveAndReorderAreRejectedDuringActiveSos() = runTest(testDispatcher) {
        val initialPrefs = ConfigPreferences(
            emergencyContact1Name = "Alice",
            emergencyContact1Phone = "+201001234567",
            emergencyContact2Name = "Bob",
            emergencyContact2Phone = "+201012223333",
            sosBypassCountdown = true,
        )
        val repo = createConfigRepo(backgroundScope, "lock_contacts.pb", initial = initialPrefs)
        val coordinator = createCoordinator(backgroundScope, repo, initial = initialPrefs)
        val vm = SosViewModel(
            safetyCoordinator = coordinator,
            configPreferencesRepo = repo,
            locationEngine = createLocationEngine(FakeLocationSource()),
            environmentProvider = FakeSosEnv(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
            wallClockMs = { virtualWallMs },
        )
        settle()
        vm.triggerSos()
        settle()
        assertTrue(coordinator.snapshot.value.state is SafetyState.SosActive)

        vm.addManualContact("Carol", "+201023334444")
        settle()
        assertEquals(2, vm.uiState.value.contacts.size)
        assertEquals(SosFeedback.ControlsLocked, vm.uiState.value.feedback)
        vm.consumeFeedback()

        vm.moveContactUp(1)
        settle()
        assertEquals("Alice", vm.uiState.value.contacts[0].name)
        assertEquals(SosFeedback.ControlsLocked, vm.uiState.value.feedback)
        vm.consumeFeedback()

        vm.removeContact(0)
        settle()
        assertEquals(2, vm.uiState.value.contacts.size)
        assertEquals(SosFeedback.ControlsLocked, vm.uiState.value.feedback)
    }
}
