package com.camnam.app.receiver

import com.camnam.app.coordinator.PersistedRuntimeState
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.SafetyTimerStatus
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.VaultRepository
import com.camnam.app.gateway.FlavorCapabilities
import com.google.crypto.tink.Aead
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootReconcileTest {

    @Test
    fun directFlavorAlwaysStartsSpecialUseWatchdogOnBootAndPackageReplaced() = runTest {
        for (action in listOf(
            BootReconcileOrchestrator.ACTION_BOOT_COMPLETED,
            BootReconcileOrchestrator.ACTION_MY_PACKAGE_REPLACED,
        )) {
            val env = createHarness(isDirect = true, persisted = PersistedRuntimeState(), isPluggedIn = false)

            val outcome = env.orchestrator.handleBootBroadcast(action)
            runCurrent()

            assertFalse(outcome.ignoredAction)
            assertTrue(outcome.reconciledDispatched)
            assertTrue(outcome.watchdogStartAttempted)
            assertTrue(outcome.watchdogStarted)
            assertEquals(1, env.watchdogStartCalls)
            assertTrue(
                "Expected restoreCalls >= 1, snapshot=${env.coordinator.snapshot.value}, effects=${env.effects}",
                env.recents.restoreCalls >= 1,
            )
            assertTrue(env.effects.any { it is SafetyEffect.SweepOrphanedStagingFiles })
            assertTrue(env.effects.any { it is SafetyEffect.VerifyActiveSimsPostBoot })
            // Never starts illegal camera/microphone/location/mediaPlayback FGS on boot
            assertFalse(env.effects.any { it is SafetyEffect.StartRecording })
            assertFalse(env.effects.any { it is SafetyEffect.StartSosActive })
            assertFalse(env.effects.any { it is SafetyEffect.StartAlarmFlash })
        }
    }

    @Test
    fun playFlavorSkipsWatchdogWhenChargerAlarmIsDisarmedForZeroIdleFootprint() = runTest {
        val env = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(chargerAlarmArmed = false),
            isPluggedIn = true,
        )

        val outcome = env.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()

        assertFalse(outcome.ignoredAction)
        assertTrue(outcome.reconciledDispatched)
        assertFalse(outcome.watchdogStartAttempted)
        assertFalse(outcome.watchdogStarted)
        assertEquals(0, env.watchdogStartCalls)
        assertTrue(env.recents.restoreCalls >= 1)
        assertTrue(env.effects.any { it is SafetyEffect.SweepOrphanedStagingFiles })
        assertFalse(env.effects.any { it is SafetyEffect.VerifyActiveSimsPostBoot })
    }

    @Test
    fun playFlavorStartsWatchdogOnDemandWhenChargerAlarmArmedAndPluggedIn() = runTest {
        val env = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(chargerAlarmArmed = true),
            isPluggedIn = true,
        )

        val outcome = env.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()

        assertTrue(outcome.watchdogStartAttempted)
        assertTrue(outcome.watchdogStarted)
        assertTrue(outcome.chargerAlarmRemainsArmed)
        assertEquals(1, env.watchdogStartCalls)
        assertTrue(env.coordinator.snapshot.value.telemetry.chargerAlarmArmed)
    }

    @Test
    fun playFlavorSkipsWatchdogAndResetsChargerAlarmWhenUnpluggedDuringPowerOff() = runTest {
        val env = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(chargerAlarmArmed = true),
            isPluggedIn = false,
        )

        val outcome = env.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()

        assertFalse(outcome.watchdogStartAttempted)
        assertFalse(outcome.chargerAlarmRemainsArmed)
        assertEquals(0, env.watchdogStartCalls)
        assertFalse(env.coordinator.snapshot.value.telemetry.chargerAlarmArmed)
        assertTrue(
            env.effects.any {
                it is SafetyEffect.UpdateChargerAlarmMonitoring && !it.armed
            },
        )
    }

    @Test
    fun playColdStartRebootWhileArmed_ensureReconciledAndAwaitSettledWaitsForCoordinator() = runTest {
        val env = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(chargerAlarmArmed = true),
            isPluggedIn = true,
        )

        val chargerRemainsArmed = env.orchestrator.ensureReconciledAndAwaitSettled()

        assertTrue(chargerRemainsArmed)
        assertTrue(
            "SafetyCoordinator must have settled revision > 0 before WatchdogService checks play idle",
            env.coordinator.snapshot.value.revision > 0L,
        )
        assertTrue(env.coordinator.snapshot.value.telemetry.chargerAlarmArmed)
    }

    @Test
    fun ignoresUnsupportedAndLockedBootActions() = runTest {
        val env = createHarness(isDirect = true, persisted = PersistedRuntimeState(), isPluggedIn = true)

        val lockedOutcome = env.orchestrator.handleBootBroadcast("android.intent.action.LOCKED_BOOT_COMPLETED")
        val nullOutcome = env.orchestrator.handleBootBroadcast(null)
        runCurrent()

        assertTrue(lockedOutcome.ignoredAction)
        assertTrue(nullOutcome.ignoredAction)
        assertEquals(0, env.watchdogStartCalls)
        assertEquals(0, env.recents.restoreCalls)
        assertTrue(env.effects.isEmpty())
    }

    @Test
    fun blockedBootWatchdogFgsDispatchesFgsStartNotAllowedWithoutCrashing() = runTest {
        val env = createHarness(
            isDirect = true,
            persisted = PersistedRuntimeState(),
            isPluggedIn = false,
            watchdogStartSucceeds = false,
        )

        val outcome = env.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()

        assertTrue(outcome.watchdogStartAttempted)
        assertFalse(outcome.watchdogStarted)
        assertTrue(
            "Expected PostFgsBlockedNotice in ${env.effects}",
            env.effects.any {
                it is SafetyEffect.PostFgsBlockedNotice &&
                    it.targetService == BootReconcileOrchestrator.WATCHDOG_SERVICE_NAME
            },
        )
    }

    @Test
    fun reconcilesPendingAndStaleSafetyTimersAcrossReboot() = runTest {
        val wallNow = 1_700_000_000_000L

        // 1. Future main deadline -> re-armed
        val futureEnv = createHarness(
            isDirect = true,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = wallNow + 300_000L,
                safetyTimerGraceDeadlineEpochMs = wallNow + 360_000L,
            ),
            isPluggedIn = false,
            wallNowMs = wallNow,
        )
        futureEnv.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()
        assertTrue(futureEnv.coordinator.snapshot.value.telemetry.safetyTimer is SafetyTimerStatus.Armed)
        assertTrue(futureEnv.effects.any { it is SafetyEffect.ScheduleSafetyTimer })

        // 2. Grace expired < 30m ago -> escalates immediately (direct -> SosActive, play -> SafetyTimerAlarm)
        val recentOverdueEnv = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = wallNow - 120_000L,
                safetyTimerGraceDeadlineEpochMs = wallNow - 60_000L,
            ),
            isPluggedIn = false,
            wallNowMs = wallNow,
        )
        recentOverdueEnv.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()
        assertTrue(recentOverdueEnv.coordinator.snapshot.value.state is SafetyState.SafetyTimerAlarm)

        // 3. Grace expired >= 30m ago -> cleared cleanly without firing stale SOS
        val staleOverdueEnv = createHarness(
            isDirect = true,
            persisted = PersistedRuntimeState(
                safetyTimerMainDeadlineEpochMs = wallNow - 3_600_000L,
                safetyTimerGraceDeadlineEpochMs = wallNow - 1_800_000L,
            ),
            isPluggedIn = false,
            wallNowMs = wallNow,
        )
        staleOverdueEnv.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()
        assertEquals(SafetyState.Idle, staleOverdueEnv.coordinator.snapshot.value.state)
        assertEquals(SafetyTimerStatus.Inactive, staleOverdueEnv.coordinator.snapshot.value.telemetry.safetyTimer)
        assertEquals(
            SafetyCoordinator.NOTICE_STALE_SAFETY_TIMER_MISSED,
            staleOverdueEnv.coordinator.snapshot.value.telemetry.activeHealthNotice,
        )
    }

    @Test
    fun orphanedStagingSweepDeletesEmptyStubsAndEncryptsNonEmptyChunksAsRecovered() = runTest {
        val tempDir = createTempDirectory("camnam-boot-sweep").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val keyProvider = InMemoryVaultKeyProvider()
            val crypto = VaultCryptoEngine(keyProvider)
            val repo = VaultRepository(
                filesDir = tempDir,
                aeadProvider = { PassThroughTestAead() },
                vaultCryptoEngine = crypto,
                keyProvider = keyProvider,
                ioDispatcher = dispatcher,
            )

            repo.ensureVaultStructure()
            val emptyStub = repo.stagingFileFor("sess-crash", 1).apply { createNewFile() }
            val nonEmptyOrphan = repo.stagingFileFor("sess-crash", 2).apply {
                writeBytes("PARTIAL_MP4_STREAM_DATA_123456".encodeToByteArray())
            }

            val recoveredCount = repo.recoverOrphanedStagingFiles(nowEpochMs = 1_700_000_000_000L)

            assertEquals(1, recoveredCount)
            assertFalse(emptyStub.exists())
            assertFalse(nonEmptyOrphan.exists())

            val entries = repo.loadIndex()
            assertEquals(1, entries.size)
            assertTrue(entries.single().recovered)

            val encryptedFile = repo.mediaFileFor(entries.single().id, entries.single().mediaType)
            assertTrue(encryptedFile.exists())
            val decrypted = ByteArrayOutputStream()
            crypto.decryptFile(encryptedFile, decrypted)
            assertArrayEquals(
                "PARTIAL_MP4_STREAM_DATA_123456".encodeToByteArray(),
                decrypted.toByteArray(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun liveCoordinatorStateIsNeverClobberedByLateWatchdogReconcile() = runTest {
        // Simulate cold UI launch where user starts StealthRecord and arms Charger Alarm BEFORE
        // WatchdogService runs ensureReconciledAndAwaitSettled() with stale persisted state.
        val env = createHarness(
            isDirect = false,
            persisted = PersistedRuntimeState(chargerAlarmArmed = false),
            isPluggedIn = false,
        )

        env.coordinator.dispatch(
            com.camnam.app.coordinator.SafetyEvent.UiStartStealthRecord(elapsedMs = 1_000L),
        )
        env.coordinator.dispatch(
            com.camnam.app.coordinator.SafetyEvent.UiArmChargerAlarm(elapsedMs = 1_500L),
        )
        runCurrent()

        assertTrue(env.coordinator.snapshot.value.state is SafetyState.StealthRecord)
        assertTrue(env.coordinator.snapshot.value.telemetry.chargerAlarmArmed)

        // Verify PersistRuntimeState is emitted BEFORE UpdateChargerAlarmMonitoring (C-1 ordering).
        val persistIdx = env.effects.indexOfLast { it is SafetyEffect.PersistRuntimeState }
        val monitorIdx = env.effects.indexOfLast { it is SafetyEffect.UpdateChargerAlarmMonitoring }
        assertTrue("PersistRuntimeState must precede UpdateChargerAlarmMonitoring", persistIdx in 0 until monitorIdx)

        val effectsCountBefore = env.effects.size
        val remainsArmed = env.orchestrator.ensureReconciledAndAwaitSettled()
        runCurrent()

        assertTrue("Live chargerAlarmArmed must be preserved", remainsArmed)
        assertTrue(
            "Active StealthRecord must NEVER be wiped to Idle by late Watchdog reconcile",
            env.coordinator.snapshot.value.state is SafetyState.StealthRecord,
        )
        assertTrue(env.coordinator.snapshot.value.telemetry.chargerAlarmArmed)
        assertFalse(
            "SweepOrphanedStagingFiles must NEVER run while StealthRecord is active",
            env.effects.drop(effectsCountBefore).any { it is SafetyEffect.SweepOrphanedStagingFiles },
        )
    }

    @Test
    fun watchdogPlayTeardownPreservesHostedFallbackAlarmAndAvoidsSpuriousSpawn() {
        // Play flavor hosting a fallback alarm must NOT stop even when chargerAlarmArmed == false.
        assertFalse(
            com.camnam.app.service.WatchdogService.evaluatePlayIdleTeardown(
                runsPersistentWatchdog = false,
                reconciledReady = true,
                fallbackAlarmHosted = true,
                chargerAlarmArmed = false,
                persistedChargerRemainsArmed = false,
                coordinatorRevision = 2L,
            ),
        )
        // Once fallback alarm ends and charger is disarmed, play Watchdog stops immediately.
        assertTrue(
            com.camnam.app.service.WatchdogService.evaluatePlayIdleTeardown(
                runsPersistentWatchdog = false,
                reconciledReady = true,
                fallbackAlarmHosted = false,
                chargerAlarmArmed = false,
                persistedChargerRemainsArmed = false,
                coordinatorRevision = 3L,
            ),
        )
        // Direct flavor never stops on idle.
        assertFalse(
            com.camnam.app.service.WatchdogService.evaluatePlayIdleTeardown(
                runsPersistentWatchdog = true,
                reconciledReady = true,
                fallbackAlarmHosted = false,
                chargerAlarmArmed = false,
                persistedChargerRemainsArmed = false,
                coordinatorRevision = 3L,
            ),
        )
        // stopIfIdle / stopFallbackAlarm must be no-op when WatchdogService is not running (zero spurious spawn).
        assertEquals(
            null,
            com.camnam.app.service.WatchdogService.resolveControlActionWhenRunning(
                running = false,
                action = com.camnam.app.service.WatchdogService.ACTION_STOP_IF_IDLE,
            ),
        )
        assertEquals(
            com.camnam.app.service.WatchdogService.ACTION_STOP_IF_IDLE,
            com.camnam.app.service.WatchdogService.resolveControlActionWhenRunning(
                running = true,
                action = com.camnam.app.service.WatchdogService.ACTION_STOP_IF_IDLE,
            ),
        )
    }

    private fun TestScope.createHarness(
        isDirect: Boolean,
        persisted: PersistedRuntimeState,
        isPluggedIn: Boolean,
        watchdogStartSucceeds: Boolean = true,
        wallNowMs: Long = 1_700_000_000_000L,
        loadSafeSimulationEnabled: suspend () -> Boolean = { false },
    ): BootHarness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val recents = FakeRecentsController()
        val effects = mutableListOf<SafetyEffect>()
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = isDirect) },
            recentsVisibilityController = recents,
            effectExecutor = SafetyEffectExecutor { effect -> effects += effect },
            wallClockMs = { wallNowMs },
        )

        var startCalls = 0
        val orchestrator = BootReconcileOrchestrator(
            capabilities = FakeCapabilities(isDirect),
            loadPersistedState = { persisted },
            chargingStateProvider = ChargingStateProvider { isPluggedIn },
            watchdogLauncher = WatchdogLauncher {
                startCalls++
                watchdogStartSucceeds
            },
            safetyCoordinator = coordinator,
            elapsedClockMs = { 5_000L },
            loadSafeSimulationEnabled = loadSafeSimulationEnabled,
        )

        return BootHarness(
            coordinator = coordinator,
            orchestrator = orchestrator,
            recents = recents,
            effects = effects,
            watchdogStartCallsProvider = { startCalls },
        )
    }

    @Test
    fun coldStartOverdueTimerEscalationPreservesSafeSimulationAndFailsClosedOnReadError() = runTest {
        val wallNow = 1_700_000_000_000L
        val overdue = PersistedRuntimeState(
            safetyTimerMainDeadlineEpochMs = wallNow - 180_000L,
            safetyTimerGraceDeadlineEpochMs = wallNow - 60_000L,
        )

        val simEnv = createHarness(
            isDirect = true,
            persisted = overdue,
            isPluggedIn = false,
            wallNowMs = wallNow,
            loadSafeSimulationEnabled = { true },
        )
        simEnv.orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()
        assertTrue(simEnv.coordinator.snapshot.value.telemetry.safeSimulationEnabled)
        val simStartSos = simEnv.effects.filterIsInstance<SafetyEffect.StartSosActive>().single()
        assertTrue(simStartSos.safeSimulationEnabled)

        val errorEnv = createHarness(
            isDirect = true,
            persisted = overdue,
            isPluggedIn = false,
            wallNowMs = wallNow,
            loadSafeSimulationEnabled = { error("keystore unavailable") },
        )
        errorEnv.orchestrator.ensureReconciledAndAwaitSettled()
        runCurrent()
        assertTrue(errorEnv.coordinator.snapshot.value.telemetry.safeSimulationEnabled)
        val errStartSos = errorEnv.effects.filterIsInstance<SafetyEffect.StartSosActive>().single()
        assertTrue("Transient read error MUST fail closed to safeSimulationEnabled=true", errStartSos.safeSimulationEnabled)
    }

    @Test
    fun runBoundedBootWork_enforcesTimeoutAndCallsFinishExactlyOnce() = runTest {
        var finishCalls = 0
        var timeoutCalls = 0
        var errorCalls = 0

        val timedOut = BootReconcileOrchestrator.runBoundedBootWork(
            timeoutMs = 8_000L,
            work = { kotlinx.coroutines.delay(20_000L) },
            onFinish = { finishCalls++ },
            onTimeout = { timeoutCalls++ },
            onError = { errorCalls++ },
        )

        assertFalse(timedOut)
        assertEquals(1, finishCalls)
        assertEquals(1, timeoutCalls)
        assertEquals(0, errorCalls)

        var errFinishCalls = 0
        var capturedError: Throwable? = null
        val errored = BootReconcileOrchestrator.runBoundedBootWork(
            timeoutMs = 8_000L,
            work = { throw IllegalStateException("boot_datastore_corrupt") },
            onFinish = { errFinishCalls++ },
            onError = { capturedError = it },
        )
        assertFalse(errored)
        assertEquals(1, errFinishCalls)
        assertEquals("boot_datastore_corrupt", capturedError?.message)
    }

    @Test
    fun handleBootBroadcast_logsDiagnosticOnPersistedLoadFailureWhileFailingClosed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = SafetyCoordinator(
            scope = backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = FakeRecentsController(),
            effectExecutor = SafetyEffectExecutor { },
        )
        val diagnostics = mutableListOf<Pair<String, Throwable>>()
        val orchestrator = BootReconcileOrchestrator(
            capabilities = FakeCapabilities(isDirect = true),
            loadPersistedState = { throw IllegalStateException("keystore_boot_io_error") },
            chargingStateProvider = ChargingStateProvider { false },
            watchdogLauncher = WatchdogLauncher { true },
            safetyCoordinator = coordinator,
            elapsedClockMs = { 5_000L },
            loadSafeSimulationEnabled = { false },
            onDiagnosticError = { tag, t -> diagnostics += tag to t },
        )

        orchestrator.handleBootBroadcast(BootReconcileOrchestrator.ACTION_BOOT_COMPLETED)
        runCurrent()

        assertTrue(coordinator.snapshot.value.telemetry.safeSimulationEnabled)
        assertTrue(diagnostics.any { it.first == BootReconcileOrchestrator.TAG_BOOT_RECONCILE })
    }

    private class BootHarness(
        val coordinator: SafetyCoordinator,
        val orchestrator: BootReconcileOrchestrator,
        val recents: FakeRecentsController,
        val effects: List<SafetyEffect>,
        private val watchdogStartCallsProvider: () -> Int,
    ) {
        val watchdogStartCalls: Int get() = watchdogStartCallsProvider()
    }

    private class FakeRecentsController : RecentsVisibilityController {
        var restoreCalls = 0
        var hideCalls = 0

        override fun setExcludedFromRecents(excluded: Boolean) {
            if (excluded) hideCalls++ else restoreCalls++
        }
    }

    private class FakeCapabilities(private val isDirect: Boolean) : FlavorCapabilities {
        override val isDirectFlavor: Boolean = isDirect
        override val supportsSms: Boolean = isDirect
        override val supportsCall: Boolean = isDirect
        override val supportsLocation: Boolean = isDirect
        override val supportsDeviceAdmin: Boolean = isDirect
        override val supportsSimMonitor: Boolean = isDirect
        override val supportsTrampoline: Boolean = isDirect
        override val supportsPowerTrigger: Boolean = isDirect
        override val supportsBatteryAlerts: Boolean = isDirect
        override val supportsShizuku: Boolean = isDirect
        override val runsPersistentWatchdog: Boolean = isDirect
    }

    private class InMemoryVaultKeyProvider : VaultKeyProvider {
        private val random = SecureRandom()
        private var kek = ByteArray(32).also { random.nextBytes(it) }

        override fun wrapDek(dek: ByteArray): WrappedDek {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv = iv, ciphertextWithTag = cipher.doFinal(dek))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(kek, "AES"),
                GCMParameterSpec(128, iv),
            )
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun destroyVaultKek() {
            kek = ByteArray(32).also { random.nextBytes(it) }
        }

        override fun hasVaultKek(): Boolean = true
    }

    private class PassThroughTestAead : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray = ciphertext.copyOf()
    }
}
