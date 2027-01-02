package com.camnam.app.direct.sms

import com.camnam.app.engine.location.LocationOutcome
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Pure-Kotlin formatted Zero-URL 2-SMS payload (`ARCHITECTURE.md §2.5`).
 * - [alertBody]: single-segment alert (`<= 150` pure GSM-7 EN or `<= 70` UCS-2 AR).
 * - [locationBody]: optional single-segment raw coordinates or Cell Tower tuple (`<= 70` chars).
 */
data class FormattedSmsPair(
    val alertBody: String,
    val locationBody: String?,
)

enum class AlertKind {
    SOS,
    LOCATE,
    TRACK,
    INTRUDER,
    SIM_CHANGE,
    LOW_BATTERY,
}

/**
 * Pure-Kotlin Zero-URL 2-SMS single-segment formatter (zero `android.*` imports).
 *
 * Guarantees:
 * - Zero `http://`, `https://`, `ftp://`, or `www.` URLs in any outbound SMS.
 * - English alert SMS #1 is strictly pure 1-septet GSM-7 basic (`<= 150` chars) with zero
 *   UCS-2 trigger characters (`±`, curly quotes, em-dashes, emojis, etc.).
 * - Arabic alert SMS #1 is strictly `<= 70` UTF-16 code units with surrogate emojis stripped.
 * - Location SMS #2 is strictly `<= 70` pure GSM-7 basic characters (`LAT, LNG (Acc Xm)` or
 *   `CELL <radio> MCC:... MNC:... LAC:... CID:...`).
 */
@Singleton
class SmsMessageFormatter @Inject constructor() {

    fun formatLocationAlert(
        kind: AlertKind,
        location: LocationOutcome,
        batteryPct: Int,
        arabic: Boolean,
        failedAttempts: Int = 0,
        detail: String = "",
    ): FormattedSmsPair {
        val safeBattery = batteryPct.coerceIn(0, 100)
        val safeAttempts = failedAttempts.coerceIn(0, 999)
        val locationPayload = formatLocationPayload(location)
        val locNoteEn = if (locationPayload != null) "Loc in next SMS." else "Loc unavailable."
        val locNoteAr = if (locationPayload != null) "الموقع بالرسالة التالية" else "الموقع غير متاح"

        val alertBody = if (arabic) {
            val cleanDetail = sanitizeArabic(detail, MAX_DETAIL_AR_CHARS)
            val base = when (kind) {
                AlertKind.SOS -> "طوارئ! بطارية $safeBattery%. $locNoteAr"
                AlertKind.LOCATE -> "تحديد موقع. بطارية $safeBattery%. $locNoteAr"
                AlertKind.TRACK -> "تتبع نشط. بطارية $safeBattery%. $locNoteAr"
                AlertKind.INTRUDER -> "محاولة فتح فاشلة ($safeAttempts). بطارية $safeBattery%. $locNoteAr"
                AlertKind.SIM_CHANGE -> "تنبيه تغيير شريحة. بطارية $safeBattery%. $locNoteAr"
                AlertKind.LOW_BATTERY -> "بطارية منخفضة $safeBattery%. $locNoteAr"
            }
            val combined = if (cleanDetail.isNotEmpty() && kind == AlertKind.SIM_CHANGE) {
                "$base $cleanDetail"
            } else {
                base
            }
            sanitizeArabic(combined, MAX_AR_ALERT_CHARS)
        } else {
            val cleanDetail = sanitizeToGsm7(detail, MAX_DETAIL_EN_CHARS)
            val base = when (kind) {
                AlertKind.SOS -> "SOS ALERT: Emergency triggered. Battery $safeBattery%. $locNoteEn"
                AlertKind.LOCATE -> "LOCATE: Device status OK. Battery $safeBattery%. $locNoteEn"
                AlertKind.TRACK -> "TRACK: Periodic update active. Battery $safeBattery%. $locNoteEn"
                AlertKind.INTRUDER ->
                    "INTRUDER: $safeAttempts failed unlock attempts. Battery $safeBattery%. $locNoteEn"
                AlertKind.SIM_CHANGE -> {
                    val safeDetail = sanitizeToGsm7(cleanDetail, MAX_DETAIL_EN_CHARS)
                    val suffix = if (safeDetail.isNotEmpty()) " ($safeDetail)" else ""
                    "SIM ALERT: SIM changed$suffix. Battery $safeBattery%. $locNoteEn"
                }
                AlertKind.LOW_BATTERY -> "LOW BATTERY: $safeBattery% remaining. $locNoteEn"
            }
            sanitizeToGsm7(base, MAX_EN_ALERT_CHARS)
        }

        return FormattedSmsPair(
            alertBody = alertBody,
            locationBody = locationPayload,
        )
    }

    /**
     * Formats immediate SMS #1 alert before GNSS completes so emergency recipients are notified
     * right away while accuracy-first acquisition finishes for SMS #2 (`ISS-07`).
     */
    fun formatImmediateAlertOnly(
        kind: AlertKind,
        batteryPct: Int,
        arabic: Boolean,
        failedAttempts: Int = 0,
        detail: String = "",
    ): String {
        val safeBattery = batteryPct.coerceIn(0, 100)
        val safeAttempts = failedAttempts.coerceIn(0, 999)
        return if (arabic) {
            val cleanDetail = sanitizeArabic(detail, MAX_DETAIL_AR_CHARS)
            val base = when (kind) {
                AlertKind.SOS -> "طوارئ! بطارية $safeBattery%. الموقع بالرسالة التالية"
                AlertKind.LOCATE -> "تحديد موقع. بطارية $safeBattery%. الموقع بالرسالة التالية"
                AlertKind.TRACK -> "تتبع نشط. بطارية $safeBattery%. الموقع بالرسالة التالية"
                AlertKind.INTRUDER -> "محاولة فتح فاشلة ($safeAttempts). بطارية $safeBattery%. الموقع بالرسالة التالية"
                AlertKind.SIM_CHANGE -> "تنبيه تغيير شريحة. بطارية $safeBattery%. الموقع بالرسالة التالية"
                AlertKind.LOW_BATTERY -> "بطارية منخفضة $safeBattery%. الموقع بالرسالة التالية"
            }
            val combined = if (cleanDetail.isNotEmpty() && kind == AlertKind.SIM_CHANGE) {
                "$base $cleanDetail"
            } else {
                base
            }
            sanitizeArabic(combined, MAX_AR_ALERT_CHARS)
        } else {
            val cleanDetail = sanitizeToGsm7(detail, MAX_DETAIL_EN_CHARS)
            val base = when (kind) {
                AlertKind.SOS -> "SOS ALERT: Emergency triggered. Battery $safeBattery%. Loc in next SMS."
                AlertKind.LOCATE -> "LOCATE: Device status OK. Battery $safeBattery%. Loc in next SMS."
                AlertKind.TRACK -> "TRACK: Periodic update active. Battery $safeBattery%. Loc in next SMS."
                AlertKind.INTRUDER ->
                    "INTRUDER: $safeAttempts failed unlock attempts. Battery $safeBattery%. Loc in next SMS."
                AlertKind.SIM_CHANGE -> {
                    val safeDetail = sanitizeToGsm7(cleanDetail, MAX_DETAIL_EN_CHARS)
                    val suffix = if (safeDetail.isNotEmpty()) " ($safeDetail)" else ""
                    "SIM ALERT: SIM changed$suffix. Battery $safeBattery%. Loc in next SMS."
                }
                AlertKind.LOW_BATTERY -> "LOW BATTERY: $safeBattery% remaining. Loc in next SMS."
            }
            sanitizeToGsm7(base, MAX_EN_ALERT_CHARS)
        }
    }

    fun formatLocationUnavailableFollowUp(arabic: Boolean): String = if (arabic) {
        sanitizeArabic("الموقع غير متاح حالياً (GPS/برج الاتصال).", MAX_AR_ALERT_CHARS)
    } else {
        sanitizeToGsm7("Location unavailable (no GPS or cell fix).", MAX_LOCATION_SMS_CHARS)
    }

    fun formatLocationPayload(outcome: LocationOutcome): String? = when (outcome) {
        is LocationOutcome.Coordinates -> {
            if (!outcome.latitude.isFinite() ||
                !outcome.longitude.isFinite() ||
                outcome.latitude !in -90.0..90.0 ||
                outcome.longitude !in -180.0..180.0
            ) {
                null
            } else {
                val lat = if (outcome.latitude == 0.0) 0.0 else outcome.latitude
                val lng = if (outcome.longitude == 0.0) 0.0 else outcome.longitude
                val hasAcc = outcome.accuracyMeters.isFinite() && outcome.accuracyMeters >= 0f
                val accuracyMeters = if (hasAcc) {
                    outcome.accuracyMeters.roundToInt().coerceAtMost(MAX_ACCURACY_METERS)
                } else {
                    -1
                }
                val isLowConfidence = hasAcc && outcome.accuracyMeters >
                    com.camnam.app.engine.location.FixQualityScorer.LOW_CONFIDENCE_ACCURACY_METERS
                val suffix = buildString {
                    val parts = mutableListOf<String>()
                    if (hasAcc) parts += "Acc ${accuracyMeters}m"
                    if (outcome.isLastKnownFallback) {
                        val ageMin = (outcome.ageMs.coerceAtLeast(0L) / 60_000L)
                        parts += if (ageMin <= 0L) "Last <1m" else "Last ${ageMin}m"
                    } else if (isLowConfidence) {
                        parts += "Low"
                    }
                    if (parts.isNotEmpty()) {
                        append(" (")
                        append(parts.joinToString(", "))
                        append(")")
                    }
                }
                val formatted = String.format(Locale.US, "%.6f, %.6f%s", lat, lng, suffix)
                sanitizeToGsm7(formatted, MAX_LOCATION_SMS_CHARS)
            }
        }

        is LocationOutcome.CellTowerFallback -> {
            if (outcome.lacOrTac < 0L || outcome.cellId < 0L) {
                null
            } else {
                val radio = sanitizeAlphaNumToken(outcome.radioType, maxLen = 8)
                    .uppercase(Locale.ROOT)
                    .ifEmpty { "CELL" }
                val mcc = sanitizeDigitsToken(outcome.mcc, maxLen = 6)
                val mnc = sanitizeDigitsToken(outcome.mnc, maxLen = 6)
                if (mcc.isEmpty() || mnc.isEmpty()) {
                    null
                } else {
                    // Matches LocationOutcome.CellTowerFallback.toSmsPayload() contract.
                    val areaLabel = if (radio == "NR" || radio == "LTE") "TAC" else "LAC"
                    val verbose = "CELL $radio MCC:$mcc MNC:$mnc $areaLabel:${outcome.lacOrTac} CID:${outcome.cellId}"
                    val compact = "$radio $mcc-$mnc $areaLabel:${outcome.lacOrTac} CID:${outcome.cellId}"
                    when {
                        verbose.length <= MAX_LOCATION_SMS_CHARS -> sanitizeToGsm7(verbose, MAX_LOCATION_SMS_CHARS)
                        compact.length <= MAX_LOCATION_SMS_CHARS -> sanitizeToGsm7(compact, MAX_LOCATION_SMS_CHARS)
                        else -> null // Never silently truncate CID digits to a wrong tower.
                    }
                }
            }
        }

        is LocationOutcome.Unavailable -> null
    }

    fun formatSafeStopReassurance(arabic: Boolean): String = if (arabic) {
        sanitizeArabic("تأكيد أمان: تم إيقاف حالة الطوارئ وأنا بخير.", MAX_AR_ALERT_CHARS)
    } else {
        sanitizeToGsm7("SAFE STOP: Emergency cancelled. I am safe now.", MAX_EN_ALERT_CHARS)
    }

    fun formatSafeChargingReassurance(
        batteryPct: Int,
        arabic: Boolean,
    ): String {
        val safeBattery = batteryPct.coerceIn(0, 100)
        return if (arabic) {
            sanitizeArabic("تطمين: الجهاز على الشاحن الآن. البطارية $safeBattery%.", MAX_AR_ALERT_CHARS)
        } else {
            sanitizeToGsm7("CHARGING: Device plugged in safely. Battery $safeBattery%.", MAX_EN_ALERT_CHARS)
        }
    }

    fun formatStatusReply(
        batteryPct: Int,
        activeMode: String,
        gpsEnabled: Boolean,
        simCount: Int,
        arabic: Boolean,
    ): String {
        val safeBattery = batteryPct.coerceIn(0, 100)
        val safeSimCount = simCount.coerceIn(0, 4)
        return if (arabic) {
            val mode = sanitizeArabic(activeMode, 18).ifEmpty { "عادي" }
            val gpsText = if (gpsEnabled) "مفعل" else "متوقف"
            sanitizeArabic(
                "الحالة: $mode / بطارية $safeBattery% / موقع:$gpsText / شرائح:$safeSimCount",
                MAX_AR_ALERT_CHARS,
            )
        } else {
            val mode = sanitizeToGsm7(activeMode, 28).ifEmpty { "IDLE" }
            val gpsText = if (gpsEnabled) "ON" else "OFF"
            sanitizeToGsm7(
                "STATUS: Mode=$mode / Batt=$safeBattery% / GPS=$gpsText / SIMs=$safeSimCount",
                MAX_EN_ALERT_CHARS,
            )
        }
    }

    fun formatCommandAck(
        command: String,
        arabic: Boolean,
    ): String {
        return if (arabic) {
            val cmd = sanitizeArabic(command, 20).ifEmpty { "أمر" }
            sanitizeArabic("تم تنفيذ الأمر: $cmd", MAX_AR_ALERT_CHARS)
        } else {
            val cmd = sanitizeToGsm7(command, 24).ifEmpty { "CMD" }
            sanitizeToGsm7("OK: Command $cmd executed.", MAX_EN_ALERT_CHARS)
        }
    }

    fun formatWipeConfirmation(
        success: Boolean,
        filesDeleted: Int,
        simulatedOnly: Boolean,
        arabic: Boolean,
    ): String {
        val safeCount = filesDeleted.coerceAtLeast(0).coerceAtMost(99_999)
        return if (arabic) {
            val text = when {
                simulatedOnly -> "محاكاة مسح: تم التسجيل دون حذف أي ملف حقيقي."
                success -> "تم المسح الآمن: حذف $safeCount ملف. الخزنة فارغة."
                else -> "فشل المسح الجزئي. يرجى إعادة المحاولة."
            }
            sanitizeArabic(text, MAX_AR_ALERT_CHARS)
        } else {
            val text = when {
                simulatedOnly -> "WIPE SIMULATED: No real vault files or keys were deleted."
                success -> "WIPE OK: Deleted $safeCount files. Vault cleared and key destroyed."
                else -> "WIPE FAILED: Partial cleanup occurred. Retry if needed."
            }
            sanitizeToGsm7(text, MAX_EN_ALERT_CHARS)
        }
    }

    private fun sanitizeAlphaNumToken(raw: String, maxLen: Int): String = buildString(minOf(raw.length, maxLen)) {
        for (ch in stripForbiddenUrls(raw)) {
            if (length >= maxLen) break
            if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9')) {
                append(ch)
            }
        }
    }

    private fun sanitizeDigitsToken(raw: String, maxLen: Int): String = buildString(minOf(raw.length, maxLen)) {
        for (ch in stripForbiddenUrls(raw)) {
            if (length >= maxLen) break
            if (ch in '0'..'9') {
                append(ch)
            }
        }
    }

    companion object {
        const val MAX_EN_ALERT_CHARS = 150
        const val MAX_AR_ALERT_CHARS = 70
        const val MAX_LOCATION_SMS_CHARS = 70
        private const val MAX_DETAIL_EN_CHARS = 48
        private const val MAX_DETAIL_AR_CHARS = 14
        private const val MAX_ACCURACY_METERS = 99_999

        private val FORBIDDEN_URL_REGEX = Regex(
            "(?i)(?:https?|ftp):/+\\S*|www\\.\\S*|(?:geo|intent|market|mailto):\\S*",
        )
        private val WHITESPACE_COLLAPSE_REGEX = Regex("[\\t ]+")

        // Strict GSM 03.38 1-septet printable ASCII subset (excludes extension-table 2-septet
        // chars ^, {, }, \, [, ~, ], | and backtick `, which is absent from GSM 03.38 and triggers UCS-2).
        private val GSM7_BASIC_DISALLOWED = setOf('`', '^', '{', '}', '\\', '[', '~', ']', '|')

        fun hasForbiddenUrl(text: String): Boolean = FORBIDDEN_URL_REGEX.containsMatchIn(text)

        fun stripForbiddenUrls(text: String): String {
            var current = text
            repeat(3) {
                val stripped = FORBIDDEN_URL_REGEX.replace(current, " ").trim()
                if (stripped == current) return stripped
                current = stripped
            }
            return current
        }

        fun isPureGsm7Basic(text: String): Boolean {
            for (ch in text) {
                if (ch == '\n') continue
                if (ch.code !in 0x20..0x7E) return false
                if (ch in GSM7_BASIC_DISALLOWED) return false
            }
            return true
        }

        fun sanitizeToGsm7(raw: String, maxChars: Int): String {
            if (maxChars <= 0) return ""
            val noUrls = stripForbiddenUrls(raw)
            val mapped = buildString(noUrls.length) {
                for (ch in noUrls) {
                    when (ch) {
                        '\u00B1' -> append("+/-") // ±
                        '\u2013', '\u2014', '\u2212' -> append('-') // – — −
                        '\u201C', '\u201D', '\u00AB', '\u00BB' -> append('"') // “ ” « »
                        '\u2018', '\u2019' -> append('\'') // ‘ ’
                        '\u2026' -> append("...") // …
                        '\u00A0', '\u0085', '\u2028', '\u2029', '\r', '\n', '\t' -> append(' ')
                        else -> {
                            if (ch.code in 0x20..0x7E && ch !in GSM7_BASIC_DISALLOWED) {
                                append(ch)
                            } else if (ch == '`') {
                                append('\'')
                            } else if (ch == '{' || ch == '[') {
                                append('(')
                            } else if (ch == '}' || ch == ']') {
                                append(')')
                            } else if (ch == '|') {
                                append('/')
                            } else if (ch.isWhitespace()) {
                                append(' ')
                            }
                            // Drop all remaining non-GSM-7 characters (emojis, Arabic, accents, Cf marks, etc.).
                        }
                    }
                }
            }
            // Second URL strip pass defeats reconstructed URLs (e.g. "ht😀tps://..." or "https:||...").
            val reStripped = stripForbiddenUrls(mapped)
            val collapsed = WHITESPACE_COLLAPSE_REGEX.replace(reStripped, " ").trim()
            return if (collapsed.length <= maxChars) {
                collapsed
            } else {
                collapsed.substring(0, maxChars).trimEnd()
            }
        }

        fun sanitizeArabic(raw: String, maxChars: Int): String {
            if (maxChars <= 0) return ""
            val noUrls = stripForbiddenUrls(raw)
            val cleaned = buildString(noUrls.length) {
                for (ch in noUrls) {
                    if (Character.isSurrogate(ch)) continue // Drop emojis & SMP symbols
                    if (Character.getType(ch) == Character.FORMAT.toInt()) continue // Drop BiDi/Cf/ZWJ marks
                    if (ch == '\uFE0F' || ch == '\u200D') continue // Drop emoji variation selectors
                    if (ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                        append(' ')
                        continue
                    }
                    if (ch.isISOControl()) {
                        if (ch == '\r' || ch == '\n' || ch == '\t') append(' ')
                        continue
                    }
                    append(ch)
                }
            }
            // Second URL strip pass defeats reconstructed URLs (e.g. "ht\u200Dtp://..." or "http😀://...").
            val reStripped = stripForbiddenUrls(cleaned)
            val collapsed = WHITESPACE_COLLAPSE_REGEX.replace(reStripped, " ").trim()
            return if (collapsed.length <= maxChars) {
                collapsed
            } else {
                collapsed.substring(0, maxChars).trimEnd()
            }
        }
    }
}
