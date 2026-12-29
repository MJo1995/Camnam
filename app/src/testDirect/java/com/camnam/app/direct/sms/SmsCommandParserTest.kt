package com.camnam.app.direct.sms

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsCommandParserTest {

    private val parser = SmsCommandParser()
    private val validPin = "947261"

    @Test
    fun parsesAllEightEnglishCommandsCaseInsensitivelyUnderTurkishLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val cases = listOf(
                "$validPin locate" to SmsCommand.Locate,
                "$validPin LOCATE" to SmsCommand.Locate,
                "$validPin TrAcK" to SmsCommand.Track,
                "$validPin alarm" to SmsCommand.Alarm,
                "$validPin lock +201001234567" to SmsCommand.Lock("+201001234567"),
                "$validPin LOCK" to SmsCommand.Lock(""),
                "$validPin call" to SmsCommand.Call,
                "$validPin wipe" to SmsCommand.Wipe,
                "$validPin status" to SmsCommand.Status,
                "$validPin stop" to SmsCommand.Stop,
            )
            for ((input, expected) in cases) {
                val result = parser.parse(input, validPin)
                assertEquals("Failed for input '$input'", SmsParseResult.Authenticated(expected), result)
            }
            // Turkish dotted capital I must NOT match ASCII 'I' in WIPE.
            assertEquals(
                SmsParseResult.SilentDrop(SmsDropReason.UNKNOWN_COMMAND),
                parser.parse("$validPin W\u0130PE", validPin),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun parsesArabicAliasesWithDiacriticsHamzaVariantsAndTaMarbuta() {
        val cases = listOf(
            "$validPin موقع" to SmsCommand.Locate,
            "$validPin الْمَوْقِع" to SmsCommand.Locate,
            "$validPin موقعي" to SmsCommand.Locate,
            "$validPin موقعى" to SmsCommand.Locate,
            "$validPin مـوـقـع" to SmsCommand.Locate,
            "$validPin تتبع" to SmsCommand.Track,
            "$validPin التَّتَبُّع" to SmsCommand.Track,
            "$validPin إنذار" to SmsCommand.Alarm,
            "$validPin انذار" to SmsCommand.Alarm,
            "$validPin صفارة" to SmsCommand.Alarm,
            "$validPin الصفارة" to SmsCommand.Alarm,
            "$validPin قفل +201001234567" to SmsCommand.Lock("+201001234567"),
            "$validPin القفل +201001234567" to SmsCommand.Lock("+201001234567"),
            "$validPin إغلاق اتصل بأحمد" to SmsCommand.Lock("اتصل بأحمد"),
            "$validPin الاغلاق" to SmsCommand.Lock(""),
            "$validPin اتصال" to SmsCommand.Call,
            "$validPin الاتصال" to SmsCommand.Call,
            "$validPin اتّصل" to SmsCommand.Call,
            "$validPin مسح" to SmsCommand.Wipe,
            "$validPin المسح" to SmsCommand.Wipe,
            "$validPin محو" to SmsCommand.Wipe,
            "$validPin حالة" to SmsCommand.Status,
            "$validPin الحالة" to SmsCommand.Status,
            "$validPin إيقاف" to SmsCommand.Stop,
            "$validPin الايقاف" to SmsCommand.Stop,
            "$validPin توقف" to SmsCommand.Stop,
            "$validPin التوقف" to SmsCommand.Stop,
        )
        for ((input, expected) in cases) {
            val result = parser.parse(input, validPin)
            assertEquals("Failed for AR input '$input'", SmsParseResult.Authenticated(expected), result)
        }
    }

    @Test
    fun stripsInvisibleBidiMarksAndNormalizesWhitespace() {
        val body = "\u2066\u200F\u200B  $validPin \t\n\u00A0\u0085  LOCATE  \u200E\u200D\u2069"
        assertEquals(SmsParseResult.Authenticated(SmsCommand.Locate), parser.parse(body, "\u200F$validPin\u200E"))

        val lockBody = "\u202A$validPin   LOCK\u00A0   Call   Mom\t+201000000001\u0007\u200B\u202C"
        assertEquals(
            SmsParseResult.Authenticated(SmsCommand.Lock("Call Mom +201000000001")),
            parser.parse(lockBody, validPin),
        )

        // Embedded NUL byte inside PIN must NOT silently fuse into a valid PIN.
        assertEquals(
            SmsParseResult.SilentDrop(SmsDropReason.INVALID_PIN),
            parser.parse("947\u0000261 WIPE", validPin),
        )
    }

    @Test
    fun clampsOversizedLockRecoveryContactWithoutSplittingSurrogatePairs() {
        val longContact = "A".repeat(250)
        val result = parser.parse("$validPin LOCK $longContact", validPin)
        assertTrue(result is SmsParseResult.Authenticated)
        val lock = (result as SmsParseResult.Authenticated).command as SmsCommand.Lock
        assertEquals(SmsCommandParser.MAX_RECOVERY_CONTACT_LENGTH, lock.recoveryContact.length)

        // Surrogate pair straddling index 119..120 must trim cleanly to 119.
        val emojiBoundary = "A".repeat(119) + "🚨" + "B"
        val emojiResult = parser.parse("$validPin LOCK $emojiBoundary", validPin) as SmsParseResult.Authenticated
        val contact = (emojiResult.command as SmsCommand.Lock).recoveryContact
        assertEquals(119, contact.length)
        assertTrue(contact.none { Character.isHighSurrogate(it) || Character.isLowSurrogate(it) })
    }

    @Test
    fun silentlyDropsWrongPrefixShortLongOrMalformedPins() {
        val badInputs = listOf(
            "947260 LOCATE" to SmsDropReason.INVALID_PIN,
            "94726 LOCATE" to SmsDropReason.INVALID_PIN,
            "9472610 LOCATE" to SmsDropReason.INVALID_PIN,
            "LOCATE" to SmsDropReason.MALFORMED_SYNTAX,
            validPin to SmsDropReason.MALFORMED_SYNTAX,
            "   " to SmsDropReason.BLANK_BODY,
            null to SmsDropReason.BLANK_BODY,
            "$validPin UNKNOWN" to SmsDropReason.UNKNOWN_COMMAND,
            "wrongpin LOCATE" to SmsDropReason.INVALID_PIN,
        )
        for ((input, expectedReason) in badInputs) {
            assertEquals(
                "Unexpected drop result for '$input'",
                SmsParseResult.SilentDrop(expectedReason),
                parser.parse(input, validPin),
            )
        }
    }

    @Test
    fun silentlyDropsWhenExpectedPinIsBlankOrInputOversized() {
        assertEquals(
            SmsParseResult.SilentDrop(SmsDropReason.BLANK_EXPECTED_PIN),
            parser.parse("$validPin LOCATE", "   "),
        )
        assertEquals(
            SmsParseResult.SilentDrop(SmsDropReason.BLANK_EXPECTED_PIN),
            parser.parse("$validPin LOCATE", null),
        )
        val exactMax = "$validPin LOCK " + "X".repeat(SmsCommandParser.MAX_INPUT_LENGTH - "$validPin LOCK ".length)
        assertTrue(parser.parse(exactMax, validPin) is SmsParseResult.Authenticated)
        val oversized = exactMax + "X"
        assertEquals(
            SmsParseResult.SilentDrop(SmsDropReason.OVERSIZED_BODY),
            parser.parse(oversized, validPin),
        )
    }

    @Test
    fun silentlyDropsUnexpectedTrailingArgumentsOnNonLockCommandsEspeciallyWipe() {
        val trailingCases = listOf(
            "$validPin WIPE now",
            "$validPin WIPE please",
            "$validPin LOCATE extra",
            "$validPin TRACK 10",
            "$validPin ALARM loud",
            "$validPin CALL me",
            "$validPin STATUS full",
            "$validPin STOP all",
        )
        for (input in trailingCases) {
            assertEquals(
                "Expected UNEXPECTED_ARGUMENT drop for '$input'",
                SmsParseResult.SilentDrop(SmsDropReason.UNEXPECTED_ARGUMENT),
                parser.parse(input, validPin),
            )
        }
    }
}
