package com.camnam.app.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure-Kotlin streaming AES-256-GCM encryption and random-access decryption engine
 * for CamNam `.cnv` (`CNV001`) vault files.
 *
 * Operates in O(1) heap memory (two 64 KB staging buffers) so multi-gigabyte 4K recordings
 * stream cleanly without temporary plaintext files on disk.
 */
@Singleton
class VaultCryptoEngine @Inject constructor(
    private val keyProvider: VaultKeyProvider,
) {
    private val secureRandom = SecureRandom()

    fun encryptBytes(
        plaintext: ByteArray,
        chunkSize: Int = VaultStreamFormat.DEFAULT_CHUNK_SIZE,
    ): ByteArray {
        val output = ByteArrayOutputStream(
            VaultStreamFormat.HEADER_SIZE + plaintext.size + VaultStreamFormat.GCM_TAG_SIZE_BYTES * 2,
        )
        encryptStream(ByteArrayInputStream(plaintext), output, chunkSize)
        return output.toByteArray()
    }

    fun decryptBytes(cnvBytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(
            (cnvBytes.size - VaultStreamFormat.HEADER_SIZE).coerceAtLeast(0),
        )
        decryptStream(ByteArrayInputStream(cnvBytes), output)
        return output.toByteArray()
    }

    /**
     * Encrypts [sourceFile] into [destCnvFile] via a sibling `.part` temp file and atomic rename.
     */
    fun encryptFile(
        sourceFile: File,
        destCnvFile: File,
        chunkSize: Int = VaultStreamFormat.DEFAULT_CHUNK_SIZE,
    ): Long {
        destCnvFile.parentFile?.mkdirs()
        val tempFile = File(destCnvFile.parentFile, "${destCnvFile.name}.part")
        var totalPlaintextBytes = 0L
        try {
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tempFile).use { output ->
                    totalPlaintextBytes = encryptStream(input, output, chunkSize)
                    output.fd.sync()
                }
            }
            if (!tempFile.renameTo(destCnvFile)) {
                FileInputStream(tempFile).use { input ->
                    FileOutputStream(destCnvFile).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }
                tempFile.delete()
            }
            return totalPlaintextBytes
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    /**
     * Streams plaintext from [input] into framed `CNV001` ciphertext written to [output].
     * Uses a 1-chunk lookahead buffer to authenticate `isFinalChunk` on every stream length.
     */
    fun encryptStream(
        input: InputStream,
        output: OutputStream,
        chunkSize: Int = VaultStreamFormat.DEFAULT_CHUNK_SIZE,
    ): Long {
        require(chunkSize in VaultStreamFormat.MIN_CHUNK_SIZE..VaultStreamFormat.MAX_CHUNK_SIZE) {
            "Chunk size out of range: $chunkSize"
        }

        val dek = ByteArray(VaultStreamFormat.DEK_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val streamSalt = ByteArray(VaultStreamFormat.STREAM_SALT_SIZE).also { secureRandom.nextBytes(it) }
        val currentBuf = ByteArray(chunkSize)
        val nextBuf = ByteArray(chunkSize)

        try {
            val wrapped = keyProvider.wrapDek(dek)
            val header = VaultStreamFormat.Header(
                kekWrapIv = wrapped.iv,
                wrappedDekWithTag = wrapped.ciphertextWithTag,
                streamSalt = streamSalt,
                chunkSize = chunkSize,
            )
            output.write(header.toBytes())

            val dekSpec = SecretKeySpec(dek, AES_ALGORITHM)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)

            var activeBuf = currentBuf
            var lookaheadBuf = nextBuf
            var activeLen = readChunkFully(input, activeBuf, chunkSize)

            if (activeLen == 0) {
                // Authenticate empty payload as a single final chunk (16-byte tag only).
                val emptyFrame = encryptSingleChunk(
                    cipher = cipher,
                    dekSpec = dekSpec,
                    streamSalt = streamSalt,
                    chunkIndex = 0,
                    isFinalChunk = true,
                    plaintext = activeBuf,
                    length = 0,
                )
                output.write(emptyFrame)
                output.flush()
                return 0L
            }

            var chunkIndex = 0
            var totalPlaintext = 0L

            while (true) {
                val nextLen = if (activeLen == chunkSize) {
                    readChunkFully(input, lookaheadBuf, chunkSize)
                } else {
                    0
                }
                val isFinal = nextLen == 0

                val encryptedFrame = encryptSingleChunk(
                    cipher = cipher,
                    dekSpec = dekSpec,
                    streamSalt = streamSalt,
                    chunkIndex = chunkIndex,
                    isFinalChunk = isFinal,
                    plaintext = activeBuf,
                    length = activeLen,
                )
                output.write(encryptedFrame)
                totalPlaintext += activeLen

                if (isFinal) break

                val swap = activeBuf
                activeBuf = lookaheadBuf
                lookaheadBuf = swap
                activeLen = nextLen
                chunkIndex++
            }

            output.flush()
            return totalPlaintext
        } finally {
            Arrays.fill(dek, 0)
            Arrays.fill(currentBuf, 0)
            Arrays.fill(nextBuf, 0)
        }
    }

    /**
     * Streams and verifies an entire `CNV001` input stream into [output].
     * Throws [AEADBadTagException] on tampered ciphertext, reordered chunks, or truncation.
     */
    fun decryptStream(input: InputStream, output: OutputStream): Long {
        val headerBytes = ByteArray(VaultStreamFormat.HEADER_SIZE)
        val headerRead = readChunkFully(input, headerBytes, VaultStreamFormat.HEADER_SIZE)
        if (headerRead < VaultStreamFormat.HEADER_SIZE) {
            throw AEADBadTagException("Truncated CNV001 header ($headerRead bytes)")
        }
        val header = VaultStreamFormat.parseHeader(headerBytes)
        val dek = keyProvider.unwrapDek(header.kekWrapIv, header.wrappedDekWithTag)

        val encryptedFrameSize = VaultStreamFormat.encryptedFrameSize(header.chunkSize)
        val currentBuf = ByteArray(encryptedFrameSize)
        val nextBuf = ByteArray(encryptedFrameSize)

        try {
            val dekSpec = SecretKeySpec(dek, AES_ALGORITHM)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)

            var activeBuf = currentBuf
            var lookaheadBuf = nextBuf
            var activeLen = readChunkFully(input, activeBuf, encryptedFrameSize)
            if (activeLen < VaultStreamFormat.GCM_TAG_SIZE_BYTES) {
                throw AEADBadTagException("Truncated CNV001 payload ($activeLen bytes)")
            }

            var chunkIndex = 0
            var totalPlaintext = 0L

            while (true) {
                val nextLen = if (activeLen == encryptedFrameSize) {
                    readChunkFully(input, lookaheadBuf, encryptedFrameSize)
                } else {
                    0
                }
                val isFinal = nextLen == 0

                val plaintext = decryptSingleChunk(
                    cipher = cipher,
                    dekSpec = dekSpec,
                    streamSalt = header.streamSalt,
                    chunkIndex = chunkIndex,
                    isFinalChunk = isFinal,
                    ciphertextWithTag = activeBuf,
                    length = activeLen,
                )
                if (plaintext.isNotEmpty()) {
                    output.write(plaintext)
                    totalPlaintext += plaintext.size
                }
                Arrays.fill(plaintext, 0)

                if (isFinal) break
                if (nextLen < VaultStreamFormat.GCM_TAG_SIZE_BYTES) {
                    throw AEADBadTagException("Truncated final CNV001 chunk ($nextLen bytes)")
                }

                val swap = activeBuf
                activeBuf = lookaheadBuf
                lookaheadBuf = swap
                activeLen = nextLen
                chunkIndex++
            }

            output.flush()
            return totalPlaintext
        } finally {
            Arrays.fill(dek, 0)
            Arrays.fill(currentBuf, 0)
            Arrays.fill(nextBuf, 0)
        }
    }

    fun decryptFile(cnvFile: File, output: OutputStream): Long =
        FileInputStream(cnvFile).use { input -> decryptStream(input, output) }

    /**
     * Opens a seekable random-access reader for Media3 playback (`VaultDataSource`)
     * without ever decrypting the full file or creating temp files on disk.
     */
    fun openRandomAccess(cnvFile: File): VaultRandomAccessReader =
        VaultRandomAccessReader(cnvFile, keyProvider)

    /**
     * Convenience helper that decrypts an arbitrary plaintext byte slice `[offset, offset + length)`
     * directly from [cnvFile] by seeking to only the intersecting 64 KB chunks.
     */
    fun decryptSlice(cnvFile: File, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "Offset must be non-negative: $offset" }
        require(length >= 0) { "Length must be non-negative: $length" }
        if (length == 0) return ByteArray(0)
        return openRandomAccess(cnvFile).use { reader ->
            val available = (reader.plaintextLength - offset).coerceAtLeast(0L)
            val targetLen = minOf(length.toLong(), available).toInt()
            if (targetLen == 0) return ByteArray(0)
            val result = ByteArray(targetLen)
            var totalRead = 0
            while (totalRead < targetLen) {
                val read = reader.readAt(
                    plaintextOffset = offset + totalRead,
                    destination = result,
                    destOffset = totalRead,
                    length = targetLen - totalRead,
                )
                if (read <= 0) break
                totalRead += read
            }
            if (totalRead == targetLen) result else result.copyOf(totalRead)
        }
    }

    companion object {
        internal const val AES_ALGORITHM = "AES"
        internal const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

        internal fun encryptSingleChunk(
            cipher: Cipher,
            dekSpec: SecretKeySpec,
            streamSalt: ByteArray,
            chunkIndex: Int,
            isFinalChunk: Boolean,
            plaintext: ByteArray,
            length: Int,
        ): ByteArray {
            val nonce = VaultStreamFormat.buildChunkNonce(streamSalt, chunkIndex)
            val aad = VaultStreamFormat.buildChunkAad(chunkIndex, isFinalChunk)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                dekSpec,
                GCMParameterSpec(VaultStreamFormat.GCM_TAG_SIZE_BITS, nonce),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(plaintext, 0, length)
        }

        internal fun decryptSingleChunk(
            cipher: Cipher,
            dekSpec: SecretKeySpec,
            streamSalt: ByteArray,
            chunkIndex: Int,
            isFinalChunk: Boolean,
            ciphertextWithTag: ByteArray,
            length: Int,
        ): ByteArray {
            val nonce = VaultStreamFormat.buildChunkNonce(streamSalt, chunkIndex)
            val aad = VaultStreamFormat.buildChunkAad(chunkIndex, isFinalChunk)
            cipher.init(
                Cipher.DECRYPT_MODE,
                dekSpec,
                GCMParameterSpec(VaultStreamFormat.GCM_TAG_SIZE_BITS, nonce),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertextWithTag, 0, length)
        }

        private fun readChunkFully(input: InputStream, buffer: ByteArray, maxBytes: Int): Int {
            var total = 0
            while (total < maxBytes) {
                val count = input.read(buffer, total, maxBytes - total)
                if (count < 0) break
                total += count
            }
            return total
        }
    }
}

/**
 * Random-access chunked decryptor for `.cnv` files, keeping only a single 64 KB decrypted chunk
 * in RAM at any instant.
 */
class VaultRandomAccessReader internal constructor(
    cnvFile: File,
    keyProvider: VaultKeyProvider,
) : Closeable {

    private val raf = RandomAccessFile(cnvFile, "r")
    private val header: VaultStreamFormat.Header
    private val layout: VaultStreamFormat.LayoutMetrics
    private val dek: ByteArray
    private val dekSpec: SecretKeySpec
    private val cipher = Cipher.getInstance(VaultCryptoEngine.AES_GCM_TRANSFORMATION)
    private val encryptedFrameSize: Int

    private var cachedChunkIndex: Int = -1
    private var cachedChunkPlaintext: ByteArray? = null
    private var closed: Boolean = false

    val plaintextLength: Long
    val chunkSize: Int
    val totalChunks: Int

    init {
        var success = false
        try {
            val headerBytes = ByteArray(VaultStreamFormat.HEADER_SIZE)
            if (raf.length() < VaultStreamFormat.HEADER_SIZE) {
                throw AEADBadTagException("Truncated CNV001 header (${raf.length()} bytes)")
            }
            raf.readFully(headerBytes)
            header = VaultStreamFormat.parseHeader(headerBytes)
            layout = VaultStreamFormat.calculateLayout(raf.length(), header.chunkSize)
            dek = keyProvider.unwrapDek(header.kekWrapIv, header.wrappedDekWithTag)
            dekSpec = SecretKeySpec(dek, VaultCryptoEngine.AES_ALGORITHM)
            encryptedFrameSize = VaultStreamFormat.encryptedFrameSize(header.chunkSize)
            plaintextLength = layout.plaintextLength
            chunkSize = header.chunkSize
            totalChunks = layout.totalChunks
            if (plaintextLength == 0L) {
                // Authenticate empty payload tag eagerly so tampered 0-byte files cannot pass open.
                loadChunk(0)
            }
            success = true
        } finally {
            if (!success) {
                raf.close()
            }
        }
    }

    /**
     * Reads up to [length] plaintext bytes starting at [plaintextOffset] into [destination].
     * Returns `-1` when [plaintextOffset] is at or beyond [plaintextLength].
     */
    @Synchronized
    fun readAt(
        plaintextOffset: Long,
        destination: ByteArray,
        destOffset: Int = 0,
        length: Int = destination.size - destOffset,
    ): Int {
        check(!closed) { "VaultRandomAccessReader is already closed" }
        require(plaintextOffset >= 0) { "Negative offset: $plaintextOffset" }
        require(length >= 0) { "Negative length: $length" }
        if (length == 0) return 0
        if (plaintextOffset >= plaintextLength) return -1

        val bytesToRead = minOf(length.toLong(), plaintextLength - plaintextOffset).toInt()
        var remaining = bytesToRead
        var currentPos = plaintextOffset
        var outCursor = destOffset

        while (remaining > 0) {
            val chunkIndex = Math.toIntExact(currentPos / chunkSize)
            val offsetInChunk = (currentPos % chunkSize).toInt()
            val chunkPlaintext = loadChunk(chunkIndex)
            val copyCount = minOf(remaining, chunkPlaintext.size - offsetInChunk)
            System.arraycopy(chunkPlaintext, offsetInChunk, destination, outCursor, copyCount)
            currentPos += copyCount
            outCursor += copyCount
            remaining -= copyCount
        }

        return bytesToRead
    }

    private fun loadChunk(chunkIndex: Int): ByteArray {
        if (chunkIndex == cachedChunkIndex) {
            cachedChunkPlaintext?.let { return it }
        }
        val isFinalChunk = chunkIndex == totalChunks - 1
        val frameLength = if (isFinalChunk) layout.lastChunkEncryptedSize else encryptedFrameSize
        val fileOffset = VaultStreamFormat.HEADER_SIZE.toLong() +
            chunkIndex.toLong() * encryptedFrameSize.toLong()

        val encryptedFrame = ByteArray(frameLength)
        raf.seek(fileOffset)
        raf.readFully(encryptedFrame)

        val plaintext = VaultCryptoEngine.decryptSingleChunk(
            cipher = cipher,
            dekSpec = dekSpec,
            streamSalt = header.streamSalt,
            chunkIndex = chunkIndex,
            isFinalChunk = isFinalChunk,
            ciphertextWithTag = encryptedFrame,
            length = frameLength,
        )

        cachedChunkPlaintext?.let { Arrays.fill(it, 0) }
        cachedChunkIndex = chunkIndex
        cachedChunkPlaintext = plaintext
        return plaintext
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        cachedChunkPlaintext?.let { Arrays.fill(it, 0) }
        cachedChunkPlaintext = null
        cachedChunkIndex = -1
        Arrays.fill(dek, 0)
        raf.close()
    }
}
