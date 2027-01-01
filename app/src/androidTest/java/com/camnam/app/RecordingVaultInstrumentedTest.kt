package com.camnam.app

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.crypto.EncryptedDataStoreFactory
import com.camnam.app.crypto.KeystoreManager
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultDataSource
import com.camnam.app.crypto.VaultStreamFormat
import com.camnam.app.crypto.VideoThumbnailGenerator
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.engine.recording.Camera2SessionController
import com.camnam.app.engine.recording.ChunkSegmentManager
import com.camnam.app.engine.recording.RecordingCallbacks
import com.camnam.app.engine.recording.RecordingConfig
import com.camnam.app.engine.recording.RecordingEngine
import com.camnam.app.engine.recording.RecordingResolution
import com.camnam.app.engine.recording.StorageBatteryGuard
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Android verification suite (`BUILD_AND_TEST_PLAN.md §2.1`):
 * 1. 5-second headless stealth recording -> encrypted `.cnv` with zero leftover `.mp4.tmp` files.
 * 2. Media3 [VaultDataSource] random-access zero-copy decryption & MP4 `moov` metadata decode.
 * 3. Hardware Keystore KEK destruction (`RemoteWipe`) renders prior `.cnv` permanently undecryptable.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class RecordingVaultInstrumentedTest {

    @Test
    fun fiveSecondRecordingProducesValidCnvAndDecodesViaVaultDataSource() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hasCameraPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val cameraIds = context.getSystemService(CameraManager::class.java)
            ?.let { runCatching { it.cameraIdList }.getOrDefault(emptyArray()) }
            ?: emptyArray()

        assumeTrue("CAMERA permission required for hardware recording test", hasCameraPerm)
        assumeTrue("Device camera hardware required for recording test", cameraIds.isNotEmpty())

        val keystoreManager = KeystoreManager()
        val cryptoEngine = VaultCryptoEngine(keystoreManager)
        val thumbGenerator = VideoThumbnailGenerator(cryptoEngine)
        val dataStoreFactory = EncryptedDataStoreFactory(context, Dispatchers.IO)
        val vaultRepository = VaultRepository(
            context = context,
            encryptedDataStoreFactory = dataStoreFactory,
            vaultCryptoEngine = cryptoEngine,
            keyProvider = keystoreManager,
            ioDispatcher = Dispatchers.IO,
        )
        val cameraController = Camera2SessionController(context)
        val chunkManager = ChunkSegmentManager(
            vaultRepository = vaultRepository,
            vaultCryptoEngine = cryptoEngine,
            videoThumbnailGenerator = thumbGenerator,
            ioDispatcher = Dispatchers.IO,
        )
        val guard = StorageBatteryGuard(
            context = context,
            vaultRepository = vaultRepository,
            ioDispatcher = Dispatchers.IO,
        )
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val diagnosticStore = FieldDiagnosticStore(
            context = context,
            applicationScope = testScope,
            ioDispatcher = Dispatchers.IO,
        )
        val recordingEngine = RecordingEngine(
            context = context,
            camera2SessionController = cameraController,
            chunkSegmentManager = chunkManager,
            storageBatteryGuard = guard,
            vaultRepository = vaultRepository,
            applicationScope = testScope,
            ioDispatcher = Dispatchers.IO,
            fieldDiagnosticStore = diagnosticStore,
        )

        val sessionId = "inst-rec-${System.currentTimeMillis()}"
        var fatalError: String? = null
        try {
            val started = recordingEngine.startRecording(
                sessionId = sessionId,
                config = RecordingConfig(
                    lensFacing = CameraLens.BACK,
                    resolution = RecordingResolution.P720,
                    audioEnabled = false,
                    torchEnabled = false,
                ),
                callbacks = object : RecordingCallbacks {
                    override fun onLowStorage(freeBytes: Long) = Unit
                    override fun onBatteryEmergencyCutoff(batteryPct: Int) = Unit
                    override fun onHardwareError(component: String, message: String, fatal: Boolean) {
                        if (fatal) fatalError = "$component: $message"
                    }
                },
            )
            assertTrue("Recording failed to start: $fatalError", started)

            // Record for 5 seconds so valid video frames + MP4 moov atom are captured.
            delay(5_000L)

            val flushResult = recordingEngine.stopAndFinalizeAtomic(
                sessionId = sessionId,
                discardStaging = false,
            )
            assertNotNull("Expected encrypted .cnv entry ID, error=${flushResult.error}", flushResult.encryptedFileId)

            val entryId = flushResult.encryptedFileId!!
            val cnvFile = vaultRepository.mediaFileFor(entryId, VaultMediaType.VIDEO)
            assertTrue("Encrypted .cnv file must exist", cnvFile.exists() && cnvFile.length() > VaultStreamFormat.HEADER_SIZE)

            // Verify zero leftover staging files for this session.
            val leftoverStaging = vaultRepository.stagingDir
                .listFiles { file -> file.name.startsWith(sessionId) }
                .orEmpty()
            assertTrue("No leftover .mp4.tmp staging files allowed", leftoverStaging.isEmpty())

            // Verify VaultDataSource decodes valid MP4 header & Media3 track metadata without temp files.
            val dataSource = VaultDataSource(cryptoEngine)
            try {
                val length = dataSource.open(DataSpec(Uri.fromFile(cnvFile)))
                assertTrue("Decrypted MP4 length must be positive", length > 32L)
                val header = ByteArray(16)
                val read = dataSource.read(header, 0, header.size)
                assertEquals(16, read)
                val boxType = String(header, 4, 4, Charsets.US_ASCII)
                assertEquals("Expected ISO BMFF ftyp box", "ftyp", boxType)
            } finally {
                dataSource.close()
            }

            // Verify Media3 MetadataRetriever parses tracks/moov atom through VaultDataSource.Factory.
            val mediaSourceFactory = ProgressiveMediaSource.Factory(VaultDataSource.Factory(cryptoEngine))
            val trackGroups = MetadataRetriever
                .retrieveMetadata(
                    mediaSourceFactory,
                    MediaItem.fromUri(Uri.fromFile(cnvFile)),
                )
                .get(10, TimeUnit.SECONDS)
            assertTrue("Media3 must parse at least 1 video track from decrypted .cnv", trackGroups.length > 0)

            // Clean up test entry.
            vaultRepository.deleteEntry(entryId)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun vaultDataSourceRandomAccessAndRemoteWipeKekDestruction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keystoreManager = KeystoreManager()
        val cryptoEngine = VaultCryptoEngine(keystoreManager)

        val scratchDir = File(context.filesDir, "vault_inst_wipe_test").apply { mkdirs() }
        val plainFile = File(scratchDir, "sample.bin")
        val cnvFile = File(scratchDir, "sample.cnv")

        try {
            // Build multi-chunk payload (~180 KB = 3 CNV001 64 KB chunks) to verify cross-chunk seeking.
            val payload = ByteArray(VaultStreamFormat.DEFAULT_CHUNK_SIZE * 2 + 50_000)
            SecureRandom().nextBytes(payload)
            plainFile.writeBytes(payload)

            cryptoEngine.encryptFile(plainFile, cnvFile)
            plainFile.delete()

            // 1. Verify random-access read spanning a 64 KB chunk boundary (chunk 0 -> chunk 1).
            val crossStart = VaultStreamFormat.DEFAULT_CHUNK_SIZE - 1_024L
            val crossLength = 4_096
            val expectedCross = payload.copyOfRange(crossStart.toInt(), crossStart.toInt() + crossLength)
            val actualCross = ByteArray(crossLength)

            val crossSource = VaultDataSource(cryptoEngine)
            try {
                val openedCross = crossSource.open(
                    DataSpec.Builder()
                        .setUri(Uri.fromFile(cnvFile))
                        .setPosition(crossStart)
                        .setLength(crossLength.toLong())
                        .build(),
                )
                assertEquals(crossLength.toLong(), openedCross)
                var cursor = 0
                while (cursor < crossLength) {
                    val count = crossSource.read(actualCross, cursor, crossLength - cursor)
                    assertTrue("Unexpected EOF during cross-chunk read", count > 0)
                    cursor += count
                }
                assertEquals(C.RESULT_END_OF_INPUT, crossSource.read(ByteArray(16), 0, 16))
                assertArrayEquals(expectedCross, actualCross)
            } finally {
                crossSource.close()
            }

            // 2. Verify random-access read at EOF-adjacent offset (simulating MP4 moov atom seek).
            val seekOffset = payload.size - 12_345L
            val expectedSlice = payload.copyOfRange(seekOffset.toInt(), payload.size)
            val actualSlice = ByteArray(expectedSlice.size)

            val dataSource = VaultDataSource(cryptoEngine)
            try {
                val openedLen = dataSource.open(
                    DataSpec.Builder()
                        .setUri(Uri.fromFile(cnvFile))
                        .setPosition(seekOffset)
                        .setLength(C.LENGTH_UNSET.toLong())
                        .build(),
                )
                assertEquals(expectedSlice.size.toLong(), openedLen)

                var cursor = 0
                while (cursor < actualSlice.size) {
                    val count = dataSource.read(actualSlice, cursor, actualSlice.size - cursor)
                    assertTrue("Unexpected EOF before slice completed", count > 0)
                    cursor += count
                }
                assertEquals(C.RESULT_END_OF_INPUT, dataSource.read(ByteArray(16), 0, 16))
                assertArrayEquals(expectedSlice, actualSlice)
            } finally {
                dataSource.close()
            }

            // Simulate P1 RemoteWipe hardware KEK destruction.
            keystoreManager.destroyVaultKek()

            // Opening prior .cnv must now fail cryptographically (permanently undecryptable).
            val wipedDataSource = VaultDataSource(cryptoEngine)
            try {
                wipedDataSource.open(DataSpec(Uri.fromFile(cnvFile)))
                fail("Expected VaultDataSource.open() to fail after Keystore KEK destruction")
            } catch (_: IOException) {
                // Expected: unwrapDek fails with AEAD/Keystore error wrapped in IOException.
            } finally {
                wipedDataSource.close()
            }
        } finally {
            scratchDir.deleteRecursively()
        }
    }
}
