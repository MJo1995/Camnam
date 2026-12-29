package com.camnam.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.camnam.app.R
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.NotificationCompatExt.configureChronometerRecording
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.coordinator.CameraLens
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.di.ApplicationScope
import com.camnam.app.di.IoDispatcher
import com.camnam.app.engine.recording.RecordingCallbacks
import com.camnam.app.engine.recording.RecordingConfig
import com.camnam.app.engine.recording.RecordingEngine
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Headless Stealth Recording Foreground Service (`foregroundServiceType="camera|microphone"`,
 * dynamically narrowed to `camera` only when audio is disabled or `RECORD_AUDIO` is ungranted).
 *
 * Invariants (`ARCHITECTURE.md §2.3, §3.1`, `BUILD_AND_TEST_PLAN.md §1 Phase 2.3`):
 * - Promotes synchronously inside `onStartCommand` within the 5-second FGS SLA.
 * - Uses a SINGLE ongoing chronometer notification (`setUsesChronometer(true)`, `setWhen(startMs)`,
 *   `setOnlyAlertOnce(true)`) with **zero** 1-second `notify()` or `file.length()` polling loops.
 * - Owns the headless [RecordingEngine] session so recording survives screen-off and Doze.
 * - Routes all hardware faults, `< 250 MB` storage cutoffs, `<= 3%` battery cutoffs, and FGS blocks
 *   back to [SafetyCoordinator].
 */
@AndroidEntryPoint
class RecordingService : Service() {

    @Inject
    lateinit var recordingEngine: RecordingEngine

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val serviceScope by lazy { CoroutineScope(SupervisorJob() + ioDispatcher) }

    @Volatile
    private var activeStartWallClockMs: Long = 0L

    @Volatile
    private var activeFgsType: CamNamFgsType = CamNamFgsType.CAMERA

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStartAction(intent)
            ACTION_TOGGLE_TORCH -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
                val enabled = intent.getBooleanExtra(EXTRA_TORCH_ENABLED, false)
                if (sessionId.isNotBlank()) {
                    recordingEngine.setTorchEnabled(sessionId, enabled)
                }
            }

            ACTION_FLUSH_AND_STOP -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                    ?: recordingEngine.activeSessionId.value
                val discardStaging = intent.getBooleanExtra(EXTRA_DISCARD_STAGING, false)
                handleFlushAndStop(sessionId, discardStaging)
            }

            else -> {
                if (recordingEngine.activeSessionId.value == null) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val danglingSessionId = recordingEngine.activeSessionId.value
        if (danglingSessionId != null) {
            applicationScope.launch(ioDispatcher) {
                val result = recordingEngine.stopAndFinalizeAtomic(
                    sessionId = danglingSessionId,
                    discardStaging = false,
                )
                safetyCoordinator.dispatch(
                    SafetyEvent.MediaFlushCompleted(
                        sessionId = result.sessionId,
                        encryptedFileId = result.encryptedFileId,
                        error = result.error,
                        elapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleStartAction(intent: Intent) {
        val confirmId = intent.getStringExtra(EXTRA_CONFIRM_ID)
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        if (sessionId.isBlank()) {
            completeStartConfirmation(confirmId, false)
            stopSelf()
            return
        }
        if (recordingEngine.activeSessionId.value == sessionId) {
            completeStartConfirmation(confirmId, true)
            return
        }

        val lens = parseLens(intent.getStringExtra(EXTRA_LENS_FACING))
        val audioRequested = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, true)
        val torchRequested = intent.getBooleanExtra(EXTRA_TORCH_ENABLED, false)

        val hasRecordAudioPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        val fgsType = resolveFgsType(
            audioEnabled = audioRequested,
            hasRecordAudioPermission = hasRecordAudioPermission,
        )
        val startWallClockMs = System.currentTimeMillis()
        activeStartWallClockMs = startWallClockMs
        activeFgsType = fgsType

        // Synchronously promote to foreground before any async I/O (5-second FGS SLA).
        val promoted = promoteToForeground(
            startWallClockMs = startWallClockMs,
            fgsType = fgsType,
            customTitle = null,
        )
        if (!promoted) {
            completeStartConfirmation(confirmId, false)
            safetyCoordinator.dispatch(
                SafetyEvent.FgsStartNotAllowed(
                    targetService = SERVICE_NAME,
                    reason = "startForeground rejected for $fgsType",
                    elapsedMs = SystemClock.elapsedRealtime(),
                ),
            )
            stopSelf()
            return
        }

        completeStartConfirmation(confirmId, true)

        serviceScope.launch {
            if (!isSessionActiveInCoordinator(sessionId)) {
                ServiceCompatExt.stopForegroundCompat(this@RecordingService, removeNotification = true)
                stopSelf()
                return@launch
            }

            val prefs = runCatching { configPreferencesRepo.current() }.getOrNull()
            if (!isSessionActiveInCoordinator(sessionId)) {
                ServiceCompatExt.stopForegroundCompat(this@RecordingService, removeNotification = true)
                stopSelf()
                return@launch
            }

            val customTitle = prefs?.neutralNotificationTitle?.takeIf { it.isNotBlank() }
            if (customTitle != null) {
                // Single one-time neutral title refresh preserving the original chronometer base.
                promoteToForeground(
                    startWallClockMs = activeStartWallClockMs,
                    fgsType = activeFgsType,
                    customTitle = customTitle,
                )
            }

            val effectiveAudio = audioRequested && hasRecordAudioPermission
            val config = if (prefs != null) {
                RecordingConfig.fromPreferences(
                    prefs = prefs,
                    lensOverride = lens,
                    audioOverride = effectiveAudio,
                    torchOverride = torchRequested,
                )
            } else {
                RecordingConfig(
                    lensFacing = lens,
                    audioEnabled = effectiveAudio,
                    torchEnabled = torchRequested,
                )
            }

            val started = recordingEngine.startRecording(
                sessionId = sessionId,
                config = config,
                callbacks = object : RecordingCallbacks {
                    override fun onLowStorage(freeBytes: Long) {
                        safetyCoordinator.dispatch(
                            SafetyEvent.LowStorageDetected(
                                freeBytes = freeBytes,
                                elapsedMs = SystemClock.elapsedRealtime(),
                            ),
                        )
                    }

                    override fun onBatteryEmergencyCutoff(batteryPct: Int) {
                        safetyCoordinator.dispatch(
                            SafetyEvent.BatteryEmergencyCutoff3Pct(
                                batteryPct = batteryPct,
                                elapsedMs = SystemClock.elapsedRealtime(),
                            ),
                        )
                    }

                    override fun onHardwareError(
                        component: String,
                        message: String,
                        fatal: Boolean,
                    ) {
                        safetyCoordinator.dispatch(
                            SafetyEvent.HardwareError(
                                component = component,
                                message = message,
                                fatalToActiveMode = fatal,
                                elapsedMs = SystemClock.elapsedRealtime(),
                            ),
                        )
                    }
                },
                isSessionStillActive = { isSessionActiveInCoordinator(sessionId) },
            )

            if (!started) {
                ServiceCompatExt.stopForegroundCompat(this@RecordingService, removeNotification = true)
                stopSelf()
            }
        }
    }

    private fun isSessionActiveInCoordinator(sessionId: String): Boolean {
        val state = safetyCoordinator.snapshot.value.state
        return state is com.camnam.app.coordinator.SafetyState.StealthRecord &&
            state.sessionId == sessionId
    }

    private fun handleFlushAndStop(
        sessionId: String?,
        discardStaging: Boolean,
    ) {
        if (sessionId.isNullOrBlank()) {
            ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
            stopSelf()
            return
        }

        applicationScope.launch(ioDispatcher) {
            val result = recordingEngine.stopAndFinalizeAtomic(
                sessionId = sessionId,
                discardStaging = discardStaging,
            )
            safetyCoordinator.dispatch(
                SafetyEvent.MediaFlushCompleted(
                    sessionId = result.sessionId,
                    encryptedFileId = result.encryptedFileId,
                    error = result.error,
                    elapsedMs = SystemClock.elapsedRealtime(),
                ),
            )
            ServiceCompatExt.stopForegroundCompat(this@RecordingService, removeNotification = true)
            stopSelf()
        }
    }

    private fun promoteToForeground(
        startWallClockMs: Long,
        fgsType: CamNamFgsType,
        customTitle: String?,
    ): Boolean {
        NotificationCompatExt.ensureChannel(
            context = this,
            channelId = CHANNEL_ID,
            name = getString(R.string.notif_channel_recording_name),
            description = getString(R.string.notif_channel_recording_desc),
            importance = NotificationManager.IMPORTANCE_LOW,
            silent = true,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )

        val title = customTitle ?: getString(R.string.notif_recording_title_default)
        val text = getString(R.string.notif_recording_text_default)

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .configureChronometerRecording(startWallClockMs)
            .build()

        return try {
            ServiceCompatExt.startForegroundTyped(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = notification,
                type = fgsType,
            )
            true
        } catch (t: Throwable) {
            if (ServiceCompatExt.isForegroundServiceStartNotAllowed(t) ||
                t is SecurityException ||
                t is IllegalStateException
            ) {
                false
            } else {
                throw t
            }
        }
    }

    companion object {
        const val SERVICE_NAME = "RecordingService"
        const val CHANNEL_ID = "camnam_recording_channel"
        const val NOTIFICATION_ID = 1002
        private const val REQUEST_CODE_OPEN_APP = 1002

        const val ACTION_START = "com.camnam.app.service.RecordingService.ACTION_START"
        const val ACTION_TOGGLE_TORCH = "com.camnam.app.service.RecordingService.ACTION_TOGGLE_TORCH"
        const val ACTION_FLUSH_AND_STOP = "com.camnam.app.service.RecordingService.ACTION_FLUSH_AND_STOP"

        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_LENS_FACING = "extra_lens_facing"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        const val EXTRA_TORCH_ENABLED = "extra_torch_enabled"
        const val EXTRA_DISCARD_STAGING = "extra_discard_staging"
        const val EXTRA_CONFIRM_ID = "extra_confirm_id"
        private const val MAX_PENDING_CONFIRMATIONS = 16

        private val pendingStartConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        fun resolveFgsType(
            audioEnabled: Boolean,
            hasRecordAudioPermission: Boolean,
        ): CamNamFgsType = if (audioEnabled && hasRecordAudioPermission) {
            CamNamFgsType.CAMERA_AND_MICROPHONE
        } else {
            CamNamFgsType.CAMERA
        }

        fun prepareStartConfirmation(confirmId: String): CompletableDeferred<Boolean> {
            if (pendingStartConfirmations.size >= MAX_PENDING_CONFIRMATIONS) {
                pendingStartConfirmations.keys.firstOrNull()?.let { oldestKey ->
                    pendingStartConfirmations.remove(oldestKey)?.complete(false)
                }
            }
            val deferred = CompletableDeferred<Boolean>()
            pendingStartConfirmations.put(confirmId, deferred)?.complete(false)
            return deferred
        }

        fun cancelStartConfirmation(confirmId: String) {
            pendingStartConfirmations.remove(confirmId)?.complete(false)
        }

        private fun completeStartConfirmation(confirmId: String?, started: Boolean) {
            if (!confirmId.isNullOrBlank()) {
                pendingStartConfirmations.remove(confirmId)?.complete(started)
            }
        }

        fun start(
            context: Context,
            sessionId: String,
            lensFacing: CameraLens,
            audioEnabled: Boolean,
            torchEnabled: Boolean,
            confirmId: String? = null,
        ): Boolean {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_LENS_FACING, lensFacing.name)
                putExtra(EXTRA_AUDIO_ENABLED, audioEnabled)
                putExtra(EXTRA_TORCH_ENABLED, torchEnabled)
                if (!confirmId.isNullOrBlank()) {
                    putExtra(EXTRA_CONFIRM_ID, confirmId)
                }
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java)
            runCatching { context.stopService(intent) }
        }

        private fun parseLens(raw: String?): CameraLens = when (raw?.uppercase()) {
            CameraLens.FRONT.name -> CameraLens.FRONT
            else -> CameraLens.BACK
        }
    }
}
