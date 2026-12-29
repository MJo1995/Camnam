package com.camnam.app.direct.sms

import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authenticated remote anti-theft SMS command hierarchy (`ARCHITECTURE.md §2.5`).
 */
sealed interface SmsCommand {
    data object Locate : SmsCommand
    data object Track : SmsCommand
    data object Alarm : SmsCommand
    data class Lock(val recoveryContact: String) : SmsCommand
    data object Call : SmsCommand
    data object Wipe : SmsCommand
    data object Status : SmsCommand
    data object Stop : SmsCommand
}

enum class SmsDropReason {
    BLANK_EXPECTED_PIN,
    BLANK_BODY,
    OVERSIZED_BODY,
    MALFORMED_SYNTAX,
    INVALID_PIN,
    UNKNOWN_COMMAND,
    UNEXPECTED_ARGUMENT,
}

sealed interface SmsParseResult {
    data class Authenticated(val command: SmsCommand) : SmsParseResult
    data class SilentDrop(val reason: SmsDropReason) : SmsParseResult
}

/**
 * Pure-Kotlin SMS anti-theft command parser and authenticator (zero `android.*` imports).
 *
 * Security invariants:
 * - Constant-time PIN authentication comparing SHA-256 digests via [MessageDigest.isEqual]
 *   to eliminate both byte-by-byte and length-oracle timing leaks.
 * - Case-insensitive English normalization via [Locale.ROOT] (safe under Turkish locale).
 * - Arabic normalization strips tashkeel/diacritics and unifies hamza forms, ta-marbuta, and alif-maqsura.
 * - Invisible BiDi directional marks/isolates are stripped before tokenizing.
 * - Silent drop on any malformed, unauthenticated, or unexpected-argument input (prevents probing and
 *   accidental `WIPE` execution).
 */
@Singleton
class SmsCommandParser @Inject constructor() {

    fun parse(
        rawBody: String?,
        expectedPin: String?,
    ): SmsParseResult {
        val cleanExpectedPin = stripInvisibleBidiAndControls(expectedPin.orEmpty()).trim()
        if (cleanExpectedPin.isEmpty()) {
            return SmsParseResult.SilentDrop(SmsDropReason.BLANK_EXPECTED_PIN)
        }

        if (rawBody == null) {
            return SmsParseResult.SilentDrop(SmsDropReason.BLANK_BODY)
        }
        if (rawBody.length > MAX_INPUT_LENGTH) {
            return SmsParseResult.SilentDrop(SmsDropReason.OVERSIZED_BODY)
        }

        val normalizedBody = normalizeInputText(rawBody).trim()
        if (normalizedBody.isEmpty()) {
            return SmsParseResult.SilentDrop(SmsDropReason.BLANK_BODY)
        }

        val tokens = normalizedBody.split(WHITESPACE_REGEX, limit = 3)
        if (tokens.size < 2) {
            return SmsParseResult.SilentDrop(SmsDropReason.MALFORMED_SYNTAX)
        }

        val providedPin = tokens[0]
        if (!verifyPinConstantTime(expectedPin = cleanExpectedPin, providedPin = providedPin)) {
            return SmsParseResult.SilentDrop(SmsDropReason.INVALID_PIN)
        }

        val rawCommandToken = tokens[1]
        val optionalRest = if (tokens.size >= 3) tokens[2] else ""
        val commandKey = normalizeCommandToken(rawCommandToken)

        val command = when (commandKey) {
            "LOCATE", "موقع", "الموقع", "موقعي" -> SmsCommand.Locate
            "TRACK", "تتبع", "التتبع" -> SmsCommand.Track
            "ALARM", "انذار", "الانذار", "صفاره", "الصفاره" -> SmsCommand.Alarm
            "LOCK", "قفل", "القفل", "اغلاق", "الاغلاق" -> {
                val recoveryContact = sanitizeOptionalArg(optionalRest)
                return SmsParseResult.Authenticated(SmsCommand.Lock(recoveryContact = recoveryContact))
            }
            "CALL", "اتصال", "الاتصال", "اتصل" -> SmsCommand.Call
            "WIPE", "مسح", "المسح", "محو", "المحو" -> SmsCommand.Wipe
            "STATUS", "حاله", "الحاله" -> SmsCommand.Status
            "STOP", "ايقاف", "الايقاف", "توقف", "التوقف" -> SmsCommand.Stop
            else -> return SmsParseResult.SilentDrop(SmsDropReason.UNKNOWN_COMMAND)
        }

        // Strict anti-accident guard: non-LOCK commands (especially WIPE) must have no trailing args.
        if (optionalRest.isNotBlank()) {
            return SmsParseResult.SilentDrop(SmsDropReason.UNEXPECTED_ARGUMENT)
        }

        return SmsParseResult.Authenticated(command)
    }

    private fun verifyPinConstantTime(
        expectedPin: String,
        providedPin: String,
    ): Boolean {
        val digest = MessageDigest.getInstance(SHA_256_ALGORITHM)
        val expectedHash = digest.digest(expectedPin.toByteArray(Charsets.UTF_8))
        val providedHash = digest.digest(providedPin.toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(expectedHash, providedHash)
    }

    private fun normalizeCommandToken(token: String): String {
        val stripped = token
            .trim()
            .replace(ARABIC_DIACRITICS_REGEX, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
        return stripped.uppercase(Locale.ROOT)
    }

    private fun sanitizeOptionalArg(rawArg: String): String {
        if (rawArg.isBlank()) return ""
        val collapsed = buildString(minOf(rawArg.length, MAX_RECOVERY_CONTACT_LENGTH)) {
            var lastWasSpace = false
            for (ch in rawArg) {
                if (isFormatChar(ch)) continue
                // Check whitespace BEFORE isISOControl() so \t, \n, \r, and NEL collapse to ' '.
                if (isAnyWhitespace(ch)) {
                    if (isNotEmpty() && !lastWasSpace) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else if (ch.isISOControl()) {
                    continue
                } else {
                    append(ch)
                    lastWasSpace = false
                }
            }
        }.trim()
        if (collapsed.length <= MAX_RECOVERY_CONTACT_LENGTH) {
            return collapsed
        }
        var end = MAX_RECOVERY_CONTACT_LENGTH
        if (end > 0 && Character.isHighSurrogate(collapsed[end - 1])) {
            end--
        }
        return collapsed.substring(0, end).trimEnd()
    }

    private fun normalizeInputText(input: String): String = buildString(input.length) {
        for (ch in input) {
            if (isFormatChar(ch)) continue
            if (isAnyWhitespace(ch)) {
                append(' ')
            } else if (ch.isISOControl()) {
                // Separate tokens rather than fusing around embedded control bytes (e.g. "947\u0000261").
                append(' ')
            } else {
                append(ch)
            }
        }
    }

    private fun stripInvisibleBidiAndControls(input: String): String = buildString(input.length) {
        for (ch in input) {
            if (isFormatChar(ch)) continue
            if (ch.isISOControl() && !isAnyWhitespace(ch)) continue
            append(ch)
        }
    }

    private fun isAnyWhitespace(ch: Char): Boolean =
        ch.isWhitespace() || ch == '\u0085'

    private fun isFormatChar(ch: Char): Boolean =
        Character.getType(ch) == Character.FORMAT.toInt()

    companion object {
        const val MAX_INPUT_LENGTH = 1_024
        const val MAX_RECOVERY_CONTACT_LENGTH = 120
        private const val SHA_256_ALGORITHM = "SHA-256"
        private val WHITESPACE_REGEX = Regex(" +")
        private val ARABIC_DIACRITICS_REGEX = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    }
}
