package com.camnam.app.ui.antitheft

import com.camnam.app.compat.SimFingerprint
import com.camnam.app.coordinator.ModePriority
import com.camnam.app.coordinator.SafetyState
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

enum class SmsKeywordValidationError {
    EMPTY,
    CONTAINS_WHITESPACE,
    TOO_SHORT,
    TOO_LONG,
    NON_ALPHANUMERIC,
}

enum class SmsCommandId {
    LOCATE,
    TRACK,
    ALARM,
    LOCK,
    CALL,
    WIPE,
    STATUS,
    STOP,
}

data class SmsCommandReference(
    val id: SmsCommandId,
    val syntax: String,
)

/**
 * Privacy-safe SIM representation for `S08` UI display.
 * Shows 1-based slot number and MCC/MNC only — NEVER ICCID.
 */
data class TrustedSimDisplay(
    val slotNumber: Int,
    val mcc: String,
    val mnc: String,
) {
    fun mccMncCode(): String = when {
        mcc.isNotBlank() && mnc.isNotBlank() -> "MCC:$mcc MNC:$mnc"
        mcc.isNotBlank() -> "MCC:$mcc"
        mnc.isNotBlank() -> "MNC:$mnc"
        else -> "MCC:-- MNC:--"
    }
}

enum class ChargerAlarmBlockReason {
    NONE,
    CONNECT_CHARGER_FIRST,
    HIGHER_PRIORITY_ACTIVE,
    CHARGER_ALARM_RINGING,
}

/**
 * Pure-Kotlin policy and validation rules for `S08` Anti-Theft Control Center
 * (`docs/UI_UX_SPEC.md §3 S08, §5.1`). Zero `android.*` imports.
 */
object AntiTheftPolicy {
    const val MIN_SMS_KEYWORD_LENGTH = 4
    const val MAX_SMS_KEYWORD_LENGTH = 16

    const val ADB_GRANT_WRITE_SECURE_SETTINGS_CMD =
        "adb shell pm grant com.camnam.app android.permission.WRITE_SECURE_SETTINGS"

    val SMS_COMMAND_REFERENCES: List<SmsCommandReference> = listOf(
        SmsCommandReference(SmsCommandId.LOCATE, "<KEY> LOCATE"),
        SmsCommandReference(SmsCommandId.TRACK, "<KEY> TRACK"),
        SmsCommandReference(SmsCommandId.ALARM, "<KEY> ALARM"),
        SmsCommandReference(SmsCommandId.LOCK, "<KEY> LOCK <PHONE>"),
        SmsCommandReference(SmsCommandId.CALL, "<KEY> CALL"),
        SmsCommandReference(SmsCommandId.WIPE, "<KEY> WIPE"),
        SmsCommandReference(SmsCommandId.STATUS, "<KEY> STATUS"),
        SmsCommandReference(SmsCommandId.STOP, "<KEY> STOP"),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val simListSerializer = ListSerializer(SimFingerprint.serializer())

    /**
     * Validates a Remote SMS Secret Keyword / PIN:
     * strictly `4–16` ASCII alphanumeric characters with zero whitespace.
     */
    fun validateSmsKeyword(input: String): SmsKeywordValidationError? {
        if (input.isEmpty()) return SmsKeywordValidationError.EMPTY
        if (input.any { it.isWhitespace() }) return SmsKeywordValidationError.CONTAINS_WHITESPACE
        if (input.length < MIN_SMS_KEYWORD_LENGTH) return SmsKeywordValidationError.TOO_SHORT
        if (input.length > MAX_SMS_KEYWORD_LENGTH) return SmsKeywordValidationError.TOO_LONG
        if (!input.all { it.isAsciiAlphanumeric() }) {
            return SmsKeywordValidationError.NON_ALPHANUMERIC
        }
        return null
    }

    fun isValidSmsKeyword(savedPin: String): Boolean = validateSmsKeyword(savedPin) == null

    fun decodeTrustedSims(rawJson: String): List<TrustedSimDisplay> {
        if (rawJson.isBlank()) return emptyList()
        val parsed = runCatching {
            json.decodeFromString(simListSerializer, rawJson)
        }.getOrDefault(emptyList())
        return parsed
            .sortedBy { it.simSlotIndex }
            .map { fp ->
                TrustedSimDisplay(
                    slotNumber = (fp.simSlotIndex + 1).coerceAtLeast(1),
                    mcc = fp.mccString.orEmpty(),
                    mnc = fp.mncString.orEmpty(),
                )
            }
    }

    fun isHigherPriorityModeActive(state: SafetyState): Boolean =
        state.priority.dominatesOrEquals(ModePriority.P4_STEALTH_RECORD)

    fun resolveChargerAlarmBlockReason(
        safetyState: SafetyState,
        isArmed: Boolean,
        isPluggedIn: Boolean,
    ): ChargerAlarmBlockReason = when {
        safetyState is SafetyState.ChargerAlarm -> ChargerAlarmBlockReason.CHARGER_ALARM_RINGING
        isArmed -> ChargerAlarmBlockReason.NONE
        isHigherPriorityModeActive(safetyState) -> ChargerAlarmBlockReason.HIGHER_PRIORITY_ACTIVE
        safetyState is SafetyState.ManualSiren -> ChargerAlarmBlockReason.HIGHER_PRIORITY_ACTIVE
        !isPluggedIn -> ChargerAlarmBlockReason.CONNECT_CHARGER_FIRST
        else -> ChargerAlarmBlockReason.NONE
    }

    fun canInteractWithChargerAlarm(
        safetyState: SafetyState,
        isArmed: Boolean,
        isPluggedIn: Boolean,
    ): Boolean = resolveChargerAlarmBlockReason(safetyState, isArmed, isPluggedIn) ==
        ChargerAlarmBlockReason.NONE

    fun canToggleManualSiren(safetyState: SafetyState): Boolean =
        safetyState is SafetyState.ManualSiren || safetyState is SafetyState.Idle

    fun isManualSirenBlocked(safetyState: SafetyState): Boolean =
        !canToggleManualSiren(safetyState)

    private fun Char.isAsciiAlphanumeric(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9'
}
