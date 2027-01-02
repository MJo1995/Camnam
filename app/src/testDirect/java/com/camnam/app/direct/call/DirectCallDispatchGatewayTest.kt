package com.camnam.app.direct.call

import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.direct.sms.SimulationSmsDecorator
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectCallDispatchGatewayTest {

    private val noOpSmsDelegate = object : SmsDispatchGateway {
        override suspend fun sendAlertPair(
            recipient: String,
            alertBody: String,
            coordinateBody: String?,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult = SmsDispatchResult.Simulated

        override suspend fun sendSingle(
            recipient: String,
            body: String,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult = SmsDispatchResult.Simulated
    }

    @Test
    fun safeSimulationIntercepts100PercentOfCallsWithZeroPlatformPlacerInvocations() = runTest {
        val placer = FakePlatformCallPlacer()
        val store = SimulationLogStore()
        val gateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(noOpSmsDelegate, store) { true },
            callPlacer = placer,
            isSpeakerphoneEnabled = { true },
        )

        val result = gateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = true)

        assertEquals(CallDispatchResult.Simulated, result)
        assertEquals(0, placer.directCalls.size)
        assertEquals(0, placer.dialerCalls.size)
        val entry = store.entries.value.single()
        assertEquals(SimulationCategory.CALL, entry.category)
        assertTrue(entry.formattedLine.contains("speakerphone=ON"))
    }

    @Test
    fun missingCallPhonePermissionOpensDialerOnTapOrFailsOnAutomatedTrigger() = runTest {
        val placer = FakePlatformCallPlacer(permissionGranted = false)
        val gateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(noOpSmsDelegate, SimulationLogStore()) { false },
            callPlacer = placer,
            isSpeakerphoneEnabled = { false },
        )

        val autoResult = gateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = false)
        assertEquals(CallDispatchResult.Failed("call_phone_permission_missing"), autoResult)
        assertEquals(0, placer.directCalls.size)
        assertEquals(0, placer.dialerCalls.size)

        val tapResult = gateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = true)
        assertEquals(CallDispatchResult.DialerOpened, tapResult)
        assertEquals(listOf("+201001234567"), placer.dialerCalls)
    }

    @Test
    fun passesSpeakerphoneToggleFaithfullyAndHandlesSecurityExceptionAndInvalidNumbers() = runTest {
        val placer = FakePlatformCallPlacer(permissionGranted = true)
        var speaker = true
        val gateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(noOpSmsDelegate, SimulationLogStore()) { false },
            callPlacer = placer,
            isSpeakerphoneEnabled = { speaker },
        )

        assertEquals(CallDispatchResult.Initiated, gateway.placeEmergencyCall("+20 100-123-4567"))
        speaker = false
        assertEquals(CallDispatchResult.Initiated, gateway.placeEmergencyCall("+201009998888"))
        assertEquals(
            listOf("+201001234567" to true, "+201009998888" to false),
            placer.directCalls,
        )

        // Invalid / punctuation-only / USSD-MMI numbers rejected cleanly.
        assertEquals(CallDispatchResult.Failed("invalid_phone_number"), gateway.placeEmergencyCall("   "))
        assertEquals(CallDispatchResult.Failed("invalid_phone_number"), gateway.placeEmergencyCall("+++"))
        assertEquals(CallDispatchResult.Failed("invalid_phone_number"), gateway.placeEmergencyCall("*100#"))
        assertEquals(CallDispatchResult.Failed("invalid_phone_number"), gateway.placeEmergencyCall("#31#+201001234567"))

        // Double-zero prefix normalizes cleanly to +.
        assertEquals(CallDispatchResult.Initiated, gateway.placeEmergencyCall("00201001234567"))
        assertEquals("+201001234567", placer.directCalls.last().first)

        // SecurityException on automated call returns Failed; on user tap falls back to dialer.
        val secPlacer = FakePlatformCallPlacer(
            permissionGranted = true,
            directCallResult = CallDispatchResult.Failed("call_phone_security_exception"),
        )
        val secGateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(noOpSmsDelegate, SimulationLogStore()) { false },
            callPlacer = secPlacer,
            isSpeakerphoneEnabled = { true },
        )
        assertTrue(secGateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = false) is CallDispatchResult.Failed)
        assertEquals(CallDispatchResult.DialerOpened, secGateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = true))

        // DataStore read failure in simulation predicate MUST block real call and log simulated.
        val failSafeStore = SimulationLogStore()
        val failSafePlacer = FakePlatformCallPlacer(permissionGranted = true)
        val failSafeGateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(
                delegate = noOpSmsDelegate,
                simulationLogStore = failSafeStore,
                isSimulationEnabled = SimulationSmsDecorator.buildFailSafePredicate(
                    readLiveFlag = { false },
                    readPersistedFlag = { error("keystore down") },
                ),
            ),
            callPlacer = failSafePlacer,
            isSpeakerphoneEnabled = { false },
        )
        assertEquals(CallDispatchResult.Simulated, failSafeGateway.placeEmergencyCall("+201001234567", isUserInitiatedTap = true))
        assertEquals(0, failSafePlacer.directCalls.size)
        assertEquals(0, failSafePlacer.dialerCalls.size)
        assertTrue(failSafeStore.entries.value.single().formattedLine.contains("speakerphone=OFF"))
    }

    @Test
    fun failedCallRecordsPiiFreeDiagnosticWithoutLeakingPhoneNumber() = runTest {
        val placer = FakePlatformCallPlacer(permissionGranted = false)
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val gateway = DirectCallDispatchGateway(
            simulationSmsDecorator = SimulationSmsDecorator(noOpSmsDelegate, SimulationLogStore()) { false },
            callPlacer = placer,
            isSpeakerphoneEnabled = { false },
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        val result = gateway.placeEmergencyCall("+201009876543", isUserInitiatedTap = false)

        assertEquals(CallDispatchResult.Failed("call_phone_permission_missing"), result)
        assertEquals(1, diagnostics.size)
        assertEquals(DirectCallDispatchGateway.TAG_AUTO_CALL, diagnostics.single().first)
        val msg = diagnostics.single().second.message.orEmpty()
        assertTrue(msg.contains("call_phone_permission_missing"))
        assertTrue("Phone number MUST NOT leak into diagnostics", !msg.contains("9876543"))
    }

    private class FakePlatformCallPlacer(
        private val permissionGranted: Boolean = true,
        private val directCallResult: CallDispatchResult = CallDispatchResult.Initiated,
    ) : PlatformCallPlacer {
        val directCalls = mutableListOf<Pair<String, Boolean>>()
        val dialerCalls = mutableListOf<String>()

        override fun hasCallPhonePermission(): Boolean = permissionGranted

        override fun placeDirectCall(phoneNumber: String, speakerphoneEnabled: Boolean): CallDispatchResult {
            directCalls += phoneNumber to speakerphoneEnabled
            return directCallResult
        }

        override fun openDialer(phoneNumber: String): CallDispatchResult {
            dialerCalls += phoneNumber
            return CallDispatchResult.DialerOpened
        }
    }
}
