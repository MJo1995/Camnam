package com.camnam.app.compat

/**
 * Pure-Kotlin notification ID registry and neutral-presence / FSI policy rules
 * (zero `android.*` imports so every invariant is deterministically JVM unit-tested).
 */
object NotificationPolicy {

    const val MAX_NEUTRAL_TITLE_LENGTH = 32
    const val MIN_NEUTRAL_ICON_ID = 0
    const val MAX_NEUTRAL_ICON_ID = 3
    const val DEFAULT_FALLBACK_TITLE = "System Sync"

    /**
     * Centralized, strictly unique notification IDs across all CamNam services and overlays.
     * Prevents ID collisions (such as the historical `SosTrackingService` / `SafetyTimerEngine` 1005 clash).
     */
    object NotificationIds {
        const val WATCHDOG = 1001
        const val RECORDING = 1002
        const val ALARM = 1003
        const val ALARM_FALLBACK = 1004
        const val SOS_TRACKING = 1005
        const val SAFETY_TIMER_GRACE = 1006
        const val FGS_BLOCKED = 1007
        const val RECOVERY_LOCK_FSI = 1008
        const val CHARGER_ALARM = 1009

        val all: List<Int> = listOf(
            WATCHDOG,
            RECORDING,
            ALARM,
            ALARM_FALLBACK,
            SOS_TRACKING,
            SAFETY_TIMER_GRACE,
            FGS_BLOCKED,
            RECOVERY_LOCK_FSI,
            CHARGER_ALARM,
        )
    }

    private val ARABIC_DIACRITICS_AND_TATWEEL = Regex("[\u0640\u064B-\u065F\u0670]")

    private val BANNED_ENGLISH_KEYWORDS: List<String> = listOf(
        "stealth",
        "spy",
        "hidden",
        "camnam",
        "secret",
        "covert",
        "surveillance",
    )

    // Stored in normalized Arabic form (ة->ه, أ/إ/آ->ا, ى->ي, no diacritics/tatweel)
    private val BANNED_ARABIC_KEYWORDS: List<String> = listOf(
        "تجسس",
        "مخفي",
        "سري",
        "كامنام",
        "مراقبه",
        "اخفاء",
    )

    /**
     * Resolves the user's configured neutral notification title with a safe fallback when blank
     * or containing banned surveillance/app terms, sanitizing control chars and clamping strictly
     * to [MAX_NEUTRAL_TITLE_LENGTH] Unicode code points (preventing split UTF-16 surrogate pairs).
     */
    fun resolveNeutralTitle(
        customTitle: String?,
        defaultTitle: String = DEFAULT_FALLBACK_TITLE,
    ): String {
        val fallback = defaultTitle.trim().ifEmpty { DEFAULT_FALLBACK_TITLE }
        val sanitized = sanitizeCodePoints(customTitle.orEmpty()).trim()
        if (sanitized.isEmpty() || containsBannedTerm(sanitized)) {
            return fallback
        }
        return sanitized
    }

    private fun sanitizeCodePoints(raw: String): String {
        val result = StringBuilder(minOf(raw.length, MAX_NEUTRAL_TITLE_LENGTH * 2))
        var codePoints = 0
        var i = 0
        while (i < raw.length && codePoints < MAX_NEUTRAL_TITLE_LENGTH) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == '\r'.code || cp == '\n'.code || cp == '\t'.code -> {
                    result.append(' ')
                    codePoints++
                }
                Character.isISOControl(cp) -> Unit
                else -> {
                    result.appendCodePoint(cp)
                    codePoints++
                }
            }
            i += charCount
        }
        return result.toString()
    }

    private fun containsBannedTerm(title: String): Boolean {
        val normalizedEn = title.lowercase(java.util.Locale.ROOT)
        if (BANNED_ENGLISH_KEYWORDS.any { keyword -> normalizedEn.contains(keyword) }) {
            return true
        }
        val normalizedAr = normalizeArabicForMatching(title)
        return BANNED_ARABIC_KEYWORDS.any { keyword -> normalizedAr.contains(keyword) }
    }

    private fun normalizeArabicForMatching(input: String): String {
        val stripped = ARABIC_DIACRITICS_AND_TATWEEL.replace(input, "")
        return buildString(stripped.length) {
            for (ch in stripped) {
                append(
                    when (ch) {
                        'أ', 'إ', 'آ' -> 'ا'
                        'ة' -> 'ه'
                        'ى' -> 'ي'
                        else -> ch
                    },
                )
            }
        }
    }

    /**
     * Clamps persisted monochrome icon IDs to the valid `0..3` catalog range.
     */
    fun resolveNeutralIconId(rawIconId: Int): Int =
        if (rawIconId in MIN_NEUTRAL_ICON_ID..MAX_NEUTRAL_ICON_ID) {
            rawIconId
        } else {
            MIN_NEUTRAL_ICON_ID
        }

    /**
     * Determines whether a Charger Unplug Alarm notification is permitted to attach a
     * Full-Screen Intent (`USE_FULL_SCREEN_INTENT`).
     *
     * CRITICAL FLAVOR INVARIANT: Always `false` in `play` builds.
     */
    fun shouldAttachChargerFullScreenIntent(
        isDirectFlavor: Boolean,
        canUseFullScreenIntent: Boolean,
    ): Boolean = isDirectFlavor && canUseFullScreenIntent
}
