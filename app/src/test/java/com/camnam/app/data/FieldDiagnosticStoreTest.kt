package com.camnam.app.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FieldDiagnosticStoreTest {

    @Test
    fun ringBufferCapsAtTenEntriesAndEvictsOldest() = runTest {
        val tempDir = Files.createTempDirectory("camnam_diag_cap").toFile()
        try {
            val diagFile = File(tempDir, "diagnostics/last_events.json")
            var fakeNow = 1_700_000_000_000L
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val store = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
                clockEpochMs = { fakeNow },
            )

            repeat(13) { idx ->
                fakeNow += 1_000L
                store.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = "TAG_$idx",
                    throwable = IllegalStateException("err $idx"),
                )
            }

            val entries = store.entries.value
            assertEquals(FieldDiagnosticPolicy.MAX_ENTRIES, entries.size)
            assertEquals("TAG_12", entries.first().tag)
            assertEquals("TAG_3", entries.last().tag)
            assertTrue("Diagnostics JSON file must exist", diagFile.exists())
            assertTrue("Persisted JSON must stay compact (<= 8 KB)", diagFile.length() <= 8_192L)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun atomicPersistenceAndReloadAcrossStoreRecreation() = runTest {
        val tempDir = Files.createTempDirectory("camnam_diag_reload").toFile()
        try {
            val diagFile = File(tempDir, "diagnostics/last_events.json")
            val dispatcher = UnconfinedTestDispatcher(testScheduler)

            val writerStore = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
                clockEpochMs = { 1_700_000_123_000L },
            )
            writerStore.recordFatalSync(
                tag = "UNCAUGHT",
                throwable = RuntimeException("Crash near +20 100-555-9999 at 30.0444, 31.2357"),
            )
            writerStore.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = "RECORDING_FGS",
                throwable = SecurityException("Camera FGS blocked"),
            )

            // Recreate a fresh store pointing at the same file.
            val reloadedStore = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
                clockEpochMs = { 1_700_000_200_000L },
            )
            reloadedStore.loadInitialAsync()

            val restored = reloadedStore.entries.value
            assertEquals(2, restored.size)
            assertEquals("RECORDING_FGS", restored[0].tag)
            assertEquals("UNCAUGHT", restored[1].tag)
            assertFalse(restored[1].message.contains("555-9999"))
            assertFalse(restored[1].message.contains("30.0444"))

            // Recording another event after reload must allocate a strictly higher monotonic ID.
            reloadedStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = "POST_RELOAD",
                throwable = IllegalArgumentException("after reload"),
            )
            val afterAppend = reloadedStore.entries.value
            assertEquals(3, afterAppend.size)
            assertTrue(afterAppend[0].id > afterAppend[1].id)
            assertEquals("POST_RELOAD", afterAppend[0].tag)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun latestUnseenBannerEntry_filtersFatalAndFgsBlocked_andRespectsMarkAllSeenAndClearAll() = runTest {
        val tempDir = Files.createTempDirectory("camnam_diag_banner").toFile()
        try {
            val diagFile = File(tempDir, "diagnostics/last_events.json")
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val store = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
                clockEpochMs = { 1_700_000_500_000L },
            )

            // ENGINE_ERROR alone must NOT trigger the unseen banner.
            store.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = "RECORDING_ENGINE",
                throwable = IllegalStateException("camera busy"),
            )
            assertNull(store.latestUnseenBannerEntry.first())

            // FGS_BLOCKED must trigger the unseen banner.
            store.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = "SOS_FGS",
                throwable = SecurityException("location FGS blocked"),
            )
            val fgsBanner = store.latestUnseenBannerEntry.first()
            assertNotNull(fgsBanner)
            assertEquals(DiagnosticSeverity.FGS_BLOCKED, fgsBanner?.severity)
            assertEquals("SOS_FGS", fgsBanner?.tag)

            // markAllSeen clears the banner and persists seen=true across reload.
            store.markAllSeen()
            assertNull(store.latestUnseenBannerEntry.first())
            assertTrue(store.entries.value.all { it.seen })

            val reloaded = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            reloaded.loadInitialAsync()
            assertNull(reloaded.latestUnseenBannerEntry.first())
            assertEquals(2, reloaded.entries.value.size)

            // New FATAL crash re-triggers the banner.
            reloaded.recordFatalSync(
                tag = "UNCAUGHT",
                throwable = NullPointerException("boom"),
            )
            val fatalBanner = reloaded.latestUnseenBannerEntry.first()
            assertNotNull(fatalBanner)
            assertEquals(DiagnosticSeverity.FATAL, fatalBanner?.severity)

            // clearAll wipes both memory and disk.
            reloaded.clearAll()
            assertTrue(reloaded.entries.value.isEmpty())
            assertNull(reloaded.latestUnseenBannerEntry.first())

            val reloadedAfterClear = FieldDiagnosticStore(
                diagnosticsFile = diagFile,
                applicationScope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            reloadedAfterClear.loadInitialAsync()
            assertTrue(reloadedAfterClear.entries.value.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
