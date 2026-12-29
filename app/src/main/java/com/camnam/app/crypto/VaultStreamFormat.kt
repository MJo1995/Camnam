package com.camnam.app.crypto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.AEADBadTagException

/**
 * Pure-Kotlin binary framing specification for CamNam Vault `.cnv` (`CNV001`) files.
 *
 * Header layout (78 bytes total):
 * - `[0..5]`   Magic + Version: ASCII `"CNV001"` (6 bytes)
 * - `[6..17]`  KEK Wrap IV (12 bytes)
 * - `[18..65]` Wrapped 256-bit DEK + 128-bit GCM tag (48 bytes)
 * - `[66..73]` Per-file Stream Salt (8 bytes)
 * - `[74..77]` Plaintext chunk size in bytes, big-endian int32 (4 bytes; default 65,536)
 *
 * Per-chunk framing:
 * - Nonce (12 bytes): `streamSalt (8 bytes) || bigEndianUInt32(chunkIndex)`
 * - AAD (11 bytes):   `"CNV001" (6 bytes) || bigEndianUInt32(chunkIndex) || byte(isFinal ? 1 : 0)`
 * - Encrypted frame:  `ciphertext (<= chunkSize bytes) || GCM auth tag (16 bytes)`
 */
object VaultStreamFormat {

    val MAGIC_BYTES: ByteArray = "CNV001".encodeToByteArray()

    const val MAGIC_SIZE = 6
    const val KEK_WRAP_IV_SIZE = 12
    const val DEK_SIZE_BYTES = 32
    const val GCM_TAG_SIZE_BYTES = 16
    const val GCM_TAG_SIZE_BITS = 128
    const val WRAPPED_DEK_SIZE = DEK_SIZE_BYTES + GCM_TAG_SIZE_BYTES // 48 bytes
    const val STREAM_SALT_SIZE = 8
    const val CHUNK_SIZE_FIELD_SIZE = 4
    const val HEADER_SIZE =
        MAGIC_SIZE + KEK_WRAP_IV_SIZE + WRAPPED_DEK_SIZE + STREAM_SALT_SIZE + CHUNK_SIZE_FIELD_SIZE // 78 bytes

    const val DEFAULT_CHUNK_SIZE = 65_536 // 64 KB
    const val MIN_CHUNK_SIZE = 1_024
    const val MAX_CHUNK_SIZE = 1_048_576 // 1 MB safety upper bound
    const val NONCE_SIZE = 12
    const val AAD_SIZE = MAGIC_SIZE + 4 + 1 // 11 bytes

    data class Header(
        val kekWrapIv: ByteArray,
        val wrappedDekWithTag: ByteArray,
        val streamSalt: ByteArray,
        val chunkSize: Int,
    ) {
        init {
            require(kekWrapIv.size == KEK_WRAP_IV_SIZE) {
                "KEK wrap IV must be $KEK_WRAP_IV_SIZE bytes"
            }
            require(wrappedDekWithTag.size == WRAPPED_DEK_SIZE) {
                "Wrapped DEK must be $WRAPPED_DEK_SIZE bytes"
            }
            require(streamSalt.size == STREAM_SALT_SIZE) {
                "Stream salt must be $STREAM_SALT_SIZE bytes"
            }
            require(chunkSize in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
                "Chunk size out of range: $chunkSize"
            }
        }

        fun toBytes(): ByteArray {
            val buffer = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            buffer.put(MAGIC_BYTES)
            buffer.put(kekWrapIv)
            buffer.put(wrappedDekWithTag)
            buffer.put(streamSalt)
            buffer.putInt(chunkSize)
            return buffer.array()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Header) return false
            return kekWrapIv.contentEquals(other.kekWrapIv) &&
                wrappedDekWithTag.contentEquals(other.wrappedDekWithTag) &&
                streamSalt.contentEquals(other.streamSalt) &&
                chunkSize == other.chunkSize
        }

        override fun hashCode(): Int {
            var result = kekWrapIv.contentHashCode()
            result = 31 * result + wrappedDekWithTag.contentHashCode()
            result = 31 * result + streamSalt.contentHashCode()
            result = 31 * result + chunkSize
            return result
        }
    }

    fun parseHeader(headerBytes: ByteArray): Header {
        if (headerBytes.size < HEADER_SIZE) {
            throw AEADBadTagException("Truncated CNV001 header (${headerBytes.size} bytes)")
        }
        for (i in 0 until MAGIC_SIZE) {
            if (headerBytes[i] != MAGIC_BYTES[i]) {
                throw AEADBadTagException("Invalid CNV001 magic header")
            }
        }
        val buffer = ByteBuffer.wrap(headerBytes, MAGIC_SIZE, HEADER_SIZE - MAGIC_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
        val kekWrapIv = ByteArray(KEK_WRAP_IV_SIZE).also { buffer.get(it) }
        val wrappedDekWithTag = ByteArray(WRAPPED_DEK_SIZE).also { buffer.get(it) }
        val streamSalt = ByteArray(STREAM_SALT_SIZE).also { buffer.get(it) }
        val chunkSize = buffer.int
        if (chunkSize !in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
            throw AEADBadTagException("Invalid CNV001 chunk size: $chunkSize")
        }
        return Header(
            kekWrapIv = kekWrapIv,
            wrappedDekWithTag = wrappedDekWithTag,
            streamSalt = streamSalt,
            chunkSize = chunkSize,
        )
    }

    /**
     * Deterministic 12-byte chunk nonce: `streamSalt (8B) || bigEndianUInt32(chunkIndex)`.
     */
    fun buildChunkNonce(streamSalt: ByteArray, chunkIndex: Int): ByteArray {
        require(streamSalt.size == STREAM_SALT_SIZE) {
            "Stream salt must be $STREAM_SALT_SIZE bytes"
        }
        require(chunkIndex >= 0) { "Chunk index must be non-negative: $chunkIndex" }
        return ByteBuffer.allocate(NONCE_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(streamSalt)
            .putInt(chunkIndex)
            .array()
    }

    /**
     * Per-chunk AAD binding magic, chunk position, and finality to block reordering or truncation.
     */
    fun buildChunkAad(chunkIndex: Int, isFinalChunk: Boolean): ByteArray {
        require(chunkIndex >= 0) { "Chunk index must be non-negative: $chunkIndex" }
        return ByteBuffer.allocate(AAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC_BYTES)
            .putInt(chunkIndex)
            .put(if (isFinalChunk) 1.toByte() else 0.toByte())
            .array()
    }

    fun encryptedFrameSize(plaintextChunkSize: Int): Int =
        plaintextChunkSize + GCM_TAG_SIZE_BYTES

    data class LayoutMetrics(
        val totalChunks: Int,
        val plaintextLength: Long,
        val lastChunkEncryptedSize: Int,
    )

    /**
     * Computes exact chunk count and plaintext byte length from total `.cnv` file size.
     * Throws [AEADBadTagException] if the payload is truncated below a single GCM auth tag.
     */
    fun calculateLayout(fileSizeBytes: Long, chunkSize: Int): LayoutMetrics {
        val payloadBytes = fileSizeBytes - HEADER_SIZE
        if (payloadBytes < GCM_TAG_SIZE_BYTES) {
            throw AEADBadTagException("Truncated CNV001 payload ($payloadBytes bytes)")
        }
        val fullEncryptedFrame = encryptedFrameSize(chunkSize).toLong()
        val fullChunks = (payloadBytes - 1L) / fullEncryptedFrame
        val lastFrameSize = (payloadBytes - fullChunks * fullEncryptedFrame).toInt()
        if (lastFrameSize < GCM_TAG_SIZE_BYTES) {
            throw AEADBadTagException("Truncated final CNV001 chunk ($lastFrameSize bytes)")
        }
        val totalChunks = Math.toIntExact(fullChunks + 1L)
        val lastPlaintextSize = lastFrameSize - GCM_TAG_SIZE_BYTES
        val plaintextLength = fullChunks * chunkSize.toLong() + lastPlaintextSize.toLong()
        return LayoutMetrics(
            totalChunks = totalChunks,
            plaintextLength = plaintextLength,
            lastChunkEncryptedSize = lastFrameSize,
        )
    }
}
