package com.camnam.app.direct.sms

import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimulationSmsDecoratorTest {

    @Test
    fun simulationModeIntercepts100PercentOfSmsPairsSingleAndCallsWithZeroDelegateInvocations() = runTest {
        val delegate = RecordingSmsDelegate()
        val store = SimulationLogStore()
        var realCallInvocations = 0
        val decorator = SimulationSmsDecorator(
            delegate = delegate,
            simulationLogStore = store,
            isSimulationEnabled = { true },
        )

        val pairResult = decorator.sendAlertPair(
            recipient = "+201001111111",
            alertBody = "SOS ht\u200Dtp://evil.test alert",
            coordinateBody = "30.044420, 31.235712 (Acc 10m)",
            preferredSubscriptionId = 2,
        )
        val singleResult = decorator.sendSingle(
            recipient = "+201002222222",
            body = "STATUS: OK",
            preferredSubscriptionId = SmsEngine.DEFAULT_SUBSCRIPTION_ID,
        )
        val callResult = decorator.executeOrSimulateCall(
            phoneNumber = "+201001111111",
            speakerphoneEnabled = true,
            onRealCall = {
                realCallInvocations++
                CallDispatchResult.Initiated
            },
        )

        assertEquals(SmsDispatchResult.Simulated, pairResult)
        assertEquals(SmsDispatchResult.Simulated, singleResult)
        assertEquals(CallDispatchResult.Simulated, callResult)
        assertEquals("Zero calls may reach delegate SmsEngine in simulation mode", 0, delegate.sendCount)
        assertEquals("Zero calls may reach real Telecom/Call placer in simulation mode", 0, realCallInvocations)

        val entries = store.entries.value
        assertEquals(4, entries.size)
        assertTrue(entries.all { it.timestampEpochMs > 0L })
        assertTrue(entries.any { it.category == SimulationCategory.CALL && it.formattedLine.contains("SIMULATED CALL -> +201001111111") })
        assertTrue(entries.any { it.category == SimulationCategory.SMS && it.formattedLine.contains("SIMULATED SMS -> +201001111111 (SUB 2)") })
        assertTrue(entries.any { it.category == SimulationCategory.SMS && it.target == "+201002222222" })
        assertTrue(entries.all { !SmsMessageFormatter.hasForbiddenUrl(it.message) })

        // URL-only body and blank recipient fail consistently without polluting the log.
        assertEquals(
            SmsDispatchResult.Failed("empty_sms_body"),
            decorator.sendSingle("+201001111111", "https://only-url.test"),
        )
        assertEquals(
            SmsDispatchResult.Failed("invalid_recipient"),
            decorator.sendSingle("   ", "Hello"),
        )
        assertEquals(
            CallDispatchResult.Failed("invalid_phone_number"),
            decorator.executeOrSimulateCall("   ", speakerphoneEnabled = false) { CallDispatchResult.Initiated },
        )
        assertEquals(4, store.entries.value.size)
    }

    @Test
    fun failSafePredicateOrCombinesLiveAndPersistedAndFailsClosedOnErrors() = runTest {
        assertTrue(SimulationSmsDecorator.buildFailSafePredicate({ true }, { false })())
        assertTrue(SimulationSmsDecorator.buildFailSafePredicate({ false }, { true })())
        assertTrue(
            "Transient DataStore/Keystore read error MUST fail safe to simulated=true",
            SimulationSmsDecorator.buildFailSafePredicate({ false }, { error("keystore down") })(),
        )
        var propagated = false
        try {
            SimulationSmsDecorator.buildFailSafePredicate({ false }, { throw CancellationException("cancel") })()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(propagated)
    }

    @Test
    fun liveModeDelegatesAllSmsAndCallsWithoutPollutingSimulationLogStore() = runTest {
        val delegate = RecordingSmsDelegate()
        val store = SimulationLogStore()
        var realCallInvocations = 0
        val decorator = SimulationSmsDecorator(
            delegate = delegate,
            simulationLogStore = store,
            isSimulationEnabled = { false },
        )

        assertEquals(
            SmsDispatchResult.Sent,
            decorator.sendAlertPair("+201001111111", "Alert", "30.044420, 31.235712", preferredSubscriptionId = 1),
        )
        assertEquals(
            SmsDispatchResult.Sent,
            decorator.sendSingle("+201001111111", "Ack", preferredSubscriptionId = 1),
        )
        assertEquals(
            CallDispatchResult.Initiated,
            decorator.executeOrSimulateCall("+201001111111", speakerphoneEnabled = false) {
                realCallInvocations++
                CallDispatchResult.Initiated
            },
        )

        assertEquals(2, delegate.sendCount)
        assertEquals(listOf(1, 1), delegate.lastSubscriptionIds)
        assertEquals(1, realCallInvocations)
        assertTrue(store.entries.value.isEmpty())
    }

    @Test
    fun simulatedRemoteWipeConfirmationIsInterceptedAndLoggedWithoutTouchingDelegate() = runTest {
        val delegate = RecordingSmsDelegate()
        val store = SimulationLogStore()
        val formatter = SmsMessageFormatter()
        val decorator = SimulationSmsDecorator(
            delegate = delegate,
            simulationLogStore = store,
            isSimulationEnabled = { true },
        )

        val confirmBody = formatter.formatWipeConfirmation(
            success = true,
            filesDeleted = 0,
            simulatedOnly = true,
            arabic = false,
        )
        assertEquals(
            SmsDispatchResult.Simulated,
            decorator.sendSingle("+201009999999", confirmBody, preferredSubscriptionId = 3),
        )
        assertEquals(0, delegate.sendCount)
        assertEquals(1, store.entries.value.size)
        assertTrue(store.entries.value.single().formattedLine.contains("SUB 3"))
        assertTrue(store.entries.value.single().message.contains("SIMULATED"))
        assertTrue(!SmsMessageFormatter.hasForbiddenUrl(confirmBody))
    }

    private class RecordingSmsDelegate : SmsDispatchGateway {
        var sendCount = 0
        val lastSubscriptionIds = mutableListOf<Int?>()

        override suspend fun sendAlertPair(
            recipient: String,
            alertBody: String,
            coordinateBody: String?,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult {
            sendCount++
            lastSubscriptionIds += preferredSubscriptionId
            return SmsDispatchResult.Sent
        }

        override suspend fun sendSingle(
            recipient: String,
            body: String,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult {
            sendCount++
            lastSubscriptionIds += preferredSubscriptionId
            return SmsDispatchResult.Sent
        }
    }
}
