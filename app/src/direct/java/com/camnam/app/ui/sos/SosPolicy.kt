package com.camnam.app.ui.sos

import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.EmergencyContact
import com.camnam.app.engine.location.LocationOutcome
import java.util.Locale

enum class PhoneValidationError {
    EMPTY,
    INVALID_FORMAT,
    DUPLICATE,
    MAX_CONTACTS_REACHED,
}

sealed interface ContactValidationResult {
    data class Valid(val contact: EmergencyContact) : ContactValidationResult
    data class Invalid(val error: PhoneValidationError) : ContactValidationResult
}

/**
 * Pure-Kotlin policy helpers for `S06` Emergency SOS Dashboard, Countdown, and Active Tracking
 * (`docs/UI_UX_SPEC.md §3 S06`, zero `android.*` imports).
 */
object SosPolicy {

    const val MAX_CONTACTS = 2
    const val MIN_PHONE_DIGITS = 6
    const val MAX_PHONE_DIGITS = 15
    const val MAX_CONTACT_NAME_LENGTH = 48

    const val SOS_COOLDOWN_MS = CooldownGuard.DEFAULT_GLOBAL_SOS_COOLDOWN_MS
    const val SOS_TRACKING_CAP_MS = 7_200_000L

    val COUNTDOWN_OPTIONS_SEC: List<Int> = listOf(3, 5, 10)
    val TRACKING_INTERVAL_OPTIONS_MIN: List<Int> = listOf(5, 10, 15)

    const val DEFAULT_COUNTDOWN_SEC = 5
    const val DEFAULT_TRACKING_INTERVAL_MIN = 5

    /**
     * Normalizes a user-entered or picked phone number to canonical ASCII form (`+` optional
     * prefix + 6..15 digits). Converts Arabic-Indic (`\u0660..\u0669`) and Extended Arabic-Indic
     * (`\u06F0..\u06F9`) numerals, strips spaces/dashes/parens/dots/BiDi format markers, converts
     * leading `00` to `+`, and rejects letters or unexpected symbols.
     */
    fun normalizePhoneNumber(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val builder = StringBuilder(trimmed.length)
        var seenDigit = false
        for (ch in trimmed) {
            if (Character.getType(ch) == Character.FORMAT.toInt()) continue
            if (Character.isLetter(ch)) return null
            val mappedDigit = mapUnicodeDigit(ch)
            when {
                mappedDigit != null -> {
                    builder.append(mappedDigit)
                    seenDigit = true
                }
                ch == '+' -> {
                    if (builder.isNotEmpty() || seenDigit) return null
                    builder.append('+')
                }
                ch.isWhitespace() || ch == '-' || ch == '(' || ch == ')' || ch == '.' -> Unit
                else -> return null
            }
        }

        val collapsed = builder.toString()
        val canonical = if (collapsed.startsWith("00") && collapsed.length > 2) {
            "+" + collapsed.substring(2)
        } else {
            collapsed
        }
        val digitCount = canonical.count { it in '0'..'9' }
        if (digitCount !in MIN_PHONE_DIGITS..MAX_PHONE_DIGITS) return null
        return canonical
    }

    /**
     * Canonical deduplication key matching equivalent numbers across formatting styles
     * and international prefixes (`+20 100-123-4567`, `00201001234567`, `٢٠١٠٠١٢٣٤٥٦٧`).
     */
    fun canonicalPhoneKey(phone: String): String {
        val normalized = normalizePhoneNumber(phone)
        if (normalized != null) {
            return normalized.removePrefix("+")
        }
        return buildString(phone.length) {
            for (ch in phone) {
                val mapped = mapUnicodeDigit(ch)
                if (mapped != null) append(mapped)
            }
        }
    }

    fun validateAddContact(
        existing: List<EmergencyContact>,
        rawName: String,
        rawPhone: String,
    ): ContactValidationResult {
        if (existing.size >= MAX_CONTACTS) {
            return ContactValidationResult.Invalid(PhoneValidationError.MAX_CONTACTS_REACHED)
        }
        if (rawPhone.trim().isEmpty()) {
            return ContactValidationResult.Invalid(PhoneValidationError.EMPTY)
        }
        val normalizedPhone = normalizePhoneNumber(rawPhone)
            ?: return ContactValidationResult.Invalid(PhoneValidationError.INVALID_FORMAT)
        val newKey = canonicalPhoneKey(normalizedPhone)
        val duplicate = existing.any { canonicalPhoneKey(it.phone) == newKey }
        if (duplicate) {
            return ContactValidationResult.Invalid(PhoneValidationError.DUPLICATE)
        }
        val cleanedName = rawName.trim().take(MAX_CONTACT_NAME_LENGTH)
        return ContactValidationResult.Valid(
            EmergencyContact(
                name = cleanedName,
                phone = normalizedPhone,
            ),
        )
    }

    fun applyContactsToPrefs(
        prefs: ConfigPreferences,
        contacts: List<EmergencyContact>,
    ): ConfigPreferences {
        val bounded = contacts.take(MAX_CONTACTS)
        val c1 = bounded.getOrNull(0)
        val c2 = bounded.getOrNull(1)
        val c3 = bounded.getOrNull(2)
        return prefs.copy(
            emergencyContact1Name = c1?.name.orEmpty(),
            emergencyContact1Phone = c1?.phone.orEmpty(),
            emergencyContact2Name = c2?.name.orEmpty(),
            emergencyContact2Phone = c2?.phone.orEmpty(),
            emergencyContact3Name = c3?.name.orEmpty(),
            emergencyContact3Phone = c3?.phone.orEmpty(),
        )
    }

    fun moveContact(
        contacts: List<EmergencyContact>,
        fromIndex: Int,
        toIndex: Int,
    ): List<EmergencyContact> {
        if (fromIndex !in contacts.indices || toIndex !in contacts.indices || fromIndex == toIndex) {
            return contacts
        }
        val mutable = contacts.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        return mutable
    }

    fun clampCountdownSeconds(sec: Int): Int =
        if (sec in COUNTDOWN_OPTIONS_SEC) sec else DEFAULT_COUNTDOWN_SEC

    fun clampTrackingIntervalMinutes(min: Int): Int =
        if (min in TRACKING_INTERVAL_OPTIONS_MIN) min else DEFAULT_TRACKING_INTERVAL_MIN

    /**
     * Computes remaining global SOS cooldown in ceiling whole seconds from monotonic timestamps.
     * Returns `0` when no prior SOS fired, cooldown elapsed, or monotonic clock jumped backwards.
     */
    fun remainingCooldownSeconds(
        lastSosTriggeredAtElapsedMs: Long?,
        nowElapsedMs: Long,
    ): Int {
        if (lastSosTriggeredAtElapsedMs == null) return 0
        val elapsed = nowElapsedMs - lastSosTriggeredAtElapsedMs
        if (elapsed < 0L || elapsed >= SOS_COOLDOWN_MS) return 0
        val remainingMs = SOS_COOLDOWN_MS - elapsed
        return ((remainingMs + 999L) / 1_000L).toInt().coerceAtLeast(0)
    }

    fun remainingTrackingCapMs(
        startedAtElapsedMs: Long,
        maxDurationMs: Long,
        nowElapsedMs: Long,
    ): Long {
        val effectiveCap = maxDurationMs.coerceIn(0L, SOS_TRACKING_CAP_MS)
        val elapsed = (nowElapsedMs - startedAtElapsedMs).coerceAtLeast(0L)
        return (effectiveCap - elapsed).coerceAtLeast(0L)
    }

    fun areControlsLocked(state: SafetyState): Boolean =
        state is SafetyState.SosCountdown ||
            state is SafetyState.SosActive ||
            state is SafetyState.RemoteWipe

    fun isHigherPriorityBlockingSos(state: SafetyState): Boolean =
        !ModePriority.P2_SOS.dominates(state.priority)

    fun formatCoordinatesTuple(latitude: Double, longitude: Double): String =
        String.format(Locale.US, "%.6f, %.6f", latitude, longitude)

    /**
     * Formats manual WhatsApp SOS share text using cached offline location only (zero network,
     * zero embedded URLs).
     */
    fun formatWhatsAppMessage(
        header: String,
        location: LocationOutcome,
        coordinatesLineBuilder: (coordsTuple: String, accuracyMeters: Int) -> String,
        cellLineBuilder: (cellTuple: String) -> String,
        unavailableLine: String,
    ): String {
        val locationLine = when (location) {
            is LocationOutcome.Coordinates -> {
                val coords = formatCoordinatesTuple(location.latitude, location.longitude)
                val accuracy = if (location.accuracyMeters.isFinite() && location.accuracyMeters >= 0f) {
                    location.accuracyMeters.toInt()
                } else {
                    0
                }
                coordinatesLineBuilder(coords, accuracy)
            }
            is LocationOutcome.CellTowerFallback -> cellLineBuilder(location.toSmsPayload())
            is LocationOutcome.Unavailable -> unavailableLine
        }
        return "$header\n$locationLine"
    }

    private fun mapUnicodeDigit(ch: Char): Char? = when (ch) {
        in '0'..'9' -> ch
        in '\u0660'..'\u0669' -> ('0' + (ch - '\u0660'))
        in '\u06F0'..'\u06F9' -> ('0' + (ch - '\u06F0'))
        else -> null
    }
}
