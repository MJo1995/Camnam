package com.camnam.app.direct.sos

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.camnam.app.R
import com.camnam.app.compat.BalStartMode
import com.camnam.app.compat.CamNamFgsType
import com.camnam.app.compat.NotificationCompatExt
import com.camnam.app.compat.ServiceCompatExt
import com.camnam.app.coordinator.SafetyCoordinator
import com.camnam.app.coordinator.SafetyEvent
import com.camnam.app.coordinator.SafetyState
import com.camnam.app.coordinator.TrackingKind
import com.camnam.app.data.ConfigPreferences
import com.camnam.app.data.ConfigPreferencesRepo
import com.camnam.app.data.DiagnosticSeverity
import com.camnam.app.data.FieldDiagnosticStore
import com.camnam.app.di.IoDispatcher
import com.camnam.app.direct.WakeLockBudgetPolicy
import com.camnam.app.direct.sms.AlertKind
import com.camnam.app.direct.sms.SmsEngine
import com.camnam.app.direct.sms.SmsMessageFormatter
import com.camnam.app.direct.sms.SmsRateLimiter
import com.camnam.app.engine.location.LocationEngine
import com.camnam.app.engine.location.LocationOutcome
import com.camnam.app.gateway.SmsDispatchGateway
import com.camnam.app.gateway.SmsDispatchResult
import com.camnam.app.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * WakeLock abstraction ensuring bounded `PARTIAL_WAKE_LOCK` acquisition strictly around each
 * single-shot fix+SMS cycle — NEVER held while sleeping between spaced intervals.
 */
interface TrackingWakeLockPort {
    fun acquireCycleWakeLock(timeoutMs: Long)
    fun releaseCycleWakeLock()
}

@Singleton
class AndroidTrackingWakeLockPort @Inject constructor(
    @ApplicationContext private val context: Context,
) : TrackingWakeLockPort {
    private val lock = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun acquireCycleWakeLock(timeoutMs: Long) {
        synchronized(lock) {
            val existing = wakeLock
            if (existing != null) {
                // Re-acquire non-refcounted WakeLock to extend its bounded expiry on overlapping cycles.
                val renewed = runCatching {
                    existing.acquire(timeoutMs)
                    true
                }.getOrDefault(false)
                if (renewed) return
                wakeLock = null
            }
            val powerManager = context.getSystemService(PowerManager::class.java) ?: return
            val created = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
            }
            val acquired = runCatching {
                created.acquire(timeoutMs)
                true
            }.getOrDefault(false)
            if (acquired) {
                wakeLock = created
            }
        }
    }

    override fun releaseCycleWakeLock() {
        synchronized(lock) {
            val held = wakeLock
            wakeLock = null
            if (held != null && held.isHeld) {
                runCatching { held.release() }
            }
        }
    }

    companion object {
        const val WAKE_LOCK_TAG = "camnam:sos_fix_cycle"
    }
}

data class TrackingRunRequest(
    val kind: TrackingKind,
    val intervalMinutes: Int,
    val endsAtEpochMs: Long,
    val antiTheftSender: String? = null,
    val antiTheftSubId: Int? = null,
    val sendImmediately: Boolean = true,
)

data class TrackingRunSnapshot(
    val runId: Long,
    val kind: TrackingKind,
    val endsAtEpochMs: Long,
    val endsAtElapsedMs: Long,
    val intervalMs: Long,
    val antiTheftSender: String?,
    val antiTheftSubId: Int?,
)

/**
 * Pure-Kotlin coordinator sync tracker ensuring sticky observer flags never kill freshly
 * started sessions (e.g., `SOS #2` started while `ANTI_THEFT` kept the service alive).
 */
class CoordinatorSessionSyncTracker {
    private val sawActive = HashMap<TrackingKind, Boolean>()
    private val minRevision = HashMap<TrackingKind, Long>()

    @Synchronized
    fun onRunnerSessionStarted(kind: TrackingKind, currentCoordinatorRevision: Long) {
        sawActive[kind] = false
        minRevision[kind] = currentCoordinatorRevision
    }

    @Synchronized
    fun onRunnerSessionCleared(kind: TrackingKind) {
        sawActive.remove(kind)
        minRevision.remove(kind)
    }

    @Synchronized
    fun shouldStopKind(
        kind: TrackingKind,
        coordinatorHasSession: Boolean,
        coordinatorRevision: Long,
        runnerHasKind: Boolean,
    ): Boolean {
        if (!runnerHasKind) {
            sawActive.remove(kind)
            minRevision.remove(kind)
            return false
        }
        if (coordinatorHasSession) {
            sawActive[kind] = true
            return false
        }
        val wasSeenActive = sawActive[kind] == true
        val startRev = minRevision[kind] ?: 0L
        // Stop either if we previously observed the session active and it cleared,
        // OR if coordinator revision advanced past the session's start without showing it.
        if (wasSeenActive || coordinatorRevision > startRev) {
            sawActive.remove(kind)
            minRevision.remove(kind)
            return true
        }
        return false
    }
}

/**
 * Pure coroutine engine executing spaced single-shot offline location fixes + Zero-URL 2-SMS
 * dispatches up to a hard immutable 2-hour cap (`7_200_000ms`), immune to wall-clock rollbacks,
 * sibling-session kill races, WakeLock overlap races, and duplicate re-start extensions.
 */
class SosTrackingRunner(
    private val scope: CoroutineScope,
    private val acquireLocation: suspend () -> LocationOutcome,
    private val smsDispatchGateway: SmsDispatchGateway,
    private val smsMessageFormatter: SmsMessageFormatter,
    private val wakeLockPort: TrackingWakeLockPort,
    private val wallClockMs: () -> Long,
    private val elapsedClockMs: () -> Long,
    private val batteryPctProvider: () -> Int,
    private val configProvider: suspend () -> ConfigPreferences,
    private val onSessionExpired: (TrackingKind) -> Unit,
    private val onAllSessionsStopped: () -> Unit,
    private val delayFn: (suspend (Long) -> Unit)? = null,
    private val isKindStillActive: (TrackingKind) -> Boolean = { true },
    private val onSosDeliveryOutcome: (deliveredCount: Int, failedCount: Int) -> Unit = { _, _ -> },
    private val onDiagnosticError: (tag: String, Throwable) -> Unit = { _, _ -> },
    private val alarmScheduler: TrackingAlarmScheduler? = null,
    private val isArabicLocale: () -> Boolean = { false },
) {
    private val stateLock = Any()
    private val wakeLockStateLock = Any()
    private val nextRunId = AtomicLong(0L)
    private val activeJobs = ConcurrentHashMap<TrackingKind, Job>()
    private val activeDeadlines = ConcurrentHashMap<TrackingKind, TrackingRunSnapshot>()
    private var activeCycleCount: Int = 0

    fun startOrKeepCap(request: TrackingRunRequest): TrackingRunSnapshot? {
        if (request.kind == TrackingKind.ANTI_THEFT) {
            val cleanSender = request.antiTheftSender?.let(SmsRateLimiter::normalizeRecipient).orEmpty()
            if (cleanSender.isEmpty()) {
                return null
            }
        }

        val nowWall = wallClockMs()
        val nowElapsed = elapsedClockMs()
        val maxWallCap = saturatingAdd(nowWall, MAX_TRACKING_DURATION_MS)
        val cappedWallDeadline = minOf(request.endsAtEpochMs, maxWallCap)
        val initialRemainingMs = safeRemainingMs(cappedWallDeadline, nowWall)

        var expiredOutsideLock = false
        var allStoppedOutsideLock = false
        val snapshotToRun: TrackingRunSnapshot
        val oldJob: Job?

        synchronized(stateLock) {
            val existing = activeDeadlines[request.kind]
            if (initialRemainingMs <= 0L) {
                val removed = activeDeadlines.remove(request.kind) != null
                val cancelled = activeJobs.remove(request.kind)
                cancelled?.cancel()
                expiredOutsideLock = true
                allStoppedOutsideLock = removed && isEmptyLocked()
                oldJob = null
                snapshotToRun = TrackingRunSnapshot(
                    runId = -1L,
                    kind = request.kind,
                    endsAtEpochMs = cappedWallDeadline,
                    endsAtElapsedMs = nowElapsed,
                    intervalMs = 0L,
                    antiTheftSender = null,
                    antiTheftSubId = null,
                )
            } else {
                // Hard 2-hour invariant: re-starting an active tracking kind MUST NEVER extend its
                // immutable wall-clock OR monotonic elapsed deadline.
                val effectiveWallEnd = if (existing != null) {
                    minOf(existing.endsAtEpochMs, cappedWallDeadline)
                } else {
                    cappedWallDeadline
                }
                val incomingElapsedEnd = saturatingAdd(nowElapsed, initialRemainingMs)
                val effectiveElapsedEnd = if (existing != null) {
                    minOf(existing.endsAtElapsedMs, incomingElapsedEnd)
                } else {
                    incomingElapsedEnd
                }

                if (effectiveWallEnd <= nowWall || effectiveElapsedEnd <= nowElapsed) {
                    activeJobs.remove(request.kind)?.cancel()
                    activeDeadlines.remove(request.kind)
                    expiredOutsideLock = true
                    allStoppedOutsideLock = isEmptyLocked()
                    oldJob = null
                    snapshotToRun = TrackingRunSnapshot(
                        runId = -1L,
                        kind = request.kind,
                        endsAtEpochMs = effectiveWallEnd,
                        endsAtElapsedMs = effectiveElapsedEnd,
                        intervalMs = 0L,
                        antiTheftSender = null,
                        antiTheftSubId = null,
                    )
                } else {
                    val normalizedNewSender = request.antiTheftSender
                        ?.let(SmsRateLimiter::normalizeRecipient)
                        ?.takeIf { it.isNotEmpty() }
                    val normalizedNewSubId = request.antiTheftSubId?.takeIf(SmsEngine::isConcreteSubscriptionId)

                    val existingActive = existing != null &&
                        (alarmScheduler != null || activeJobs[request.kind]?.isActive == true)
                    if (existingActive) {
                        val existingNormSender = existing!!.antiTheftSender
                            ?.let(SmsRateLimiter::normalizeRecipient)
                            ?.takeIf { it.isNotEmpty() }
                        val senderChanged = normalizedNewSender != null && normalizedNewSender != existingNormSender
                        val resolvedSender = normalizedNewSender ?: existing.antiTheftSender
                        // Never leak previous sender's SIM affinity onto a different sender.
                        val resolvedSubId = if (senderChanged) {
                            normalizedNewSubId
                        } else {
                            normalizedNewSubId ?: existing.antiTheftSubId
                        }
                        val kept = existing.copy(
                            endsAtEpochMs = effectiveWallEnd,
                            endsAtElapsedMs = effectiveElapsedEnd,
                            antiTheftSender = resolvedSender,
                            antiTheftSubId = resolvedSubId,
                        )
                        activeDeadlines[request.kind] = kept
                        return kept
                    }

                    val intervalMs = request.intervalMinutes.coerceIn(1, 60) * 60_000L
                    snapshotToRun = TrackingRunSnapshot(
                        runId = nextRunId.incrementAndGet(),
                        kind = request.kind,
                        endsAtEpochMs = effectiveWallEnd,
                        endsAtElapsedMs = effectiveElapsedEnd,
                        intervalMs = intervalMs,
                        antiTheftSender = normalizedNewSender,
                        antiTheftSubId = normalizedNewSubId,
                    )
                    oldJob = activeJobs.remove(request.kind)
                    activeDeadlines[request.kind] = snapshotToRun
                }
            }
        }

        if (expiredOutsideLock) {
            alarmScheduler?.cancel(request.kind)
            onSessionExpired(request.kind)
            if (allStoppedOutsideLock) {
                onAllSessionsStopped()
            }
            return null
        }

        oldJob?.cancel()
        alarmScheduler?.cancel(request.kind)

        if (alarmScheduler != null) {
            if (request.sendImmediately) {
                launchAlarmDrivenCycle(snapshotToRun)
            } else {
                scheduleNextAlarmOrExpire(snapshotToRun)
            }
        } else {
            val job = scope.launch {
                runLoop(snapshotToRun, sendImmediately = request.sendImmediately)
            }
            synchronized(stateLock) {
                if (activeDeadlines[request.kind]?.runId == snapshotToRun.runId) {
                    activeJobs[request.kind] = job
                } else {
                    job.cancel()
                }
            }
        }
        return snapshotToRun
    }

    /**
     * Entrypoint invoked by [TrackingAlarmReceiver] -> [SosTrackingService] when an OS Doze-safe
     * alarm fires for [kind]. Re-validates the immutable 2-hour cap before running a bounded cycle.
     */
    fun onAlarmTick(kind: TrackingKind) {
        val currentSession = synchronized(stateLock) {
            val session = activeDeadlines[kind] ?: return
            if (activeJobs[kind]?.isActive == true) {
                // A cycle for this kind is already executing; skip duplicate concurrent run.
                return
            }
            session
        }
        val remainingMs = computeRemainingMs(currentSession)
        if (remainingMs <= 0L) {
            val shouldStopService = synchronized(stateLock) {
                if (activeDeadlines[kind]?.runId == currentSession.runId) {
                    activeDeadlines.remove(kind)
                    activeJobs.remove(kind)
                }
                isEmptyLocked()
            }
            alarmScheduler?.cancel(kind)
            onSessionExpired(kind)
            if (shouldStopService) {
                onAllSessionsStopped()
            }
            return
        }
        launchAlarmDrivenCycle(currentSession)
    }

    private fun launchAlarmDrivenCycle(session: TrackingRunSnapshot) {
        val job = scope.launch {
            try {
                executeSingleCycle(session)
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                val latest = synchronized(stateLock) {
                    val active = activeDeadlines[session.kind]?.takeIf { it.runId == session.runId }
                    if (activeJobs[session.kind] === coroutineContext[Job]) {
                        activeJobs.remove(session.kind)
                    }
                    active
                }
                if (latest != null) {
                    scheduleNextAlarmOrExpire(latest)
                } else {
                    alarmScheduler?.cancel(session.kind)
                    val shouldStop = synchronized(stateLock) { isEmptyLocked() }
                    releaseWakeLockIfIdle()
                    if (shouldStop) {
                        onAllSessionsStopped()
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (activeDeadlines[session.kind]?.runId == session.runId) {
                activeJobs[session.kind] = job
            } else {
                job.cancel()
            }
        }
    }

    private fun scheduleNextAlarmOrExpire(session: TrackingRunSnapshot) {
        val remainingMs = computeRemainingMs(session)
        if (remainingMs <= 0L) {
            val shouldStopService = synchronized(stateLock) {
                if (activeDeadlines[session.kind]?.runId == session.runId) {
                    activeDeadlines.remove(session.kind)
                    activeJobs.remove(session.kind)
                }
                isEmptyLocked()
            }
            alarmScheduler?.cancel(session.kind)
            onSessionExpired(session.kind)
            releaseWakeLockIfIdle()
            if (shouldStopService) {
                onAllSessionsStopped()
            }
            return
        }
        val nextDelayMs = minOf(session.intervalMs, remainingMs)
        val triggerAtElapsedMs = saturatingAdd(elapsedClockMs(), nextDelayMs)
        val scheduled = alarmScheduler?.scheduleNextCycle(session.kind, triggerAtElapsedMs) == true
        if (!scheduled) {
            // Fallback to coroutine delay only if AlarmManager is unavailable on an exotic device.
            val fallbackJob = scope.launch {
                runLoop(session, sendImmediately = false)
            }
            synchronized(stateLock) {
                if (activeDeadlines[session.kind]?.runId == session.runId) {
                    activeJobs[session.kind] = fallbackJob
                } else {
                    fallbackJob.cancel()
                }
            }
        }
    }

    fun stop(kind: TrackingKind) {
        val jobToCancel: Job?
        val shouldNotifyAllStopped: Boolean
        synchronized(stateLock) {
            val removedDeadline = activeDeadlines.remove(kind) != null
            jobToCancel = activeJobs.remove(kind)
            val removedAnything = removedDeadline || jobToCancel != null
            shouldNotifyAllStopped = removedAnything && isEmptyLocked()
        }
        alarmScheduler?.cancel(kind)
        jobToCancel?.cancel()
        releaseWakeLockIfIdle()
        if (shouldNotifyAllStopped) {
            onAllSessionsStopped()
        }
    }

    fun stopAll() {
        val jobs: List<Job>
        synchronized(stateLock) {
            activeDeadlines.clear()
            jobs = activeJobs.values.toList()
            activeJobs.clear()
        }
        alarmScheduler?.cancelAll()
        for (job in jobs) {
            job.cancel()
        }
        synchronized(wakeLockStateLock) {
            activeCycleCount = 0
            wakeLockPort.releaseCycleWakeLock()
        }
    }

    fun activeKinds(): Set<TrackingKind> = synchronized(stateLock) {
        activeDeadlines.keys.toSet()
    }

    fun activeDeadlineFor(kind: TrackingKind): TrackingRunSnapshot? = synchronized(stateLock) {
        activeDeadlines[kind]
    }

    private fun isEmptyLocked(): Boolean =
        activeDeadlines.isEmpty() && activeJobs.isEmpty()

    private suspend fun runLoop(
        initialSession: TrackingRunSnapshot,
        sendImmediately: Boolean,
    ) {
        var firstIteration = true
        try {
            while (true) {
                val currentSession = synchronized(stateLock) {
                    activeDeadlines[initialSession.kind]?.takeIf { it.runId == initialSession.runId }
                } ?: break

                val remainingMs = computeRemainingMs(currentSession)
                if (remainingMs <= 0L) {
                    handleExpired(initialSession.kind, initialSession.runId)
                    break
                }

                val sessionToExecute: TrackingRunSnapshot
                if (!firstIteration || !sendImmediately) {
                    val sleepMs = minOf(currentSession.intervalMs, remainingMs)
                    if (delayFn != null) delayFn(sleepMs) else delay(sleepMs)

                    // Re-read latest snapshot after waking so sender/subId updates take effect immediately.
                    val afterSleep = synchronized(stateLock) {
                        activeDeadlines[initialSession.kind]?.takeIf { it.runId == initialSession.runId }
                    } ?: break
                    if (computeRemainingMs(afterSleep) <= 0L) {
                        handleExpired(initialSession.kind, initialSession.runId)
                        break
                    }
                    sessionToExecute = afterSleep
                } else {
                    sessionToExecute = currentSession
                }
                firstIteration = false

                executeSingleCycle(sessionToExecute)
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            val shouldStopService = synchronized(stateLock) {
                if (activeDeadlines[initialSession.kind]?.runId == initialSession.runId) {
                    activeDeadlines.remove(initialSession.kind)
                    activeJobs.remove(initialSession.kind)
                }
                isEmptyLocked()
            }
            releaseWakeLockIfIdle()
            if (shouldStopService) {
                onAllSessionsStopped()
            }
        }
    }

    private suspend fun executeSingleCycle(session: TrackingRunSnapshot) {
        val cycleContacts = if (session.kind == TrackingKind.SOS) MAX_SOS_CONTACTS else 1
        val cycleWakeBudgetMs = WakeLockBudgetPolicy.computeAlertPairBurstBudgetMs(
            contactCount = cycleContacts,
        )
        acquireWakeLockForCycle(cycleWakeBudgetMs)
        try {
            val config = try {
                configProvider()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onDiagnosticError(TAG_SOS_TRACKING, t)
                ConfigPreferences(safeSimulationModeEnabled = true)
            }
            if (!isRunStillActive(session)) return
            val batteryPct = runCatching { batteryPctProvider() }.getOrDefault(0).coerceIn(0, 100)
            val arabic = isArabicLocale()

            when (session.kind) {
                TrackingKind.SOS -> {
                    val contacts = config.emergencyContacts().take(MAX_SOS_CONTACTS)
                    if (contacts.isEmpty()) return
                    // Decoupled SOS dispatch (`ISS-07`): fire SMS #1 immediately while running
                    // accuracy-first GNSS concurrently for SMS #2!
                    val immediateAlert = smsMessageFormatter.formatImmediateAlertOnly(
                        kind = AlertKind.SOS,
                        batteryPct = batteryPct,
                        arabic = arabic,
                    )
                    val outcomes = coroutineScope {
                        val locationDeferred = async { acquireLocation() }
                        smsDispatchGateway.sendImmediateAlertBatchWithDeferredLocation(
                            recipients = contacts.map { it.phone },
                            alertBody = immediateAlert,
                            resolveLocationBody = {
                                val loc = locationDeferred.await()
                                smsMessageFormatter.formatLocationPayload(loc)
                                    ?: smsMessageFormatter.formatLocationUnavailableFollowUp(arabic)
                            },
                            preferredSubscriptionId = null,
                            shouldContinueBeforeSecond = { isRunStillActive(session) },
                        )
                    }
                    var deliveredCount = 0
                    var failedCount = 0
                    for (result in outcomes.values) {
                        recordSmsResult(result)
                        when (result) {
                            SmsDispatchResult.Sent,
                            SmsDispatchResult.Simulated,
                            -> deliveredCount++
                            SmsDispatchResult.RateLimited,
                            SmsDispatchResult.UnsupportedInFlavor,
                            is SmsDispatchResult.Failed,
                            -> failedCount++
                        }
                    }
                    if (isRunStillActive(session)) {
                        onSosDeliveryOutcome(deliveredCount, failedCount)
                    }
                }

                TrackingKind.ANTI_THEFT -> {
                    val recipient = session.antiTheftSender?.takeIf { it.isNotBlank() } ?: return
                    val subId = session.antiTheftSubId?.takeIf(SmsEngine::isConcreteSubscriptionId)
                    val location = acquireLocation()
                    if (!isRunStillActive(session)) return
                    val pair = smsMessageFormatter.formatLocationAlert(
                        kind = AlertKind.TRACK,
                        location = location,
                        batteryPct = batteryPct,
                        arabic = arabic,
                    )
                    val result = smsDispatchGateway.sendAlertPair(
                        recipient = recipient,
                        alertBody = pair.alertBody,
                        coordinateBody = pair.locationBody,
                        preferredSubscriptionId = subId,
                        shouldContinueBeforeSecond = { isRunStillActive(session) },
                    )
                    recordSmsResult(result)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // Isolate transient location/SMS errors so future spaced tracking cycles continue,
            // while recording PII-free telemetry for field diagnostics.
            onDiagnosticError(TAG_SOS_TRACKING, t)
        } finally {
            releaseWakeLockAfterCycle()
        }
    }

    private fun isRunStillActive(session: TrackingRunSnapshot): Boolean {
        if (!isKindStillActive(session.kind)) return false
        return synchronized(stateLock) {
            activeDeadlines[session.kind]?.runId == session.runId
        }
    }

    private fun recordSmsResult(result: SmsDispatchResult) {
        when (result) {
            is SmsDispatchResult.Failed -> onDiagnosticError(
                TAG_SOS_TRACKING,
                IllegalStateException("tracking_sms_failed:${result.reason}"),
            )
            SmsDispatchResult.RateLimited -> onDiagnosticError(
                TAG_SOS_TRACKING,
                IllegalStateException("tracking_sms_rate_limited"),
            )
            SmsDispatchResult.UnsupportedInFlavor -> onDiagnosticError(
                TAG_SOS_TRACKING,
                IllegalStateException("tracking_sms_unsupported_in_flavor"),
            )
            SmsDispatchResult.Sent,
            SmsDispatchResult.Simulated,
            -> Unit
        }
    }

    private fun acquireWakeLockForCycle(timeoutMs: Long = CYCLE_WAKE_LOCK_TIMEOUT_MS) {
        synchronized(wakeLockStateLock) {
            activeCycleCount++
            wakeLockPort.acquireCycleWakeLock(timeoutMs)
        }
    }

    private fun releaseWakeLockAfterCycle() {
        synchronized(wakeLockStateLock) {
            activeCycleCount = (activeCycleCount - 1).coerceAtLeast(0)
            if (activeCycleCount == 0) {
                wakeLockPort.releaseCycleWakeLock()
            }
        }
    }

    private fun releaseWakeLockIfIdle() {
        synchronized(wakeLockStateLock) {
            if (activeCycleCount == 0) {
                wakeLockPort.releaseCycleWakeLock()
            }
        }
    }

    private fun handleExpired(kind: TrackingKind, runId: Long) {
        synchronized(stateLock) {
            if (activeDeadlines[kind]?.runId == runId) {
                activeDeadlines.remove(kind)
                activeJobs.remove(kind)
            }
        }
        alarmScheduler?.cancel(kind)
        onSessionExpired(kind)
    }

    private fun computeRemainingMs(session: TrackingRunSnapshot): Long {
        val remainingWall = if (session.endsAtEpochMs <= wallClockMs()) {
            0L
        } else {
            session.endsAtEpochMs - wallClockMs()
        }
        val remainingElapsed = if (session.endsAtElapsedMs <= elapsedClockMs()) {
            0L
        } else {
            session.endsAtElapsedMs - elapsedClockMs()
        }
        // Enforce the tighter of wall-clock and monotonic elapsed ceilings (defeats clock rollback).
        return minOf(remainingWall, remainingElapsed)
    }

    private fun safeRemainingMs(deadline: Long, now: Long): Long {
        if (deadline <= now) return 0L
        val diff = deadline - now
        return if (diff < 0L) MAX_TRACKING_DURATION_MS else diff.coerceAtMost(MAX_TRACKING_DURATION_MS)
    }

    private fun saturatingAdd(base: Long, delta: Long): Long {
        if (delta <= 0L) return base
        return if (base > Long.MAX_VALUE - delta) Long.MAX_VALUE else base + delta
    }

    companion object {
        const val MAX_TRACKING_DURATION_MS = 7_200_000L // Hard 2-hour cap
        const val CYCLE_WAKE_LOCK_TIMEOUT_MS = 45_000L
        const val MAX_SOS_CONTACTS = 2
        const val TAG_SOS_TRACKING = "SOS_TRACKING"
    }
}

/**
 * Direct-flavor periodic location tracking Foreground Service (`foregroundServiceType="location"`).
 *
 * Battery & safety invariants (`ARCHITECTURE.md §2.2, §3.1, §6.2`):
 * - Promotes synchronously inside `onStartCommand()` within the 5-second FGS SLA.
 * - Catches `ForegroundServiceStartNotAllowedException`, `SecurityException`, and
 *   `IllegalStateException` cleanly, reporting `SafetyEvent.FgsStartNotAllowed`.
 * - Runs spaced single-shot `LocationEngine` fixes (`5 / 10 / 15 min`) up to an immutable 2-hour
 *   hard cap, holding a bounded WakeLock strictly during each fix+SMS cycle (0 WakeLock in sleep).
 * - Immediately stops on `ACTION_STOP_TRACKING`, coordinator `SAFE_STOP`/`STOP`, or `onDestroy()`
 *   with zero leaked WakeLocks or lingering location listeners, using main-thread `stopSelfResult`.
 */
@AndroidEntryPoint
class SosTrackingService : Service() {

    @Inject
    lateinit var locationEngine: LocationEngine

    @Inject
    lateinit var smsDispatchGateway: SmsDispatchGateway

    @Inject
    lateinit var smsMessageFormatter: SmsMessageFormatter

    @Inject
    lateinit var wakeLockPort: TrackingWakeLockPort

    @Inject
    lateinit var alarmScheduler: TrackingAlarmScheduler

    @Inject
    lateinit var configPreferencesRepo: ConfigPreferencesRepo

    @Inject
    lateinit var safetyCoordinator: SafetyCoordinator

    @Inject
    lateinit var fieldDiagnosticStore: FieldDiagnosticStore

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val serviceScope by lazy { CoroutineScope(SupervisorJob() + ioDispatcher) }
    private val coordinatorObserverStarted = AtomicBoolean(false)
    private val sessionSyncTracker = CoordinatorSessionSyncTracker()

    @Volatile
    private var lastStartId: Int = 0

    @Volatile
    private var lastNotifiedCount: Int = -1

    private val runner: SosTrackingRunner by lazy {
        SosTrackingRunner(
            scope = serviceScope,
            acquireLocation = { locationEngine.acquireBestFix() },
            smsDispatchGateway = smsDispatchGateway,
            smsMessageFormatter = smsMessageFormatter,
            wakeLockPort = wakeLockPort,
            wallClockMs = System::currentTimeMillis,
            elapsedClockMs = SystemClock::elapsedRealtime,
            batteryPctProvider = ::readCurrentBatteryPct,
            configProvider = { configPreferencesRepo.current() },
            onSessionExpired = { kind ->
                sessionSyncTracker.onRunnerSessionCleared(kind)
                safetyCoordinator.dispatch(
                    SafetyEvent.TrackingSessionExpired(
                        kind = kind,
                        elapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
            },
            onAllSessionsStopped = {
                val expectedStartId = lastStartId
                mainHandler.post {
                    if (runner.activeKinds().isEmpty()) {
                        ServiceCompatExt.stopForegroundCompat(
                            this@SosTrackingService,
                            removeNotification = true,
                        )
                        stopSelfResult(expectedStartId)
                    }
                }
            },
            isKindStillActive = { kind ->
                val snap = safetyCoordinator.snapshot.value
                when (kind) {
                    TrackingKind.SOS -> snap.state is SafetyState.SosActive &&
                        snap.telemetry.sosTrackingSession != null
                    TrackingKind.ANTI_THEFT -> snap.telemetry.antiTheftTrackingSession != null
                }
            },
            onSosDeliveryOutcome = { deliveredCount, failedCount ->
                val activeSessionId = (safetyCoordinator.snapshot.value.state as? SafetyState.SosActive)
                    ?.sessionId
                    .orEmpty()
                safetyCoordinator.dispatch(
                    SafetyEvent.SosDeliveryOutcomeUpdated(
                        sessionId = activeSessionId,
                        deliveredContactsCount = deliveredCount,
                        failedContactsCount = failedCount,
                        elapsedMs = SystemClock.elapsedRealtime(),
                    ),
                )
            },
            onDiagnosticError = { tag, throwable ->
                fieldDiagnosticStore.recordAsync(
                    severity = DiagnosticSeverity.ENGINE_ERROR,
                    tag = tag,
                    throwable = throwable,
                )
            },
            alarmScheduler = alarmScheduler,
            isArabicLocale = {
                com.camnam.app.compat.LocaleCompat.getCurrentLanguageTag(applicationContext) ==
                    com.camnam.app.compat.LocaleCompat.LANG_AR
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START_SOS_TRACKING -> {
                val confirmId = intent.getStringExtra(EXTRA_CONFIRM_ID)
                if (!promoteToForeground(startId, confirmId)) return START_NOT_STICKY
                ensureCoordinatorObserver()
                val intervalMin = intent.getIntExtra(EXTRA_INTERVAL_MINUTES, DEFAULT_INTERVAL_MIN)
                val nowWall = System.currentTimeMillis()
                val intentEndsAt = intent.getLongExtra(
                    EXTRA_ENDS_AT_EPOCH_MS,
                    nowWall + SosTrackingRunner.MAX_TRACKING_DURATION_MS,
                )
                val coordinatorEndsAt = safetyCoordinator.snapshot.value.telemetry
                    .sosTrackingSession?.endsAtEpochMs
                val clampedEndsAt = if (coordinatorEndsAt != null) {
                    minOf(intentEndsAt, coordinatorEndsAt)
                } else {
                    intentEndsAt
                }
                val sendImmediately = intent.getBooleanExtra(EXTRA_SEND_IMMEDIATELY, true)
                val currentRev = safetyCoordinator.snapshot.value.revision
                sessionSyncTracker.onRunnerSessionStarted(TrackingKind.SOS, currentRev)
                val started = runner.startOrKeepCap(
                    TrackingRunRequest(
                        kind = TrackingKind.SOS,
                        intervalMinutes = intervalMin,
                        endsAtEpochMs = clampedEndsAt,
                        sendImmediately = sendImmediately,
                    ),
                )
                if (started == null) {
                    sessionSyncTracker.onRunnerSessionCleared(TrackingKind.SOS)
                    stopIfEmpty(startId)
                }
            }

            ACTION_START_ANTI_THEFT_TRACKING -> {
                val confirmId = intent.getStringExtra(EXTRA_CONFIRM_ID)
                if (!promoteToForeground(startId, confirmId)) return START_NOT_STICKY
                ensureCoordinatorObserver()
                val intervalMin = intent.getIntExtra(EXTRA_INTERVAL_MINUTES, DEFAULT_INTERVAL_MIN)
                val nowWall = System.currentTimeMillis()
                val intentEndsAt = intent.getLongExtra(
                    EXTRA_ENDS_AT_EPOCH_MS,
                    nowWall + SosTrackingRunner.MAX_TRACKING_DURATION_MS,
                )
                val coordinatorEndsAt = safetyCoordinator.snapshot.value.telemetry
                    .antiTheftTrackingSession?.endsAtEpochMs
                val clampedEndsAt = if (coordinatorEndsAt != null) {
                    minOf(intentEndsAt, coordinatorEndsAt)
                } else {
                    intentEndsAt
                }
                val sender = intent.getStringExtra(EXTRA_ANTI_THEFT_SENDER)
                val rawSubId = intent.getIntExtra(EXTRA_ANTI_THEFT_SUB_ID, SmsEngine.INVALID_SUBSCRIPTION_ID)
                val subId = rawSubId.takeIf(SmsEngine::isConcreteSubscriptionId)
                val sendImmediately = intent.getBooleanExtra(EXTRA_SEND_IMMEDIATELY, true)
                val currentRev = safetyCoordinator.snapshot.value.revision
                sessionSyncTracker.onRunnerSessionStarted(TrackingKind.ANTI_THEFT, currentRev)
                val started = runner.startOrKeepCap(
                    TrackingRunRequest(
                        kind = TrackingKind.ANTI_THEFT,
                        intervalMinutes = intervalMin,
                        endsAtEpochMs = clampedEndsAt,
                        antiTheftSender = sender,
                        antiTheftSubId = subId,
                        sendImmediately = sendImmediately,
                    ),
                )
                if (started == null) {
                    sessionSyncTracker.onRunnerSessionCleared(TrackingKind.ANTI_THEFT)
                    stopIfEmpty(startId)
                }
            }

            ACTION_TRACKING_ALARM_TICK -> {
                val rawKind = intent.getStringExtra(EXTRA_TRACKING_KIND)
                val targetKind = TrackingKind.entries.firstOrNull { it.name == rawKind }
                if (targetKind != null && targetKind in runner.activeKinds()) {
                    runner.onAlarmTick(targetKind)
                } else {
                    if (targetKind != null) {
                        alarmScheduler.cancel(targetKind)
                    }
                    stopIfEmpty(startId)
                }
            }

            ACTION_SAFE_STOP_FROM_NOTIFICATION -> {
                safetyCoordinator.dispatch(
                    SafetyEvent.UiSafeStop(elapsedMs = SystemClock.elapsedRealtime()),
                )
                stopIfEmpty(startId)
            }

            ACTION_STOP_TRACKING -> {
                val rawKind = intent.getStringExtra(EXTRA_TRACKING_KIND)
                val targetKind = TrackingKind.entries.firstOrNull { it.name == rawKind }
                if (targetKind != null) {
                    sessionSyncTracker.onRunnerSessionCleared(targetKind)
                    runner.stop(targetKind)
                } else {
                    sessionSyncTracker.onRunnerSessionCleared(TrackingKind.SOS)
                    sessionSyncTracker.onRunnerSessionCleared(TrackingKind.ANTI_THEFT)
                    runner.stopAll()
                    stopIfEmpty(startId)
                }
            }

            else -> {
                stopIfEmpty(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        completeAllStartConfirmations(false)
        alarmScheduler.cancelAll()
        runner.stopAll()
        serviceScope.cancel()
        ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
        super.onDestroy()
    }

    private fun stopIfEmpty(startId: Int) {
        if (runner.activeKinds().isEmpty()) {
            ServiceCompatExt.stopForegroundCompat(this, removeNotification = true)
            stopSelfResult(startId)
        }
    }

    private fun ensureCoordinatorObserver() {
        if (!coordinatorObserverStarted.compareAndSet(false, true)) return
        serviceScope.launch {
            safetyCoordinator.snapshot.collect { snap ->
                val activeKinds = runner.activeKinds()
                if (sessionSyncTracker.shouldStopKind(
                        kind = TrackingKind.SOS,
                        coordinatorHasSession = snap.telemetry.sosTrackingSession != null,
                        coordinatorRevision = snap.revision,
                        runnerHasKind = TrackingKind.SOS in activeKinds,
                    )
                ) {
                    runner.stop(TrackingKind.SOS)
                }
                if (sessionSyncTracker.shouldStopKind(
                        kind = TrackingKind.ANTI_THEFT,
                        coordinatorHasSession = snap.telemetry.antiTheftTrackingSession != null,
                        coordinatorRevision = snap.revision,
                        runnerHasKind = TrackingKind.ANTI_THEFT in activeKinds,
                    )
                ) {
                    runner.stop(TrackingKind.ANTI_THEFT)
                }
                val currentCount = (snap.state as? SafetyState.SosActive)?.notifiedContactsCount ?: 0
                if (runner.activeKinds().isNotEmpty() && currentCount != lastNotifiedCount) {
                    lastNotifiedCount = currentCount
                    val manager = getSystemService(NotificationManager::class.java)
                    runCatching {
                        manager?.notify(NOTIFICATION_ID, buildNotification(currentCount))
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (err is Error) throw err
                        fieldDiagnosticStore.recordAsync(
                            severity = DiagnosticSeverity.ENGINE_ERROR,
                            tag = TAG_SOS_FGS,
                            throwable = err,
                        )
                    }
                }
            }
        }
    }

    private fun promoteToForeground(startId: Int, confirmId: String?): Boolean {
        val notifiedCount = (safetyCoordinator.snapshot.value.state as? SafetyState.SosActive)
            ?.notifiedContactsCount ?: 0
        lastNotifiedCount = notifiedCount
        return try {
            val notification = buildNotification(notifiedCount)
            ServiceCompatExt.startForegroundTyped(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = notification,
                type = CamNamFgsType.LOCATION,
            )
            completeStartConfirmation(confirmId, true)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Error) {
            throw err
        } catch (t: Throwable) {
            fieldDiagnosticStore.recordAsync(
                severity = DiagnosticSeverity.FGS_BLOCKED,
                tag = TAG_SOS_FGS,
                throwable = t,
            )
            completeStartConfirmation(confirmId, false)
            safetyCoordinator.dispatch(
                SafetyEvent.FgsStartNotAllowed(
                    targetService = SERVICE_NAME,
                    reason = t.message ?: "location_fgs_start_blocked",
                    elapsedMs = SystemClock.elapsedRealtime(),
                ),
            )
            stopSelfResult(startId)
            false
        }
    }

    private fun buildNotification(notifiedContactsCount: Int): Notification {
        val localizedContext = com.camnam.app.compat.LocaleCompat.wrapContextForLocale(this)
        if (legacyChannelDeleted.compareAndSet(false, true)) {
            NotificationCompatExt.deleteChannel(this, LEGACY_CHANNEL_ID)
        }
        NotificationCompatExt.ensureChannel(
            context = this,
            channelId = CHANNEL_ID,
            name = localizedContext.getString(R.string.notif_channel_tracking_name),
            description = localizedContext.getString(R.string.notif_channel_tracking_desc),
            importance = NotificationManager.IMPORTANCE_HIGH,
            silent = true,
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC,
        )
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = NotificationCompatExt.createContentActivityPendingIntent(
            context = this,
            requestCode = REQUEST_CODE_OPEN_APP,
            intent = launchIntent,
            mode = BalStartMode.ALLOW_IF_VISIBLE,
        )
        val safeStopIntent = Intent(this, SosTrackingService::class.java).apply {
            action = ACTION_SAFE_STOP_FROM_NOTIFICATION
        }
        val safeStopPendingIntent = NotificationCompatExt.createServiceActionPendingIntent(
            context = this,
            requestCode = REQUEST_CODE_SAFE_STOP,
            intent = safeStopIntent,
        )
        val subtitle = if (notifiedContactsCount > 0) {
            localizedContext.resources.getQuantityString(
                R.plurals.notif_sos_tracking_subtitle,
                notifiedContactsCount,
                notifiedContactsCount,
            )
        } else {
            localizedContext.getString(R.string.notif_sos_tracking_subtitle_active)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_neutral_shield)
            .setContentTitle(localizedContext.getString(R.string.notif_sos_tracking_title))
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                0,
                localizedContext.getString(R.string.action_im_safe),
                safeStopPendingIntent,
            )
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun readCurrentBatteryPct(): Int {
        // One-shot sticky intent query — never registers a persistent idle receiver.
        val sticky = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return 0
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return 0
        return ((level * 100L) / scale).toInt().coerceIn(0, 100)
    }

    companion object {
        const val SERVICE_NAME = "SosTrackingService"
        private const val TAG_SOS_FGS = "SOS_FGS"
        private const val LEGACY_CHANNEL_ID = "camnam_tracking_channel"
        const val CHANNEL_ID = "camnam_tracking_channel_v2"
        private val legacyChannelDeleted = java.util.concurrent.atomic.AtomicBoolean(false)
        const val NOTIFICATION_ID = NotificationCompatExt.NotificationIds.SOS_TRACKING
        private const val REQUEST_CODE_OPEN_APP = NotificationCompatExt.NotificationIds.SOS_TRACKING
        private const val REQUEST_CODE_SAFE_STOP = 2005
        private const val DEFAULT_INTERVAL_MIN = 5

        const val ACTION_START_SOS_TRACKING = "com.camnam.app.direct.sos.ACTION_START_SOS_TRACKING"
        const val ACTION_START_ANTI_THEFT_TRACKING = "com.camnam.app.direct.sos.ACTION_START_ANTI_THEFT_TRACKING"
        const val ACTION_TRACKING_ALARM_TICK = "com.camnam.app.direct.sos.ACTION_TRACKING_ALARM_TICK"
        const val ACTION_STOP_TRACKING = "com.camnam.app.direct.sos.ACTION_STOP_TRACKING"
        const val ACTION_SAFE_STOP_FROM_NOTIFICATION = "com.camnam.app.direct.sos.ACTION_SAFE_STOP_FROM_NOTIFICATION"

        const val EXTRA_INTERVAL_MINUTES = "extra_interval_minutes"
        const val EXTRA_ENDS_AT_EPOCH_MS = "extra_ends_at_epoch_ms"
        const val EXTRA_ANTI_THEFT_SENDER = "extra_anti_theft_sender"
        const val EXTRA_ANTI_THEFT_SUB_ID = "extra_anti_theft_sub_id"
        const val EXTRA_SEND_IMMEDIATELY = "extra_send_immediately"
        const val EXTRA_TRACKING_KIND = "extra_tracking_kind"
        const val EXTRA_CONFIRM_ID = "extra_confirm_id"
        private const val MAX_PENDING_CONFIRMATIONS = 16

        private val pendingStartConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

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

        private fun completeAllStartConfirmations(started: Boolean) {
            val keys = pendingStartConfirmations.keys.toList()
            for (key in keys) {
                pendingStartConfirmations.remove(key)?.complete(started)
            }
        }

        fun startSosTracking(
            context: Context,
            intervalMinutes: Int,
            endsAtEpochMs: Long,
            sendImmediately: Boolean = true,
            confirmId: String? = null,
        ): Boolean {
            val intent = Intent(context, SosTrackingService::class.java).apply {
                action = ACTION_START_SOS_TRACKING
                putExtra(EXTRA_INTERVAL_MINUTES, intervalMinutes)
                putExtra(EXTRA_ENDS_AT_EPOCH_MS, endsAtEpochMs)
                putExtra(EXTRA_SEND_IMMEDIATELY, sendImmediately)
                if (!confirmId.isNullOrBlank()) {
                    putExtra(EXTRA_CONFIRM_ID, confirmId)
                }
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun startAntiTheftTracking(
            context: Context,
            senderNumber: String,
            subscriptionId: Int,
            intervalMinutes: Int,
            endsAtEpochMs: Long,
            sendImmediately: Boolean = true,
            confirmId: String? = null,
        ): Boolean {
            val intent = Intent(context, SosTrackingService::class.java).apply {
                action = ACTION_START_ANTI_THEFT_TRACKING
                putExtra(EXTRA_ANTI_THEFT_SENDER, senderNumber)
                putExtra(EXTRA_ANTI_THEFT_SUB_ID, subscriptionId)
                putExtra(EXTRA_INTERVAL_MINUTES, intervalMinutes)
                putExtra(EXTRA_ENDS_AT_EPOCH_MS, endsAtEpochMs)
                putExtra(EXTRA_SEND_IMMEDIATELY, sendImmediately)
                if (!confirmId.isNullOrBlank()) {
                    putExtra(EXTRA_CONFIRM_ID, confirmId)
                }
            }
            return ServiceCompatExt.startForegroundServiceSafe(context, intent)
        }

        fun stop(context: Context, kind: TrackingKind? = null) {
            if (kind == null) {
                val stopIntent = Intent(context, SosTrackingService::class.java)
                runCatching { context.stopService(stopIntent) }
            } else {
                val intent = Intent(context, SosTrackingService::class.java).apply {
                    action = ACTION_STOP_TRACKING
                    putExtra(EXTRA_TRACKING_KIND, kind.name)
                }
                runCatching { context.startService(intent) }
            }
        }

        fun dispatchAlarmTick(context: Context, kind: TrackingKind) {
            val intent = Intent(context, SosTrackingService::class.java).apply {
                action = ACTION_TRACKING_ALARM_TICK
                putExtra(EXTRA_TRACKING_KIND, kind.name)
            }
            // Only wake an already-running location FGS; never escalate a stale tick to
            // startForegroundService without an active session (avoids FGS 5s SLA crash).
            runCatching { context.startService(intent) }
        }
    }
}
