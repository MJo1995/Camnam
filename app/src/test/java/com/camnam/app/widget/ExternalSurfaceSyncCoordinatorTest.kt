package com.camnam.app.widget

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalSurfaceSyncCoordinatorTest {

    @Test
    fun syncAllRunsAllThreeSurfacesAsynchronouslyOnProvidedDispatcher() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            syncWidgetsAction = { calls += "widgets" },
            requestTileSyncAction = { calls += "tile" },
            syncShortcutsAction = { calls += "shortcuts" },
        )

        val job = coordinator.syncAll(includeShortcuts = true)
        assertEquals(emptyList<String>(), calls)

        scope.runCurrent()
        assertEquals(true, job.isCompleted)
        assertEquals(listOf("widgets", "tile", "shortcuts"), calls)
    }

    @Test
    fun syncAllSkipsShortcutsWhenIncludeShortcutsIsFalse() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            syncWidgetsAction = { calls += "widgets" },
            requestTileSyncAction = { calls += "tile" },
            syncShortcutsAction = { calls += "shortcuts" },
        )

        coordinator.syncAll(includeShortcuts = false)
        scope.runCurrent()

        assertEquals(listOf("widgets", "tile"), calls)
    }

    @Test
    fun syncAllIsolatesWidgetFailureSoTileAndShortcutsStillSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(ioDispatcher)
        val calls = mutableListOf<String>()

        val coordinator = ExternalSurfaceSyncCoordinator(
            applicationScope = scope,
            ioDispatcher = ioDispatcher,
            syncWidgetsAction = {
                calls += "widgets_throw"
                error("transient AppWidgetManager error")
            },
            requestTileSyncAction = { calls += "tile" },
            syncShortcutsAction = { calls += "shortcuts" },
        )

        coordinator.syncAll(includeShortcuts = true)
        scope.runCurrent()

        assertEquals(listOf("widgets_throw", "tile", "shortcuts"), calls)
    }
}
