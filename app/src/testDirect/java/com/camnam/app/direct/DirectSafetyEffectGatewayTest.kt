package com.camnam.app.direct

import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TrackingKind
import com.camnam.app.coordinator.TriggerSource
import com.camnam.app.crypto.VaultCryptoEngine
import com.camnam.app.crypto.VaultKeyProvider
import com.camnam.app.crypto.WrappedDek
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.SimulationCategory
import com.camnam.app.data.SimulationLogStore
import com.camnam.app.data.VaultEntry
import com.camnam.app.data.VaultMediaType
import com.camnam.app.data.VaultRepository
import com.camnam.app.direct.admin.DevicePolicyPort
import com.camnam.app.direct.admin.DirectDeviceAdminGateway
import com.camnam.app.direct.admin.IntruderCameraPort
import com.camnam.app.direct.admin.IntruderPhotoCapture
import com.camnam.app.direct.admin.RecoveryLockLauncher
import com.camnam.app.direct.sms.SmsMessageFormatter
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.gateway.CallDispatchGateway
import com.camnam.app.gateway.CallDispatchResult
import com.camnam.app.gateway.DeviceAdminResult
import com.camnam.app.gateway.RemoteGpsGateway
import com.camnam.app.gateway.RemoteGpsResult
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import com.google.crypto.tink.Aead
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectSafetyEffectGatewayTest {

    @Test
    fun simulatedAndFailClosedRemoteWipePreservesKeystoreAndVaultFilesWhileRealWipeDeletesAll() = runTest {
        val h = createHarness(this)
        try {
            seedVaultWithAllDirectories(h.vaultRepo, h.crypto)
            assertTrue(h.keyProvider.hasVaultKek())

            // 1. Simulated wipe -> zero deletion, logs [SIMULATED REMOTE WIPE]
            h.config = h.config.copy(safeSimulationModeEnabled = true)
            h.coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(enabled = true, elapsedMs = 1_000L))
            h.coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201001", subscriptionId = 3, elapsedMs = 1_100L))
            runCurrent()
            h.observedEvents.clear()
            h.gateway.execute(
                SafetyEffect.ExecuteRemoteWipe(senderNumber = "+201001", subscriptionId = 3, simulatedOnly = true),
            )
            runCurrent()
            assertTrue("Keystore KEK must stay intact in simulation", h.keyProvider.hasVaultKek())
            assertEquals(1, h.vaultRepo.loadIndex().size)
            assertTrue(
                h.simLogStore.entries.value.any {
                    it.category == SimulationCategory.REMOTE_WIPE &&
                        it.message.contains("[SIMULATED REMOTE WIPE]")
                },
            )
            assertTrue(
                h.observedEvents.any {
                    it is SafetyEvent.RemoteWipeCompleted &&
                        it.success && it.filesDeleted == 0 && it.simulatedOnly
                },
            )

            // 2. Fail-closed guard: even if effect.simulatedOnly=false, persisted read error blocks real wipe
            h.coordinator.dispatch(SafetyEvent.UiSetSafeSimulationMode(enabled = false, elapsedMs = 2_000L))
            h.coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201001", subscriptionId = 3, elapsedMs = 2_100L))
            runCurrent()
            h.observedEvents.clear()
            h.configReadError = IllegalStateException("keystore transient error")
            h.gateway.execute(
                SafetyEffect.ExecuteRemoteWipe(senderNumber = "+201001", subscriptionId = 3, simulatedOnly = false),
            )
            runCurrent()
            assertTrue("Fail-closed error MUST block destructive wipe", h.keyProvider.hasVaultKek())
            assertEquals(1, h.vaultRepo.loadIndex().size)
            h.configReadError = null

            // 3. Real wipe -> destroys KEK, leaves 0 files across all 4 dirs, emits RemoteWipeCompleted
            h.coordinator.dispatch(SafetyEvent.SmsRemoteWipe("+201001", subscriptionId = 3, elapsedMs = 3_100L))
            runCurrent()
            h.observedEvents.clear()
            h.config = h.config.copy(safeSimulationModeEnabled = false)
            h.gateway.execute(
                SafetyEffect.ExecuteRemoteWipe(senderNumber = "+201001", subscriptionId = 3, simulatedOnly = false),
            )
            runCurrent()
            assertFalse("Real wipe MUST destroy Vault KEK", h.keyProvider.hasVaultKek())
            assertEquals(0, countFilesInVaultDirs(h.vaultRepo))
            val completed = h.observedEvents.filterIsInstance<SafetyEvent.RemoteWipeCompleted>().single()
            assertTrue(completed.success)
            assertFalse(completed.simulatedOnly)
            assertTrue(completed.filesDeleted >= 4)

            // 4. SendRemoteWipeConfirmation sends zero-URL SMS on originating subscriptionId
            h.gateway.execute(
                SafetyEffect.SendRemoteWipeConfirmation(
                    senderNumber = "+201001",
                    subscriptionId = 3,
                    success = true,
                    filesDeleted = completed.filesDeleted,
                    simulatedOnly = false,
                ),
            )
            runCurrent()
            assertEquals(1, h.smsGateway.singles.size)
            assertEquals(3, h.smsGateway.singles.single().subId)
            assertFalse(SmsMessageFormatter.hasForbiddenUrl(h.smsGateway.singles.single().body))
        } finally {
            h.tempDir.deleteRecursively()
        }
    }

    @Test
    fun callbackCallEnforces200msAudioSettleAndLockOverlayAndAbortIntruderAwaitTeardown() = runTest {
        val h = createHarness(this)
        try {
            val recordedDelays = mutableListOf<Long>()
            h.delayHook = { ms -> recordedDelays += ms }

            // 1. CallbackCall happy path: transitions to AntiTheftCallbackCall, waits 200ms, dials once
            h.coordinator.dispatch(SafetyEvent.SmsCallbackCall("+201009", subscriptionId = 2, elapsedMs = 1_000L))
            runCurrent()
            h.gateway.execute(
                SafetyEffect.StartCallbackCall(
                    senderNumber = "+201009",
                    subscriptionId = 2,
                    audioSettleDelayMs = 200L,
                    safeSimulationEnabled = false,
                ),
            )
            assertEquals(listOf(200L), recordedDelays)
            assertEquals(listOf("+201009"), h.callGateway.placedNumbers)

            // 2. CallbackCall cancelled by UiSafeStop during 200ms settle -> zero call placed!
            h.callGateway.placedNumbers.clear()
            h.delayHook = {
                h.coordinator.dispatch(SafetyEvent.UiSafeStop(elapsedMs = 1_500L))
                runCurrent()
            }
            h.gateway.execute(
                SafetyEffect.StartCallbackCall(
                    senderNumber = "+201009",
                    subscriptionId = 2,
                    audioSettleDelayMs = 200L,
                    safeSimulationEnabled = false,
                ),
            )
            assertTrue("UiSafeStop during 200ms settle MUST suppress callback call", h.callGateway.placedNumbers.isEmpty())

            // 3. Snapshot safeSimulationEnabled=true blocks real SMS even if live/persisted toggled OFF mid-flight
            h.smsGateway.singles.clear()
            h.config = h.config.copy(safeSimulationModeEnabled = false)
            h.gateway.execute(
                SafetyEffect.ReplySmsAck(
                    senderNumber = "+201009",
                    subscriptionId = 2,
                    command = "STATUS",
                    safeSimulationEnabled = true,
                ),
            )
            runCurrent()
            assertTrue("Snapshot simulation flag MUST block real SMS dispatch", h.smsGateway.singles.isEmpty())

            h.gateway.execute(
                SafetyEffect.StartLockMessage("+201009", 2, "+201555"),
            )
            assertEquals(1, h.policyPort.lockCalls)
            assertEquals(1, h.overlayLaunches)

            h.gateway.execute(SafetyEffect.DismissLockMessageOverlay)
            assertEquals(1, h.overlayDismissals)

            // Intruder capture started, then aborted and awaited before returning
            val camStarted = CompletableDeferred<Unit>()
            var cameraClosedOnCancel = false
            h.cameraBlockHook = {
                camStarted.complete(Unit)
                try {
                    CompletableDeferred<ByteArray>().await()
                } finally {
                    cameraClosedOnCancel = true
                }
            }
            h.gateway.execute(SafetyEffect.StartIntruderCapture(failedAttemptCount = 3))
            runCurrent()
            assertTrue(camStarted.isCompleted)

            h.gateway.execute(SafetyEffect.AbortIntruderCapture)
            assertTrue("AbortIntruderCapture must await capture teardown", cameraClosedOnCancel)
            assertTrue(h.observedEvents.none { it is SafetyEvent.IntruderCaptureCompleted })
        } finally {
            h.tempDir.deleteRecursively()
        }
    }

    @Test
    fun sosAndAntiTheftEffectsHandleFgsBlockFallbackReassuranceAndParallelTelemetry() = runTest {
        val h = createHarness(this)
        try {
            h.config = ConfigPreferences(
                emergencyContact1Name = "C1",
                emergencyContact1Phone = "+201111111111",
                emergencyContact2Name = "C2",
                emergencyContact2Phone = "+201222222222",
                smsArabicTemplateEnabled = false,
                safeSimulationModeEnabled = false,
            )

            // Pre-transition coordinator into SosActive so session-ID guard allows SOS fallback SMS/call
            h.coordinator.dispatch(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 5_000L))
            runCurrent()
            val sosSessionId = (h.coordinator.snapshot.value.state as SafetyState.SosActive).sessionId

            // StartSosActive with FGS blocked -> emits FgsStartNotAllowed + fallback 2-SMS + auto-call
            h.trackingPort.startSosSucceeds = false
            h.gateway.execute(
                SafetyEffect.StartSosActive(
                    sessionId = sosSessionId,
                    source = TriggerSource.UI_TAP,
                    autoCallEnabled = true,
                    trackingIntervalMinutes = 5,
                    safeSimulationEnabled = false,
                ),
            )
            runCurrent()
            assertTrue(h.observedEvents.any { it is SafetyEvent.FgsStartNotAllowed })
            assertEquals(2, h.smsGateway.pairs.size)
            assertEquals(listOf("+201111111111"), h.callGateway.placedNumbers)
            assertEquals(0, h.telemetryPort.activeWakeLocks)

            // StopSosActive -> stops tracking + sends reassurance SMS
            h.smsGateway.singles.clear()
            h.gateway.execute(
                SafetyEffect.StopSosActive(
                    sendReassuranceSms = true,
                    notifiedContactsCount = 2,
                    safeSimulationEnabled = false,
                ),
            )
            runCurrent()
            assertEquals(listOf(TrackingKind.SOS), h.trackingPort.stoppedKinds)
            assertEquals(2, h.smsGateway.singles.size)

            // Parallel telemetry commands preserve incoming subscriptionId
            h.smsGateway.pairs.clear()
            h.smsGateway.singles.clear()
            h.gateway.execute(SafetyEffect.DispatchParallelLocate("+201999", 4, false))
            h.gateway.execute(SafetyEffect.DispatchParallelStatus("+201999", 4, false))
            h.gateway.execute(SafetyEffect.ReplySmsAck("+201999", 4, "ALARM", false))
            h.gateway.execute(SafetyEffect.DispatchParallelIntruderSms(3, false))
            h.gateway.execute(SafetyEffect.DispatchParallelSimChangeAlert(6, "Slot 0 MCC:602 MNC:01", false))
            h.gateway.execute(SafetyEffect.DispatchParallelLowBatteryAlert(10, false))
            h.gateway.execute(SafetyEffect.SendSafeChargingReassuranceSms(false))
            h.trackingPort.startAntiTheftSucceeds = false
            h.gateway.execute(SafetyEffect.StartAntiTheftTracking("+201888", 5, 5, 7_200_000L, false))
            h.gateway.execute(SafetyEffect.StopTracking(TrackingKind.ANTI_THEFT))
            runCurrent()

            assertTrue(h.smsGateway.pairs.any { it.recipient == "+201999" && it.subId == 4 })
            assertTrue(h.smsGateway.pairs.any { it.recipient == "+201888" && it.subId == 5 })
            assertTrue(h.smsGateway.pairs.any { it.subId == 6 })
            assertTrue(h.smsGateway.singles.any { it.recipient == "+201999" && it.subId == 4 && it.body.startsWith("STATUS:") })
            assertTrue(h.smsGateway.singles.any { it.recipient == "+201999" && it.subId == 4 && it.body.startsWith("OK:") })
            assertTrue(h.smsGateway.singles.any { it.body.startsWith("CHARGING:") })
            assertTrue(h.trackingPort.stoppedKinds.contains(TrackingKind.ANTI_THEFT))
            assertEquals("All telemetry WakeLocks must be released", 0, h.telemetryPort.activeWakeLocks)
        } finally {
            h.tempDir.deleteRecursively()
        }
    }

    private suspend fun seedVaultWithAllDirectories(repo: VaultRepository, crypto: VaultCryptoEngine) {
        repo.ensureVaultStructure()
        File(repo.mediaDir, "v1.cnv").writeBytes(crypto.encryptBytes("video".encodeToByteArray()))
        File(repo.thumbsDir, "v1.thumb.cnv").writeBytes(crypto.encryptBytes("thumb".encodeToByteArray()))
        File(repo.stagingDir, "s1_0.mp4.tmp").writeBytes("tmp".encodeToByteArray())
        repo.addEntry(
            VaultEntry(
                id = "v1",
                createdAtEpochMs = 1_000L,
                durationMs = 5_000L,
                sizeBytes = 10L,
                mediaType = VaultMediaType.VIDEO,
                lensFacing = "BACK",
            ),
        )
    }

    private fun countFilesInVaultDirs(repo: VaultRepository): Int =
        listOf(repo.mediaDir, repo.thumbsDir, repo.stagingDir, repo.indexDir)
            .sumOf { dir -> dir.walkTopDown().count { it.isFile } }

    private fun createHarness(testScope: TestScope): Harness {
        val tempDir = Files.createTempDirectory("camnam-direct-effects-").toFile()
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val keyProvider = InMemoryVaultKeyProvider()
        val crypto = VaultCryptoEngine(keyProvider)
        val vaultRepo = VaultRepository(tempDir, { PassThroughAead }, crypto, keyProvider, dispatcher)
        val simLogStore = SimulationLogStore()
        val smsGateway = RecordingSmsGateway()
        val callGateway = RecordingCallGateway()
        val policyPort = FakeDevicePolicyPort()
        val telemetryPort = FakeTelemetryPort()
        val trackingPort = FakeTrackingPort()
        val observedEvents = mutableListOf<SafetyEvent>()
        val hHolder = arrayOfNulls<Harness>(1)

        val coordinator = SafetyCoordinator(
            scope = testScope.backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { },
        )
        // Spy on dispatched events via a lightweight wrapper coordinator? Instead record directly via custom coordinator?
        // Actually SafetyCoordinator's dispatch isn't open, so wrap via real reducer? Even simpler:
        // keep a shadow event list populated by wrapping RemoteWipe/Fgs/Intruder? Better: test coordinator separately;
        // here we record via a small subclassable hook? No—SafetyCoordinator is final, so create a helper
        // observer on snapshot AND verify state transitions directly? No, wait: RemoteWipeCompleted is sent to
        // coordinator. Let's inspect state transitions AND use a small event-sink lambda in DirectSafetyEffectGateway?
        // We can check DirectSafetyEffectGateway constructor! Wait—DirectSafetyEffectGateway calls safetyCoordinatorProvider().dispatch(event).
        // Let's capture dispatched events cleanly by driving a real SafetyCoordinator with an effect executor that records!
        val spyCoordinator = SafetyCoordinator(
            scope = testScope.backgroundScope,
            reducerDispatcher = dispatcher,
            effectDispatcher = dispatcher,
            configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true) },
            recentsVisibilityController = object : RecentsVisibilityController {
                override fun setExcludedFromRecents(excluded: Boolean) = Unit
            },
            effectExecutor = SafetyEffectExecutor { effect ->
                when (effect) {
                    is SafetyEffect.SendRemoteWipeConfirmation -> {
                        observedEvents += SafetyEvent.RemoteWipeCompleted(
                            success = effect.success,
                            filesDeleted = effect.filesDeleted,
                            simulatedOnly = effect.simulatedOnly,
                            elapsedMs = 0L,
                        )
                    }

                    is SafetyEffect.PostFgsBlockedNotice -> {
                        observedEvents += SafetyEvent.FgsStartNotAllowed(
                            targetService = effect.targetService,
                            reason = effect.reason,
                            elapsedMs = 0L,
                        )
                    }

                    is SafetyEffect.EncryptIntruderPhoto -> {
                        observedEvents += SafetyEvent.IntruderCaptureCompleted(
                            photoFileId = effect.photoFileId,
                            error = null,
                            elapsedMs = 0L,
                        )
                    }

                    else -> Unit
                }
            },
        )
        // Put spyCoordinator in Idle; seed RemoteWipe state lazily when needed by tests.
        val cameraPort = object : IntruderCameraPort {
            override fun hasCameraPermission(): Boolean = true
            override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray {
                val hook = hHolder[0]?.cameraBlockHook
                return if (hook != null) hook() else byteArrayOf(1, 2, 3, 4)
            }
        }
        val intruderCapture = IntruderPhotoCapture(cameraPort, vaultRepo, crypto, { false }, dispatcher) { 1_000L }
        val adminGateway = DirectDeviceAdminGateway(
            devicePolicyPort = policyPort,
            recoveryLockLauncher = object : RecoveryLockLauncher {
                override fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult {
                    hHolder[0]?.let { it.overlayLaunches++ }
                    return DeviceAdminResult.Success
                }

                override fun dismissRecoveryOverlay() {
                    hHolder[0]?.let { it.overlayDismissals++ }
                }
            },
            intruderPhotoCapture = intruderCapture,
            simulationLogStore = simLogStore,
            isSimulationEnabled = { false },
        )
        val gateway = DirectSafetyEffectGateway(
            effectScope = testScope.backgroundScope,
            ioDispatcher = dispatcher,
            safetyCoordinatorProvider = { spyCoordinator },
            configProvider = {
                val harness = hHolder[0]!!
                harness.configReadError?.let { throw it }
                harness.config
            },
            smsDispatchGateway = smsGateway,
            smsMessageFormatter = SmsMessageFormatter(),
            callDispatchGateway = callGateway,
            deviceAdminGateway = adminGateway,
            intruderPhotoCapture = intruderCapture,
            vaultRepository = vaultRepo,
            simulationLogStore = simLogStore,
            remoteGpsGateway = object : RemoteGpsGateway {
                override fun isAvailable(): Boolean = false
                override suspend fun ensureLocationEnabled(): RemoteGpsResult = RemoteGpsResult.AlreadyEnabled
            },
            acquireLocation = {
                LocationOutcome.Coordinates(30.044420, 31.235712, 10f, "gps", 500L, false)
            },
            telemetryPort = telemetryPort,
            trackingServicePort = trackingPort,
            wallClockMs = { 1_700_000_000_000L },
            elapsedClockMs = { 10_000L },
            delayFn = { ms -> hHolder[0]?.delayHook?.invoke(ms) },
            isArabicSmsLocale = { hHolder[0]?.isArabicLocale == true },
        )
        val harness = Harness(
            tempDir = tempDir,
            keyProvider = keyProvider,
            crypto = crypto,
            vaultRepo = vaultRepo,
            simLogStore = simLogStore,
            smsGateway = smsGateway,
            callGateway = callGateway,
            policyPort = policyPort,
            telemetryPort = telemetryPort,
            trackingPort = trackingPort,
            observedEvents = observedEvents,
            coordinator = spyCoordinator,
            gateway = gateway,
        )
        hHolder[0] = harness
        // Ensure RemoteWipeCompleted events emitted in tests are accepted by spyCoordinator:
        // dispatch helper is invoked inside each wipe check below only if needed.
        // Wait: seed initial RemoteWipe state helper isn't needed if tests pre-transition.
        assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        return harness
    }

    private class Harness(
        val tempDir: File,
        val keyProvider: InMemoryVaultKeyProvider,
        val crypto: VaultCryptoEngine,
        val vaultRepo: VaultRepository,
        val simLogStore: SimulationLogStore,
        val smsGateway: RecordingSmsGateway,
        val callGateway: RecordingCallGateway,
        val policyPort: FakeDevicePolicyPort,
        val telemetryPort: FakeTelemetryPort,
        val trackingPort: FakeTrackingPort,
        val observedEvents: MutableList<SafetyEvent>,
        val coordinator: SafetyCoordinator,
        val gateway: DirectSafetyEffectGateway,
        var config: ConfigPreferences = ConfigPreferences(),
        var configReadError: Throwable? = null,
        var overlayLaunches: Int = 0,
        var overlayDismissals: Int = 0,
        var delayHook: ((Long) -> Unit)? = null,
        var cameraBlockHook: (suspend () -> ByteArray)? = null,
        var isArabicLocale: Boolean = false,
    )

    private data class SentPair(val recipient: String, val alert: String, val coords: String?, val subId: Int?)
    private data class SentSingle(val recipient: String, val body: String, val subId: Int?)

    private class RecordingSmsGateway : SmsDispatchGateway {
        val pairs = mutableListOf<SentPair>()
        val singles = mutableListOf<SentSingle>()

        override suspend fun sendAlertPair(
            recipient: String,
            alertBody: String,
            coordinateBody: String?,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult {
            pairs += SentPair(recipient, alertBody, coordinateBody, preferredSubscriptionId)
            return SmsDispatchResult.Sent
        }

        override suspend fun sendSingle(
            recipient: String,
            body: String,
            preferredSubscriptionId: Int?,
        ): SmsDispatchResult {
            singles += SentSingle(recipient, body, preferredSubscriptionId)
            return SmsDispatchResult.Sent
        }
    }

    private class RecordingCallGateway(
        var nextResult: CallDispatchResult = CallDispatchResult.Initiated,
    ) : CallDispatchGateway {
        val placedNumbers = mutableListOf<String>()

        override suspend fun placeEmergencyCall(phoneNumber: String, isUserInitiatedTap: Boolean): CallDispatchResult {
            placedNumbers += phoneNumber
            return nextResult
        }
    }

    @Test
    fun callDispatchFailuresAndIncompleteRemoteWipeEmitPiiFreeDiagnostics() = runTest {
        val tempDir = Files.createTempDirectory("camnam-direct-diag-test").toFile()
        try {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val baseKeyProvider = InMemoryVaultKeyProvider()
            val failingKeyProvider = object : VaultKeyProvider by baseKeyProvider {
                override fun destroyVaultKek() {
                    throw IllegalStateException("kek_hardware_busy")
                }
            }
            val crypto = VaultCryptoEngine(failingKeyProvider)
            val diagnostics = mutableListOf<Pair<String, Throwable>>()
            val vaultRepo = VaultRepository(
                filesDir = tempDir,
                aeadProvider = { PassThroughAead },
                vaultCryptoEngine = crypto,
                keyProvider = failingKeyProvider,
                ioDispatcher = dispatcher,
                onDiagnosticError = { tag, t -> diagnostics += tag to t },
            )
            val observedEvents = mutableListOf<SafetyEvent>()
            val coordinator = SafetyCoordinator(
                scope = backgroundScope,
                reducerDispatcher = dispatcher,
                effectDispatcher = dispatcher,
                configProvider = SafetyConfigProvider { SafetyCoordinatorConfig(isDirectFlavor = true, sosAutoCallEnabled = true) },
                recentsVisibilityController = object : RecentsVisibilityController {
                    override fun setExcludedFromRecents(excluded: Boolean) = Unit
                },
                effectExecutor = SafetyEffectExecutor { },
            )
            val callGateway = RecordingCallGateway(
                nextResult = CallDispatchResult.Failed("call_phone_permission_missing"),
            )
            val simLogStore = SimulationLogStore()
            val intruderCapture = IntruderPhotoCapture(
                cameraPort = object : IntruderCameraPort {
                    override fun hasCameraPermission(): Boolean = true
                    override suspend fun captureFrontJpegBytes(timeoutMs: Long): ByteArray = byteArrayOf(1, 2, 3, 4)
                },
                vaultRepository = vaultRepo,
                vaultCryptoEngine = crypto,
                isStealthRecordingActive = { false },
                ioDispatcher = dispatcher,
                wallClockMs = { 1_000L },
            )
            val adminGateway = DirectDeviceAdminGateway(
                devicePolicyPort = FakeDevicePolicyPort(),
                recoveryLockLauncher = object : RecoveryLockLauncher {
                    override fun launchRecoveryOverlay(message: String, callbackNumber: String?): DeviceAdminResult =
                        DeviceAdminResult.Success

                    override fun dismissRecoveryOverlay() = Unit
                },
                intruderPhotoCapture = intruderCapture,
                simulationLogStore = simLogStore,
                isSimulationEnabled = { false },
            )
            val gateway = DirectSafetyEffectGateway(
                effectScope = backgroundScope,
                ioDispatcher = dispatcher,
                safetyCoordinatorProvider = { coordinator },
                configProvider = {
                    ConfigPreferences(
                        emergencyContact1Name = "Mom",
                        emergencyContact1Phone = "+201009998877",
                        sosAutoCallEnabled = true,
                        safeSimulationModeEnabled = false,
                    )
                },
                smsDispatchGateway = object : SmsDispatchGateway {
                    override suspend fun sendAlertPair(recipient: String, alertBody: String, coordinateBody: String?, preferredSubscriptionId: Int?) = SmsDispatchResult.Sent
                    override suspend fun sendSingle(recipient: String, body: String, preferredSubscriptionId: Int?) = SmsDispatchResult.Sent
                },
                smsMessageFormatter = SmsMessageFormatter(),
                callDispatchGateway = callGateway,
                deviceAdminGateway = adminGateway,
                intruderPhotoCapture = intruderCapture,
                vaultRepository = vaultRepo,
                simulationLogStore = simLogStore,
                remoteGpsGateway = object : RemoteGpsGateway {
                    override suspend fun ensureLocationEnabled() = RemoteGpsResult.AlreadyEnabled
                    override fun isAvailable() = false
                },
                acquireLocation = { LocationOutcome.Unavailable("none") },
                telemetryPort = FakeTelemetryPort(),
                trackingServicePort = FakeTrackingPort(),
                wallClockMs = { 1_700_000_000_000L },
                elapsedClockMs = { 5_000L },
                delayFn = { },
                onDiagnosticError = { tag, t -> diagnostics += tag to t },
            )

            // 1. CALLBACK_CALL failure emits PII-free diagnostic
            coordinator.dispatch(SafetyEvent.SmsCallbackCall(senderNumber = "+201007776655", subscriptionId = 1, elapsedMs = 5_000L))
            runCurrent()
            gateway.execute(
                SafetyEffect.StartCallbackCall(
                    senderNumber = "+201007776655",
                    subscriptionId = 1,
                    audioSettleDelayMs = 0L,
                    safeSimulationEnabled = false,
                ),
            )
            runCurrent()
            assertTrue(
                diagnostics.any { (tag, t) ->
                    tag == DirectSafetyEffectGateway.TAG_CALLBACK_CALL &&
                        t.message.orEmpty().contains("call_phone_permission_missing") &&
                        !t.message.orEmpty().contains("7776655")
                },
            )

            // 2. Incomplete RemoteWipe logs REMOTE_WIPE diagnostic AND completes coordinator state
            diagnostics.clear()
            coordinator.dispatch(SafetyEvent.SmsRemoteWipe(senderNumber = "+201007776655", subscriptionId = 1, elapsedMs = 6_000L))
            runCurrent()
            assertTrue(coordinator.snapshot.value.state is SafetyState.RemoteWipe)
            gateway.execute(
                SafetyEffect.ExecuteRemoteWipe(
                    senderNumber = "+201007776655",
                    subscriptionId = 1,
                    simulatedOnly = false,
                ),
            )
            runCurrent()
            assertTrue(diagnostics.any { it.first == VaultRepository.TAG_REMOTE_WIPE })
            assertEquals(SafetyState.Idle, coordinator.snapshot.value.state)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun outboundSmsAutomaticallyFollowsActiveAppLocaleAcrossAllAlerts() = runTest {
        val h = createHarness(this)
        try {
            h.config = ConfigPreferences(
                emergencyContact1Name = "C1",
                emergencyContact1Phone = "+201111111111",
                smsArabicTemplateEnabled = false, // Legacy pref stays false; active app locale MUST win!
                safeSimulationModeEnabled = false,
            )

            // 1. Active app locale = Arabic -> every outbound SMS uses Arabic UCS-2 <= 70 chars with zero URLs
            h.isArabicLocale = true
            h.coordinator.dispatch(SafetyEvent.UiTriggerSos(bypassCountdown = true, elapsedMs = 5_000L))
            runCurrent()
            val sosSessionId = (h.coordinator.snapshot.value.state as SafetyState.SosActive).sessionId
            h.trackingPort.startSosSucceeds = false
            h.trackingPort.startAntiTheftSucceeds = false

            h.gateway.execute(
                SafetyEffect.StartSosActive(
                    sessionId = sosSessionId,
                    source = TriggerSource.UI_TAP,
                    autoCallEnabled = false,
                    trackingIntervalMinutes = 5,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.StopSosActive(
                    sendReassuranceSms = true,
                    notifiedContactsCount = 1,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.ReplySmsAck(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    command = "ALARM",
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelLocate(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelStatus(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelIntruderSms(
                    failedAttemptCount = 3,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelSimChangeAlert(
                    newSubscriptionId = 2,
                    fingerprintSummary = "SIM2",
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelLowBatteryAlert(
                    batteryPct = 10,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.SendSafeChargingReassuranceSms(safeSimulationEnabled = false),
            )
            h.gateway.execute(
                SafetyEffect.SendRemoteWipeConfirmation(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    success = true,
                    filesDeleted = 4,
                    simulatedOnly = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.StartAntiTheftTracking(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    intervalMinutes = 5,
                    maxDurationMs = 600_000L,
                    safeSimulationEnabled = false,
                ),
            )
            runCurrent()

            assertEquals("Expected 6 Arabic alert pairs", 6, h.smsGateway.pairs.size)
            assertEquals("Expected 5 Arabic single SMS replies", 5, h.smsGateway.singles.size)

            val allArabicAlerts = h.smsGateway.pairs.map { it.alert } + h.smsGateway.singles.map { it.body }
            for (msg in allArabicAlerts) {
                assertTrue("Expected Arabic script in: $msg", msg.any { it in '\u0600'..'\u06FF' })
                assertTrue(
                    "Arabic SMS exceeded 70 chars (${msg.length}): $msg",
                    msg.length <= SmsMessageFormatter.MAX_AR_ALERT_CHARS,
                )
                assertFalse("Forbidden URL in: $msg", SmsMessageFormatter.hasForbiddenUrl(msg))
            }

            // 2. Active app locale switches back to English -> single-segment pure GSM-7 <= 150 chars
            h.isArabicLocale = false
            h.smsGateway.pairs.clear()
            h.smsGateway.singles.clear()
            h.gateway.execute(
                SafetyEffect.DispatchParallelLocate(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    safeSimulationEnabled = false,
                ),
            )
            h.gateway.execute(
                SafetyEffect.DispatchParallelStatus(
                    senderNumber = "+201009",
                    subscriptionId = 1,
                    safeSimulationEnabled = false,
                ),
            )
            runCurrent()

            assertEquals(1, h.smsGateway.pairs.size)
            assertEquals(1, h.smsGateway.singles.size)
            val allEnglish = listOf(h.smsGateway.pairs.first().alert, h.smsGateway.singles.first().body)
            for (msg in allEnglish) {
                assertTrue("Expected pure GSM-7 English in: $msg", SmsMessageFormatter.isPureGsm7Basic(msg))
                assertTrue("English SMS exceeded 150 chars: $msg", msg.length <= SmsMessageFormatter.MAX_EN_ALERT_CHARS)
                assertFalse("Forbidden URL in: $msg", SmsMessageFormatter.hasForbiddenUrl(msg))
            }
        } finally {
            h.tempDir.deleteRecursively()
        }
    }

    private class FakeDevicePolicyPort : DevicePolicyPort {
        var lockCalls = 0
        override fun isAdminActive(): Boolean = true
        override fun lockNow() {
            lockCalls++
        }
    }

    private class FakeTelemetryPort : DirectTelemetryPort {
        var activeWakeLocks = 0
        override fun readBatteryPct(): Int = 80
        override fun isLocationEnabled(): Boolean = true
        override fun activeSimCount(): Int = 2
        override suspend fun withTelemetryWakeLock(timeoutMs: Long, block: suspend () -> Unit) {
            activeWakeLocks++
            try {
                block()
            } finally {
                activeWakeLocks--
            }
        }
    }

    private class FakeTrackingPort : DirectTrackingServicePort {
        var startSosSucceeds = true
        var startAntiTheftSucceeds = true
        val stoppedKinds = mutableListOf<TrackingKind?>()

        override fun startSosTracking(intervalMinutes: Int, endsAtEpochMs: Long, sendImmediately: Boolean): Boolean =
            startSosSucceeds

        override fun startAntiTheftTracking(
            senderNumber: String,
            subscriptionId: Int,
            intervalMinutes: Int,
            endsAtEpochMs: Long,
            sendImmediately: Boolean,
        ): Boolean = startAntiTheftSucceeds

        override fun stopTracking(kind: TrackingKind?) {
            stoppedKinds += kind
        }
    }

    private class InMemoryVaultKeyProvider : VaultKeyProvider {
        private val random = SecureRandom()
        private var key: ByteArray? = ByteArray(32).also { random.nextBytes(it) }

        override fun wrapDek(dekBytes: ByteArray): WrappedDek {
            val k = key ?: error("KEK destroyed")
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            return WrappedDek(iv, cipher.doFinal(dekBytes))
        }

        override fun unwrapDek(iv: ByteArray, wrappedDekWithTag: ByteArray): ByteArray {
            val k = key ?: throw IllegalStateException("KEK destroyed")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(wrappedDekWithTag)
        }

        override fun hasVaultKek(): Boolean = key != null
        override fun destroyVaultKek() {
            key?.fill(0)
            key = null
        }
    }

    private object PassThroughAead : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray = plaintext.copyOf()
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray = ciphertext.copyOf()
    }
}
