package com.camnam.app.di

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.camnam.app.R
import com.camnam.app.compat.AndroidRecentsVisibilityController
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CompatLayer
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.CooldownGuard
import com.camnam.app.coordinator.PowerButtonAction
import com.camnam.app.coordinator.RecentsVisibilityController
import com.camnam.app.coordinator.SafetyConfigProvider
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyCoordinatorConfig
import com.camnam.app.coordinator.SafetyEffect
import com.camnam.app.coordinator.SafetyEffectExecutor
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.data.RuntimeStateRepo
import com.camnam.app.data.VaultRepository
import com.camnam.app.engine.alarm.SirenStrobeEngine
import com.camnam.app.engine.recording.RecordingEngine
import com.camnam.app.engine.timer.SafetyTimerEngine
import com.camnam.app.gateway.DeviceAdminGateway
import com.camnam.app.gateway.FlavorCapabilities
import com.camnam.app.gateway.FlavorSafetyEffectGateway
import com.camnam.app.gateway.FullScreenIntentGateway
import com.camnam.app.gateway.SimMonitorGateway
import com.camnam.app.gateway.TrampolineLaunchGateway
import com.camnam.app.gateway.TrampolineLaunchResult
import com.camnam.app.receiver.AndroidChargingStateProvider
import com.camnam.app.receiver.AndroidWatchdogLauncher
import com.camnam.app.receiver.ChargingStateProvider
import com.camnam.app.receiver.WatchdogLauncher
import com.camnam.app.service.AlarmMode
import com.camnam.app.service.AlarmService
import com.camnam.app.service.RecordingService
import com.camnam.app.service.WatchdogService
import com.camnam.app.ui.MainActivity
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

@Module
@InstallIn(SingletonComponent::class)
abstract class CoordinatorBindingsModule {

    @Binds
    @Singleton
    abstract fun bindRecentsVisibilityController(
        impl: AndroidRecentsVisibilityController,
    ): RecentsVisibilityController

    @Binds
    @Singleton
    abstract fun bindWatchdogLauncher(
        impl: AndroidWatchdogLauncher,
    ): WatchdogLauncher

    @Binds
    @Singleton
    abstract fun bindChargingStateProvider(
        impl: AndroidChargingStateProvider,
    ): ChargingStateProvider
}

@Module
@InstallIn(SingletonComponent::class)
object CoordinatorModule {

    private const val FGS_BLOCKED_CHANNEL_ID = "camnam_fgs_blocked_channel"
    private const val FGS_BLOCKED_NOTIFICATION_ID = NotificationCompatExt.NotificationIds.FGS_BLOCKED
    private const val REQUEST_CODE_FGS_BLOCKED = NotificationCompatExt.NotificationIds.FGS_BLOCKED
    private const val TAG_CONFIG_PREFS = "CONFIG_PREFS"
    private const val TAG_COORDINATOR_EFFECT = "COORDINATOR_EFFECT"
    private const val TAG_RUNTIME_PERSIST = "RUNTIME_PERSIST"
    private const val TAG_NOTIF_POST = "NOTIF_POST"
    private const val TAG_SIM_MONITOR = "SIM_MONITOR"

    @Provides
    @Singleton
    fun provideSafetyConfigProvider(
        @ApplicationContext context: Context,
        capabilities: FlavorCapabilities,
        configPreferencesRepo: ConfigPreferencesRepo,
        deviceAdminGateway: DeviceAdminGateway,
        fieldDiagnosticStore: FieldDiagnosticStore,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): SafetyConfigProvider {
        // Non-blocking in-memory mirror of encrypted ConfigPreferences so the reducer
        // reads current user settings synchronously without ever calling runBlocking.
        val cachedPrefs = MutableStateFlow(ConfigPreferences())
        val prefsLock = Any()
        var collectorEmitted = false
        applicationScope.launch(ioDispatcher) {
            try {
                val initial = configPreferencesRepo.current()
                synchronized(prefsLock) {
                    if (!collectorEmitted) {
                        cachedPrefs.value = initial
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                fieldDiagnosticStore.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = TAG_CONFIG_PREFS,
                    throwable = t,
                )
            }
        }
        applicationScope.launch(ioDispatcher) {
            configPreferencesRepo.data
                .catch { t ->
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = TAG_CONFIG_PREFS,
                        throwable = t,
                    )
                    emit(cachedPrefs.value)
                }
                .collect { prefs ->
                    synchronized(prefsLock) {
                        collectorEmitted = true
                        cachedPrefs.value = prefs
                    }
                }
        }
        return SafetyConfigProvider {
            val prefs = cachedPrefs.value
            val powerAction = when (prefs.power4xAction.trim().uppercase(Locale.ROOT)) {
                "STEALTH_RECORD" -> PowerButtonAction.STEALTH_RECORD
                "SOS" -> PowerButtonAction.SOS
                else -> PowerButtonAction.DISABLED
            }
            val lens = if (prefs.recLens.trim().equals("FRONT", ignoreCase = true)) {
                CameraLens.FRONT
            } else {
                CameraLens.BACK
            }
            val dndGranted = runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.isNotificationPolicyAccessGranted == true
            }.getOrDefault(false)
            val hasCameraPermission = runCatching {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            SafetyCoordinatorConfig(
                isDirectFlavor = capabilities.isDirectFlavor,
                powerButtonAction = powerAction,
                sosCountdownSeconds = prefs.sosCountdownSec,
                sosBypassCountdown = prefs.sosBypassCountdown,
                sosAutoCallEnabled = prefs.sosAutoCallEnabled,
                emergencyContactsCount = prefs.emergencyContacts().size,
                sosTrackingIntervalMinutes = prefs.sosTrackingIntervalMin.coerceAtLeast(1),
                antiTheftTrackingIntervalMinutes = prefs.sosTrackingIntervalMin.coerceAtLeast(1),
                recordingLens = lens,
                recordingAudioEnabled = prefs.recAudioEnabled,
                recordingTorchDefault = false,
                dndOverrideEnabled = dndGranted,
                deviceAdminActive = deviceAdminGateway.isAdminActive(),
                canStartRecording = hasCameraPermission,
                safeChargingReassuranceEnabled = prefs.safeChargingReassuranceEnabled,
            )
        }
    }

    @Provides
    @Singleton
    fun provideSafetyEffectExecutor(
        @ApplicationContext context: Context,
        capabilities: FlavorCapabilities,
        runtimeStateRepo: RuntimeStateRepo,
        vaultRepository: VaultRepository,
        simMonitorGateway: SimMonitorGateway,
        trampolineLaunchGateway: TrampolineLaunchGateway,
        flavorSafetyEffectGateway: FlavorSafetyEffectGateway,
        fullScreenIntentGateway: FullScreenIntentGateway,
        watchdogLauncher: WatchdogLauncher,
        recordingEngine: RecordingEngine,
        sirenStrobeEngine: SirenStrobeEngine,
        safetyTimerEngine: SafetyTimerEngine,
        fieldDiagnosticStore: FieldDiagnosticStore,
        safetyCoordinatorProvider: Provider<SafetyCoordinator>,
        @ApplicationScope applicationScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ): SafetyEffectExecutor = SafetyEffectExecutor { effect ->
        fun startAlarmWithWatchdogFallback(
            mode: AlarmMode,
            withTorch: Boolean,
            overrideDnd: Boolean,
        ) {
            val started = AlarmService.start(
                context = context,
                mode = mode,
                withTorch = withTorch,
                overrideDnd = overrideDnd,
            )
            if (!started) {
                val hostedInWatchdog = WatchdogService.startFallbackAlarm(
                    context = context,
                    mode = mode,
                    withTorch = withTorch,
                    overrideDnd = overrideDnd,
                )
                if (!hostedInWatchdog) {
                    // Last-resort direct playback + high-priority notification so alarm never silently fails.
                    sirenStrobeEngine.start(withTorch = withTorch, overrideDnd = overrideDnd)
                    val notification = AlarmService.buildAlarmNotification(
                        context = context,
                        mode = mode,
                        isDirectFlavor = capabilities.isDirectFlavor,
                        fullScreenIntentGateway = fullScreenIntentGateway,
                    )
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val notificationId = AlarmService.notificationIdFor(mode, isFallback = true)
                    runCatching {
                        manager?.notify(notificationId, notification)
                    }.onFailure { t ->
                        fieldDiagnosticStore.recordAsync(
                            severity = DiagnosticSeverity.ENGINE_ERROR,
                            tag = TAG_NOTIF_POST,
                            throwable = t,
                        )
                    }
                }
            }
        }

        fun postFgsBlockedNotification(targetService: String) {
            val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(context)
            NotificationCompatExt.ensureChannel(
                context = context,
                channelId = FGS_BLOCKED_CHANNEL_ID,
                name = localizedContext.getString(R.string.notif_channel_fgs_blocked_name),
                description = localizedContext.getString(R.string.notif_channel_fgs_blocked_desc),
                importance = NotificationManager.IMPORTANCE_HIGH,
                silent = false,
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
            )
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val contentIntent = NotificationCompatExt.createContentActivityPendingIntent(
                context = context,
                requestCode = REQUEST_CODE_FGS_BLOCKED,
                intent = launchIntent,
                mode = BalStartMode.ALLOW_IF_VISIBLE,
            )
            val notification = NotificationCompat.Builder(context, FGS_BLOCKED_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_neutral_shield)
                .setContentTitle(localizedContext.getString(R.string.notif_fgs_blocked_title))
                .setContentText(localizedContext.getString(R.string.notif_fgs_blocked_text, targetService))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            val manager = context.getSystemService(NotificationManager::class.java)
            runCatching { manager?.notify(FGS_BLOCKED_NOTIFICATION_ID, notification) }
                .onFailure { t ->
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = TAG_NOTIF_POST,
                        throwable = t,
                    )
                }
        }

        when (effect) {
            is SafetyEffect.StartRecording -> {
                val needsTrampoline = capabilities.supportsTrampoline &&
                    CompatLayer.isDeviceLockedOrScreenOff(context)
                if (!needsTrampoline) {
                    val directStarted = RecordingService.start(
                        context = context,
                        sessionId = effect.sessionId,
                        lensFacing = effect.lensFacing,
                        audioEnabled = effect.audioEnabled,
                        torchEnabled = effect.torchEnabled,
                    )
                    if (directStarted) return@SafetyEffectExecutor
                }
                applicationScope.launch(ioDispatcher) {
                    val activeState = safetyCoordinatorProvider.get().snapshot.value.state
                    if (activeState !is com.camnam.app.coordinator.SafetyState.StealthRecord ||
                        activeState.sessionId != effect.sessionId
                    ) {
                        return@launch
                    }
                    var started = false
                    if (capabilities.supportsTrampoline) {
                        val trampolineResult = trampolineLaunchGateway.launchRecordingFromLockScreen(
                            sessionId = effect.sessionId,
                            lensFacing = effect.lensFacing,
                            audioEnabled = effect.audioEnabled,
                            torchEnabled = effect.torchEnabled,
                        )
                        started = trampolineResult == TrampolineLaunchResult.Launched ||
                            trampolineResult == TrampolineLaunchResult.AcceptedUnconfirmed
                    }
                    if (!started && needsTrampoline) {
                        val latestState = safetyCoordinatorProvider.get().snapshot.value.state
                        if (latestState !is com.camnam.app.coordinator.SafetyState.StealthRecord ||
                            latestState.sessionId != effect.sessionId
                        ) {
                            return@launch
                        }
                        started = RecordingService.start(
                            context = context,
                            sessionId = effect.sessionId,
                            lensFacing = effect.lensFacing,
                            audioEnabled = effect.audioEnabled,
                            torchEnabled = effect.torchEnabled,
                        )
                    }
                    if (!started) {
                        safetyCoordinatorProvider.get().dispatch(
                            SafetyEvent.FgsStartNotAllowed(
                                targetService = RecordingService.SERVICE_NAME,
                                reason = "Background camera/microphone FGS start blocked",
                                elapsedMs = SystemClock.elapsedRealtime(),
                            ),
                        )
                    }
                }
            }

            is SafetyEffect.ToggleRecordingTorch -> {
                recordingEngine.setTorchEnabled(effect.sessionId, effect.enabled)
            }

            is SafetyEffect.FlushRecording -> {
                val result = recordingEngine.stopAndFinalizeAtomic(
                    sessionId = effect.sessionId,
                    discardStaging = effect.discardStaging,
                )
                RecordingService.stop(context)
                safetyCoordinatorProvider.get().dispatch(
                    SafetyEvent.MediaFlushCompleted(
                        sessionId = result.sessionId,
                        encryptedFileId = result.encryptedFileId,
                        error = result.error,
                        elapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
            }

            is SafetyEffect.StartSafetyTimerAlarm -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.SAFETY_TIMER_ALARM,
                    withTorch = false,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartAlarmFlash -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.ANTI_THEFT_ALARM_FLASH,
                    withTorch = true,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartManualSiren -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.MANUAL_SIREN,
                    withTorch = effect.withTorch,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StartChargerAlarm -> {
                startAlarmWithWatchdogFallback(
                    mode = AlarmMode.CHARGER_ALARM,
                    withTorch = false,
                    overrideDnd = effect.dndOverridden,
                )
            }

            is SafetyEffect.StopAlarmAndTorch -> {
                // Guarantee torch strobe coroutine exits and LED turns off before any subsequent
                // StartRecording or StartCallbackCall effect acquires hardware.
                sirenStrobeEngine.stopAndAwaitTorchOff(
                    restoreVolumeAndDnd = effect.restoreVolumeAndDnd,
                )
                AlarmService.stop(context)
                WatchdogService.stopFallbackAlarm(
                    context = context,
                    restoreVolumeAndDnd = effect.restoreVolumeAndDnd,
                )
                NotificationCompatExt.cancelNotification(context, AlarmService.FALLBACK_NOTIFICATION_ID)
                NotificationCompatExt.cancelNotification(context, AlarmService.CHARGER_NOTIFICATION_ID)
            }

            is SafetyEffect.ScheduleSafetyTimer -> {
                safetyTimerEngine.scheduleMainExpiry(effect.mainDeadlineEpochMs)
            }

            is SafetyEffect.ScheduleSafetyTimerGrace -> {
                safetyTimerEngine.scheduleGraceExpiry(effect.graceDeadlineEpochMs)
            }

            SafetyEffect.CancelSafetyTimerAlarms -> {
                safetyTimerEngine.cancelAll()
            }

            SafetyEffect.NotifySafetyTimerGraceCheckIn -> {
                safetyTimerEngine.postGraceCheckInNotification()
            }

            is SafetyEffect.PersistRuntimeState -> {
                try {
                    runtimeStateRepo.persist(effect.persisted)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    fieldDiagnosticStore.recordAsync(
                        severity = DiagnosticSeverity.ENGINE_ERROR,
                        tag = TAG_RUNTIME_PERSIST,
                        throwable = t,
                    )
                }
            }

            SafetyEffect.SweepOrphanedStagingFiles -> {
                applicationScope.launch(ioDispatcher) {
                    try {
                        vaultRepository.recoverOrphanedStagingFiles()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        fieldDiagnosticStore.recordAsync(
                            severity = DiagnosticSeverity.ENGINE_ERROR,
                            tag = VaultRepository.TAG_VAULT_RECOVERY,
                            throwable = t,
                        )
                    }
                }
            }

            SafetyEffect.VerifyActiveSimsPostBoot -> {
                if (capabilities.supportsSimMonitor) {
                    try {
                        simMonitorGateway.verifyActiveSims()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        fieldDiagnosticStore.recordAsync(
                            severity = DiagnosticSeverity.ENGINE_ERROR,
                            tag = TAG_SIM_MONITOR,
                            throwable = t,
                        )
                    }
                }
            }

            is SafetyEffect.UpdateChargerAlarmMonitoring -> {
                if (effect.armed) {
                    watchdogLauncher.startWatchdog()
                } else if (!capabilities.runsPersistentWatchdog) {
                    WatchdogService.stopIfIdle(context)
                }
            }

            is SafetyEffect.PostFgsBlockedNotice -> {
                postFgsBlockedNotification(effect.targetService)
            }

            else -> {
                flavorSafetyEffectGateway.execute(effect)
            }
        }
    }

    @Provides
    @Singleton
    fun provideCooldownGuard(): CooldownGuard = CooldownGuard()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideSafetyCoordinator(
        @ApplicationScope applicationScope: CoroutineScope,
        @DefaultDispatcher defaultDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        configProvider: SafetyConfigProvider,
        recentsVisibilityController: RecentsVisibilityController,
        effectExecutor: SafetyEffectExecutor,
        cooldownGuard: CooldownGuard,
        fieldDiagnosticStore: FieldDiagnosticStore,
    ): SafetyCoordinator = SafetyCoordinator(
        scope = applicationScope,
        reducerDispatcher = defaultDispatcher.limitedParallelism(1),
        effectDispatcher = ioDispatcher.limitedParallelism(1),
        configProvider = configProvider,
        recentsVisibilityController = recentsVisibilityController,
        effectExecutor = effectExecutor,
        cooldownGuard = cooldownGuard,
        onEffectFailure = { effect, throwable ->
            val effectName = effect::class.java.simpleName.ifBlank { "SafetyEffect" }
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.ENGINE_ERROR,
                tag = TAG_COORDINATOR_EFFECT,
                throwable = IllegalStateException(
                    "$effectName failed: ${throwable.message ?: throwable::class.java.simpleName}",
                    throwable,
                ),
            )
        },
    )
}
