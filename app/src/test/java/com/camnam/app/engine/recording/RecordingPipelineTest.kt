package com.camnam.app.engine.recording

import com.camnam.app.compat.CameraCompat
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.google.crypto.tink.Aead
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingPipelineTest {

    @Test
    fun recordingConfig_clampsChunkDurationBetweenTwoAndFiveMinutes() {
        val tooShort = RecordingConfig.fromPreferences(
            ConfigPreferences(recLens = "FRONT", recResolution = "720P", recChunkMinutes = 1),
        )
        assertEquals(CameraLens.FRONT, tooShort.lensFacing)
        assertEquals(RecordingResolution.P720, tooShort.resolution)
        assertEquals(120_000L, tooShort.clampedChunkDurationMs)

        val tooLong = RecordingConfig.fromPreferences(
            ConfigPreferences(recLens = "BACK", recResolution = "4K", recChunkMinutes = 15),
        )
        assertEquals(CameraLens.BACK, tooLong.lensFacing)
        assertEquals(RecordingResolution.P2160, tooLong.resolution)
        assertEquals(300_000L, tooLong.clampedChunkDurationMs)

        val defaultConfig = RecordingConfig.fromPreferences(ConfigPreferences())
        assertEquals(RecordingResolution.P1080, defaultConfig.resolution)
        assertEquals(180_000L, defaultConfig.clampedChunkDurationMs)
    }

    @Test
    fun cameraCompatSelectClampedSizeAndBitRate_clampsResolutionAndCapsFallbackBitRate() {
        val supported = listOf(
            640 to 480,
            1280 to 720,
            1920 to 1080,
        )
        assertEquals(
            1920 to 1080,
            CameraCompat.selectClampedSize(3840, 2160, supported),
        )
        assertEquals(
            1280 to 720,
            CameraCompat.selectClampedSize(1280, 720, supported),
        )
        assertEquals(
            640 to 480,
            CameraCompat.selectClampedSize(320, 240, supported),
        )

        // Requesting 720p (5 Mbps default) with 48 Mbps 4K QUALITY_HIGH fallback must cap at 1.5x default.
        assertEquals(
            7_500_000,
            CameraCompat.clampVideoBitRate(
                platformBitRate = 48_000_000,
                defaultBitRate = RecordingResolution.P720.defaultBitRate,
            ),
        )
        // Below-floor bitrate clamps up to 1.5 Mbps minimum.
        assertEquals(
            1_500_000,
            CameraCompat.clampVideoBitRate(
                platformBitRate = 500_000,
                defaultBitRate = RecordingResolution.P720.defaultBitRate,
            ),
        )
    }

    @Test
    fun chunkSegmentManager_rollsEncryptsIndexesAndDeletesStagingFiles() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_chunk_test").toFile()
        try {
            val keyProvider = InMemoryVaultKeyProvider()
            val aead = InMemoryAead()
            val cryptoEngine = VaultCryptoEngine(keyProvider)
            val vaultRepo = VaultRepository(
                filesDir = tempRoot,
                aeadProvider = { aead },
                vaultCryptoEngine = cryptoEngine,
                keyProvider = keyProvider,
                ioDispatcher = Dispatchers.Unconfined,
            )

            val idCounter = AtomicInteger(0)
            val thumbCalls = AtomicInteger(0)
            var fakeNow = 1_700_000_000_000L
            val manager = ChunkSegmentManager(
                vaultRepository = vaultRepo,
                vaultCryptoEngine = cryptoEngine,
                generateThumbnail = { _, destThumb ->
                    thumbCalls.incrementAndGet()
                    destThumb.parentFile?.mkdirs()
                    destThumb.writeBytes(cryptoEngine.encryptBytes("thumb-jpeg".encodeToByteArray()))
                    true
                },
                extractDurationMs = { 125_000L },
                idGenerator = { "entry-${idCounter.incrementAndGet()}" },
                clockEpochMs = { fakeNow },
                ioDispatcher = Dispatchers.Unconfined,
            )

            val chunk0 = manager.prepareInitialChunk("sess-1")
            val chunk0Plain = "FAKE_MP4_CHUNK_0_PAYLOAD_DATA".encodeToByteArray()
            chunk0.writeBytes(chunk0Plain)

            val chunk1 = manager.prepareNextChunk("sess-1")
            assertNotNull(chunk1)
            fakeNow += 125_000L

            val completed0 = manager.onNextChunkStarted("sess-1")
            assertNotNull(completed0)
            assertEquals(0, completed0!!.sequence)

            val id0 = manager.finalizeAndEncryptChunk(
                chunk = completed0,
                lensFacing = CameraLens.BACK,
                discardStaging = false,
            )
            assertEquals("entry-1", id0)
            assertFalse("Staging chunk 0 must be deleted after encryption", chunk0.exists())
            assertEquals(1, thumbCalls.get())

            // Verify encrypted vault file decrypts identically to plaintext
            val mediaFile0 = vaultRepo.mediaFileFor("entry-1", VaultMediaType.VIDEO)
            assertTrue(mediaFile0.exists())
            assertArrayEquals(chunk0Plain, cryptoEngine.decryptBytes(mediaFile0.readBytes()))

            // Write chunk 1 and finalize with discardStaging = true (RemoteWipe)
            val chunk1Plain = "FAKE_MP4_CHUNK_1_TO_DISCARD".encodeToByteArray()
            chunk1!!.writeBytes(chunk1Plain)
            val finalChunk = manager.takeActiveChunkForFinalization("sess-1")
            assertNotNull(finalChunk)
            val discardedId = manager.finalizeAndEncryptChunk(
                chunk = finalChunk!!,
                lensFacing = CameraLens.BACK,
                discardStaging = true,
            )
            assertNull(discardedId)
            assertFalse("Discarded staging file must be deleted", chunk1.exists())

            val entries = vaultRepo.loadIndex()
            assertEquals(1, entries.size)
            assertEquals("entry-1", entries.first().id)
            assertEquals(125_000L, entries.first().durationMs)
            assertEquals("BACK", entries.first().lensFacing)
            assertFalse(entries.first().recovered)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun chunkSegmentManager_deletesPlaintextStagingFileOnFatalEncryptionFailure() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_chunk_err_test").toFile()
        try {
            val failingKeyProvider = object : VaultKeyProvider {
                override fun wrapDek(dek: ByteArray): WrappedDek = throw IOException("Keystore unavailable")
                override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray =
                    throw IOException("Keystore unavailable")
                override fun destroyVaultKek() = Unit
                override fun hasVaultKek(): Boolean = false
            }
            val cryptoEngine = VaultCryptoEngine(failingKeyProvider)
            val vaultRepo = VaultRepository(
                filesDir = tempRoot,
                aeadProvider = { InMemoryAead() },
                vaultCryptoEngine = cryptoEngine,
                keyProvider = failingKeyProvider,
                ioDispatcher = Dispatchers.Unconfined,
            )
            val manager = ChunkSegmentManager(
                vaultRepository = vaultRepo,
                vaultCryptoEngine = cryptoEngine,
                generateThumbnail = { _, _ -> false },
                extractDurationMs = { 5_000L },
                idGenerator = { "entry-fail" },
                clockEpochMs = { 1_700_000_000_000L },
                ioDispatcher = Dispatchers.Unconfined,
            )

            val chunkFile = manager.prepareInitialChunk("sess-err")
            chunkFile.writeBytes("SENSITIVE_PLAINTEXT_VIDEO_BYTES".encodeToByteArray())
            val completed = manager.takeActiveChunkForFinalization("sess-err")!!

            try {
                manager.finalizeAndEncryptChunk(completed, CameraLens.BACK, discardStaging = false)
                fail("Expected encryption failure")
            } catch (_: IOException) {
                // Expected
            }

            assertFalse("Plaintext .mp4.tmp must NEVER leak on encryption error", chunkFile.exists())
            assertFalse(vaultRepo.mediaFileFor("entry-fail", VaultMediaType.VIDEO).exists())
            assertFalse(vaultRepo.thumbnailFileFor("entry-fail").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun storageBatteryGuard_triggersOnceOnLowStorageAnd3PctBatteryAndUnregistersOnStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val freeBytes = AtomicLong(500L * 1024L * 1024L)
        val registeredCount = AtomicInteger(0)
        val unregisteredCount = AtomicInteger(0)

        val guard = StorageBatteryGuard(
            availableBytesProvider = { freeBytes.get() },
            currentBatteryPctProvider = { 50 },
            registerBatteryReceiver = { _, _ ->
                registeredCount.incrementAndGet()
                null
            },
            unregisterBatteryReceiver = {
                unregisteredCount.incrementAndGet()
            },
            ioDispatcher = dispatcher,
        )

        val lowStorageEvents = mutableListOf<Long>()
        val batteryCutoffEvents = mutableListOf<Int>()

        guard.startMonitoring(
            scope = backgroundScope,
            onLowStorage = { lowStorageEvents += it },
            onBatteryEmergencyCutoff = { batteryCutoffEvents += it },
            storagePollIntervalMs = 30_000L,
        )
        runCurrent()

        assertEquals(1, registeredCount.get())
        assertTrue(lowStorageEvents.isEmpty())
        assertTrue(batteryCutoffEvents.isEmpty())

        // 4% should not trigger cutoff; 3% and 2% should trigger exactly once.
        assertFalse(guard.onBatteryReading(level = 4, scale = 100))
        assertTrue(batteryCutoffEvents.isEmpty())

        assertTrue(guard.onBatteryReading(level = 3, scale = 100))
        assertTrue(guard.onBatteryReading(level = 2, scale = 100))
        assertEquals(listOf(3), batteryCutoffEvents)

        // Drop storage below 250 MB and advance 30s poll interval.
        freeBytes.set(StorageBatteryGuard.MIN_FREE_STORAGE_BYTES - 1L)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(listOf(StorageBatteryGuard.MIN_FREE_STORAGE_BYTES - 1L), lowStorageEvents)

        // Additional check does not double-fire.
        assertFalse(guard.checkStorageNow())
        assertEquals(1, lowStorageEvents.size)

        guard.stopMonitoring()
        assertEquals(1, unregisteredCount.get())
        // Idempotent second stopMonitoring does not double-unregister.
        guard.stopMonitoring()
        assertEquals(1, unregisteredCount.get())
    }

    @Test
    fun recordingEngine_preChecks3PctBatteryBeforeOpeningCamera() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_rec_batt_test").toFile()
        try {
            val env = createRecordingEngineHarness(
                tempRoot = tempRoot,
                batteryPct = 3,
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            val batteryEvents = mutableListOf<Int>()

            val started = env.engine.startRecording(
                sessionId = "sess-low-batt",
                config = RecordingConfig(),
                callbacks = object : RecordingCallbacks {
                    override fun onLowStorage(freeBytes: Long) = Unit
                    override fun onBatteryEmergencyCutoff(batteryPct: Int) {
                        batteryEvents += batteryPct
                    }
                    override fun onHardwareError(component: String, message: String, fatal: Boolean) = Unit
                },
            )

            assertFalse(started)
            assertEquals(listOf(3), batteryEvents)
            assertEquals("Camera2 must NOT open when battery is already <= 3%", 0, env.camera.startCalls)
            assertEquals(0, env.guardRegisterCalls.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun recordingEngine_preventsGhostStartAndProtectsNewerSessionFromStaleStop() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_rec_ghost_test").toFile()
        try {
            val env = createRecordingEngineHarness(
                tempRoot = tempRoot,
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            val noopCallbacks = object : RecordingCallbacks {
                override fun onLowStorage(freeBytes: Long) = Unit
                override fun onBatteryEmergencyCutoff(batteryPct: Int) = Unit
                override fun onHardwareError(component: String, message: String, fatal: Boolean) = Unit
            }

            // 1. Flush arrives before startRecording -> session marked cancelled; late start rejected.
            val earlyFlush = env.engine.stopAndFinalizeAtomic("sess-ghost", discardStaging = false)
            assertEquals("sess-ghost", earlyFlush.sessionId)
            val ghostStarted = env.engine.startRecording("sess-ghost", RecordingConfig(), noopCallbacks)
            assertFalse(ghostStarted)
            assertEquals(0, env.camera.startCalls)

            // 2. isSessionStillActive == false rejects start without opening camera.
            val inactiveStarted = env.engine.startRecording(
                sessionId = "sess-inactive",
                config = RecordingConfig(),
                callbacks = noopCallbacks,
                isSessionStillActive = { false },
            )
            assertFalse(inactiveStarted)
            assertEquals(0, env.camera.startCalls)

            // 3. Active session must NOT be stopped by a stale flush carrying a different sessionId.
            assertTrue(env.engine.startRecording("sess-live", RecordingConfig(), noopCallbacks))
            assertEquals("sess-live", env.engine.activeSessionId.value)
            env.engine.stopAndFinalizeAtomic("sess-stale-old", discardStaging = false)
            assertEquals("sess-live", env.engine.activeSessionId.value)
            assertEquals(0, env.camera.stopCalls)

            // Clean stop of actual session releases WakeLock cleanly.
            env.engine.stopAndFinalizeAtomic("sess-live", discardStaging = true)
            assertNull(env.engine.activeSessionId.value)
            assertEquals(1, env.camera.stopCalls)
            assertEquals(1, env.wakeLockAcquires.get())
            assertEquals(1, env.wakeLockReleases.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun recordingEngine_remoteWipeDiscardStagingDrainsRollingEncryptionAndLeavesZeroFiles() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_rec_wipe_test").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var thumbnailCalled = false
            val env = createRecordingEngineHarness(
                tempRoot = tempRoot,
                dispatcher = dispatcher,
                onThumbnailExtract = {
                    thumbnailCalled = true
                    true
                },
            )
            val noopCallbacks = object : RecordingCallbacks {
                override fun onLowStorage(freeBytes: Long) = Unit
                override fun onBatteryEmergencyCutoff(batteryPct: Int) = Unit
                override fun onHardwareError(component: String, message: String, fatal: Boolean) = Unit
            }

            assertTrue(env.engine.startRecording("sess-wipe", RecordingConfig(), noopCallbacks))
            val chunk0 = env.camera.lastOutputFile!!
            chunk0.writeBytes("CHUNK_0_MP4_DATA".encodeToByteArray())

            // Trigger chunk rollover (queued lazily on StandardTestDispatcher ahead of stopAndFinalizeAtomic)
            val chunk1 = env.camera.lastListener!!.onChunkRolloverApproaching()!!
            chunk1.writeBytes("CHUNK_1_MP4_DATA".encodeToByteArray())
            env.camera.lastListener!!.onNextOutputFileStarted()

            // Immediately preempt with P1 RemoteWipe (discardStaging = true) while rolling job is pending
            val result = env.engine.stopAndFinalizeAtomic("sess-wipe", discardStaging = true)
            assertNull(result.encryptedFileId)
            assertNull(result.error)
            runCurrent()

            assertFalse("Queued rolling job must abort before thumbnailing once discard is signaled", thumbnailCalled)
            assertFalse("Chunk 0 staging must be deleted", chunk0.exists())
            assertFalse("Chunk 1 staging must be deleted", chunk1.exists())
            assertTrue("No entries may be indexed after discardStaging = true", env.vaultRepo.loadIndex().isEmpty())
            assertEquals(1, env.wakeLockAcquires.get())
            assertEquals(1, env.wakeLockReleases.get())

            // Also verify mid-flight discardRequested flip during thumbnail extraction cleans up all files.
            val midFlightChunk = env.chunkManager.prepareInitialChunk("sess-midflight")
            midFlightChunk.writeBytes("MIDFLIGHT_MP4_DATA".encodeToByteArray())
            val completedMidFlight = env.chunkManager.takeActiveChunkForFinalization("sess-midflight")!!
            var discardFlipped = false
            val midFlightManager = ChunkSegmentManager(
                vaultCryptoEngine = env.cryptoEngine,
                vaultRepository = env.vaultRepo,
                ioDispatcher = dispatcher,
                generateThumbnail = { _, destThumb ->
                    destThumb.writeBytes("PARTIAL_THUMB".encodeToByteArray())
                    discardFlipped = true // Simulate P1 RemoteWipe arriving mid-flight
                    true
                },
                extractDurationMs = { 5_000L },
                clockEpochMs = { 1_700_000_000_000L },
                idGenerator = { "midflight-entry-id" },
            )
            val midFlightEntry = midFlightManager.finalizeAndEncryptChunk(
                chunk = completedMidFlight,
                lensFacing = CameraLens.BACK,
                discardStaging = false,
                isDiscardRequested = { discardFlipped },
            )
            assertNull(midFlightEntry)
            assertFalse("Mid-flight staging file must be deleted", midFlightChunk.exists())
            assertFalse("Partial thumbnail must be deleted", env.vaultRepo.thumbnailFileFor("midflight-entry-id").exists())
            assertFalse("No media .cnv may remain", env.vaultRepo.mediaFileFor("midflight-entry-id", VaultMediaType.VIDEO).exists())
            assertTrue("Vault index must remain empty after mid-flight abort", env.vaultRepo.loadIndex().isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun recordingEngine_stopErrorWithCorruptMp4DiscardsStagingAndReleasesWakeLock() = runTest {
        val tempRoot = Files.createTempDirectory("camnam_rec_corrupt_test").toFile()
        try {
            val env = createRecordingEngineHarness(
                tempRoot = tempRoot,
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                stopErrorToReturn = "MediaRecorder.stop() failed: no valid frames",
                extractedDurationMs = null, // Corrupt MP4 without valid moov metadata
            )
            val noopCallbacks = object : RecordingCallbacks {
                override fun onLowStorage(freeBytes: Long) = Unit
                override fun onBatteryEmergencyCutoff(batteryPct: Int) = Unit
                override fun onHardwareError(component: String, message: String, fatal: Boolean) = Unit
            }

            assertTrue(env.engine.startRecording("sess-corrupt", RecordingConfig(), noopCallbacks))
            val corruptFile = env.camera.lastOutputFile!!
            corruptFile.writeBytes("CORRUPT_NO_MOOV_BYTES".encodeToByteArray())

            val result = env.engine.stopAndFinalizeAtomic("sess-corrupt", discardStaging = false)

            assertNull("Corrupt MP4 must NOT be indexed into Vault", result.encryptedFileId)
            assertNotNull("Stop diagnostic error must be surfaced", result.error)
            assertFalse("Corrupt .mp4.tmp must be deleted immediately", corruptFile.exists())
            assertTrue(env.vaultRepo.loadIndex().isEmpty())
            assertEquals(1, env.wakeLockAcquires.get())
            assertEquals(1, env.wakeLockReleases.get())
            assertEquals(RecordingEngine.FLUSH_WAKELOCK_TAG, env.lastWakeLockTag)
            assertEquals(RecordingEngine.FLUSH_WAKELOCK_TIMEOUT_MS, env.lastWakeLockTimeoutMs)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun recordingServiceResolveFgsType_narrowsToCameraWhenAudioDisabledOrUngranted() {
        assertEquals(
            com.camnam.app.compat.CamNamFgsType.CAMERA_AND_MICROPHONE,
            com.camnam.app.service.RecordingService.resolveFgsType(
                audioEnabled = true,
                hasRecordAudioPermission = true,
            ),
        )
        assertEquals(
            com.camnam.app.compat.CamNamFgsType.CAMERA,
            com.camnam.app.service.RecordingService.resolveFgsType(
                audioEnabled = false,
                hasRecordAudioPermission = true,
            ),
        )
        assertEquals(
            com.camnam.app.compat.CamNamFgsType.CAMERA,
            com.camnam.app.service.RecordingService.resolveFgsType(
                audioEnabled = true,
                hasRecordAudioPermission = false,
            ),
        )
    }

    private fun kotlinx.coroutines.test.TestScope.createRecordingEngineHarness(
        tempRoot: File,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        batteryPct: Int = 80,
        stopErrorToReturn: String? = null,
        extractedDurationMs: Long? = 5_000L,
        onThumbnailExtract: () -> Boolean = { true },
    ): RecordingEngineHarness {
        val keyProvider = InMemoryVaultKeyProvider()
        val aead = InMemoryAead()
        val cryptoEngine = VaultCryptoEngine(keyProvider)
        val vaultRepo = VaultRepository(
            filesDir = tempRoot,
            aeadProvider = { aead },
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keyProvider,
            ioDispatcher = dispatcher,
        )
        val idCounter = AtomicInteger(0)
        val chunkManager = ChunkSegmentManager(
            vaultRepository = vaultRepo,
            vaultCryptoEngine = cryptoEngine,
            generateThumbnail = { _, dest ->
                val ok = onThumbnailExtract()
                if (ok) {
                    dest.parentFile?.mkdirs()
                    dest.writeBytes(cryptoEngine.encryptBytes("thumb".encodeToByteArray()))
                }
                ok
            },
            extractDurationMs = { extractedDurationMs },
            idGenerator = { "vid-${idCounter.incrementAndGet()}" },
            clockEpochMs = { 1_700_000_000_000L },
            ioDispatcher = dispatcher,
        )
        val guardRegisterCalls = AtomicInteger(0)
        val guard = StorageBatteryGuard(
            availableBytesProvider = { 1_024L * 1024L * 1024L },
            currentBatteryPctProvider = { batteryPct },
            registerBatteryReceiver = { _, _ ->
                guardRegisterCalls.incrementAndGet()
                null
            },
            unregisterBatteryReceiver = {},
            ioDispatcher = dispatcher,
        )
        val camera = FakeRecordingCameraPort(stopErrorToReturn = stopErrorToReturn)
        val wakeAcquires = AtomicInteger(0)
        val wakeReleases = AtomicInteger(0)
        var capturedTag: String? = null
        var capturedTimeout: Long = 0L
        val wakePort = RecordingWakeLockPort { tag, timeoutMs ->
            capturedTag = tag
            capturedTimeout = timeoutMs
            wakeAcquires.incrementAndGet()
            val released = AtomicBoolean(false)
            object : RecordingWakeLockHandle {
                override fun release() {
                    if (released.compareAndSet(false, true)) {
                        wakeReleases.incrementAndGet()
                    }
                }
            }
        }
        val engine = RecordingEngine(
            cameraPort = camera,
            wakeLockPort = wakePort,
            chunkSegmentManager = chunkManager,
            storageBatteryGuard = guard,
            vaultRepository = vaultRepo,
            applicationScope = backgroundScope,
            ioDispatcher = dispatcher,
        )
        return RecordingEngineHarness(
            engine = engine,
            camera = camera,
            vaultRepo = vaultRepo,
            chunkManager = chunkManager,
            cryptoEngine = cryptoEngine,
            guardRegisterCalls = guardRegisterCalls,
            wakeLockAcquires = wakeAcquires,
            wakeLockReleases = wakeReleases,
            lastWakeLockTagProvider = { capturedTag },
            lastWakeLockTimeoutProvider = { capturedTimeout },
        )
    }

    private class RecordingEngineHarness(
        val engine: RecordingEngine,
        val camera: FakeRecordingCameraPort,
        val vaultRepo: VaultRepository,
        val chunkManager: ChunkSegmentManager,
        val cryptoEngine: VaultCryptoEngine,
        val guardRegisterCalls: AtomicInteger,
        val wakeLockAcquires: AtomicInteger,
        val wakeLockReleases: AtomicInteger,
        private val lastWakeLockTagProvider: () -> String?,
        private val lastWakeLockTimeoutProvider: () -> Long,
    ) {
        val lastWakeLockTag: String? get() = lastWakeLockTagProvider()
        val lastWakeLockTimeoutMs: Long get() = lastWakeLockTimeoutProvider()
    }

    private class FakeRecordingCameraPort(
        private val stopErrorToReturn: String? = null,
    ) : RecordingCameraPort {
        var startCalls = 0
        var stopCalls = 0
        var lastOutputFile: File? = null
        var lastListener: Camera2SessionListener? = null
        var torchState: Boolean = false

        override suspend fun startSession(
            config: RecordingConfig,
            initialOutputFile: File,
            listener: Camera2SessionListener,
        ) {
            startCalls++
            lastOutputFile = initialOutputFile
            lastListener = listener
            torchState = config.torchEnabled
        }

        override fun setTorchEnabled(enabled: Boolean): Boolean {
            torchState = enabled
            return true
        }

        override suspend fun stopAndClose(): String? {
            stopCalls++
            return stopErrorToReturn
        }
    }

    private class InMemoryVaultKeyProvider : VaultKeyProvider {
        private val kekBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val random = SecureRandom()

        override fun wrapDek(dek: ByteArray): WrappedDek {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kekBytes, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv = iv, ciphertextWithTag = cipher.doFinal(dek))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kekBytes, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun destroyVaultKek() = Unit

        override fun hasVaultKek(): Boolean = true
    }

    private class InMemoryAead : Aead {
        private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val random = SecureRandom()

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            if (associatedData != null) cipher.updateAAD(associatedData)
            return iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            if (associatedData != null) cipher.updateAAD(associatedData)
            return cipher.doFinal(body)
        }
    }
}
