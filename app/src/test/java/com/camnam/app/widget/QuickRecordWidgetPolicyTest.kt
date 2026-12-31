package com.camnam.app.widget

import com.camnam.app.compat.NotificationPolicy
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.FlushReason
import com.camnam.app.coordinator.HardwareLease
import com.camnam.app.coordinator.PostFlushAction
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickRecordWidgetPolicyTest {

    private data class MatrixRow(
        val name: String,
        val state: SafetyState,
        val visualWithCamera: QuickRecordWidgetVisualState,
        val actionWithCamera: QuickRecordWidgetTapAction,
        val visualWithoutCamera: QuickRecordWidgetVisualState,
        val actionWithoutCamera: QuickRecordWidgetTapAction,
    )

    private val allThirteenStatesMatrix: List<MatrixRow> = listOf(
        MatrixRow(
            name = "Idle",
            state = SafetyState.Idle,
            visualWithCamera = QuickRecordWidgetVisualState.IDLE,
            actionWithCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
            visualWithoutCamera = QuickRecordWidgetVisualState.SETUP_REQUIRED,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_SETUP_TOAST,
        ),
        MatrixRow(
            name = "FlushingMedia",
            state = SafetyState.FlushingMedia(
                sessionId = "s-flush",
                reason = FlushReason.USER_STOP,
                discardStaging = false,
                postFlushAction = PostFlushAction.ReturnToIdle,
                previousLeases = setOf(HardwareLease.CAMERA_BACK),
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "StealthRecord",
            state = SafetyState.StealthRecord(
                sessionId = "s-rec",
                startedAtElapsedMs = 1_000L,
                lensFacing = CameraLens.BACK,
                audioEnabled = true,
                torchEnabled = false,
                source = TriggerSource.HOME_WIDGET,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.RECORDING,
            actionWithCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
            visualWithoutCamera = QuickRecordWidgetVisualState.RECORDING,
            actionWithoutCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
        ),
        MatrixRow(
            name = "SosCountdown",
            state = SafetyState.SosCountdown(
                sessionId = "s-sos-cd",
                remainingSeconds = 5,
                totalSeconds = 5,
                source = TriggerSource.HOME_WIDGET,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "SosActive",
            state = SafetyState.SosActive(
                sessionId = "s-sos",
                startedAtElapsedMs = 2_000L,
                source = TriggerSource.HOME_WIDGET,
                autoCallPlaced = false,
                notifiedContactsCount = 2,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "SafetyTimerAlarm",
            state = SafetyState.SafetyTimerAlarm(
                startedAtElapsedMs = 3_000L,
                dndOverridden = false,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "AntiTheftAlarmFlash",
            state = SafetyState.AntiTheftAlarmFlash(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                startedAtElapsedMs = 4_000L,
                dndOverridden = true,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "AntiTheftLockMessage",
            state = SafetyState.AntiTheftLockMessage(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                recoveryContact = "+201000000001",
                screenLocked = true,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "AntiTheftCallbackCall",
            state = SafetyState.AntiTheftCallbackCall(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                startedAtElapsedMs = 5_000L,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
        MatrixRow(
            name = "ChargerAlarm",
            state = SafetyState.ChargerAlarm(
                triggeredAtElapsedMs = 6_000L,
                dndOverridden = false,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.IDLE,
            actionWithCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
            visualWithoutCamera = QuickRecordWidgetVisualState.SETUP_REQUIRED,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_SETUP_TOAST,
        ),
        MatrixRow(
            name = "ManualSiren",
            state = SafetyState.ManualSiren(
                startedAtElapsedMs = 7_000L,
                torchEnabled = true,
                dndOverridden = false,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.IDLE,
            actionWithCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
            visualWithoutCamera = QuickRecordWidgetVisualState.SETUP_REQUIRED,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_SETUP_TOAST,
        ),
        MatrixRow(
            name = "IntruderCapture",
            state = SafetyState.IntruderCapture(
                failedAttemptCount = 3,
                startedAtElapsedMs = 8_000L,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.IDLE,
            actionWithCamera = QuickRecordWidgetTapAction.DISPATCH_TOGGLE,
            visualWithoutCamera = QuickRecordWidgetVisualState.SETUP_REQUIRED,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_SETUP_TOAST,
        ),
        MatrixRow(
            name = "RemoteWipe",
            state = SafetyState.RemoteWipe(
                senderNumber = "+201000000000",
                subscriptionId = 1,
                simulatedOnly = true,
                startedAtElapsedMs = 9_000L,
            ),
            visualWithCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
            visualWithoutCamera = QuickRecordWidgetVisualState.BUSY,
            actionWithoutCamera = QuickRecordWidgetTapAction.SHOW_BUSY_TOAST,
        ),
    )

    @Test
    fun allThirteenSafetyStatesResolveDeterministicallyWithAndWithoutCameraPermission() {
        assertEquals(13, allThirteenStatesMatrix.size)
        for (row in allThirteenStatesMatrix) {
            assertEquals(
                "Visual state mismatch with camera for ${row.name}",
                row.visualWithCamera,
                QuickRecordWidgetPolicy.resolveVisualState(row.state, hasCameraPermission = true),
            )
            assertEquals(
                "Tap action mismatch with camera for ${row.name}",
                row.actionWithCamera,
                QuickRecordWidgetPolicy.resolveTapAction(row.state, hasCameraPermission = true),
            )
            assertEquals(
                "Visual state mismatch without camera for ${row.name}",
                row.visualWithoutCamera,
                QuickRecordWidgetPolicy.resolveVisualState(row.state, hasCameraPermission = false),
            )
            assertEquals(
                "Tap action mismatch without camera for ${row.name}",
                row.actionWithoutCamera,
                QuickRecordWidgetPolicy.resolveTapAction(row.state, hasCameraPermission = false),
            )
        }
    }

    @Test
    fun neutralTitleSanitizerRejectsBlankAndBannedEnglishAndArabicTerms() {
        val fallback = "System Sync"

        assertEquals(fallback, NotificationPolicy.resolveNeutralTitle("", fallback))
        assertEquals(fallback, NotificationPolicy.resolveNeutralTitle("   \t\n ", fallback))

        val bannedEnglish = listOf(
            "Stealth Cam",
            "My SPY Tool",
            "Hidden Recorder",
            "CamNam Pro",
            "Secret Vault",
            "Covert Ops",
            "Surveillance Hub",
        )
        for (candidate in bannedEnglish) {
            assertEquals(
                "Expected banned EN title '$candidate' to fall back",
                fallback,
                NotificationPolicy.resolveNeutralTitle(candidate, fallback),
            )
        }

        val bannedArabicWithDiacritics = listOf(
            "تَجَسُّس",
            "مَخْفِيّ",
            "سِرِّي",
            "كامنام",
            "مُرَاقَبَة",
            "إِخْفَاء",
            "تسجيل سـري",
        )
        for (candidate in bannedArabicWithDiacritics) {
            assertEquals(
                "Expected banned AR title '$candidate' to fall back",
                fallback,
                NotificationPolicy.resolveNeutralTitle(candidate, fallback),
            )
        }

        assertEquals(
            "Calendar Sync",
            NotificationPolicy.resolveNeutralTitle("  Calendar Sync  ", fallback),
        )
    }

    @Test
    fun neutralTitleSanitizerClampsEmojiSurrogatesByCodePointWithoutSplittingPairs() {
        // 40 supplementary-plane emoji characters (each is 2 UTF-16 code units, 1 Unicode code point).
        val emojiTitle = "\uD83D\uDD12".repeat(40)
        val resolved = NotificationPolicy.resolveNeutralTitle(emojiTitle, "System Sync")

        assertEquals(
            NotificationPolicy.MAX_NEUTRAL_TITLE_LENGTH,
            resolved.codePointCount(0, resolved.length),
        )
        assertEquals(NotificationPolicy.MAX_NEUTRAL_TITLE_LENGTH * 2, resolved.length)
        for (i in resolved.indices) {
            val ch = resolved[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < resolved.length && Character.isLowSurrogate(resolved[i + 1]))
            } else if (Character.isLowSurrogate(ch)) {
                assertTrue(i > 0 && Character.isHighSurrogate(resolved[i - 1]))
            }
        }
        assertFalse(resolved.contains('\uFFFD'))
    }
}
