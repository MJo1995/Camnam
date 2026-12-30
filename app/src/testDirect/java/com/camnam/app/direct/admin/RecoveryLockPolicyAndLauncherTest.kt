package com.camnam.app.direct.admin

import com.camnam.app.coordinator.SafetyState
import com.camnam.app.gateway.DeviceAdminResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryLockPolicyAndLauncherTest {

    @Test
    fun sanitizeRecoveryContactStripsFormattingAndRejectsUssd() {
        assertEquals("+201001234567", RecoveryLockPolicy.sanitizeRecoveryContact("+20 100-123 4567"))
        assertEquals("01001234567", RecoveryLockPolicy.sanitizeRecoveryContact("0100 123 4567"))
        assertEquals("", RecoveryLockPolicy.sanitizeRecoveryContact("*#06#"))
        assertEquals("", RecoveryLockPolicy.sanitizeRecoveryContact("*123#"))
        assertEquals("", RecoveryLockPolicy.sanitizeRecoveryContact("12"))
        assertEquals("", RecoveryLockPolicy.sanitizeRecoveryContact("   "))
        assertFalse(RecoveryLockPolicy.canPlaceRecoveryCall("*#21#"))
        assertTrue(RecoveryLockPolicy.canPlaceRecoveryCall("+201001234567"))
    }

    @Test
    fun dismissAndUnlockRulesTrackAntiTheftLockMessageState() {
        val lockState = SafetyState.AntiTheftLockMessage(
            senderNumber = "+201001234567",
            subscriptionId = 1,
            recoveryContact = "+201001234567",
            screenLocked = true,
        )
        assertFalse(RecoveryLockPolicy.shouldDismissForState(lockState))
        assertTrue(RecoveryLockPolicy.shouldDispatchSafeStopOnUnlock(lockState))
        assertEquals(
            "+201001234567",
            RecoveryLockPolicy.resolveDisplayedContact(intentContact = "fallback", state = lockState),
        )

        assertTrue(RecoveryLockPolicy.shouldDismissForState(SafetyState.Idle))
        assertFalse(RecoveryLockPolicy.shouldDispatchSafeStopOnUnlock(SafetyState.Idle))
        assertEquals(
            "+201009998888",
            RecoveryLockPolicy.resolveDisplayedContact(intentContact = "+201009998888", state = SafetyState.Idle),
        )
    }

    @Test
    fun androidRecoveryLockLauncherPostsFsiAndEmitsDismissSignal() = runTest {
        var postedContact: String? = null
        var postedMessage: String? = null
        var cancelCalls = 0
        val fakePort = object : RecoveryOverlayPlatformPort {
            override fun postFullScreenRecoveryNotification(
                recoveryContact: String,
                recoveryMessage: String,
            ): Boolean {
                postedContact = recoveryContact
                postedMessage = recoveryMessage
                return true
            }

            override fun cancelRecoveryNotification() {
                cancelCalls++
            }
        }
        val launcher = AndroidRecoveryLockLauncher(fakePort)

        val result = launcher.launchRecoveryOverlay(
            message = "Call owner immediately",
            callbackNumber = "+20 100 123 4567",
        )
        assertEquals(DeviceAdminResult.Success, result)
        assertEquals("+201001234567", postedContact)
        assertEquals("Call owner immediately", postedMessage)

        var dismissCount = 0
        val job = launch {
            launcher.dismissSignal.collect { dismissCount++ }
        }
        runCurrent()
        launcher.dismissRecoveryOverlay()
        runCurrent()

        assertEquals(1, cancelCalls)
        assertEquals(1, dismissCount)
        job.cancel()
    }

    @Test
    fun androidRecoveryLockLauncherReturnsFailedWhenNotificationRejected() {
        val failingPort = object : RecoveryOverlayPlatformPort {
            override fun postFullScreenRecoveryNotification(
                recoveryContact: String,
                recoveryMessage: String,
            ): Boolean = false

            override fun cancelRecoveryNotification() = Unit
        }
        val launcher = AndroidRecoveryLockLauncher(failingPort)
        val result = launcher.launchRecoveryOverlay(
            message = "Lost phone",
            callbackNumber = "+201001234567",
        )
        assertTrue(result is DeviceAdminResult.Failed)
    }

    @Test
    fun ussdStringsAreNeverForwardedOrDisplayedOnRecoveryOverlay() {
        var postedContact: String? = "unset"
        val fakePort = object : RecoveryOverlayPlatformPort {
            override fun postFullScreenRecoveryNotification(
                recoveryContact: String,
                recoveryMessage: String,
            ): Boolean {
                postedContact = recoveryContact
                return true
            }

            override fun cancelRecoveryNotification() = Unit
        }
        val launcher = AndroidRecoveryLockLauncher(fakePort)
        val result = launcher.launchRecoveryOverlay(
            message = "*#06#",
            callbackNumber = "*#06#",
        )
        assertEquals(DeviceAdminResult.Success, result)
        assertEquals("", postedContact)

        val ussdLockState = SafetyState.AntiTheftLockMessage(
            senderNumber = "+201001234567",
            subscriptionId = 1,
            recoveryContact = "*#21#",
            screenLocked = true,
        )
        assertEquals(
            "",
            RecoveryLockPolicy.resolveDisplayedContact(intentContact = "*#06#", state = ussdLockState),
        )
        assertEquals(
            "",
            RecoveryLockPolicy.resolveDisplayedContact(intentContact = "*123#", state = SafetyState.Idle),
        )
    }
}
