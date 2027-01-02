package com.camnam.app.widget

import com.camnam.app.compat.LocaleCompat
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TriggerSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalSurfaceSyncCoordinatorTest {

    private fun baseFingerprint(
        state: SafetyState = SafetyState.Idle,
        safeSimulationEnabled: Boolean = false,
        hasCameraPermission: Boolean = true,
        languageTag: String = LocaleCompat.LANG_EN,
        neutralTitle: String = "",
        neutralIconId: Int = 0,
    ) = ExternalSurfaceFingerprint(
        state = state,
        safeSimulationEnabled = safeSimulationEnabled,
        hasCameraPermission = hasCameraPermission,
        languageTag = languageTag,
        neutralTitle = neutralTitle,
        neutralIconId = neutralIconId,
    )

    @Test
    fun syncIfChangedRunsOnceAndSkipsRedundantUnchangedResumes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()
        var currentFingerprint = baseFingerprint()

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            fingerprintProvider = { currentFingerprint },
            syncWidgetsAction = { calls += "widgets" },
            requestTileSyncAction = { calls += "tile" },
        )

        // First sync runs asynchronously on ioDispatcher (zero shortcuts per DEC-01).
        val job1 = coordinator.syncIfChanged()
        assertEquals(emptyList<String>(), calls)
        scope.runCurrent()
        assertEquals(true, job1.isCompleted)
        assertEquals(listOf("widgets", "tile"), calls)

        // Identical consecutive onResume() calls MUST skip redundant widget & tile IPCs (ISS-16).
        coordinator.syncIfChanged()
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(listOf("widgets", "tile"), calls)

        // Changing camera permission triggers a fresh sync.
        currentFingerprint = currentFingerprint.copy(hasCameraPermission = false)
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(listOf("widgets", "tile", "widgets", "tile"), calls)

        // Changing active app locale triggers a fresh sync.
        currentFingerprint = currentFingerprint.copy(languageTag = LocaleCompat.LANG_AR)
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(6, calls.size)

        // Changing Safe Simulation mode triggers a fresh sync.
        currentFingerprint = currentFingerprint.copy(safeSimulationEnabled = true)
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(8, calls.size)

        // Changing coordinator state triggers a fresh sync.
        currentFingerprint = currentFingerprint.copy(
            state = SafetyState.StealthRecord(
                sessionId = "s-1",
                startedAtElapsedMs = 100L,
                lensFacing = CameraLens.BACK,
                audioEnabled = true,
                torchEnabled = false,
                source = TriggerSource.UI_TAP,
            ),
        )
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(10, calls.size)

        // Changing neutral title/icon triggers a fresh sync.
        currentFingerprint = currentFingerprint.copy(neutralTitle = "Device Care", neutralIconId = 2)
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(12, calls.size)

        // Unchanged resume after all mutations is skipped again.
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(12, calls.size)
    }

    @Test
    fun syncAllForcesSyncAndUpdatesCachedFingerprintForSubsequentResumes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()
        val fingerprint = baseFingerprint(languageTag = LocaleCompat.LANG_AR)

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            fingerprintProvider = { fingerprint },
            syncWidgetsAction = { calls += "widgets" },
            requestTileSyncAction = { calls += "tile" },
        )

        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(listOf("widgets", "tile"), calls)

        // Explicit forced sync (e.g., language selection) still runs even if fingerprint matches.
        coordinator.syncAll()
        scope.runCurrent()
        assertEquals(listOf("widgets", "tile", "widgets", "tile"), calls)

        // Subsequent unchanged onResume() after recreation is skipped cleanly.
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(4, calls.size)
    }

    @Test
    fun syncIfChangedIsolatesWidgetFailureAndRetriesOnNextResume() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()
        var failWidget = true

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            fingerprintProvider = { baseFingerprint() },
            syncWidgetsAction = {
                if (failWidget) {
                    calls += "widgets_throw"
                    error("transient AppWidgetManager error")
                } else {
                    calls += "widgets"
                }
            },
            requestTileSyncAction = { calls += "tile" },
        )

        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(listOf("widgets_throw", "tile"), calls)

        // Because widgets failed, fingerprint was NOT latched — next resume recovers cleanly.
        failWidget = false
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(listOf("widgets_throw", "tile", "widgets", "tile"), calls)

        // Once both surfaces succeed, subsequent unchanged resume is skipped.
        coordinator.syncIfChanged()
        scope.runCurrent()
        assertEquals(4, calls.size)
    }
}
