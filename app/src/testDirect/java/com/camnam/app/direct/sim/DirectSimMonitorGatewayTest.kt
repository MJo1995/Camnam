package com.camnam.app.direct.sim

import android.content.Context
import com.camnam.app.compat.SimFingerprint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectSimMonitorGatewayTest {

    private val simA = SimFingerprint(subscriptionId = 1, carrierId = 100, simSlotIndex = 0, mccString = "602", mncString = "01")
    private val simB = SimFingerprint(subscriptionId = 2, carrierId = 200, simSlotIndex = 0, mccString = "602", mncString = "02")
    private val simC = SimFingerprint(subscriptionId = 3, carrierId = 300, simSlotIndex = 1, mccString = "602", mncString = "03")

    @Test
    fun baselineSeedAirplaneModeEmptyListUnrecognizedSimAndDeduplicationWorkDeterministically() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeSimPort()
        var enabled = true
        var storedJson = "[]"
        val alerts = mutableListOf<Pair<Int, String>>()

        val gateway = DirectSimMonitorGateway(
            simPort = port,
            isSimAlertEnabled = { enabled },
            loadKnownSimJson = { storedJson },
            saveKnownSimJson = { storedJson = it },
            onSimChangeDetected = { subId, summary, _ -> alerts += subId to summary },
            monitorScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 5_000L },
        )

        // 1. First capture seeds baseline without firing alert
        port.activeSims = listOf(simA)
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())
        assertTrue(storedJson.contains("602"))
        val baselineSnapshot = storedJson

        // 2. Same SIM -> no alert
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())

        // 3. Airplane mode / modem reset empty list -> MUST be ignored with zero alert
        port.activeSims = emptyList()
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())

        // 4. Unrecognized SIM -> dispatches SimChangeDetected with incoming subscriptionId & summary
        port.activeSims = listOf(simB)
        assertFalse(gateway.verifyActiveSims())
        assertEquals(1, alerts.size)
        assertEquals(2, alerts.single().first)
        assertEquals("Slot 0 MCC:602 MNC:02", alerts.single().second)

        // 5. Duplicate listener notification for same unrecognized SIM -> deduplicated
        assertFalse(gateway.verifyActiveSims())
        assertEquals(1, alerts.size)

        // 6. Malformed non-blank stored JSON MUST NOT overwrite baseline silently
        storedJson = "{not-valid-json"
        assertTrue(gateway.verifyActiveSims())
        assertEquals("{not-valid-json", storedJson)
        assertEquals(1, alerts.size)

        // 7. Disabled setting -> zero alert even on SIM swap
        storedJson = baselineSnapshot
        enabled = false
        port.activeSims = listOf(simB)
        assertTrue(gateway.verifyActiveSims())
        assertEquals(1, alerts.size)

        // 8. Re-enabled with original SIM resets alert dedup cleanly
        enabled = true
        port.activeSims = listOf(simA)
        assertTrue(gateway.verifyActiveSims())
        port.activeSims = listOf(simB)
        assertFalse(gateway.verifyActiveSims())
        assertEquals(2, alerts.size)
        assertEquals(2, alerts.last().first)

        runCurrent()
    }

    @Test
    fun startStopIdempotencyDebounceCoalescingAndOnAttachFailedRollbackWorkSafely() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeSimPort()
        var storedJson = "[]"
        var readCount = 0
        val alerts = mutableListOf<Pair<Int, String>>()

        val gateway = DirectSimMonitorGateway(
            simPort = port,
            isSimAlertEnabled = { true },
            loadKnownSimJson = { storedJson },
            saveKnownSimJson = { storedJson = it },
            onSimChangeDetected = { subId, summary, _ -> alerts += subId to summary },
            monitorScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 7_000L },
            settleDelayMs = 2_000L,
        )

        // Seed baseline simA
        port.activeSims = listOf(simA)
        gateway.captureCurrentBaseline()
        port.onRead = { readCount++ }

        // Idempotent startMonitoring registers listener once
        gateway.startMonitoringInternal(null)
        gateway.startMonitoringInternal(null)
        assertEquals(1, port.registerCalls)

        // Rapid burst of 3 subscription changes coalesces into 1 verify after 2_000ms settle delay
        port.activeSims = listOf(simB)
        port.listenerCallback!!.invoke()
        advanceTimeBy(500L)
        port.listenerCallback!!.invoke()
        advanceTimeBy(500L)
        port.listenerCallback!!.invoke()
        runCurrent()
        assertEquals(0, readCount)
        assertTrue(alerts.isEmpty())

        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(0, readCount)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, readCount)
        assertEquals(1, alerts.size)
        assertEquals(2, alerts.single().first)

        // Stop unregisters cleanly
        gateway.stopMonitoring()
        assertEquals(1, port.unregisterCalls)

        // Deferred onAttachFailed resets monitoringActive so future startMonitoring() succeeds
        gateway.startMonitoringInternal(null)
        assertEquals(2, port.registerCalls)
        port.onAttachFailedCallback!!.invoke()
        gateway.startMonitoringInternal(null)
        assertEquals(3, port.registerCalls)

        // captureCurrentBaseline updates trusted baseline and clears dedup state
        port.activeSims = listOf(simB)
        gateway.captureCurrentBaseline()
        port.activeSims = listOf(simA)
        assertFalse(gateway.verifyActiveSims())
        assertEquals(2, alerts.size)
        assertEquals(1, alerts.last().first)

        gateway.stopMonitoring()
        assertEquals(2, port.unregisterCalls)
    }

    @Test
    fun dualSimPartialDropoutDoesNotTriggerFalseAlertWhileUnrecognizedSecondSimAlerts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeSimPort()
        var storedJson = "[]"
        val alerts = mutableListOf<Pair<Int, String>>()

        val gateway = DirectSimMonitorGateway(
            simPort = port,
            isSimAlertEnabled = { true },
            loadKnownSimJson = { storedJson },
            saveKnownSimJson = { storedJson = it },
            onSimChangeDetected = { subId, summary, _ -> alerts += subId to summary },
            monitorScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 8_000L },
        )

        port.activeSims = listOf(simA, simB)
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())

        // Transient modem dropout showing only trusted simA -> NO false positive
        port.activeSims = listOf(simA)
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())

        // Trusted simA + unrecognized simC -> alerts specifically for simC
        port.activeSims = listOf(simA, simC)
        assertFalse(gateway.verifyActiveSims())
        assertEquals(1, alerts.size)
        assertEquals(3, alerts.single().first)
        assertEquals("Slot 1 MCC:602 MNC:03", alerts.single().second)
    }

    @Test
    fun transientRoamingIncompleteMetadataForTrustedSlotDoesNotFalseAlertAndErrorsLogDiagnostics() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val port = FakeSimPort()
        var storedJson = "[]"
        val alerts = mutableListOf<Pair<Int, String>>()
        val diagnostics = mutableListOf<Pair<String, Throwable>>()

        val gateway = DirectSimMonitorGateway(
            simPort = port,
            isSimAlertEnabled = { true },
            loadKnownSimJson = { storedJson },
            saveKnownSimJson = { storedJson = it },
            onSimChangeDetected = { subId, summary, _ -> alerts += subId to summary },
            monitorScope = backgroundScope,
            ioDispatcher = dispatcher,
            elapsedClockMs = { 9_000L },
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        // Seed trusted simA (subId=1, slot=0, carrierId=100, mcc=602, mnc=01)
        port.activeSims = listOf(simA)
        assertTrue(gateway.verifyActiveSims())
        assertTrue(alerts.isEmpty())

        // Transient roaming/carrier-config reload with UNKNOWN_CARRIER_ID (-1) or blank MCC/MNC on same slot+subId -> NO false alert
        port.activeSims = listOf(simA.copy(carrierId = -1, mccString = "", mncString = ""))
        assertTrue(gateway.verifyActiveSims())
        assertTrue("Transient incomplete metadata on trusted slot MUST NOT false-alert", alerts.isEmpty())

        // Corrupt persisted JSON MUST log SIM_MONITOR diagnostic without overwriting
        storedJson = "{corrupt"
        port.activeSims = listOf(simB)
        assertTrue(gateway.verifyActiveSims())
        assertTrue(diagnostics.any { it.first == DirectSimMonitorGateway.TAG_SIM_MONITOR })
    }

    private class FakeSimPort : SimSubscriptionPort {
        var activeSims: List<SimFingerprint> = emptyList()
        var registerCalls = 0
        var unregisterCalls = 0
        var listenerCallback: (() -> Unit)? = null
        var onAttachFailedCallback: (() -> Unit)? = null
        var onRead: (() -> Unit)? = null

        override fun readActiveSimFingerprints(): List<SimFingerprint> {
            onRead?.invoke()
            return activeSims
        }

        override fun registerListener(
            context: Context?,
            onSubscriptionsChanged: () -> Unit,
            onAttachFailed: () -> Unit,
        ): Boolean {
            registerCalls++
            listenerCallback = onSubscriptionsChanged
            onAttachFailedCallback = onAttachFailed
            return true
        }

        override fun unregisterListener(context: Context?) {
            unregisterCalls++
            listenerCallback = null
            onAttachFailedCallback = null
        }
    }
}
