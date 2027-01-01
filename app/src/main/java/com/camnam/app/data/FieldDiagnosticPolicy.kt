package com.camnam.app.data

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable

/**
 * Severity tier for offline runtime diagnostics persisted by [FieldDiagnosticStore].
 */
@Serializable
enum class DiagnosticSeverity {
    FATAL,
    FGS_BLOCKED,
    ENGINE_ERROR,
}

/**
 * Compact, PII-free offline diagnostic record stored in private app storage.
 */
@Serializable
data class FieldDiagnosticEntry(
    val id: Long,
    val timestampEpochMs: Long,
    val severity: DiagnosticSeverity,
    val tag: String,
    val exceptionClass: String,
    val message: String,
    val stackSummary: String,
    val seen: Boolean = false,
)

/**
 * Root JSON envelope persisted to `filesDir/diagnostics/last_events.json`.
 */
@Serializable
data class FieldDiagnosticLog(
    val entries: List<FieldDiagnosticEntry> = emptyList(),
)

/**
 * Pure-Kotlin PII scrubber, stack summarizer, and offline report formatter for
 * [FieldDiagnosticStore] (zero `android.*` imports).
 */
object FieldDiagnosticPolicy {

    const val MAX_ENTRIES: Int = 10
    const val MAX_MESSAGE_CODE_POINTS: Int = 180
    const val MAX_STACK_FRAMES: Int = 6
    const val MAX_FRAME_CODE_POINTS: Int = 96
    const val MAX_TAG_CODE_POINTS: Int = 32
    const val MAX_CLASS_CODE_POINTS: Int = 64

    private const val APP_PACKAGE_MARKER = "com.camnam.app"
    private const val REDACTED_GPS = "[REDACTED_GPS]"
    private const val REDACTED_PATH = "[REDACTED_PATH]"
    private const val REDACTED_NUM = "[REDACTED_NUM]"

    // Matches decimal latitude/longitude pairs (e.g. "30.044420, 31.235712" or "-33.8688,151.2093").
    private val GPS_PAIR_REGEX = Regex(
        """(?<![0-9.])[-+]?(?:[0-8]?\d|90)\.\d{3,}\s*[,;/\s]\s*[-+]?(?:1[0-7]\d|180|0?\d{1,2})\.\d{3,}(?![0-9.])""",
    )

    // Matches absolute POSIX paths (e.g. "/storage/emulated/0/DCIM/a.jpg", "/data/user/0/com.camnam.app/files/x").
    private val POSIX_PATH_REGEX = Regex(
        """(?<=^|[\s'"(=:,\[])/(?:[A-Za-z0-9._-]+/)+[A-Za-z0-9._-]+""",
    )

    // Matches phone-like digit sequences containing >= 6 digits with optional leading '+' or separators.
    private val PHONE_LIKE_REGEX = Regex(
        """(?<!\w)(?:\+?|\(\s*)\d(?:[\s\-()]*\d){5,}(?!\w)""",
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val UTC_FORMATTER: DateTimeFormatter = DateTimeFormatter
        .ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US)
        .withZone(ZoneOffset.UTC)

    /**
     * Scrubs control characters, GPS coordinate pairs, external file paths, and phone-like digit
     * sequences (`>= 6` digits), then clamps by Unicode code points to [MAX_MESSAGE_CODE_POINTS].
     */
    fun sanitizeMessage(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val withoutControl = stripControlChars(raw)
        val noGps = GPS_PAIR_REGEX.replace(withoutControl, REDACTED_GPS)
        val noExternalPaths = POSIX_PATH_REGEX.replace(noGps) { match ->
            val path = match.value
            val pkgIndex = path.indexOf(APP_PACKAGE_MARKER)
            if (pkgIndex >= 0) {
                ".../${path.substring(pkgIndex)}"
            } else {
                REDACTED_PATH
            }
        }
        val noPhones = PHONE_LIKE_REGEX.replace(noExternalPaths, REDACTED_NUM)
        val collapsed = WHITESPACE_REGEX.replace(noPhones, " ").trim()
        return clampCodePoints(collapsed, MAX_MESSAGE_CODE_POINTS)
    }

    /**
     * Sanitizes a short diagnostic tag or exception class name.
     */
    fun sanitizeIdentifier(raw: String?, maxCodePoints: Int = MAX_TAG_CODE_POINTS): String {
        if (raw.isNullOrBlank()) return "UNKNOWN"
        val cleaned = WHITESPACE_REGEX.replace(stripControlChars(raw), " ").trim()
        if (cleaned.isEmpty()) return "UNKNOWN"
        return clampCodePoints(cleaned, maxCodePoints)
    }

    /**
     * Selects up to [MAX_STACK_FRAMES] concise frames, always keeping the top frame and
     * prioritizing `com.camnam.app.*` frames before filling remaining slots in order.
     */
    fun extractStackSummary(frames: List<String>): String {
        val cleaned = frames
            .map { frame ->
                val noControl = WHITESPACE_REGEX.replace(stripControlChars(frame), " ").trim()
                clampCodePoints(noControl, MAX_FRAME_CODE_POINTS)
            }
            .filter { it.isNotEmpty() }

        if (cleaned.isEmpty()) return ""

        val selected = LinkedHashSet<String>(MAX_STACK_FRAMES)
        selected.add(cleaned.first())

        for (frame in cleaned) {
            if (selected.size >= MAX_STACK_FRAMES) break
            if (frame.contains("$APP_PACKAGE_MARKER.")) {
                selected.add(frame)
            }
        }

        for (frame in cleaned) {
            if (selected.size >= MAX_STACK_FRAMES) break
            selected.add(frame)
        }

        return selected.joinToString(separator = "\n")
    }

    /**
     * Converts a [Throwable]'s stack trace into concise `Class.method(File:Line)` strings.
     */
    fun formatStackTraceFrames(throwable: Throwable): List<String> =
        throwable.stackTrace.map { element ->
            val file = element.fileName ?: "?"
            val line = if (element.lineNumber >= 0) ":${element.lineNumber}" else ""
            "${element.className}.${element.methodName}($file$line)"
        }

    /**
     * Formats an epoch timestamp as deterministic UTC text (`yyyy-MM-dd HH:mm:ss UTC`).
     */
    fun formatTimestampUtc(epochMs: Long): String =
        UTC_FORMATTER.format(Instant.ofEpochMilli(epochMs.coerceAtLeast(0L)))

    /**
     * Formats an offline plain-text diagnostics report suitable for local copy/paste.
     */
    fun formatShareableReport(
        entries: List<FieldDiagnosticEntry>,
        deviceSummary: String,
    ): String {
        val cleanDevice = sanitizeMessage(deviceSummary).ifBlank { "Unknown" }
        val sb = StringBuilder()
        sb.appendLine("CamNam Offline Diagnostics")
        sb.appendLine("Device: $cleanDevice")
        sb.appendLine("Events: ${entries.size}")
        if (entries.isEmpty()) {
            sb.appendLine()
            sb.append("No runtime errors recorded.")
            return sb.toString()
        }
        entries.forEachIndexed { index, entry ->
            sb.appendLine()
            sb.appendLine(
                "[${index + 1}] ${formatTimestampUtc(entry.timestampEpochMs)} | " +
                    "${entry.severity.name} | ${entry.tag}",
            )
            if (entry.message.isNotBlank()) {
                sb.appendLine("${entry.exceptionClass}: ${entry.message}")
            } else {
                sb.appendLine(entry.exceptionClass)
            }
            if (entry.stackSummary.isNotBlank()) {
                sb.appendLine(entry.stackSummary)
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * Clamps [text] to at most [maxCodePoints] Unicode code points without ever splitting
     * a UTF-16 surrogate pair.
     */
    internal fun clampCodePoints(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        val totalCodePoints = text.codePointCount(0, text.length)
        if (totalCodePoints <= maxCodePoints) return text
        val endIndex = text.offsetByCodePoints(0, maxCodePoints)
        return text.substring(0, endIndex)
    }

    private fun stripControlChars(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == '\n'.code || cp == '\r'.code || cp == '\t'.code -> sb.append(' ')
                Character.isISOControl(cp) -> Unit
                else -> sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }
}
