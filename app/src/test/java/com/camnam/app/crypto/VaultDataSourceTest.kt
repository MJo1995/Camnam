package com.camnam.app.crypto

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(UnstableApi::class)
class VaultDataSourceTest {

    @Test
    fun readsAcross64KbChunkBoundariesWithZeroTempFilesCreated() {
        val tempDir = Files.createTempDirectory("camnam_vds_cross").toFile()
        try {
            val crypto = VaultCryptoEngine(InMemoryVaultKeyProvider())
            val plainFile = File(tempDir, "source.bin")
            val cnvFile = File(tempDir, "video.cnv")

            // 3 full chunks + tail (~210 KB) to exercise chunk 0 -> 1 -> 2 boundary crossings.
            val payload = ByteArray(VaultStreamFormat.DEFAULT_CHUNK_SIZE * 3 + 12_345)
            SecureRandom().nextBytes(payload)
            plainFile.writeBytes(payload)
            crypto.encryptFile(plainFile, cnvFile)
            plainFile.delete()

            val filesBefore = tempDir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val dataSource = VaultDataSource(crypto)
            try {
                // Seek 500 bytes before the first 64 KB boundary and read 70 KB (crosses 2 chunk boundaries!).
                val startPos = VaultStreamFormat.DEFAULT_CHUNK_SIZE - 500L
                val readLen = VaultStreamFormat.DEFAULT_CHUNK_SIZE + 4_500
                val opened = dataSource.openFile(cnvFile, position = startPos, length = readLen.toLong())
                assertEquals(readLen.toLong(), opened)

                val actual = ByteArray(readLen)
                var cursor = 0
                while (cursor < readLen) {
                    val step = minOf(4_096, readLen - cursor)
                    val count = dataSource.read(actual, cursor, step)
                    assertTrue("Expected positive byte read", count > 0)
                    cursor += count
                }
                assertEquals(C.RESULT_END_OF_INPUT, dataSource.read(ByteArray(32), 0, 32))
                assertArrayEquals(
                    payload.copyOfRange(startPos.toInt(), startPos.toInt() + readLen),
                    actual,
                )
            } finally {
                dataSource.close()
            }

            // Verify zero plaintext temp files created on disk during random-access playback.
            val filesAfter = tempDir.listFiles()?.map { it.name }?.toSet().orEmpty()
            assertEquals(filesBefore, filesAfter)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun enforcesOutOfRangeExactEofAndBoundedPartialReads() {
        val tempDir = Files.createTempDirectory("camnam_vds_bounds").toFile()
        try {
            val crypto = VaultCryptoEngine(InMemoryVaultKeyProvider())
            val plainFile = File(tempDir, "small.bin")
            val cnvFile = File(tempDir, "small.cnv")
            val payload = ByteArray(10_000).also { SecureRandom().nextBytes(it) }
            plainFile.writeBytes(payload)
            crypto.encryptFile(plainFile, cnvFile)
            plainFile.delete()

            val ds = VaultDataSource(crypto)
            try {
                // 1. Out of range > totalLength throws ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                try {
                    ds.openFile(cnvFile, position = payload.size.toLong() + 1L)
                    fail("Expected DataSourceException for position > length")
                } catch (e: DataSourceException) {
                    assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
                }

                // 2. Negative position throws ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                try {
                    ds.openFile(cnvFile, position = -1L)
                    fail("Expected DataSourceException for negative position")
                } catch (e: DataSourceException) {
                    assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
                }

                // 3. Exact EOF position == totalLength opens with 0 remaining bytes
                assertEquals(0L, ds.openFile(cnvFile, position = payload.size.toLong()))
                assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(16), 0, 16))

                // 4. Reopen without explicit close closes prior reader cleanly and honors bounded length
                assertEquals(250L, ds.openFile(cnvFile, position = 1_000L, length = 250L))
                val partial = ByteArray(250)
                assertEquals(250, ds.read(partial, 0, 512))
                assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(16), 0, 16))
                assertArrayEquals(payload.copyOfRange(1_000, 1_250), partial)
            } finally {
                ds.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun wrapsCorruptOrTruncatedCnvHeaderInIoException() {
        val tempDir = Files.createTempDirectory("camnam_vds_corrupt").toFile()
        try {
            val crypto = VaultCryptoEngine(InMemoryVaultKeyProvider())
            val corruptFile = File(tempDir, "corrupt.cnv").apply {
                writeBytes("NOT_A_VALID_CNV001_FILE".encodeToByteArray())
            }
            val ds = VaultDataSource(crypto)
            try {
                ds.openFile(corruptFile)
                fail("Expected IOException for corrupt CNV header")
            } catch (_: IOException) {
                // Expected: Media3 requires IOException subclasses, never unchecked exceptions.
            } finally {
                ds.close()
            }
        } finally {
            tempDir.deleteRecursively()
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
}
