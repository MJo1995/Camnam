package com.camnam.app.direct.sms

import com.camnam.app.engine.location.LocationOutcome
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsMessageFormatterTest {

    private val formatter = SmsMessageFormatter()

    private val sampleCoords = LocationOutcome.Coordinates(
        latitude = 30.044420,
        longitude = 31.235712,
        accuracyMeters = 12.4f,
        provider = "gps",
        ageMs = 500L,
        isLastKnownFallback = false,
    )

    @Test
    fun allAlertTemplatesEnAndArSatisfyZeroUrlAndStrictSingleSegmentLimits() {
        val evilDetail = "https://maps.google.com/?q=1 http://phish.test www.evil.com ± “quoted” — 🚨🔥"
        val locations = listOf(
            sampleCoords,
            LocationOutcome.CellTowerFallback("LTE", "602", "01", 1234L, 56789L, -85),
            LocationOutcome.Unavailable("no_fix"),
        )
        for (kind in AlertKind.entries) {
            for (loc in locations) {
                val enPair = formatter.formatLocationAlert(
                    kind = kind,
                    location = loc,
                    batteryPct = 100,
                    arabic = false,
                    failedAttempts = 999,
                    detail = evilDetail,
                )
                assertEnglishGsm7Invariants(enPair.alertBody, "EN alert $kind / $loc")
                enPair.locationBody?.let {
                    assertLocationInvariants(it, "EN loc $kind / $loc")
                }

                val arPair = formatter.formatLocationAlert(
                    kind = kind,
                    location = loc,
                    batteryPct = 100,
                    arabic = true,
                    failedAttempts = 999,
                    detail = evilDetail,
                )
                assertArabicInvariants(arPair.alertBody, "AR alert $kind / $loc")
                arPair.locationBody?.let {
                    assertLocationInvariants(it, "AR loc $kind / $loc")
                }
            }
        }
    }

    @Test
    fun allSingleSmsTemplatesSatisfyZeroUrlAndStrictSingleSegmentLimits() {
        val evilMode = "SOS https://evil.example ± ‘hi’ 😀"
        val enMessages = listOf(
            formatter.formatSafeStopReassurance(arabic = false),
            formatter.formatSafeChargingReassurance(batteryPct = 100, arabic = false),
            formatter.formatStatusReply(100, evilMode, gpsEnabled = true, simCount = 2, arabic = false),
            formatter.formatCommandAck("LOCK https://x.test ±", arabic = false),
            formatter.formatWipeConfirmation(success = true, filesDeleted = 9999, simulatedOnly = false, arabic = false),
            formatter.formatWipeConfirmation(success = true, filesDeleted = 0, simulatedOnly = true, arabic = false),
            formatter.formatWipeConfirmation(success = false, filesDeleted = 12, simulatedOnly = false, arabic = false),
        )
        for (msg in enMessages) {
            assertEnglishGsm7Invariants(msg, "EN single")
        }

        val arMessages = listOf(
            formatter.formatSafeStopReassurance(arabic = true),
            formatter.formatSafeChargingReassurance(batteryPct = 100, arabic = true),
            formatter.formatStatusReply(100, evilMode, gpsEnabled = true, simCount = 2, arabic = true),
            formatter.formatCommandAck("LOCK https://x.test 🚨", arabic = true),
            formatter.formatWipeConfirmation(success = true, filesDeleted = 9999, simulatedOnly = false, arabic = true),
            formatter.formatWipeConfirmation(success = true, filesDeleted = 0, simulatedOnly = true, arabic = true),
            formatter.formatWipeConfirmation(success = false, filesDeleted = 12, simulatedOnly = false, arabic = true),
        )
        for (msg in arMessages) {
            assertArabicInvariants(msg, "AR single")
        }
    }

    @Test
    fun coordinatesFormatUsesDotDecimalEvenUnderCommaDecimalLocales() {
        val previous = Locale.getDefault()
        try {
            for (locale in listOf(Locale.GERMANY, Locale.forLanguageTag("ar-EG"))) {
                Locale.setDefault(locale)
                val formatted = formatter.formatLocationPayload(sampleCoords)
                assertEquals("30.044420, 31.235712 (Acc 12m)", formatted)
            }
            val negZero = formatter.formatLocationPayload(sampleCoords.copy(latitude = -0.0, longitude = -0.0))
            assertEquals("0.000000, 0.000000 (Acc 12m)", negZero)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun invalidCoordinatesReturnNullWhileNonFiniteOrNegativeAccuracyIsOmitted() {
        assertNull(formatter.formatLocationPayload(sampleCoords.copy(latitude = Double.NaN)))
        assertNull(formatter.formatLocationPayload(sampleCoords.copy(latitude = Double.POSITIVE_INFINITY)))
        assertNull(formatter.formatLocationPayload(sampleCoords.copy(longitude = 181.0)))
        assertNull(formatter.formatLocationPayload(sampleCoords.copy(latitude = -91.0)))
        assertNull(formatter.formatLocationPayload(LocationOutcome.Unavailable("gps_off")))

        assertEquals(
            "30.044420, 31.235712",
            formatter.formatLocationPayload(sampleCoords.copy(accuracyMeters = Float.NaN)),
        )
        assertEquals(
            "30.044420, 31.235712",
            formatter.formatLocationPayload(sampleCoords.copy(accuracyMeters = -5f)),
        )
    }

    @Test
    fun formatsAllCellTowerRadioTypesMatchingToSmsPayloadAndRejectsInvalidOrOversized() {
        val cells = listOf(
            LocationOutcome.CellTowerFallback("NR", "602", "01", 1001L, 550001L, -82),
            LocationOutcome.CellTowerFallback("LTE", "602", "02", 1234L, 56789L, -91),
            LocationOutcome.CellTowerFallback("WCDMA", "602", "03", 3003L, 770003L, -95),
            LocationOutcome.CellTowerFallback("GSM", "602", "01", 4004L, 880004L, -99),
        )
        for (cell in cells) {
            val formatted = formatter.formatLocationPayload(cell)
            assertNotNull(formatted)
            assertEquals(cell.toSmsPayload(), formatted)
            assertLocationInvariants(formatted!!, "Cell ${cell.radioType}")
        }
        // Negative sentinels and blank MCC/MNC must return null instead of fabricating 000/0.
        assertNull(formatter.formatLocationPayload(LocationOutcome.CellTowerFallback("LTE", "602", "01", -1L, 56789L, -90)))
        assertNull(formatter.formatLocationPayload(LocationOutcome.CellTowerFallback("LTE", "602", "01", 1234L, -1L, -90)))
        assertNull(formatter.formatLocationPayload(LocationOutcome.CellTowerFallback("LTE", "", "01", 1234L, 56789L, -90)))
        // Extreme Long.MAX_VALUE values either compact cleanly or return null — never silently slice CID digits.
        val huge = LocationOutcome.CellTowerFallback("WCDMA", "602", "01", Long.MAX_VALUE, Long.MAX_VALUE, -90)
        val hugeFormatted = formatter.formatLocationPayload(huge)
        if (hugeFormatted != null) {
            assertTrue(hugeFormatted.contains("CID:${Long.MAX_VALUE}"))
            assertLocationInvariants(hugeFormatted, "Huge Cell")
        }
    }

    @Test
    fun gsm7AndArabicSanitizersDefeatUrlReconstructionBypassesAndEmptyParens() {
        val gsmBypassPayloads = listOf(
            "ht😀tps://evil.com",
            "ht\u200Btp://evil.com",
            "https:||evil.com",
            "a_www.evil.com",
            "https://",
            "geo:30.0,31.2",
        )
        for (payload in gsmBypassPayloads) {
            val clean = SmsMessageFormatter.sanitizeToGsm7("Alert $payload", 150)
            assertFalse("URL leaked in GSM-7 for '$payload': '$clean'", SmsMessageFormatter.hasForbiddenUrl(clean))
            assertTrue(SmsMessageFormatter.isPureGsm7Basic(clean))
        }

        val arBypassPayloads = listOf(
            "ht\u200Dtp://evil.com",
            "https\uFE0F://evil.com",
            "http😀://evil.com",
            "alert \u202Espoof\u202C",
        )
        for (payload in arBypassPayloads) {
            val clean = SmsMessageFormatter.sanitizeArabic("تنبيه $payload", 70)
            assertFalse("URL leaked in AR for '$payload': '$clean'", SmsMessageFormatter.hasForbiddenUrl(clean))
            assertFalse("BiDi format char leaked in AR: '$clean'", clean.any { Character.getType(it) == Character.FORMAT.toInt() })
        }

        val raw = "Alert ±12m “test” — ‘ok’… https://a.b/c http://x.y www.z.io 😀 [box] {c} | ^ ` ~ \\"
        val clean = SmsMessageFormatter.sanitizeToGsm7(raw, 150)
        assertFalse(SmsMessageFormatter.hasForbiddenUrl(clean))
        assertTrue(SmsMessageFormatter.isPureGsm7Basic(clean))
        assertTrue(clean.contains("+/-12m"))
        assertTrue(clean.contains("\"test\""))
        assertTrue(clean.contains("'ok'..."))
        assertFalse(clean.contains("±"))
        assertFalse(clean.contains("http"))

        // SIM_CHANGE with URL-only detail must NOT produce empty "()".
        val simPair = formatter.formatLocationAlert(
            kind = AlertKind.SIM_CHANGE,
            location = sampleCoords,
            batteryPct = 50,
            arabic = false,
            detail = "https://evil.com",
        )
        assertFalse(simPair.alertBody.contains("()"))
        // Status reply uses "/" directly instead of GSM-7 extension char "|".
        assertEquals(
            "STATUS: Mode=IDLE / Batt=80% / GPS=ON / SIMs=2",
            formatter.formatStatusReply(80, "IDLE", gpsEnabled = true, simCount = 2, arabic = false),
        )
    }

    @Test
    fun immediateAlertsAndConfidenceTaggedCoordinatesMeetSingleSegmentAndZeroUrlBounds() {
        for (kind in AlertKind.entries) {
            val en = formatter.formatImmediateAlertOnly(kind, batteryPct = 45, arabic = false, failedAttempts = 3, detail = "SIM2")
            val ar = formatter.formatImmediateAlertOnly(kind, batteryPct = 45, arabic = true, failedAttempts = 3, detail = "SIM2")
            assertEnglishGsm7Invariants(en, "Immediate EN $kind")
            assertArabicInvariants(ar, "Immediate AR $kind")
        }
        assertEnglishGsm7Invariants(formatter.formatLocationUnavailableFollowUp(arabic = false), "Unavailable EN")
        assertArabicInvariants(formatter.formatLocationUnavailableFollowUp(arabic = true), "Unavailable AR")

        val cached = formatter.formatLocationPayload(
            sampleCoords.copy(accuracyMeters = 85f, ageMs = 240_000L, isLastKnownFallback = true),
        )!!
        assertTrue("Expected Last 4m label, got '$cached'", cached.contains("Last 4m"))
        assertLocationInvariants(cached, "Cached coordinates")

        val lowConf = formatter.formatLocationPayload(
            sampleCoords.copy(accuracyMeters = 220f, ageMs = 1_000L, isLastKnownFallback = false),
        )!!
        assertTrue("Expected Low confidence label, got '$lowConf'", lowConf.contains("Low"))
        assertLocationInvariants(lowConf, "Low-confidence live coordinates")
    }

    private fun assertEnglishGsm7Invariants(body: String, label: String) {
        assertTrue("$label must not be blank", body.isNotBlank())
        assertTrue(
            "$label length ${body.length} > ${SmsMessageFormatter.MAX_EN_ALERT_CHARS}: '$body'",
            body.length <= SmsMessageFormatter.MAX_EN_ALERT_CHARS,
        )
        assertFalse("$label contains forbidden URL: '$body'", SmsMessageFormatter.hasForbiddenUrl(body))
        assertTrue("$label contains non-GSM-7 basic char: '$body'", SmsMessageFormatter.isPureGsm7Basic(body))
    }

    private fun assertArabicInvariants(body: String, label: String) {
        assertTrue("$label must not be blank", body.isNotBlank())
        assertTrue(
            "$label length ${body.length} > ${SmsMessageFormatter.MAX_AR_ALERT_CHARS}: '$body'",
            body.length <= SmsMessageFormatter.MAX_AR_ALERT_CHARS,
        )
        assertFalse("$label contains forbidden URL: '$body'", SmsMessageFormatter.hasForbiddenUrl(body))
        assertFalse("$label contains surrogate emoji: '$body'", body.any { Character.isSurrogate(it) })
    }

    private fun assertLocationInvariants(body: String, label: String) {
        assertTrue("$label must not be blank", body.isNotBlank())
        assertTrue(
            "$label length ${body.length} > ${SmsMessageFormatter.MAX_LOCATION_SMS_CHARS}: '$body'",
            body.length <= SmsMessageFormatter.MAX_LOCATION_SMS_CHARS,
        )
        assertFalse("$label contains forbidden URL: '$body'", SmsMessageFormatter.hasForbiddenUrl(body))
        assertTrue("$label contains non-GSM-7 basic char: '$body'", SmsMessageFormatter.isPureGsm7Basic(body))
    }
}
