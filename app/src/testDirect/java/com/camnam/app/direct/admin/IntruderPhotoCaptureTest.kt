package com.camnam.app.direct.admin

import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.google.crypto.tink.Aead
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IntruderPhotoCaptureTest {

    @Test
    fun capturesSingleFrontJpegDirectlyIntoEncryptedVaultWithZeroPlaintextFilesOnDisk() = runTest {
        val tempDir = Files.createTempDirectory("camnam-intruder-").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val keyProvider = InMemoryKeyProvider()
            val crypto = VaultCryptoEngine(keyProvider)
            val repo = VaultRepository(tempDir, { TestAead }, crypto, keyProvider, dispatcher)
            val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 10, 20, 30, 0xFF.toByte(), 0xD9.toByte())
            val originalCopy = sampleJpeg.copyOf()
            var cameraOpens = 0
            val cameraPort = object : IntruderCameraPort {
                override fun hasCameraPermission(): Boolean = true
                override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
                    cameraOpens++
                    return sampleJpeg
                }
            }

            val capture = IntruderPhotoCapture(
                cameraPort = cameraPort,
                vaultRepository = repo,
                vaultCryptoEngine = crypto,
                isStealthRecordingActive = { false },
                ioDispatcher = dispatcher,
                wallClockMs = { 42_000L },
            )

            val outcome = capture.captureAndEncrypt()
            assertTrue("Expected Captured, got $outcome", outcome is IntruderCaptureOutcome.Captured)
            val captured = outcome as IntruderCaptureOutcome.Captured
            assertEquals(1, cameraOpens)
            assertTrue(captured.encryptedFile.name.endsWith("_intruder.cnv"))
            assertTrue(File(tempDir, "vault/.nomedia").exists())

            // Zero plaintext .jpg or leftover .part files anywhere inside filesDir.
            val allFiles = tempDir.walkTopDown().filter { it.isFile }.toList()
            assertTrue(allFiles.none { it.name.endsWith(".jpg") || it.name.endsWith(".jpeg") || it.name.endsWith(".part") })

            // In-RAM JPEG array MUST be zeroed in finally.
            assertTrue(sampleJpeg.all { it == 0.toByte() })

            // Ciphertext round-trips cleanly back to original JPEG bytes.
            val rawCiphertext = captured.encryptedFile.readBytes()
            assertFalse(rawCiphertext.contentEquals(originalCopy))
            assertArrayEquals(originalCopy, crypto.decryptBytes(rawCiphertext))

            val entries = repo.loadIndex()
            assertEquals(1, entries.size)
            assertEquals(VaultMediaType.INTRUDER_PHOTO, entries[0].mediaType)
            assertEquals("FRONT", entries[0].lensFacing)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun strictlySkipsCameraWhenStealthRecordIsActiveAndCleansUpOnErrorsAndMissingPermission() = runTest {
        val tempDir = Files.createTempDirectory("camnam-intruder-skip-").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val keyProvider = InMemoryKeyProvider()
            val crypto = VaultCryptoEngine(keyProvider)
            val repo = VaultRepository(tempDir, { TestAead }, crypto, keyProvider, dispatcher)
            var cameraOpens = 0
            val cameraPort = object : IntruderCameraPort {
                override fun hasCameraPermission(): Boolean = true
                override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
                    cameraOpens++
                    throw IllegalStateException("camera busy")
                }
            }

            // Active StealthRecord -> ZERO camera opens.
            val skippedCapture = IntruderPhotoCapture(cameraPort, repo, crypto, { true }, dispatcher) { 1L }
            assertEquals(IntruderCaptureOutcome.SkippedRecordingActive, skippedCapture.captureAndEncrypt())
            assertEquals(0, cameraOpens)

            // Missing permission -> Failed with ZERO camera opens.
            val noPermPort = object : IntruderCameraPort {
                override fun hasCameraPermission(): Boolean = false
                override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
                    cameraOpens++
                    return byteArrayOf(1)
                }
            }
            val noPermCapture = IntruderPhotoCapture(noPermPort, repo, crypto, { false }, dispatcher) { 1L }
            assertTrue(noPermCapture.captureAndEncrypt() is IntruderCaptureOutcome.Failed)
            assertEquals(0, cameraOpens)

            // Camera error -> Failed and ZERO leftover .cnv or .part files.
            val errorCapture = IntruderPhotoCapture(cameraPort, repo, crypto, { false }, dispatcher) { 1L }
            assertTrue(errorCapture.captureAndEncrypt() is IntruderCaptureOutcome.Failed)
            assertEquals(1, cameraOpens)
            assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())

            // CancellationException propagates cleanly with zero leftover files.
            val cancelPort = object : IntruderCameraPort {
                override fun hasCameraPermission(): Boolean = true
                override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
                    throw CancellationException("stopped")
                }
            }
            var propagated = false
            try {
                IntruderPhotoCapture(cancelPort, repo, crypto, { false }, dispatcher) { 1L }.captureAndEncrypt()
            } catch (_: CancellationException) {
                propagated = true
            }
            assertTrue(propagated)
            assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())

            // Empty JPEG payload fails cleanly with zero leftover files.
            val emptyPort = object : IntruderCameraPort {
                override fun hasCameraPermission(): Boolean = true
                override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray = ByteArray(0)
            }
            assertEquals(
                IntruderCaptureOutcome.Failed("empty_jpeg_payload"),
                IntruderPhotoCapture(emptyPort, repo, crypto, { false }, dispatcher) { 1L }.captureAndEncrypt(),
            )
            assertTrue(repo.mediaDir.listFiles().orEmpty().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun selectJpegSizeHandlesPortraitLandscapeEmptyAndOversizedOutputs() {
        assertEquals(640 to 480, AndroidIntruderCameraPort.selectJpegSize(emptyList()))
        assertEquals(
            1280 to 720,
            AndroidIntruderCameraPort.selectJpegSize(listOf(640 to 480, 1280 to 720, 4000 to 3000)),
        )
        assertEquals(
            960 to 1280,
            AndroidIntruderCameraPort.selectJpegSize(listOf(160 to 120, 960 to 1280, 3000 to 4000)),
        )
        assertEquals(
            1920 to 1080,
            AndroidIntruderCameraPort.selectJpegSize(listOf(4000 to 3000, 1920 to 1080)),
        )
    }

    private class InMemoryKeyProvider : VaultKeyProvider {
        private val kek = ByteArray(32).also { SecureRandom().nextBytes(it) }
        override fun hasVaultKek(): Boolean = true
        override fun wrapDek(dek: ByteArray): WrappedDek {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv, c.doFinal(dek))
        }
        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, iv))
            return c.doFinal(wrappedDekWithTag)
        }
        override fun destroyVaultKek() = Unit
    }

    private object TestAead : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray = ciphertext.copyOf()
    }
}
