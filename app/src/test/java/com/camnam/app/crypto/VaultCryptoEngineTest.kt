package com.camnam.app.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Random
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultCryptoEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * In-memory AES-256-GCM key provider mimicking Android Keystore KEK wrap/unwrap
     * for deterministic JVM unit tests without Robolectric.
     */
    private class FakeSoftwareKeyProvider : VaultKeyProvider {
        private var kekBytes: ByteArray? = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val random = SecureRandom()

        override fun wrapDek(dekBytes: ByteArray): WrappedDek {
            val key = kekBytes ?: error("KEK destroyed")
            val iv = ByteArray(VaultStreamFormat.KEK_WRAP_IV_SIZE).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv),
            )
            return WrappedDek(iv = iv, ciphertextWithTag = cipher.doFinal(dekBytes))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val key = kekBytes ?: throw IllegalStateException("Vault KEK destroyed")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv),
            )
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun hasVaultKek(): Boolean = kekBytes != null

        override fun destroyVaultKek() {
            kekBytes?.fill(0)
            kekBytes = null
        }

        fun rotateToDifferentKey() {
            kekBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        }
    }

    private fun deterministicBytes(size: Int, seed: Long = 42L): ByteArray {
        val bytes = ByteArray(size)
        Random(seed).nextBytes(bytes)
        return bytes
    }

    @Test
    fun roundTripEmptySmallExactChunkAndOverFiveMegabytes() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val sizes = listOf(
            0,
            1,
            1_234,
            VaultStreamFormat.DEFAULT_CHUNK_SIZE - 1,
            VaultStreamFormat.DEFAULT_CHUNK_SIZE,
            VaultStreamFormat.DEFAULT_CHUNK_SIZE + 1,
            VaultStreamFormat.DEFAULT_CHUNK_SIZE * 2,
            5 * 1024 * 1024 + 13_579, // > 5 MB multi-chunk payload
        )

        for (size in sizes) {
            val original = deterministicBytes(size, seed = size.toLong() + 7L)
            val encrypted = engine.encryptBytes(original)
            val header = VaultStreamFormat.parseHeader(encrypted)
            assertEquals(VaultStreamFormat.DEFAULT_CHUNK_SIZE, header.chunkSize)

            val decrypted = engine.decryptBytes(encrypted)
            assertArrayEquals("Mismatch for payload size=$size", original, decrypted)
        }
    }

    @Test
    fun randomAccessSeekDecryptsArbitrarySlicesAcrossChunkBoundaries() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val payloadSize = VaultStreamFormat.DEFAULT_CHUNK_SIZE * 4 + 19_321
        val original = deterministicBytes(payloadSize, seed = 99L)

        val srcFile = File(tempFolder.root, "source.bin").apply { writeBytes(original) }
        val cnvFile = File(tempFolder.root, "video.cnv")
        val written = engine.encryptFile(srcFile, cnvFile)
        assertEquals(payloadSize.toLong(), written)

        engine.openRandomAccess(cnvFile).use { reader ->
            assertEquals(payloadSize.toLong(), reader.plaintextLength)
            assertEquals(5, reader.totalChunks)

            // 1. Start of file
            assertArrayEquals(
                original.copyOfRange(0, 128),
                engine.decryptSlice(cnvFile, offset = 0L, length = 128),
            )
            // 2. Straddling chunk 0 -> chunk 1 boundary
            val boundaryOffset = VaultStreamFormat.DEFAULT_CHUNK_SIZE - 50
            assertArrayEquals(
                original.copyOfRange(boundaryOffset, boundaryOffset + 200),
                engine.decryptSlice(cnvFile, offset = boundaryOffset.toLong(), length = 200),
            )
            // 3. Spanning multiple chunks (chunk 1 -> chunk 3)
            val multiStart = VaultStreamFormat.DEFAULT_CHUNK_SIZE + 777
            val multiLen = VaultStreamFormat.DEFAULT_CHUNK_SIZE * 2 + 500
            assertArrayEquals(
                original.copyOfRange(multiStart, multiStart + multiLen),
                engine.decryptSlice(cnvFile, offset = multiStart.toLong(), length = multiLen),
            )
            // 4. Tail seek simulating MP4 moov atom read at EOF
            val tailStart = payloadSize - 4_096
            assertArrayEquals(
                original.copyOfRange(tailStart, payloadSize),
                engine.decryptSlice(cnvFile, offset = tailStart.toLong(), length = 8_192),
            )
            // 5. Exact EOF returns -1
            assertEquals(-1, reader.readAt(payloadSize.toLong(), ByteArray(16)))
        }
    }

    @Test(expected = AEADBadTagException::class)
    fun tamperingCiphertextByteThrowsAeadBadTagException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val encrypted = engine.encryptBytes(deterministicBytes(100_000))
        encrypted[VaultStreamFormat.HEADER_SIZE + 50] =
            (encrypted[VaultStreamFormat.HEADER_SIZE + 50].toInt() xor 0x01).toByte()
        engine.decryptBytes(encrypted)
    }

    @Test(expected = AEADBadTagException::class)
    fun swappingChunkOrderThrowsAeadBadTagExceptionDueToChunkIndexAad() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val chunkSize = VaultStreamFormat.DEFAULT_CHUNK_SIZE
        val encrypted = engine.encryptBytes(deterministicBytes(chunkSize * 2 + 512))
        val frameSize = VaultStreamFormat.encryptedFrameSize(chunkSize)

        val chunk0Start = VaultStreamFormat.HEADER_SIZE
        val chunk1Start = chunk0Start + frameSize
        val chunk0Copy = encrypted.copyOfRange(chunk0Start, chunk0Start + frameSize)
        val chunk1Copy = encrypted.copyOfRange(chunk1Start, chunk1Start + frameSize)

        System.arraycopy(chunk1Copy, 0, encrypted, chunk0Start, frameSize)
        System.arraycopy(chunk0Copy, 0, encrypted, chunk1Start, frameSize)

        engine.decryptBytes(encrypted)
    }

    @Test(expected = AEADBadTagException::class)
    fun truncatingFinalChunkThrowsAeadBadTagExceptionDueToFinalFlagAad() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val chunkSize = VaultStreamFormat.DEFAULT_CHUNK_SIZE
        val encrypted = engine.encryptBytes(deterministicBytes(chunkSize + 256))
        val frameSize = VaultStreamFormat.encryptedFrameSize(chunkSize)

        // Drop chunk 1 completely so chunk 0 becomes the last chunk (fails isFinalChunk AAD check)
        val truncated = encrypted.copyOfRange(0, VaultStreamFormat.HEADER_SIZE + frameSize)
        engine.decryptBytes(truncated)
    }

    @Test(expected = AEADBadTagException::class)
    fun truncatingFinalChunkInRandomAccessThrowsAeadBadTagException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val chunkSize = VaultStreamFormat.DEFAULT_CHUNK_SIZE
        val encrypted = engine.encryptBytes(deterministicBytes(chunkSize + 256))
        val frameSize = VaultStreamFormat.encryptedFrameSize(chunkSize)

        val truncatedFile = File(tempFolder.root, "truncated.cnv").apply {
            writeBytes(encrypted.copyOfRange(0, VaultStreamFormat.HEADER_SIZE + frameSize))
        }
        engine.openRandomAccess(truncatedFile).use { reader ->
            reader.readAt(0L, ByteArray(64))
        }
    }

    @Test(expected = AEADBadTagException::class)
    fun wrongKekThrowsAeadBadTagException() {
        val keyProvider = FakeSoftwareKeyProvider()
        val engine = VaultCryptoEngine(keyProvider)
        val encrypted = engine.encryptBytes(deterministicBytes(4_096))

        keyProvider.rotateToDifferentKey()
        engine.decryptBytes(encrypted)
    }

    @Test
    fun destroyingKekRendersExistingCnvUndecryptable() {
        val keyProvider = FakeSoftwareKeyProvider()
        val engine = VaultCryptoEngine(keyProvider)
        val encrypted = engine.encryptBytes(deterministicBytes(4_096))

        assertTrue(keyProvider.hasVaultKek())
        keyProvider.destroyVaultKek()
        assertFalse(keyProvider.hasVaultKek())

        var threw = false
        try {
            engine.decryptStream(ByteArrayInputStream(encrypted), ByteArrayOutputStream())
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("Expected decryption to fail after KEK destruction", threw)
    }

    @Test
    fun tamperingAnyHeaderFieldThrowsAeadBadTagException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val original = deterministicBytes(VaultStreamFormat.DEFAULT_CHUNK_SIZE + 512, seed = 123L)
        val valid = engine.encryptBytes(original)

        // Magic byte, KEK wrap IV, wrapped DEK, stream salt, and chunk size offsets
        val headerOffsets = listOf(
            0, // Magic
            VaultStreamFormat.MAGIC_SIZE + 3, // KEK wrap IV
            VaultStreamFormat.MAGIC_SIZE + VaultStreamFormat.KEK_WRAP_IV_SIZE + 10, // Wrapped DEK
            VaultStreamFormat.MAGIC_SIZE + VaultStreamFormat.KEK_WRAP_IV_SIZE +
                VaultStreamFormat.WRAPPED_DEK_SIZE + 2, // Stream salt
            VaultStreamFormat.HEADER_SIZE - 1, // Chunk size low byte
        )

        for (offset in headerOffsets) {
            val tampered = valid.copyOf()
            tampered[offset] = (tampered[offset].toInt() xor 0xFF).toByte()
            var rejected = false
            try {
                engine.decryptBytes(tampered)
            } catch (_: AEADBadTagException) {
                rejected = true
            }
            assertTrue("Expected AEADBadTagException when tampering header offset=$offset", rejected)
        }
    }

    @Test(expected = AEADBadTagException::class)
    fun swappingChunkOrderInRandomAccessThrowsAeadBadTagException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val chunkSize = VaultStreamFormat.DEFAULT_CHUNK_SIZE
        val encrypted = engine.encryptBytes(deterministicBytes(chunkSize * 2 + 512))
        val frameSize = VaultStreamFormat.encryptedFrameSize(chunkSize)

        val chunk0Start = VaultStreamFormat.HEADER_SIZE
        val chunk1Start = chunk0Start + frameSize
        val chunk0Copy = encrypted.copyOfRange(chunk0Start, chunk0Start + frameSize)
        val chunk1Copy = encrypted.copyOfRange(chunk1Start, chunk1Start + frameSize)

        System.arraycopy(chunk1Copy, 0, encrypted, chunk0Start, frameSize)
        System.arraycopy(chunk0Copy, 0, encrypted, chunk1Start, frameSize)

        val swappedFile = File(tempFolder.root, "swapped_ra.cnv").apply { writeBytes(encrypted) }
        engine.openRandomAccess(swappedFile).use { reader ->
            reader.readAt(0L, ByteArray(128))
        }
    }

    @Test
    fun truncatedHeaderOrTagThrowsAeadBadTagException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val encrypted = engine.encryptBytes(deterministicBytes(256))

        // Mid-header (< 78 bytes)
        var headerThrew = false
        try {
            engine.decryptBytes(encrypted.copyOfRange(0, 40))
        } catch (_: AEADBadTagException) {
            headerThrew = true
        }
        assertTrue(headerThrew)

        // Header + partial GCM tag (< 16 bytes)
        var tagThrew = false
        try {
            engine.decryptBytes(encrypted.copyOfRange(0, VaultStreamFormat.HEADER_SIZE + 8))
        } catch (_: AEADBadTagException) {
            tagThrew = true
        }
        assertTrue(tagThrew)
    }

    @Test(expected = AEADBadTagException::class)
    fun tamperedEmptyFileRejectedByOpenRandomAccess() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val encryptedEmpty = engine.encryptBytes(ByteArray(0))
        encryptedEmpty[encryptedEmpty.lastIndex] =
            (encryptedEmpty[encryptedEmpty.lastIndex].toInt() xor 0x01).toByte()
        val file = File(tempFolder.root, "tampered_empty.cnv").apply { writeBytes(encryptedEmpty) }
        engine.openRandomAccess(file).use { }
    }

    @Test(expected = IllegalStateException::class)
    fun readAtAfterCloseThrowsIllegalStateException() {
        val engine = VaultCryptoEngine(FakeSoftwareKeyProvider())
        val cnvFile = File(tempFolder.root, "closed_reader.cnv").apply {
            writeBytes(engine.encryptBytes(deterministicBytes(1_024)))
        }
        val reader = engine.openRandomAccess(cnvFile)
        reader.close()
        reader.readAt(0L, ByteArray(16))
    }
}
