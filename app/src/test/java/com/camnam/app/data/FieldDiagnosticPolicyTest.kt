package com.camnam.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldDiagnosticPolicyTest {

    @Test
    fun sanitizeMessage_redactsPhoneNumbersGpsAndExternalPathsWhilePreservingBenignNumbers() {
        val raw = "Failed sending to +20 100-555-1234 and 01098765432 at 30.044420, 31.235712 " +
            "file=/storage/emulated/0/DCIM/secret.jpg app=/data/user/0/com.camnam.app/files/vault/a.cnv " +
            "on API 36 (250 MB)\nline2\t\u0007"

        val cleaned = FieldDiagnosticPolicy.sanitizeMessage(raw)

        assertFalse("International phone must be redacted: $cleaned", cleaned.contains("555-1234"))
        assertFalse("Local phone must be redacted: $cleaned", cleaned.contains("01098765432"))
        assertFalse("GPS latitude must be redacted: $cleaned", cleaned.contains("30.044420"))
        assertFalse("GPS longitude must be redacted: $cleaned", cleaned.contains("31.235712"))
        assertFalse("External path must be redacted: $cleaned", cleaned.contains("/storage/emulated"))
        assertFalse("User prefix before app package must be stripped: $cleaned", cleaned.contains("/data/user/0/"))
        assertFalse("Control chars must be stripped: $cleaned", cleaned.contains("\n") || cleaned.contains("\u0007"))

        assertTrue(cleaned.contains("[REDACTED_NUM]"))
        assertTrue(cleaned.contains("[REDACTED_GPS]"))
        assertTrue(cleaned.contains("[REDACTED_PATH]"))
        assertTrue(cleaned.contains(".../com.camnam.app/files/vault/a.cnv"))
        assertTrue("Benign short numbers must remain: $cleaned", cleaned.contains("API 36"))
    }

    @Test
    fun sanitizeMessage_redactsParenthesizedPhoneAndNegativeGps() {
        val raw = "Contact (650) 555-0199 near -33.8688,151.2093"
        val cleaned = FieldDiagnosticPolicy.sanitizeMessage(raw)

        assertFalse(cleaned.contains("650"))
        assertFalse(cleaned.contains("0199"))
        assertFalse(cleaned.contains("-33.8688"))
        assertFalse(cleaned.contains("151.2093"))
        assertTrue(cleaned.contains("[REDACTED_NUM]"))
        assertTrue(cleaned.contains("[REDACTED_GPS]"))
    }

    @Test
    fun sanitizeMessage_clampsByUnicodeCodePointsWithoutSplittingSurrogatePairs() {
        val emoji = "\uD83D\uDD25" // 🔥 (1 code point, 2 UTF-16 chars)
        val raw = emoji.repeat(220)

        val cleaned = FieldDiagnosticPolicy.sanitizeMessage(raw)

        assertEquals(FieldDiagnosticPolicy.MAX_MESSAGE_CODE_POINTS, cleaned.codePointCount(0, cleaned.length))
        // Ensure zero unpaired surrogates anywhere in the clamped string.
        var i = 0
        while (i < cleaned.length) {
            val ch = cleaned[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("High surrogate at $i must be followed by low surrogate", i + 1 < cleaned.length)
                assertTrue(Character.isLowSurrogate(cleaned[i + 1]))
                i += 2
            } else {
                assertFalse("Unexpected unpaired low surrogate at $i", Character.isLowSurrogate(ch))
                i += 1
            }
        }
    }

    @Test
    fun extractStackSummary_prioritizesTopFrameAndAppFramesWithinCap() {
        val frames = listOf(
            "android.app.ForegroundServiceStartNotAllowedException.throwMe(Platform.java:10)",
            "android.app.ContextImpl.startForegroundService(ContextImpl.java:120)",
            "androidx.core.content.ContextCompat.startForegroundService(ContextCompat.java:45)",
            "com.camnam.app.compat.ServiceCompatExt.startForegroundServiceSafe(ServiceCompatExt.kt:95)",
            "com.camnam.app.service.RecordingService.promoteToForeground(RecordingService.kt:431)",
            "android.os.Handler.dispatchMessage(Handler.java:106)",
            "com.camnam.app.engine.recording.RecordingEngine.startRecording(RecordingEngine.kt:203)",
            "com.camnam.app.CamNamApplication.onCreate(CamNamApplication.kt:80)",
            "java.lang.Thread.run(Thread.java:1012)",
        )

        val summary = FieldDiagnosticPolicy.extractStackSummary(frames)
        val lines = summary.lines()

        assertEquals(FieldDiagnosticPolicy.MAX_STACK_FRAMES, lines.size)
        // Top frame is always first.
        assertEquals(frames.first(), lines[0])
        // All 4 app frames must be prioritized immediately after the top frame.
        assertTrue(lines[1].startsWith("com.camnam.app.compat.ServiceCompatExt"))
        assertTrue(lines[2].startsWith("com.camnam.app.service.RecordingService"))
        assertTrue(lines[3].startsWith("com.camnam.app.engine.recording.RecordingEngine"))
        assertTrue(lines[4].startsWith("com.camnam.app.CamNamApplication"))
        // Remaining 1 slot filled from framework frames in order.
        assertEquals(frames[1], lines[5])
    }

    @Test
    fun formatShareableReport_handlesEmptyAndPopulatedEntriesCleanly() {
        val emptyReport = FieldDiagnosticPolicy.formatShareableReport(
            entries = emptyList(),
            deviceSummary = "1.0.0 | Direct | API 36",
        )
        assertTrue(emptyReport.contains("CamNam Offline Diagnostics"))
        assertTrue(emptyReport.contains("Events: 0"))
        assertTrue(emptyReport.contains("No runtime errors recorded."))

        val entry = FieldDiagnosticEntry(
            id = 1L,
            timestampEpochMs = 1_700_000_000_000L,
            severity = DiagnosticSeverity.FGS_BLOCKED,
            tag = "RECORDING_FGS",
            exceptionClass = "IllegalStateException",
            message = "FGS blocked",
            stackSummary = "com.camnam.app.service.RecordingService.promoteToForeground(RecordingService.kt:431)",
        )
        val populated = FieldDiagnosticPolicy.formatShareableReport(
            entries = listOf(entry),
            deviceSummary = "1.0.0 | Direct | API 36",
        )
        assertTrue(populated.contains("Events: 1"))
        assertTrue(populated.contains("2023-11-14 22:13:20 UTC"))
        assertTrue(populated.contains("FGS_BLOCKED | RECORDING_FGS"))
        assertTrue(populated.contains("IllegalStateException: FGS blocked"))
        assertTrue(populated.contains("RecordingService.kt:431"))
    }
}
