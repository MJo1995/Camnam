package com.camnam.app.ui.onboarding

import java.util.Locale

/**
 * Result of normalizing user-entered offline activation input for [com.camnam.app.crypto.LicenseEngine].
 */
data class ParsedActivationInput(
    val tierCode: String,
    val encodedSignature: String,
)

/**
 * Pure-Kotlin parser for offline Ed25519 activation codes (zero `android.*` imports).
 *
 * Accepts either a bare signature (`<sig>`) defaulting to [DEFAULT_LICENSE_TIER], or an explicit
 * tier prefix (`PRO:<sig>` or `PRO|<sig>`). Strips ASCII/Unicode whitespace and BiDi/zero-width
 * copy-paste artifacts while preserving exact signature character case so case-sensitive
 * Base64Url and standard Base64 signatures validate cleanly alongside case-insensitive
 * Crockford Base32 signatures.
 */
object ActivationCodeParser {
    const val DEFAULT_LICENSE_TIER = "PRO"

    // Strip ASCII/Unicode whitespace plus zero-width/BiDi control markers inserted by chat/clipboard apps.
    private val STRIP_ARTIFACTS_REGEX = Regex("[\\s\\u00A0\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF]+")
    private val TIER_PREFIX_REGEX = Regex("^[A-Za-z0-9_]{1,24}$")

    fun parse(rawInput: String): ParsedActivationInput? {
        val compact = rawInput.replace(STRIP_ARTIFACTS_REGEX, "")
        if (compact.isEmpty()) return null

        val colonIndex = compact.indexOf(':')
        val pipeIndex = compact.indexOf('|')
        val separatorIndex = when {
            colonIndex > 0 && pipeIndex > 0 -> minOf(colonIndex, pipeIndex)
            colonIndex > 0 -> colonIndex
            pipeIndex > 0 -> pipeIndex
            else -> -1
        }

        if (separatorIndex > 0) {
            val prefix = compact.substring(0, separatorIndex)
            val remainder = compact.substring(separatorIndex + 1)
            if (TIER_PREFIX_REGEX.matches(prefix)) {
                if (remainder.isEmpty()) return null
                return ParsedActivationInput(
                    tierCode = prefix.uppercase(Locale.ROOT),
                    encodedSignature = remainder,
                )
            }
        }

        return ParsedActivationInput(
            tierCode = DEFAULT_LICENSE_TIER,
            encodedSignature = compact,
        )
    }
}
