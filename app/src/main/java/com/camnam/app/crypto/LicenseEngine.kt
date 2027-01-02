package com.camnam.app.crypto

import com.camnam.app.BuildConfig
import com.camnam.app.data.SecurityPreferencesRepo
import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class DeviceIdentitySeed(
    val packageName: String,
    val rawDeviceId: String,
)

/**
 * Pure-Kotlin boundary supplying package name and Android ID so [LicenseEngine]
 * remains 100% pure Kotlin with zero `android.*` imports.
 */
interface DeviceIdentityProvider {
    fun getDeviceIdentitySeed(): DeviceIdentitySeed
}

/**
 * Pure-Kotlin runtime defense-in-depth resolver for the embedded Ed25519 public key.
 * Decodes a 64-character hex string into 32 raw bytes and refuses the RFC 8032
 * development test key whenever [isDebugBuild] is `false`.
 */
object LicensePublicKeyResolver {
    const val ED25519_PUBLIC_KEY_BYTE_LENGTH = 32
    const val ED25519_PUBLIC_KEY_HEX_LENGTH = ED25519_PUBLIC_KEY_BYTE_LENGTH * 2
    const val DEV_ED25519_PUBLIC_KEY_HEX =
        "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"

    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    fun resolve(hex: String, isDebugBuild: Boolean): ByteArray {
        val normalized = hex.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) {
            throw IllegalStateException(
                "Ed25519 public key is blank. Configure CAMNAM_ED25519_PUBLIC_KEY_HEX for release builds.",
            )
        }
        if (!HEX_64_REGEX.matches(normalized)) {
            throw IllegalStateException(
                "Ed25519 public key must be exactly $ED25519_PUBLIC_KEY_HEX_LENGTH hex characters.",
            )
        }
        if (!isDebugBuild && normalized == DEV_ED25519_PUBLIC_KEY_HEX) {
            throw IllegalStateException(
                "Release build cannot use the RFC 8032 development Ed25519 public key.",
            )
        }
        return decodeHex32(normalized)
    }

    private fun decodeHex32(hex: String): ByteArray {
        val out = ByteArray(ED25519_PUBLIC_KEY_BYTE_LENGTH)
        for (i in 0 until ED25519_PUBLIC_KEY_BYTE_LENGTH) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

sealed interface LicenseVerificationResult {
    data class Valid(
        val deviceCode: String,
        val tierCode: String,
    ) : LicenseVerificationResult

    data class Invalid(val reason: String) : LicenseVerificationResult
}

sealed interface LicenseStatus {
    data class Licensed(
        val deviceCode: String,
        val tierCode: String,
    ) : LicenseStatus

    data class Unlicensed(val deviceCode: String) : LicenseStatus
}

/**
 * Pure-Kotlin offline Ed25519 license verification engine (zero `android.*` imports,
 * zero network calls).
 *
 * - Device Code: `SHA-256("CAMNAM_DEV_V1:<packageName>:<androidId>")`, first 10 bytes (80 bits)
 *   encoded in Crockford Base32 as `XXXX-XXXX-XXXX-XXXX`.
 * - Signed Payload: UTF-8 `"CAMNAM_LIC_V1|<deviceCode>|<tierCode>"`.
 * - Signature Verification: Tink [Ed25519Verify] over 64-byte raw Ed25519 signature.
 */
@Singleton
class LicenseEngine internal constructor(
    private val deviceIdentityProvider: DeviceIdentityProvider,
    private val securityPreferencesRepo: SecurityPreferencesRepo,
    publicKeyBytes: ByteArray,
) {
    @Inject
    constructor(
        deviceIdentityProvider: DeviceIdentityProvider,
        securityPreferencesRepo: SecurityPreferencesRepo,
    ) : this(
        deviceIdentityProvider = deviceIdentityProvider,
        securityPreferencesRepo = securityPreferencesRepo,
        publicKeyBytes = LicensePublicKeyResolver.resolve(
            hex = BuildConfig.ED25519_PUBLIC_KEY_HEX,
            isDebugBuild = BuildConfig.DEBUG,
        ),
    )

    private val verifier: Ed25519Verify = Ed25519Verify(publicKeyBytes.copyOf())

    fun currentDeviceCode(): String {
        val seed = deviceIdentityProvider.getDeviceIdentitySeed()
        return generateDeviceCode(seed.packageName, seed.rawDeviceId)
    }

    /**
     * Deterministically derives the 80-bit Crockford Base32 device code (`XXXX-XXXX-XXXX-XXXX`).
     */
    fun generateDeviceCode(packageName: String, rawDeviceId: String): String {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(rawDeviceId.isNotBlank()) { "rawDeviceId must not be blank" }
        val preimage = "$DEVICE_DOMAIN_PREFIX:$packageName:$rawDeviceId"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(preimage.toByteArray(Charsets.UTF_8))
        val raw10Bytes = digest.copyOfRange(0, DEVICE_CODE_BYTE_LENGTH)
        val encoded16 = encodeCrockfordBase32(raw10Bytes)
        return buildString(19) {
            append(encoded16, 0, 4).append('-')
            append(encoded16, 4, 8).append('-')
            append(encoded16, 8, 12).append('-')
            append(encoded16, 12, 16)
        }
    }

    /**
     * Builds the canonical UTF-8 payload signed by the publisher's offline Ed25519 private key.
     */
    fun buildLicensePayload(deviceCode: String, tierCode: String): ByteArray {
        val normalizedCode = normalizeDeviceCode(deviceCode)
        val normalizedTier = tierCode.trim().uppercase(Locale.ROOT)
        return "$LICENSE_PAYLOAD_PREFIX|$normalizedCode|$normalizedTier".toByteArray(Charsets.UTF_8)
    }

    /**
     * Verifies an offline activation signature (Base64Url, standard Base64, or Crockford Base32)
     * against [deviceCode] and [tierCode].
     */
    fun verifyActivation(
        deviceCode: String,
        tierCode: String,
        encodedSignature: String,
    ): LicenseVerificationResult {
        val normalizedCode = normalizeDeviceCode(deviceCode)
        if (!DEVICE_CODE_REGEX.matches(normalizedCode)) {
            return LicenseVerificationResult.Invalid("Malformed device code")
        }
        val normalizedTier = tierCode.trim().uppercase(Locale.ROOT)
        if (normalizedTier.isBlank() || normalizedTier.contains('|')) {
            return LicenseVerificationResult.Invalid("Invalid license tier")
        }
        val signatureBytes = decodeSignature(encodedSignature)
            ?: return LicenseVerificationResult.Invalid("Malformed activation signature encoding")
        if (signatureBytes.size != ED25519_SIGNATURE_LENGTH) {
            return LicenseVerificationResult.Invalid("Invalid Ed25519 signature length")
        }

        val payloadBytes = buildLicensePayload(normalizedCode, normalizedTier)
        return try {
            verifier.verify(signatureBytes, payloadBytes)
            LicenseVerificationResult.Valid(
                deviceCode = normalizedCode,
                tierCode = normalizedTier,
            )
        } catch (_: GeneralSecurityException) {
            LicenseVerificationResult.Invalid("Ed25519 signature verification failed")
        }
    }

    /**
     * Verifies [encodedSignature] for the current device and persists the verified license
     * token inside Tink-encrypted DataStore on success.
     */
    suspend fun activateForCurrentDevice(
        tierCode: String,
        encodedSignature: String,
    ): LicenseVerificationResult {
        val deviceCode = currentDeviceCode()
        val result = verifyActivation(deviceCode, tierCode, encodedSignature)
        if (result is LicenseVerificationResult.Valid) {
            val canonicalB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(decodeSignature(encodedSignature)!!)
            securityPreferencesRepo.saveLicense(
                deviceCode = result.deviceCode,
                signatureB64 = canonicalB64,
                verifiedTier = result.tierCode,
            )
        }
        return result
    }

    /**
     * Re-verifies the persisted license token offline on launch so tampered DataStore state
     * or copied files from another device never unlock paid tiers.
     */
    suspend fun verifyPersistedLicense(): LicenseStatus {
        val currentCode = currentDeviceCode()
        val prefs = securityPreferencesRepo.current()
        if (prefs.licenseSignatureB64.isBlank() || prefs.licenseVerifiedTier.isBlank()) {
            return LicenseStatus.Unlicensed(currentCode)
        }
        if (prefs.licenseDeviceCode.isNotBlank() &&
            normalizeDeviceCode(prefs.licenseDeviceCode) != normalizeDeviceCode(currentCode)
        ) {
            return LicenseStatus.Unlicensed(currentCode)
        }
        val result = verifyActivation(
            deviceCode = currentCode,
            tierCode = prefs.licenseVerifiedTier,
            encodedSignature = prefs.licenseSignatureB64,
        )
        return when (result) {
            is LicenseVerificationResult.Valid -> LicenseStatus.Licensed(
                deviceCode = result.deviceCode,
                tierCode = result.tierCode,
            )
            is LicenseVerificationResult.Invalid -> LicenseStatus.Unlicensed(currentCode)
        }
    }

    private fun normalizeDeviceCode(code: String): String =
        code.trim().uppercase(Locale.ROOT)

    companion object {
        const val DEVICE_DOMAIN_PREFIX = "CAMNAM_DEV_V1"
        const val LICENSE_PAYLOAD_PREFIX = "CAMNAM_LIC_V1"
        const val DEVICE_CODE_BYTE_LENGTH = 10 // 80 bits -> 16 Crockford Base32 chars
        const val ED25519_SIGNATURE_LENGTH = 64

        private const val CROCKFORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val DEVICE_CODE_REGEX = Regex(
            "^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$",
        )

        /**
         * Replaceable development Ed25519 public key (RFC 8032 test vector #1 public key).
         * Release builds reject this key at both Gradle packaging time and runtime via
         * [LicensePublicKeyResolver].
         */
        val REPLACEABLE_DEV_ED25519_PUBLIC_KEY: ByteArray = byteArrayOf(
            0xd7.toByte(), 0x5a, 0x98.toByte(), 0x01, 0x82.toByte(), 0xb1.toByte(), 0x0a, 0xb7.toByte(),
            0xd5.toByte(), 0x4b, 0xfe.toByte(), 0xd3.toByte(), 0xc9.toByte(), 0x64, 0x07, 0x3a,
            0x0e, 0xe1.toByte(), 0x72, 0xf3.toByte(), 0xda.toByte(), 0xa6.toByte(), 0x23, 0x25,
            0xaf.toByte(), 0x02, 0x1a, 0x68, 0xf7.toByte(), 0x07, 0x51, 0x1a,
        )

        /**
         * Encodes arbitrary bytes into uppercase Crockford Base32 without padding.
         */
        fun encodeCrockfordBase32(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val out = StringBuilder((bytes.size * 8 + 4) / 5)
            var buffer = 0
            var bitsLeft = 0
            for (b in bytes) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bitsLeft += 8
                while (bitsLeft >= 5) {
                    bitsLeft -= 5
                    out.append(CROCKFORD_ALPHABET[(buffer ushr bitsLeft) and 0x1F])
                }
            }
            if (bitsLeft > 0) {
                out.append(CROCKFORD_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
            }
            return out.toString()
        }

        /**
         * Decodes a Crockford Base32 string (ignoring dashes/spaces and handling Crockford
         * visually-similar aliases O->0, I/L->1) into exact [expectedBytes] bytes, or `null`.
         */
        fun decodeCrockfordBase32(encoded: String, expectedBytes: Int): ByteArray? {
            val cleaned = encoded.replace("-", "").replace(" ", "").trim().uppercase(Locale.ROOT)
            if (cleaned.isEmpty()) return null
            val out = ByteArray(expectedBytes)
            var outIndex = 0
            var buffer = 0
            var bitsLeft = 0
            for (ch in cleaned) {
                val mapped = when (ch) {
                    'O' -> '0'
                    'I', 'L' -> '1'
                    else -> ch
                }
                val value = CROCKFORD_ALPHABET.indexOf(mapped)
                if (value < 0) return null
                buffer = (buffer shl 5) or value
                bitsLeft += 5
                if (bitsLeft >= 8) {
                    bitsLeft -= 8
                    if (outIndex >= expectedBytes) return null
                    out[outIndex++] = ((buffer ushr bitsLeft) and 0xFF).toByte()
                }
            }
            if (outIndex != expectedBytes) return null
            // Any remaining trailing bits must be zero
            if (bitsLeft > 0 && (buffer and ((1 shl bitsLeft) - 1)) != 0) return null
            return out
        }

        internal fun decodeSignature(raw: String): ByteArray? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            // 1. Try Base64Url (unpadded or padded)
            tryDecodeBase64Url(trimmed)?.takeIf { it.size == ED25519_SIGNATURE_LENGTH }?.let { return it }

            // 2. Try Standard Base64
            tryDecodeStandardBase64(trimmed)?.takeIf { it.size == ED25519_SIGNATURE_LENGTH }?.let { return it }

            // 3. Try Crockford Base32 (103 chars for 64 bytes)
            return decodeCrockfordBase32(trimmed, ED25519_SIGNATURE_LENGTH)
        }

        private fun tryDecodeBase64Url(value: String): ByteArray? = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun tryDecodeStandardBase64(value: String): ByteArray? = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
