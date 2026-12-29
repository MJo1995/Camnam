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
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun cameraCompatSelectClampedSize_clamps4kDownToMaxSupported1080p() {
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
    fun storageBatteryGuard_triggersOnceOnLowStorageAnd3PctBatteryAndUnregistersOnStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val freeBytes = AtomicLong(500L * 1024L * 1024L)
        val registeredCount = AtomicInteger(0)
        val unregisteredCount = AtomicInteger(0)

        val guard = StorageBatteryGuard(
            availableBytesProvider = { freeBytes.get() },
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
