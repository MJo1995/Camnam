package com.camnam.app.ui.vault

import androidx.datastore.core.DataStoreFactory
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.crypto.EncryptedJsonSerializer
import com.camnam.app.crypto.PinHasher
import com.camnam.app.crypto.VaultAuthGate
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultDataSource
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.SecurityPreferences
import com.camnam.app.data.SecurityPreferencesRepo
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.ui.components.BiometricCapability
import com.camnam.app.ui.components.BiometricCapabilityProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VaultViewModelTest {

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

    private class FakeVaultKeyProvider : VaultKeyProvider {
        private val random = SecureRandom()
        private var kek: ByteArray? = ByteArray(32).also { random.nextBytes(it) }

        override fun wrapDek(dek: ByteArray): WrappedDek {
            val activeKek = kek ?: error("KEK destroyed")
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(activeKek, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv = iv, ciphertextWithTag = cipher.doFinal(dek))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val activeKek = kek ?: error("KEK destroyed")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(activeKek, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun destroyVaultKek() {
            kek = null
        }

        override fun hasVaultKek(): Boolean = kek != null
    }

    private class FakePreviewPort : VaultMediaPreviewPort {
        var clearCalls = 0
        var evictedIds = mutableListOf<String>()
        var thumbResultById: (String) -> VaultBitmapResult = { VaultBitmapResult.Missing }

        override suspend fun loadThumbnail(entry: VaultEntry): VaultBitmapResult = thumbResultById(entry.id)
        override suspend fun loadFullPhoto(entry: VaultEntry): VaultBitmapResult = thumbResultById(entry.id)
        override fun evict(entryId: String) {
            evictedIds += entryId
        }
        override fun evictFullPhoto(entryId: String) {
            evictedIds += "full:$entryId"
        }
        override fun clearAll() {
            clearCalls += 1
        }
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

    private fun createSecurityRepo(scope: CoroutineScope, fileName: String): SecurityPreferencesRepo =
        SecurityPreferencesRepo(
            DataStoreFactory.create(
                serializer = EncryptedJsonSerializer(
                    aeadProvider = { aead },
                    associatedData = "TEST_VAULT_SEC:$fileName".encodeToByteArray(),
                    kSerializer = SecurityPreferences.serializer(),
                    defaultValue = SecurityPreferences(),
                ),
                scope = scope,
                produceFile = { File(tempFolder.root, fileName) },
            ),
        )

    private fun createVaultRepo(keyProvider: VaultKeyProvider = FakeVaultKeyProvider()): Pair<VaultRepository, VaultCryptoEngine> {
        val crypto = VaultCryptoEngine(keyProvider)
        val repo = VaultRepository(
            filesDir = tempFolder.newFolder("vault_files_${System.nanoTime()}"),
            aeadProvider = { aead },
            vaultCryptoEngine = crypto,
            keyProvider = keyProvider,
            ioDispatcher = testDispatcher,
        )
        return repo to crypto
    }

    private fun createCoordinator(
        scope: CoroutineScope,
        onExecute: suspend (SafetyEffect) -> Unit = {},
    ): SafetyCoordinator = SafetyCoordinator(
        scope = scope,
        reducerDispatcher = testDispatcher,
        effectDispatcher = testDispatcher,
        configProvider = SafetyConfigProvider {
            SafetyCoordinatorConfig(isDirectFlavor = true, canStartRecording = true)
        },
        recentsVisibilityController = object : RecentsVisibilityController {
            override fun setExcludedFromRecents(excluded: Boolean) = Unit
        },
        effectExecutor = SafetyEffectExecutor { effect -> onExecute(effect) },
    )

    private fun enterPin(vm: VaultViewModel, pin: String) {
        pin.forEach { vm.onPinDigit(it) }
    }

    private fun TestScope.settle() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }

    @Test
    fun `5 failed PIN attempts lock pad for 30s without wiping vault and persist across recreation`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_lock.pb")
        secRepo.saveVaultPinHash(pinHasher.hash("528491", iterations = PinHasher.MIN_ITERATIONS))
        val (vaultRepo, _) = createVaultRepo()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "vid-1",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("video-bytes".encodeToByteArray()),
            createdAtEpochMs = 1000L,
            durationMs = 5000L,
            lensFacing = "BACK",
        )

        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        val lockout = VaultPinLockoutTracker(secRepo, wallClockMs = { virtualWallMs })
        val preview = FakePreviewPort()
        val coordinator = createCoordinator(backgroundScope)

        val vm1 = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = coordinator,
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.UNAVAILABLE
            },
            lockoutTracker = lockout,
            previewPort = preview,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        settle()
        assertFalse(vm1.uiState.value.isUnlocked)

        repeat(4) {
            enterPin(vm1, "111222")
            settle()
            assertTrue(vm1.uiState.value.pinErrorIncorrect)
            assertFalse(vm1.uiState.value.pinErrorLockedOut)
        }

        // 5th fail triggers 30s lockout WITHOUT wiping vault entries
        enterPin(vm1, "111222")
        runCurrent()
        assertTrue(vm1.uiState.value.pinErrorLockedOut)
        assertEquals(30, vm1.uiState.value.lockoutRemainingSec)
        assertEquals(1, vaultRepo.loadIndex().size)

        // Recreated tracker/VM retains lockout across process death
        val freshLockout = VaultPinLockoutTracker(secRepo, wallClockMs = { virtualWallMs })
        val vm2 = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = coordinator,
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.UNAVAILABLE
            },
            lockoutTracker = freshLockout,
            previewPort = preview,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        runCurrent()
        assertTrue(vm2.uiState.value.pinErrorLockedOut)
        assertEquals(30, vm2.uiState.value.lockoutRemainingSec)

        // Expire 30s virtual clock and unlock with correct PIN
        virtualWallMs += 30_000L
        advanceTimeBy(30_250L)
        runCurrent()
        assertFalse(vm2.uiState.value.pinErrorLockedOut)
        assertEquals(0, vm2.uiState.value.lockoutRemainingSec)

        enterPin(vm2, "528491")
        settle()
        assertTrue(vm2.uiState.value.isUnlocked)
        assertEquals(1, vm2.uiState.value.filteredEntries.size)

        // ON_STOP auto-locks immediately and clears RAM thumbnail cache
        val clearsBefore = preview.clearCalls
        authGate.onProcessBackgrounded()
        settle()
        assertFalse(vm2.uiState.value.isUnlocked)
        assertTrue(preview.clearCalls > clearsBefore)
        assertTrue(vm2.uiState.value.filteredEntries.isEmpty())
    }

    @Test
    fun `filter visibility differs strictly between direct and play flavors`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_flt.pb")
        secRepo.saveVaultPinHash(pinHasher.hash("357913", iterations = PinHasher.MIN_ITERATIONS))
        val (vaultRepo, _) = createVaultRepo()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "vid-1",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("vid".encodeToByteArray()),
            createdAtEpochMs = 1000L,
            durationMs = 2000L,
            lensFacing = "BACK",
        )
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "int-1",
            mediaType = VaultMediaType.INTRUDER_PHOTO,
            plaintextStream = ByteArrayInputStream("jpg".encodeToByteArray()),
            createdAtEpochMs = 2000L,
            durationMs = 0L,
            lensFacing = "FRONT",
        )
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val coordinator = createCoordinator(backgroundScope)

        val directVm = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = coordinator,
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.AVAILABLE
            },
            lockoutTracker = VaultPinLockoutTracker(secRepo, wallClockMs = { virtualWallMs }),
            previewPort = FakePreviewPort(),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        settle()
        assertEquals(
            listOf(VaultMediaFilter.ALL, VaultMediaFilter.VIDEOS, VaultMediaFilter.INTRUDER_PHOTOS),
            directVm.uiState.value.availableFilters,
        )
        assertEquals(2, directVm.uiState.value.filteredEntries.size)
        directVm.selectFilter(VaultMediaFilter.INTRUDER_PHOTOS)
        settle()
        assertEquals(1, directVm.uiState.value.filteredEntries.size)
        assertEquals("int-1", directVm.uiState.value.filteredEntries.single().id)

        val playVm = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = coordinator,
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = false),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.AVAILABLE
            },
            lockoutTracker = VaultPinLockoutTracker(secRepo, wallClockMs = { virtualWallMs }),
            previewPort = FakePreviewPort(),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        settle()
        assertEquals(
            listOf(VaultMediaFilter.ALL, VaultMediaFilter.VIDEOS),
            playVm.uiState.value.availableFilters,
        )
        playVm.selectFilter(VaultMediaFilter.INTRUDER_PHOTOS)
        settle()
        assertEquals(VaultMediaFilter.ALL, playVm.uiState.value.selectedFilter)
        assertEquals(1, playVm.uiState.value.filteredEntries.size)
        assertEquals("vid-1", playVm.uiState.value.filteredEntries.single().id)
    }

    @Test
    fun `decrypt error marks item corrupted without crashing and supports SAF export plus delete`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_exp.pb")
        val (vaultRepo, _) = createVaultRepo()
        val payload = "hello-decrypted-mp4-bytes".encodeToByteArray()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "vid-ok",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream(payload),
            createdAtEpochMs = 3000L,
            durationMs = 4000L,
            lensFacing = "BACK",
        )
        val preview = FakePreviewPort().apply {
            thumbResultById = { VaultBitmapResult.DecryptError }
        }
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val vm = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = createCoordinator(backgroundScope),
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.UNAVAILABLE
            },
            lockoutTracker = VaultPinLockoutTracker(secRepo, wallClockMs = { virtualWallMs }),
            previewPort = preview,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
        )
        settle()
        val entry = vm.uiState.value.filteredEntries.single()

        // Thumbnail decrypt error marks entry corrupted cleanly without throwing.
        val result = vm.loadThumbnail(entry)
        assertEquals(VaultBitmapResult.DecryptError, result)
        assertTrue(entry.id in vm.uiState.value.corruptedEntryIds)

        // Authenticated SAF export decrypts directly into provided stream.
        vm.prepareExport(listOf(entry))
        val exported = ByteArrayOutputStream()
        vm.exportCurrentToStream(openOutputStream = { exported })
        settle()
        assertArrayEquals(payload, exported.toByteArray())

        // Deleting removes entry and evicts thumbnail cache.
        vm.deleteEntries(setOf(entry.id))
        settle()
        assertTrue(vm.uiState.value.filteredEntries.isEmpty())
        assertTrue(entry.id in preview.evictedIds)
    }

    @Test
    fun `real RemoteWipe clears vault and closes player while simulated wipe preserves vault`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_wipe.pb")
        val keyProvider = FakeVaultKeyProvider()
        val (vaultRepo, crypto) = createVaultRepo(keyProvider)
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "vid-w",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("sensitive".encodeToByteArray()),
            createdAtEpochMs = 4000L,
            durationMs = 6000L,
            lensFacing = "BACK",
        )
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val preview = FakePreviewPort()
        lateinit var coordinator: SafetyCoordinator
        coordinator = createCoordinator(backgroundScope) { effect ->
            if (effect is SafetyEffect.ExecuteRemoteWipe) {
                if (!effect.simulatedOnly) {
                    val res = vaultRepo.purgeAllForRemoteWipe()
                    coordinator.dispatch(
                        SafetyEvent.RemoteWipeCompleted(
                            success = res.success,
                            filesDeleted = res.filesDeleted,
                            simulatedOnly = false,
                            elapsedMs = virtualElapsedMs + 100L,
                        ),
                    )
                } else {
                    coordinator.dispatch(
                        SafetyEvent.RemoteWipeCompleted(
                            success = true,
                            filesDeleted = 0,
                            simulatedOnly = true,
                            elapsedMs = virtualElapsedMs + 100L,
                        ),
                    )
                }
            }
        }
        val vm = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = coordinator,
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.UNAVAILABLE
            },
            lockoutTracker = VaultPinLockoutTracker(secRepo, { virtualWallMs }, { virtualElapsedMs }),
            previewPort = preview,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        val playerVm = VaultPlayerViewModel(
            fileId = "vid-w",
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            vaultDataSourceFactory = VaultDataSource.Factory(crypto),
            safetyCoordinator = coordinator,
            capabilities = fakeCapabilities(isDirect = true),
            previewPort = preview,
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()
        assertEquals(1, vm.uiState.value.filteredEntries.size)
        assertFalse(playerVm.uiState.value.shouldCloseViewer)

        // Simulated wipe preserves entries and keeps viewer open.
        coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(true, virtualElapsedMs))
        coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201000000001", 1, virtualElapsedMs + 1L))
        settle()
        assertEquals(1, vm.uiState.value.filteredEntries.size)
        assertFalse(playerVm.uiState.value.shouldCloseViewer)

        // Real wipe clears entries, closes viewer, and emits VaultWiped event.
        coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(false, virtualElapsedMs + 200L))
        coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201000000001", 1, virtualElapsedMs + 300L))
        settle()
        assertTrue(vm.uiState.value.filteredEntries.isEmpty())
        assertTrue(playerVm.uiState.value.shouldCloseViewer)
        val emitted = vm.events.first()
        assertEquals(VaultUiEvent.VaultWiped, emitted)
    }

    @Test
    fun `play flavor VaultPlayer rejects direct navigation to intruder photo`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_play_int.pb")
        val (vaultRepo, crypto) = createVaultRepo()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "int-secret",
            mediaType = VaultMediaType.INTRUDER_PHOTO,
            plaintextStream = ByteArrayInputStream("jpeg".encodeToByteArray()),
            createdAtEpochMs = 5000L,
            durationMs = 0L,
            lensFacing = "FRONT",
        )
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val playerVm = VaultPlayerViewModel(
            fileId = "int-secret",
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            vaultDataSourceFactory = VaultDataSource.Factory(crypto),
            safetyCoordinator = createCoordinator(backgroundScope),
            capabilities = fakeCapabilities(isDirect = false),
            previewPort = FakePreviewPort(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()
        assertTrue(playerVm.uiState.value.shouldCloseViewer)
        assertEquals(null, playerVm.uiState.value.entry)
    }

    @Test
    fun `lockout ignores wall-clock jump forward and single-use SAF export rejects abort and batch relaunch while locked`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_skew.pb")
        val tracker = VaultPinLockoutTracker(secRepo, { virtualWallMs }, { virtualElapsedMs })
        repeat(5) { tracker.recordFailure(virtualWallMs) }
        // Forwarding wall clock by 1 hour must NOT clear active monotonic 30s lockout.
        virtualWallMs += 3_600_000L
        assertTrue(tracker.currentState(virtualWallMs).isLockedOut)
        assertEquals(30, tracker.currentState(virtualWallMs).remainingSeconds)
        // Monotonic elapsed time must expire the 30s lockout cleanly.
        virtualElapsedMs += 30_000L
        assertFalse(tracker.currentState(virtualWallMs).isLockedOut)

        // Multi-file SAF export: lock after staging -> file #1 succeeds single-use, file #2 must NOT relaunch DocumentsUI.
        val (vaultRepo, _) = createVaultRepo()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "v1",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("one".encodeToByteArray()),
            createdAtEpochMs = 1L,
            durationMs = 1000L,
            lensFacing = "BACK",
        )
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "v2",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("two".encodeToByteArray()),
            createdAtEpochMs = 2L,
            durationMs = 1000L,
            lensFacing = "BACK",
        )
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val vm = VaultViewModel(
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            safetyCoordinator = createCoordinator(backgroundScope),
            securityPreferencesRepo = secRepo,
            capabilities = fakeCapabilities(isDirect = true),
            biometricCapabilityProvider = object : BiometricCapabilityProvider {
                override fun checkCapability() = BiometricCapability.UNAVAILABLE
            },
            lockoutTracker = tracker,
            previewPort = FakePreviewPort(),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            wallClockMs = { virtualWallMs },
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()
        val entries = vm.uiState.value.filteredEntries
        assertEquals(2, entries.size)
        vm.prepareExport(entries)
        assertTrue(vm.events.first() is VaultUiEvent.LaunchSafExport)

        // Simulate ON_STOP while DocumentsUI is open.
        authGate.onProcessBackgrounded()
        settle()

        val out1 = ByteArrayOutputStream()
        vm.exportCurrentToStream({ out1 })
        settle()
        assertTrue(out1.size() > 0)
        // Batch aborted after lock instead of relaunching DocumentsUI for v2.
        assertEquals(VaultUiEvent.ExportFailed, vm.events.first())

        // Reusing consumed token invokes onAborted and writes nothing.
        var abortedCalled = false
        val out2 = ByteArrayOutputStream()
        vm.exportCurrentToStream({ out2 }, onAborted = { abortedCalled = true })
        settle()
        assertEquals(0, out2.size())
        assertTrue(abortedCalled)
    }

    @Test
    fun `VaultPlayerViewModel preserves awaitingSafResult during ON_STOP while clearing media`() = runTest(testDispatcher) {
        val secRepo = createSecurityRepo(backgroundScope, "vault_saf_p.pb")
        val (vaultRepo, crypto) = createVaultRepo()
        vaultRepo.encryptStreamAndAddEntry(
            entryId = "vp-1",
            mediaType = VaultMediaType.VIDEO,
            plaintextStream = ByteArrayInputStream("mp4-data".encodeToByteArray()),
            createdAtEpochMs = 9000L,
            durationMs = 5000L,
            lensFacing = "BACK",
        )
        val authGate = VaultAuthGate(secRepo, pinHasher, backgroundScope, testDispatcher) { virtualElapsedMs }
        authGate.markUnlocked()
        val playerVm = VaultPlayerViewModel(
            fileId = "vp-1",
            vaultAuthGate = authGate,
            vaultRepository = vaultRepo,
            vaultDataSourceFactory = VaultDataSource.Factory(crypto),
            safetyCoordinator = createCoordinator(backgroundScope),
            capabilities = fakeCapabilities(isDirect = true),
            previewPort = FakePreviewPort(),
            ioDispatcher = testDispatcher,
            elapsedClockMs = { virtualElapsedMs },
        )
        settle()
        playerVm.prepareSingleExport()
        assertTrue(playerVm.uiState.value.awaitingSafResult)

        // DocumentsUI ON_STOP hides media immediately but keeps launcher alive.
        authGate.onProcessBackgrounded()
        settle()
        assertFalse(playerVm.uiState.value.isUnlocked)
        assertEquals(null, playerVm.uiState.value.entry)
        assertTrue(playerVm.uiState.value.awaitingSafResult)
        assertTrue(playerVm.uiState.value.shouldCloseViewer)

        val out = ByteArrayOutputStream()
        playerVm.exportToStream({ out })
        settle()
        assertArrayEquals("mp4-data".encodeToByteArray(), out.toByteArray())
        assertFalse(playerVm.uiState.value.awaitingSafResult)
    }
}
