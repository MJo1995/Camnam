package com.camnam.app.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton

data class PinHashResult(
    val hashBase64: String,
    val saltBase64: String,
    val iterations: Int,
)

/**
 * Pure-Kotlin PBKDF2-HMAC-SHA256 PIN hasher (zero `android.*` dependencies).
 *
 * Enforces 210,000 iterations, a unique 16-byte random salt per hash, and
 * constant-time verification via [MessageDigest.isEqual].
 */
@Singleton
class PinHasher @Inject constructor() {

    private val secureRandom = SecureRandom()

    fun hash(
        pin: String,
        iterations: Int = DEFAULT_ITERATIONS,
    ): PinHashResult {
        val chars = pin.toCharArray()
        return try {
            hash(chars, iterations)
        } finally {
            Arrays.fill(chars, '\u0000')
        }
    }

    fun hash(
        pinChars: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
    ): PinHashResult {
        require(pinChars.isNotEmpty()) { "PIN must not be empty" }
        require(iterations >= MIN_ITERATIONS) { "Iterations must be >= $MIN_ITERATIONS" }

        val salt = ByteArray(SALT_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val derived = deriveKey(pinChars, salt, iterations)
        return try {
            val encoder = Base64.getEncoder()
            PinHashResult(
                hashBase64 = encoder.encodeToString(derived),
                saltBase64 = encoder.encodeToString(salt),
                iterations = iterations,
            )
        } finally {
            Arrays.fill(derived, 0)
        }
    }

    fun verify(
        candidatePin: String,
        expectedHashBase64: String,
        saltBase64: String,
        iterations: Int,
    ): Boolean {
        val chars = candidatePin.toCharArray()
        return try {
            verify(chars, expectedHashBase64, saltBase64, iterations)
        } finally {
            Arrays.fill(chars, '\u0000')
        }
    }

    fun verify(
        candidatePinChars: CharArray,
        expectedHashBase64: String,
        saltBase64: String,
        iterations: Int,
    ): Boolean {
        if (candidatePinChars.isEmpty() || expectedHashBase64.isBlank() || saltBase64.isBlank()) {
            return false
        }
        if (iterations < MIN_ITERATIONS) {
            return false
        }
        val decoder = Base64.getDecoder()
        val expectedHash = try {
            decoder.decode(expectedHashBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val salt = try {
            decoder.decode(saltBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (expectedHash.size != HASH_SIZE_BYTES || salt.size != SALT_SIZE_BYTES) {
            return false
        }

        val derived = deriveKey(candidatePinChars, salt, iterations)
        return try {
            MessageDigest.isEqual(derived, expectedHash)
        } finally {
            Arrays.fill(derived, 0)
            Arrays.fill(expectedHash, 0)
        }
    }

    /**
     * Constant-time string comparison via SHA-256 digest + [MessageDigest.isEqual]
     * so neither content nor length differences leak timing information.
     */
    fun constantTimeEquals(first: String, second: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val firstHash = digest.digest(first.toByteArray(Charsets.UTF_8))
        val secondHash = digest.digest(second.toByteArray(Charsets.UTF_8))
        return try {
            MessageDigest.isEqual(firstHash, secondHash)
        } finally {
            Arrays.fill(firstHash, 0)
            Arrays.fill(secondHash, 0)
        }
    }

    /**
     * Constant-time [CharArray] comparison avoiding immutable JVM `String` copies
     * of sensitive PIN material; zeroes encoded UTF-8 byte buffers and digests in `finally`.
     */
    fun constantTimeEquals(first: CharArray, second: CharArray): Boolean {
        val firstBytes = encodeCharsUtf8(first)
        val secondBytes = encodeCharsUtf8(second)
        val digest = MessageDigest.getInstance("SHA-256")
        val firstHash = digest.digest(firstBytes)
        val secondHash = digest.digest(secondBytes)
        return try {
            MessageDigest.isEqual(firstHash, secondHash)
        } finally {
            Arrays.fill(firstBytes, 0)
            Arrays.fill(secondBytes, 0)
            Arrays.fill(firstHash, 0)
            Arrays.fill(secondHash, 0)
        }
    }

    private fun encodeCharsUtf8(chars: CharArray): ByteArray {
        val encoded = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(chars))
        val bytes = ByteArray(encoded.remaining())
        encoded.get(bytes)
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), 0)
        }
        return bytes
    }

    private fun deriveKey(
        pinChars: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): ByteArray {
        val spec = PBEKeySpec(pinChars, salt, iterations, HASH_KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        const val DEFAULT_ITERATIONS = 210_000
        const val MIN_ITERATIONS = 100_000
        const val SALT_SIZE_BYTES = 16
        const val HASH_KEY_LENGTH_BITS = 256
        const val HASH_SIZE_BYTES = HASH_KEY_LENGTH_BITS / 8
    }
}
