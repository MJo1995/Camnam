package com.camnam.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimulationLogStoreTest {

    @Test
    fun appendFormatsEntriesAndCapsAtMaxSize() {
        var now = 1_000L
        val store = SimulationLogStore { now++ }

        val sms = store.append(
            category = SimulationCategory.SMS,
            target = "+201001234567",
            message = "SOS alert test",
        )
        assertEquals("[SIMULATED SMS -> +201001234567] SOS alert test", sms.formattedLine)

        val wipe = store.append(
            category = SimulationCategory.REMOTE_WIPE,
            message = "Skipped destructive wipe",
        )
        assertEquals("[SIMULATED WIPE] Skipped destructive wipe", wipe.formattedLine)

        // Newest entry is first
        assertEquals(wipe.id, store.entries.value.first().id)

        // Exceeding MAX_ENTRIES retains only the newest MAX_ENTRIES records
        repeat(SimulationLogStore.MAX_ENTRIES + 25) { idx ->
            store.append(SimulationCategory.CALL, "Call #$idx", target = "+2010")
        }
        assertEquals(SimulationLogStore.MAX_ENTRIES, store.entries.value.size)

        store.clear()
        assertTrue(store.entries.value.isEmpty())
    }
}
