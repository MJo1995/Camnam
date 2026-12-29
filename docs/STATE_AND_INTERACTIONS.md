# CamNam — State Machine & Hardware Interaction Specification

**Document Status:** Final Specification v1.0 (Aligned with `PRD.md` v1.5 and `ARCHITECTURE.md` v1.0)  
**Date:** December 29, 2026  
**Platform:** Android (`minSdk = 29` / Android 10 to `targetSdk = 36` / Android 16)  
**Package Owner:** `com.camnam.app.coordinator`  
**Clean-Room Posture:** 100% Green-Field Specification (Zero legacy classes, zero network permissions, zero `AccessibilityService`)

## 1. Formal State & Event Model (Kotlin Contracts)

All exclusive hardware-owning modes and non-conflicting background telemetry in CamNam are governed by a single deterministic finite state machine inside `SafetyCoordinator` (`@Singleton`). Every state transition produces an immutable `SafetySnapshot` emitted on `StateFlow<SafetySnapshot>`.

### 1.1 Priority Levels & Hardware Leases

```kotlin
package com.camnam.app.coordinator

enum class ModePriority(val rank: Int) {
    P1_WIPE_OR_SAFE_STOP(1),
    P2_SOS(2),
    P3_ANTI_THEFT(3),
    P4_STEALTH_RECORD(4),
    P5_STANDALONE(5),
    IDLE(99)
}

enum class HardwareLease {
    CAMERA_BACK,
    CAMERA_FRONT,
    MICROPHONE,
    CAMERA2_TORCH,
    STANDALONE_TORCH,
    ALARM_AUDIO_STREAM,
    TELEPHONY_VOICE_CALL
}

enum class TriggerSource {
    UI_TAP,
    POWER_BUTTON_4X,
    HOME_WIDGET,
    QS_TILE,
    INCOMING_SMS,
    SAFETY_TIMER,
    DEVICE_ADMIN_AUTH_FAIL,
    SIM_CHANGE,
    CHARGER_UNPLUG,
    BATTERY_MONITOR,
    STORAGE_MONITOR,
    PROCESS_RECOVERY
}
```

### 1.2 Sealed `SafetyState` Hierarchy

Only **one** `SafetyState` instance may be active at any instant. Transitional cleanup states (`FlushingMedia`) explicitly model asynchronous hardware teardown so `SafetyCoordinator` never holds its serialization lock across blocking I/O and never opens a new hardware resource before the prior lease is fully released.

```kotlin
package com.camnam.app.coordinator

enum class FlushReason {
    USER_STOP,
    PREEMPTED_BY_HIGHER_PRIORITY,
    BATTERY_EMERGENCY_3PCT,
    LOW_STORAGE_CUTOFF,
    REMOTE_WIPE_ABORT,
    HARDWARE_ERROR
}

sealed interface PostFlushAction {
    data object ReturnToIdle : PostFlushAction
    data class EnterSosCountdown(val source: TriggerSource, val durationSec: Int) : PostFlushAction
    data class EnterSosActive(val source: TriggerSource, val bypassCountdown: Boolean) : PostFlushAction
    data object EnterSafetyTimerAlarm : PostFlushAction // Play-flavor P2 local alarm escalation
    data class EnterAntiTheftAlarmFlash(val senderNumber: String, val subscriptionId: Int) : PostFlushAction
    data class EnterAntiTheftLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String
    ) : PostFlushAction
    data class EnterAntiTheftCallbackCall(val senderNumber: String, val subscriptionId: Int) : PostFlushAction
    data class EnterRemoteWipe(val senderNumber: String, val subscriptionId: Int) : PostFlushAction
}

sealed interface SafetyState {
    val priority: ModePriority
    val requiredLeases: Set<HardwareLease>

    data object Idle : SafetyState {
        override val priority = ModePriority.IDLE
        override val requiredLeases = emptySet<HardwareLease>()
    }

    /**
     * Transitional state active while RecordingEngine executes NonCancellable + Dispatchers.IO
     * MP4 moov atom finalization, encryption (unless discardStaging == true), and WakeLock release.
     */
    data class FlushingMedia(
        val sessionId: String,
        val reason: FlushReason,
        val discardStaging: Boolean,
        val postFlushAction: PostFlushAction,
        val previousLeases: Set<HardwareLease>
    ) : SafetyState {
        override val priority: ModePriority = when (postFlushAction) {
            is PostFlushAction.EnterRemoteWipe -> ModePriority.P1_WIPE_OR_SAFE_STOP
            is PostFlushAction.EnterSosCountdown,
            is PostFlushAction.EnterSosActive,
            PostFlushAction.EnterSafetyTimerAlarm -> ModePriority.P2_SOS
            is PostFlushAction.EnterAntiTheftAlarmFlash,
            is PostFlushAction.EnterAntiTheftLockMessage,
            is PostFlushAction.EnterAntiTheftCallbackCall -> ModePriority.P3_ANTI_THEFT
            PostFlushAction.ReturnToIdle -> ModePriority.P4_STEALTH_RECORD
        }
        override val requiredLeases: Set<HardwareLease> = previousLeases
    }

    data class StealthRecord(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val lensFacing: CameraLens,
        val audioEnabled: Boolean,
        val torchEnabled: Boolean,
        val source: TriggerSource
    ) : SafetyState {
        override val priority = ModePriority.P4_STEALTH_RECORD
        override val requiredLeases: Set<HardwareLease> = buildSet {
            add(if (lensFacing == CameraLens.BACK) HardwareLease.CAMERA_BACK else HardwareLease.CAMERA_FRONT)
            if (audioEnabled) add(HardwareLease.MICROPHONE)
            if (torchEnabled) add(HardwareLease.CAMERA2_TORCH)
        }
    }

    data class SosCountdown(
        val sessionId: String,
        val remainingSeconds: Int,
        val totalSeconds: Int,
        val source: TriggerSource
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases = emptySet<HardwareLease>()
    }

    data class SosActive(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val source: TriggerSource,
        val autoCallPlaced: Boolean,
        val notifiedContactsCount: Int
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases: Set<HardwareLease> =
            if (autoCallPlaced) setOf(HardwareLease.TELEPHONY_VOICE_CALL) else emptySet()
    }

    /**
     * Play-flavor P2 escalation when SafetyTimer grace period expires without check-in
     * (local max-volume USAGE_ALARM siren + high-priority manual share prompt).
     */
    data class SafetyTimerAlarm(
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean
    ) : SafetyState {
        override val priority = ModePriority.P2_SOS
        override val requiredLeases = setOf(HardwareLease.ALARM_AUDIO_STREAM)
    }

    data class AntiTheftAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = setOf(
            HardwareLease.ALARM_AUDIO_STREAM,
            HardwareLease.STANDALONE_TORCH
        )
    }

    data class AntiTheftLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
        val screenLocked: Boolean
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = emptySet<HardwareLease>()
    }

    data class AntiTheftCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long
    ) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT
        override val requiredLeases = setOf(HardwareLease.TELEPHONY_VOICE_CALL)
    }

    data class ChargerAlarm(
        val triggeredAtElapsedMs: Long,
        val dndOverridden: Boolean
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases = setOf(HardwareLease.ALARM_AUDIO_STREAM)
    }

    data class ManualSiren(
        val startedAtElapsedMs: Long,
        val torchEnabled: Boolean,
        val dndOverridden: Boolean
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases: Set<HardwareLease> = buildSet {
            add(HardwareLease.ALARM_AUDIO_STREAM)
            if (torchEnabled) add(HardwareLease.STANDALONE_TORCH)
        }
    }

    data class IntruderCapture(
        val failedAttemptCount: Int,
        val startedAtElapsedMs: Long
    ) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE
        override val requiredLeases = setOf(HardwareLease.CAMERA_FRONT)
    }

    data class RemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        val simulatedOnly: Boolean,
        val startedAtElapsedMs: Long
    ) : SafetyState {
        override val priority = ModePriority.P1_WIPE_OR_SAFE_STOP
        override val requiredLeases = emptySet<HardwareLease>()
    }
}

enum class CameraLens { BACK, FRONT }
```

### 1.3 Sealed `SafetyEvent` Hierarchy

Every external input, internal timer, OS broadcast, and hardware callback enters `SafetyCoordinator.dispatch(event: SafetyEvent)` as a strongly typed `SafetyEvent`.

```kotlin
package com.camnam.app.coordinator

sealed interface SafetyEvent {
    val elapsedMs: Long

    // --- UI & Quick-Trigger Controls ---
    data class UiStartStealthRecord(override val elapsedMs: Long) : SafetyEvent
    data class UiStopStealthRecord(override val elapsedMs: Long) : SafetyEvent
    data class UiToggleRecordingTorch(val enabled: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiTriggerSos(val bypassCountdown: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiCancelSosCountdown(override val elapsedMs: Long) : SafetyEvent
    data class UiSendSosImmediately(override val elapsedMs: Long) : SafetyEvent
    data class UiSafeStop(override val elapsedMs: Long) : SafetyEvent
    data class UiStartManualSiren(val withTorch: Boolean, override val elapsedMs: Long) : SafetyEvent
    data class UiStopManualSiren(override val elapsedMs: Long) : SafetyEvent
    data class UiArmChargerAlarm(override val elapsedMs: Long) : SafetyEvent
    data class UiDisarmChargerAlarm(override val elapsedMs: Long) : SafetyEvent
    data class UiDismissChargerAlarmAuthenticated(override val elapsedMs: Long) : SafetyEvent
    data class UiArmSafetyTimer(
        val mainDurationMs: Long,
        val graceDurationMs: Long,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class UiExtendSafetyTimer(val extensionMs: Long, override val elapsedMs: Long) : SafetyEvent
    data class UiCancelSafetyTimer(override val elapsedMs: Long) : SafetyEvent
    data class UiDismissHealthNotice(override val elapsedMs: Long) : SafetyEvent
    data class UiSetSafeSimulationMode(val enabled: Boolean, override val elapsedMs: Long) : SafetyEvent

    // --- Hardware, Widget & Quick Settings Triggers ---
    data class PowerButton4xTriggered(override val elapsedMs: Long) : SafetyEvent
    data class WidgetQuickRecordToggle(override val elapsedMs: Long) : SafetyEvent
    data class WidgetSos3TapTriggered(override val elapsedMs: Long) : SafetyEvent
    data class QsTileRecordToggle(override val elapsedMs: Long) : SafetyEvent

    // --- Authenticated Incoming SMS Commands (src/direct) ---
    data class SmsLocate(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsTrackStart(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsRemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsStatus(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class SmsStopAll(
        val senderNumber: String,
        val subscriptionId: Int,
        override val elapsedMs: Long
    ) : SafetyEvent

    // --- Alarms, Countdowns & Session Timeouts ---
    data class SosCountdownTick(val sessionId: String, val remainingSeconds: Int, override val elapsedMs: Long) : SafetyEvent
    data class SosCountdownElapsed(val sessionId: String, override val elapsedMs: Long) : SafetyEvent
    data class SafetyTimerMainExpired(override val elapsedMs: Long) : SafetyEvent
    data class SafetyTimerGraceExpired(override val elapsedMs: Long) : SafetyEvent
    data class TrackingSessionExpired(val kind: TrackingKind, override val elapsedMs: Long) : SafetyEvent

    // --- Autonomous Security & Device Admin Broadcasts ---
    data class PasswordFailed(val consecutiveCount: Int, override val elapsedMs: Long) : SafetyEvent
    data class PasswordSucceeded(override val elapsedMs: Long) : SafetyEvent
    data class SimChangeDetected(
        val newSubscriptionId: Int,
        val fingerprintSummary: String,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class ChargerDisconnected(override val elapsedMs: Long) : SafetyEvent
    data class BatteryLowThresholdReached(val batteryPct: Int, override val elapsedMs: Long) : SafetyEvent
    data class PowerConnected(override val elapsedMs: Long) : SafetyEvent

    // --- Recording Guards & Internal Async Completions ---
    data class BatteryEmergencyCutoff3Pct(val batteryPct: Int, override val elapsedMs: Long) : SafetyEvent
    data class LowStorageDetected(val freeBytes: Long, override val elapsedMs: Long) : SafetyEvent
    data class MediaFlushCompleted(
        val sessionId: String,
        val encryptedFileId: String?,
        val error: String?,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class IntruderCaptureCompleted(
        val photoFileId: String?,
        val error: String?,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class RemoteWipeCompleted(
        val success: Boolean,
        val filesDeleted: Int,
        val simulatedOnly: Boolean,
        override val elapsedMs: Long
    ) : SafetyEvent

    // --- Hardware / OS Exceptions & Process Recovery ---
    data class FgsStartNotAllowed(
        val targetService: String,
        val reason: String,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class HardwareError(
        val component: String,
        val message: String,
        val fatalToActiveMode: Boolean,
        override val elapsedMs: Long
    ) : SafetyEvent
    data class ProcessRestartReconcile(
        val persisted: PersistedRuntimeState,
        val isDevicePluggedIn: Boolean,
        override val elapsedMs: Long
    ) : SafetyEvent
}

enum class TrackingKind { SOS, ANTI_THEFT }
```

### 1.4 Parallel Telemetry State & `SafetySnapshot`

Telemetry operations (`LocationEngine` single-shot or spaced fixes, `SmsDispatchGateway`, Safety Timer countdowns, low-battery latches, and simulation flags) do **not** claim Camera, Microphone, Torch, or Alarm Audio leases. They run in parallel inside `TelemetryState` without violating hardware mutual exclusion.

```kotlin
package com.camnam.app.coordinator

data class TrackingSession(
    val kind: TrackingKind,
    val startedAtElapsedMs: Long,
    val maxDurationMs: Long = 7_200_000L, // 2 hours hard cap (FR-02.2 / FR-04.3)
    val intervalMinutes: Int,
    val updatesSent: Int,
    val recipientNumbers: List<String>,
    val replySubscriptionId: Int? // Non-null for SMS anti-theft multi-SIM affinity
)

sealed interface SafetyTimerStatus {
    data object Inactive : SafetyTimerStatus
    data class Armed(val mainDeadlineEpochMs: Long, val graceDurationMs: Long) : SafetyTimerStatus
    data class GracePeriod(val graceDeadlineEpochMs: Long) : SafetyTimerStatus
}

data class TelemetryState(
    val gpsActive: Boolean = false,
    val sosTrackingSession: TrackingSession? = null,
    val antiTheftTrackingSession: TrackingSession? = null,
    val safeSimulationEnabled: Boolean = false,
    val safetyTimer: SafetyTimerStatus = SafetyTimerStatus.Inactive,
    val chargerAlarmArmed: Boolean = false,
    val lowBatteryAlertSentLatch: Boolean = false,
    val lastSosTriggeredAtElapsedMs: Long? = null,
    val lastLocalTriggerAtElapsedMs: Long? = null,
    val activeHealthNotice: String? = null
)

data class SafetySnapshot(
    val state: SafetyState = SafetyState.Idle,
    val telemetry: TelemetryState = TelemetryState(),
    val activeLeases: Set<HardwareLease> = emptySet(),
    val recentsExcluded: Boolean = false,
    val revision: Long = 0L
)
```

## 2. P1–P5 Preemption & Transition Matrix

### 2.1 Global Preemption Invariants

1. **Strict Priority Dominance:** An incoming event whose target mode has a strictly higher priority (`incoming.rank < current.priority.rank`) always preempts the current state.
2. **Same-Priority Rules:**
   - **P1:** `SmsRemoteWipe` and `UiSafeStop` / `SmsStopAll` execute immediately; if `RemoteWipe` is already in progress, `UiSafeStop` is a no-op until wipe finishes.
   - **P2:** Duplicate SOS triggers while in `SosCountdown` or `SosActive` are ignored (enforced by `CooldownGuard`).
   - **P3:** Sibling P3 commands (`SmsAlarmFlash`, `SmsLockMessage`, `SmsCallbackCall`) preempt each other cleanly after tearing down the prior P3 hardware lease.
   - **P4:** `PowerButton4xTriggered` (if configured for Stealth Record), `WidgetQuickRecordToggle`, `QsTileRecordToggle`, or `UiStopStealthRecord` while in `StealthRecord` initiates a clean stop (`StealthRecord -> FlushingMedia -> Idle`).
   - **P5:** P5 modes (`ChargerAlarm`, `ManualSiren`, `IntruderCapture`) run **only** when `SafetyState` is `Idle`. If another P5 mode is already active, incoming P5 triggers are ignored (except `PasswordFailed(>=3)` which still fires parallel location SMS).
3. **Lower-Priority Rejection:** Any incoming event whose target mode has lower priority (`incoming.rank > current.priority.rank`) is deterministically dropped with zero hardware side effects (except parallel telemetry events such as `SmsLocate`, `SmsStatus`, `SimChangeDetected`, `BatteryLowThresholdReached`, `PowerConnected`, and `PasswordFailed(>=3)`).

### 2.2 Complete Deterministic Transition Table

| Current State | Incoming Event | Guard / Condition | Action | Hardware Handoff Sequence | Next State |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `Idle` | `UiStartStealthRecord`, `WidgetQuickRecordToggle`, `QsTileRecordToggle`, `PowerButton4xTriggered` (cfg=`STEALTH_RECORD`) | Permissions valid; storage `>= 250 MB`; battery `> 3%` | Start `RecordingService` (via Trampoline if screen locked on API 34–36 & SAW granted); hide all tasks from Recents | Acquire `CAMERA_*`, optional `MICROPHONE`, optional `CAMERA2_TORCH` | `StealthRecord` |
| `Idle` | `UiTriggerSos`, `WidgetSos3TapTriggered`, `PowerButton4xTriggered` (cfg=`SOS`) | Passes 3s local debounce & 60s global SOS cooldown; `bypassCountdown == false` | Start countdown timer (`3..10s`); show cancellation UI / local haptic | None (zero hardware leased during countdown) | `SosCountdown` |
| `Idle` | `UiTriggerSos(bypass=true)` or `SafetyTimerGraceExpired` (`direct`) | Passes 60s cooldown (always bypassed for `SafetyTimerGraceExpired`); `capabilities.supportsSmsSos == true` | Hide all tasks from Recents; send SOS SMS to Contacts 1–3; start `SosTrackingService`; place call to Contact #1 if enabled | Acquire `TELEPHONY_VOICE_CALL` (if auto-call enabled); start spaced GPS telemetry | `SosActive` |
| `Idle` | `SafetyTimerGraceExpired` (`play`) | `capabilities.supportsSmsSos == false` | Sound max-volume `USAGE_ALARM` local siren + post high-priority manual share notification | Acquire `ALARM_AUDIO_STREAM` | `SafetyTimerAlarm` |
| `Idle` | `SmsAlarmFlash` | Authenticated SMS (`direct`) | Start `AlarmService` (`mediaPlayback`, `USAGE_ALARM`, DND override if granted) + `setTorchMode(true)` strobe; reply ACK on `subscriptionId` | Acquire `ALARM_AUDIO_STREAM` + `STANDALONE_TORCH` | `AntiTheftAlarmFlash` |
| `Idle` | `SmsLockMessage` | Authenticated SMS (`direct`) | Call `DevicePolicyManager.lockNow()`; launch `RecoveryLockActivity` via FSI; reply ACK on `subscriptionId` | None (screen lock + FSI overlay only) | `AntiTheftLockMessage` |
| `Idle` | `SmsCallbackCall` | Authenticated SMS (`direct`) | Dial `senderNumber` via `CallDispatchGateway` | Acquire `TELEPHONY_VOICE_CALL` | `AntiTheftCallbackCall` |
| `Idle` | `UiStartManualSiren` | None | Start `AlarmService` siren + optional torch strobe | Acquire `ALARM_AUDIO_STREAM` (+ optional `STANDALONE_TORCH`) | `ManualSiren` |
| `Idle` | `ChargerDisconnected` | `telemetry.chargerAlarmArmed == true` | Start `AlarmService` (falling back to `WatchdogService`-hosted `SirenStrobeEngine` if API 31+ blocks BG `mediaPlayback` FGS); `direct` launches `ChargerAlarmActivity` via FSI, `play` posts high-priority notification opening `ChargerAlarmActivity` on tap | Acquire `ALARM_AUDIO_STREAM` | `ChargerAlarm` |
| `Idle` | `PasswordFailed(count >= 3)` | `direct` flavor + Device Admin active | Dispatch location SMS via parallel telemetry; capture single silent front-camera photo to encrypted vault | Acquire `CAMERA_FRONT` -> capture -> encrypt -> release | `IntruderCapture` (auto-returns to `Idle` on `IntruderCaptureCompleted`) |
| `Idle` | `SmsRemoteWipe` | Authenticated SMS (`direct`) | Execute cryptographic erasure + file purge (or simulate if `safeSimulationEnabled`); reply SMS on `subscriptionId` | None | `RemoteWipe` (returns to `Idle` on `RemoteWipeCompleted`) |
| `StealthRecord` (P4) | `UiStopStealthRecord`, `WidgetQuickRecordToggle`, `QsTileRecordToggle`, `PowerButton4xTriggered` (cfg=`STEALTH_RECORD`) | Passes 4s `PowerTriggerEngine` cooldown | Invoke `RecordingEngine.stopAndFinalizeAtomic(discardStaging=false)` | Hold `camnam:recording_flush` WakeLock -> `stopRepeating` -> `mediaRecorder.stop()` -> close Camera2 -> encrypt chunk -> release WakeLock | `FlushingMedia(post=ReturnToIdle)` -> `Idle` |
| `StealthRecord` (P4) | `UiToggleRecordingTorch` | Rear camera supports flash | Update `CaptureRequest.FLASH_MODE_TORCH` inside active `CameraCaptureSession` | Toggle `CAMERA2_TORCH` lease in place (never call `setTorchMode`) | `StealthRecord` |
| `StealthRecord` (P4) | `BatteryEmergencyCutoff3Pct` or `LowStorageDetected` | `batteryPct <= 3` or `freeBytes < 250 MB` | Emergency auto-save; set health notice for user | Atomic `moov` flush + encrypt + release Camera2/Mic/WakeLock | `FlushingMedia(post=ReturnToIdle)` -> `Idle` |
| `StealthRecord` (P4) | `UiTriggerSos`, `WidgetSos3TapTriggered`, `PowerButton4xTriggered` (cfg=`SOS`), `SafetyTimerGraceExpired` | Passes cooldown (or Timer escalation) | Preempt P4 for P2; keep Recents excluded across transition for `Sos*` | Atomic `moov` flush + encrypt + release Camera2/Mic/WakeLock -> enter `SosCountdown`, `SosActive`, or `SafetyTimerAlarm` (`play`) | `FlushingMedia(post=EnterSos* / EnterSafetyTimerAlarm)` -> target P2 state |
| `StealthRecord` (P4) | `SmsAlarmFlash`, `SmsLockMessage`, `SmsCallbackCall` | Authenticated SMS (`direct`) | Preempt P4 for P3 | Atomic `moov` flush + encrypt + release Camera2/Mic/WakeLock -> acquire P3 hardware | `FlushingMedia(post=EnterAntiTheft*)` -> target P3 state |
| `StealthRecord` (P4) | `SmsRemoteWipe` | Authenticated SMS (`direct`) | Preempt P4 for P1; abort without encrypting staging chunk | Stop `MediaRecorder` + close Camera2/Mic (`discardStaging=true`) -> release WakeLock -> wipe vault | `FlushingMedia(post=EnterRemoteWipe)` -> `RemoteWipe` -> `Idle` |
| `StealthRecord` (P4) | `UiSafeStop`, `SmsStopAll` | None | Preempt P4 for P1; save current segment cleanly; stop any parallel tracking | Atomic `moov` flush + encrypt + release Camera2/Mic/WakeLock -> restore Recents | `FlushingMedia(post=ReturnToIdle)` -> `Idle` |
| `StealthRecord` (P4) | `PasswordFailed(count >= 3)` | `direct` flavor | **Do NOT preempt P4**; skip front-camera photo; send location SMS via parallel telemetry | Zero hardware lease changes | `StealthRecord` |
| `StealthRecord` (P4) | `ChargerDisconnected`, `UiStartManualSiren` | P5 lower than P4 | Ignore silently (P4 dominates P5) | Zero hardware lease changes | `StealthRecord` |
| `FlushingMedia` | `MediaFlushCompleted` | `sessionId` matches | Execute `postFlushAction`; if `ReturnToIdle` or `EnterSafetyTimerAlarm`, restore Recents visibility (`setExcludeFromRecents(false)`) | Release all `previousLeases`; acquire target state's leases if any | Target state from `postFlushAction` |
| `FlushingMedia` | `SmsRemoteWipe` | Current `postFlushAction` is not `EnterRemoteWipe` | Upgrade `postFlushAction` to `EnterRemoteWipe`; discard staging once flush finishes | Keep flush in flight; transition immediately to `RemoteWipe` upon completion | `FlushingMedia(post=EnterRemoteWipe)` |
| `FlushingMedia` | `UiSafeStop`, `SmsStopAll` | Current `postFlushAction` is not `EnterRemoteWipe` | Override `postFlushAction` to `ReturnToIdle` | Finish flush cleanly, then restore Recents and stop all tracking | `FlushingMedia(post=ReturnToIdle)` |
| `SosCountdown` (P2) | `SosCountdownTick` | `sessionId` matches | Decrement `remainingSeconds` | None | `SosCountdown` |
| `SosCountdown` (P2) | `SosCountdownElapsed`, `UiSendSosImmediately` | `sessionId` matches (or immediate tap) | Cancel countdown timer; hide Recents; send SOS SMS; start `SosTrackingService`; place Contact #1 call | Acquire `TELEPHONY_VOICE_CALL` (if enabled); start spaced GPS | `SosActive` |
| `SosCountdown` (P2) | `UiCancelSosCountdown`, `UiSafeStop`, `SmsStopAll` | None | Cancel countdown job; restore Recents; no reassurance SMS needed (no SOS sent yet) | None | `Idle` |
| `SosCountdown` (P2) | `SmsRemoteWipe` | Authenticated SMS | Cancel countdown job; execute vault wipe | None | `RemoteWipe` -> `Idle` |
| `SosActive` (P2) | `UiSafeStop`, `SmsStopAll` | None | Stop `SosTrackingService`; clear `sosTrackingSession` & `antiTheftTrackingSession`; disarm Safety Timer; send 1 reassurance SMS to notified contacts; restore Recents | Release `TELEPHONY_VOICE_CALL` lease tracking; stop GPS | `Idle` |
| `SosActive` (P2) | `SmsRemoteWipe` | Authenticated SMS | Stop `SosTrackingService`; execute vault wipe; restore Recents | Release all leases; stop GPS | `RemoteWipe` -> `Idle` |
| `SosActive` (P2) | Any P3, P4, or P5 trigger | Lower priority than P2 | Ignore silently (SOS holds exclusive dominance over P3–P5) | None | `SosActive` |
| `SafetyTimerAlarm` (P2, `play`) | `UiSafeStop`, `UiCancelSafetyTimer` | None | Stop local `USAGE_ALARM` siren; disarm Safety Timer; dismiss share notification | Release `ALARM_AUDIO_STREAM` | `Idle` |
| `SafetyTimerAlarm` (P2, `play`) | Any P4 or P5 trigger | Lower priority than P2 | Ignore silently (P2 dominates P4–P5) | None | `SafetyTimerAlarm` |
| `AntiTheftAlarmFlash` (P3) | `SmsCallbackCall` | Authenticated SMS | Silence alarm & strobe **before** dialing so surroundings are audible | Stop `AlarmService` -> `setTorchMode(false)` -> release `ALARM_AUDIO_STREAM` & `STANDALONE_TORCH` -> acquire `TELEPHONY_VOICE_CALL` | `AntiTheftCallbackCall` |
| `AntiTheftAlarmFlash` (P3) | `SmsLockMessage` | Authenticated SMS | Stop alarm & strobe; lock screen + show recovery message | Stop `AlarmService` -> release `ALARM_AUDIO_STREAM` & `STANDALONE_TORCH` | `AntiTheftLockMessage` |
| `AntiTheftAlarmFlash` (P3) | `UiTriggerSos`, `SafetyTimerGraceExpired` (P2) | Passes cooldown / Timer | Stop alarm & strobe; enter P2 | Stop `AlarmService` -> release `ALARM_AUDIO_STREAM` & `STANDALONE_TORCH` -> enter P2 | `SosCountdown` / `SosActive` |
| `AntiTheftAlarmFlash` (P3) | `UiSafeStop`, `SmsStopAll`, `SmsRemoteWipe` (P1) | None | Stop alarm & strobe; stop tracking; execute wipe if `SmsRemoteWipe` | Stop `AlarmService` -> release `ALARM_AUDIO_STREAM` & `STANDALONE_TORCH` | `Idle` or `RemoteWipe` |
| `AntiTheftLockMessage` (P3) | `SmsAlarmFlash`, `SmsCallbackCall`, P2, P1 | Higher or sibling P3 | Dismiss recovery overlay (if superseded by call/stop/wipe) and enter target state | Acquire target state leases | Target P3 / P2 / P1 / `Idle` |
| `AntiTheftCallbackCall` (P3) | `SmsAlarmFlash`, `SmsLockMessage`, P2, P1 | Higher or sibling P3 | Release call lease; enter target state | Release `TELEPHONY_VOICE_CALL` -> acquire target leases | Target P3 / P2 / P1 / `Idle` |
| `ChargerAlarm` (P5) | `UiDismissChargerAlarmAuthenticated` | Biometric or Vault PIN verified | Stop `AlarmService` (or `WatchdogService` audio fallback); disarm `chargerAlarmArmed` | Stop alarm -> release `ALARM_AUDIO_STREAM` | `Idle` |
| `ChargerAlarm` / `ManualSiren` / `IntruderCapture` (P5) | Any P1, P2, P3, or P4 trigger | Strictly higher priority | Immediately stop P5 service/capture and enter higher-priority mode | Stop `AlarmService` or abort `CAMERA_FRONT` -> release P5 leases -> acquire target leases | Target P4 / P3 / P2 / P1 / `Idle` |
| `ManualSiren` (P5) | `UiStopManualSiren` | None | Stop `AlarmService` and torch | Release `ALARM_AUDIO_STREAM` + `STANDALONE_TORCH` | `Idle` |
| `IntruderCapture` (P5) | `IntruderCaptureCompleted` | None | Encrypt captured photo in vault (if non-null) | Release `CAMERA_FRONT` | `Idle` |
| `RemoteWipe` (P1) | `RemoteWipeCompleted` | None | Reply confirmation SMS on originating `subscriptionId`; restore Recents | None | `Idle` |
| **Any State** | `SmsLocate`, `SmsStatus`, `SimChangeDetected`, `BatteryLowThresholdReached`, `PowerConnected`, `SmsTrackStart`, `TrackingSessionExpired`, `SafetyTimerMainExpired`, `UiExtendSafetyTimer`, `UiDismissHealthNotice` | Parallel telemetry (no exclusive hardware lease) | Execute telemetry/state-flag action concurrently in `TelemetryState` without interrupting `SafetyState` (`UiExtendSafetyTimer` extends armed deadline + reschedules exact alarm; `UiDismissHealthNotice` clears `activeHealthNotice`) | Zero changes to `SafetyState` hardware leases | Unchanged `SafetyState` (updated `TelemetryState`) |

### 2.3 State & Preemption Diagram

```mermaid
stateDiagram-v2
    [*] --> IDLE

    state "IDLE (P99 — Recents Visible)" as IDLE
    state "FLUSHING_MEDIA (NonCancellable IO)" as FLUSHING_MEDIA
    state "STEALTH_RECORD (P4 — Recents Hidden)" as STEALTH_RECORD
    state "SOS_COUNTDOWN (P2 Pending)" as SOS_COUNTDOWN
    state "SOS_ACTIVE (P2 — Recents Hidden)" as SOS_ACTIVE
    state "ANTI_THEFT_ALARM_FLASH (P3)" as ALARM_FLASH
    state "ANTI_THEFT_LOCK_MESSAGE (P3)" as LOCK_MSG
    state "ANTI_THEFT_CALLBACK_CALL (P3)" as CALLBACK_CALL
    state "P5 Standalone (Charger / Siren / Intruder)" as P5_STANDALONE
    state "REMOTE_WIPE (P1)" as REMOTE_WIPE

    IDLE --> STEALTH_RECORD : "UI / Widget / Tile / 4x Power"
    IDLE --> SOS_COUNTDOWN : "SOS Trigger (Countdown On)"
    IDLE --> SOS_ACTIVE : "SOS Bypass / Timer Grace Expired"
    IDLE --> ALARM_FLASH : "SMS ALARM"
    IDLE --> LOCK_MSG : "SMS LOCK"
    IDLE --> CALLBACK_CALL : "SMS CALL"
    IDLE --> P5_STANDALONE : "Charger Unplug / Siren / 3rd Bad PIN"
    IDLE --> REMOTE_WIPE : "SMS WIPE (P1)"

    STEALTH_RECORD --> FLUSHING_MEDIA : "Stop / 3% Battery / Low Storage / P1-P3 Preempt"
    FLUSHING_MEDIA --> IDLE : "Flush Done (ReturnToIdle)"
    FLUSHING_MEDIA --> SOS_COUNTDOWN : "Flush Done (P2 Countdown)"
    FLUSHING_MEDIA --> SOS_ACTIVE : "Flush Done (P2 Immediate)"
    FLUSHING_MEDIA --> ALARM_FLASH : "Flush Done (P3 Alarm)"
    FLUSHING_MEDIA --> LOCK_MSG : "Flush Done (P3 Lock)"
    FLUSHING_MEDIA --> CALLBACK_CALL : "Flush Done (P3 Call)"
    FLUSHING_MEDIA --> REMOTE_WIPE : "Flush Aborted (P1 Wipe)"

    P5_STANDALONE --> IDLE : "Auth Dismiss / Stop / Capture Done"
    P5_STANDALONE --> STEALTH_RECORD : "P4 Preempts P5"
    P5_STANDALONE --> SOS_ACTIVE : "P2 Preempts P5"
    P5_STANDALONE --> ALARM_FLASH : "P3 Preempts P5"
    P5_STANDALONE --> REMOTE_WIPE : "P1 Preempts P5"

    ALARM_FLASH --> CALLBACK_CALL : "SMS CALL (Silence Alarm First)"
    ALARM_FLASH --> LOCK_MSG : "SMS LOCK (Stop Alarm First)"
    ALARM_FLASH --> SOS_ACTIVE : "P2 Preempts P3"
    ALARM_FLASH --> IDLE : "SAFE_STOP / SMS STOP"
    ALARM_FLASH --> REMOTE_WIPE : "SMS WIPE (P1)"

    LOCK_MSG --> ALARM_FLASH : "SMS ALARM"
    LOCK_MSG --> CALLBACK_CALL : "SMS CALL"
    LOCK_MSG --> SOS_ACTIVE : "P2 Preempts P3"
    LOCK_MSG --> IDLE : "SAFE_STOP / SMS STOP"
    LOCK_MSG --> REMOTE_WIPE : "SMS WIPE (P1)"

    CALLBACK_CALL --> IDLE : "SAFE_STOP / SMS STOP"
    CALLBACK_CALL --> SOS_ACTIVE : "P2 Preempts P3"
    CALLBACK_CALL --> REMOTE_WIPE : "SMS WIPE (P1)"

    SOS_COUNTDOWN --> SOS_ACTIVE : "Countdown Elapsed"
    SOS_COUNTDOWN --> IDLE : "Cancel / SAFE_STOP"
    SOS_COUNTDOWN --> REMOTE_WIPE : "SMS WIPE (P1)"

    SOS_ACTIVE --> IDLE : "SAFE_STOP / SMS STOP (Reassurance SMS)"
    SOS_ACTIVE --> REMOTE_WIPE : "SMS WIPE (P1)"

    REMOTE_WIPE --> IDLE : "Keystore Destroyed & 0 Files Verified"
```

## 3. Hardware Arbitration & Cleanup Sequences

Every cross-mode transition executes a strict **Release-Before-Acquire** protocol so Android Camera2, `MediaRecorder`, `CameraManager.setTorchMode`, `AudioManager`, and `TelecomManager` never collide across OEM HAL implementations.

### 3.1 `STEALTH_RECORD` Preemption & Atomic Finalization (`FlushingMedia`)

Whenever `StealthRecord` exits—whether via user stop, `BatteryEmergencyCutoff3Pct`, `LowStorageDetected`, or preemption by P1/P2/P3—`SafetyCoordinator` transitions immediately into `FlushingMedia` and runs the following sequence inside `withContext(NonCancellable + Dispatchers.IO)`:

1. **Maintain/Acquire Flush WakeLock:** Ensure `PowerManager.PARTIAL_WAKE_LOCK` (`camnam:recording_flush`, hard timeout `60_000ms`) is held so the CPU cannot enter sleep mid-flush.
2. **Halt Camera2 Pipeline:** Call `cameraCaptureSession.stopRepeating()` followed by `cameraCaptureSession.abortCaptures()`. If `CAMERA2_TORCH` was enabled, the session teardown turns off the LED cleanly without invoking `CameraManager.setTorchMode()`.
3. **Flush MP4 `moov` Atom:** Call `mediaRecorder.stop()` (wrapped in `try/catch(RuntimeException)` for sub-1-second segments) and immediately call `mediaRecorder.reset()` + `mediaRecorder.release()`.
4. **Close Camera2 Device:** Call `cameraDevice.close()` and wait up to `1_000ms` for `CameraDevice.StateCallback.onClosed()` so the OEM camera HAL fully releases the sensor and ISP before any downstream `setTorchMode()` or `CAMERA_FRONT` open.
5. **Encrypt or Discard Staging Chunk:**
   - If `discardStaging == false` (normal stop, P2/P3 preemption, 3% battery, low storage): stream-encrypt `filesDir/vault/staging/<sessionId>_<seq>.mp4.tmp` via `VaultCryptoEngine.encryptStagingChunk()` into `filesDir/vault/media/<uuid>.cnv`, update `vault_index.cnv`, and delete the `.tmp` staging file.
   - If `discardStaging == true` (`SmsRemoteWipe` P1 preemption): delete the `.tmp` staging file immediately without encrypting.
6. **Stop `RecordingService`:** Call `ServiceCompat.stopForeground(service, STOP_FOREGROUND_REMOVE)` and `service.stopSelf()`.
7. **Release WakeLock (`finally`):** Release `camnam:recording_flush` in a `finally` block (guaranteeing zero leaked WakeLocks).
8. **Emit Completion:** Dispatch `SafetyEvent.MediaFlushCompleted` back into `SafetyCoordinator`. Only upon processing `MediaFlushCompleted` does `SafetyCoordinator` clear `previousLeases` and execute `postFlushAction`:
   - For `EnterSosActive`: start `SosTrackingService`, send SOS SMS, then place Contact #1 voice call (Microphone is now guaranteed free).
   - For `EnterAntiTheftAlarmFlash`: start `AlarmService` and invoke `CameraManager.setTorchMode(rearId, true)` (Camera2 is now guaranteed closed).
   - For `EnterAntiTheftCallbackCall`: invoke `CallDispatchGateway.placeCall(senderNumber)` (Microphone is now guaranteed free).
   - For `EnterRemoteWipe`: enter `RemoteWipe`, destroy `camnam_vault_kek_v1`, purge all vault directories, verify `0` files, send confirmation SMS, and return to `Idle`.

### 3.2 `ANTI_THEFT_ALARM_FLASH` → `ANTI_THEFT_CALLBACK_CALL` Handoff

When `SmsCallbackCall` preempts `AntiTheftAlarmFlash` (P3 sibling preemption):

1. Stop the `USAGE_ALARM` audio player synchronously (`audioTrack.stop()` / `mediaPlayer.stop()` + `release()`).
2. Restore the previous alarm stream volume and DND interruption filter if overridden.
3. Cancel the torch strobe coroutine and call `CameraManager.setTorchMode(rearCameraId, false)` synchronously.
4. Stop `AlarmService` (`stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()`).
5. Clear `ALARM_AUDIO_STREAM` and `STANDALONE_TORCH` from `activeLeases`.
6. Wait `200ms` for OEM audio routing settlement, then acquire `TELEPHONY_VOICE_CALL` and invoke `CallDispatchGateway.placeCall(senderNumber)` so the owner hears ambient surroundings clearly instead of the siren.

### 3.3 `P5` Preemption Handoff (`ChargerAlarm`, `ManualSiren`, `IntruderCapture`)

- **`ChargerAlarm` / `ManualSiren` preempted by P1–P4:** Execute Steps 1–5 of Section 3.2 (synchronously silence `USAGE_ALARM`, disable `STANDALONE_TORCH`, stop `AlarmService`, clear leases) before starting the higher-priority mode.
- **`IntruderCapture` preempted by P1–P4:** Cancel the capture coroutine, close the front `CameraDevice` (`onClosed` wait capped at `500ms`), delete any partial staging JPEG, release `CAMERA_FRONT`, and proceed into the higher-priority mode.

### 3.4 Dynamic Recents Visibility Protocol (`RecentsVisibilityController`)

`RecentsVisibilityController` runs inside `SafetyCoordinator` on every state transition and directly from active services (never UI-only):

| Transition | Execution | Invariant |
| :--- | :--- | :--- |
| Entering `StealthRecord` or `SosActive` | `activityManager.appTasks.forEach { it.setExcludeFromRecents(true) }` | Hides **all** app tasks (including any backgrounded `MainActivity`) even when triggered from Widget, QS Tile, or 4x Power Button. `recentsExcluded = true`. |
| `StealthRecord` → `FlushingMedia` → `SosCountdown` / `SosActive` | Keep `setExcludeFromRecents(true)` across the transition | Zero brief flash in Recents during P4 → P2 escalation. |
| Entering `Idle` from any state | `activityManager.appTasks.forEach { it.setExcludeFromRecents(false) }` | Restores Recents card visibility in standby so Samsung, Xiaomi, OnePlus/Oppo, and Realme users can pin **Lock in Recents**. `recentsExcluded = false`. |
| Cold process start in `Idle` (`ProcessRestartReconcile`) | `activityManager.appTasks.forEach { it.setExcludeFromRecents(false) }` | Self-heals if the OS killed the process mid-recording while Recents was excluded. |

### 3.5 WakeLock Power Budget Rules

- **`Idle`:** Zero `PARTIAL_WAKE_LOCK` held (strictly enforced).
- **`StealthRecord` / `FlushingMedia`:** `camnam:recording_flush` acquired only during active capture/flush; capped timeout `60_000ms` during flush; always released in `finally`.
- **Short Telemetry Bursts (SOS SMS / SMS Anti-Theft / Low-Battery SMS):** `camnam:telemetry_burst` acquired with a hard `20_000ms` timeout (covering the 15s `LocationEngine` race + SMS dispatch) and released in `finally`.

## 4. Critical Edge-Case & Conflict Matrix

Every edge case below has a single deterministic resolution. Implementers must encode these exact behaviors as unit tests in `SafetyCoordinatorTest`.

| # | Edge Case / Conflict Scenario | Deterministic Behavior & State Path |
| :--- | :--- | :--- |
| **1** | **3% battery (`BatteryEmergencyCutoff3Pct`) or low storage (`< 250 MB` free) hit mid-recording** | Immediately transition `StealthRecord -> FlushingMedia(reason = BATTERY_EMERGENCY_3PCT / LOW_STORAGE_CUTOFF, discardStaging = false, postFlushAction = ReturnToIdle)`. Complete atomic MP4 `moov` flush and AES-256-GCM encryption inside `NonCancellable + Dispatchers.IO`, delete staging file, stop `RecordingService`, release WakeLock, transition to `Idle`, restore Recents, and set `telemetry.activeHealthNotice`. Do **not** auto-restart recording. *(Note: the 5–15% Low-Battery Distress SMS fires earlier as parallel telemetry without stopping `StealthRecord`; only `<= 3%` terminates recording.)* |
| **2** | **3rd failed unlock attempt (`PasswordFailed(3)`) while `StealthRecord` is active** | `StealthRecord` (P4) dominates `IntruderCapture` (P5). **Do NOT stop or interrupt recording and do NOT open the front camera.** Immediately launch parallel telemetry (`LocationEngine.acquireBestFix()` + `SmsDispatchGateway.sendSms()` to emergency contacts with an intruder-alert payload). State remains `StealthRecord`. Reset failed counter to `0` on next `PasswordSucceeded`. |
| **3** | **`SmsCallbackCall` received while `AntiTheftAlarmFlash` is ringing** | Sibling P3 preemption. Synchronously silence `AlarmService` (`USAGE_ALARM` stopped, volume/DND restored, `setTorchMode(false)`, `AlarmService.stopSelf()`), clear `ALARM_AUDIO_STREAM` and `STANDALONE_TORCH` leases, wait `200ms` for audio route settlement, then acquire `TELEPHONY_VOICE_CALL` and dial `senderNumber` via `CallDispatchGateway`. |
| **4** | **4x Power Button pressed while already recording, during SOS 60s cooldown, or within 3s local debounce** | First filtered by `PowerTriggerEngine` (`180ms` duplicate debounce, `4000ms` post-trigger cooldown). When `PowerButton4xTriggered` reaches `SafetyCoordinator`:<br>1. **If configured action = `STEALTH_RECORD` & state is `StealthRecord`:** Treat as silent toggle-stop (`StealthRecord -> FlushingMedia -> Idle`).<br>2. **If configured action = `STEALTH_RECORD` & state is P1/P2/P3:** Drop silently (P4 cannot preempt P1–P3).<br>3. **If configured action = `SOS` & `(now - lastLocalTriggerAtElapsedMs) < 3_000ms`:** Drop silently (3s local debounce).<br>4. **If configured action = `SOS` & (`(now - lastSosTriggeredAtElapsedMs) < 60_000ms` OR state is `SosCountdown` / `SosActive`):** Drop silently (60s global SOS cooldown; prevents duplicate SMS/call bursts). |
| **5** | **Safety Timer expires while `StealthRecord` or `ChargerAlarm` is active** | 1. **On `SafetyTimerMainExpired`:** Update `telemetry.safetyTimer = GracePeriod(graceDeadlineEpochMs)` and fire high-priority check-in alert/vibration. Active `StealthRecord` or `ChargerAlarm` continues uninterrupted during the grace window so the user can tap **"I'm Safe"** without losing evidence.<br>2. **On `SafetyTimerGraceExpired` (no "I'm Safe" confirmation):** Escalate immediately to P2 (bypassing `SosCountdown` and the 60s manual cooldown). In `direct` (`supportsSmsSos == true`), target is `SosActive`; in `play` (`supportsSmsSos == false`), target is `SafetyTimerAlarm` (local max-volume `USAGE_ALARM` siren + high-priority manual share prompt). If `StealthRecord` is active -> `FlushingMedia(post = EnterSosActive / EnterSafetyTimerAlarm)` -> target P2 state. If `ChargerAlarm` is active -> stop alarm synchronously -> target P2 state. |
| **6** | **`SmsRemoteWipe` or `UiSafeStop` / `SmsStopAll` (P1) received during any active P2–P5 mode** | **Both preempt all P2–P5 modes:**<br>- **`UiSafeStop` / `SmsStopAll`:** If `StealthRecord` active -> `FlushingMedia(discardStaging = false, post = ReturnToIdle)` -> `Idle`. Cancels `SosCountdown`, stops `SosTrackingService` & `AlarmService` (or `WatchdogService` alarm fallback), clears `sosTrackingSession` & `antiTheftTrackingSession`, disarms `safetyTimer`, sends **one** reassurance SMS to all notified contacts (only if `SosActive` had already dispatched SOS SMS), restores Recents, enters `Idle`.<br>- **`SmsRemoteWipe`:** If `StealthRecord` active -> `FlushingMedia(discardStaging = true, post = EnterRemoteWipe)` -> `RemoteWipe`. Halts any active alarm/tracking/countdown. Inside `RemoteWipe`, destroys `camnam_vault_kek_v1` in Android Keystore, deletes all files in `vault/media/`, `vault/thumbs/`, `vault/staging/`, `vault/index/`, recreates `.nomedia`, verifies `0` files remain, replies via originating `subscriptionId`, restores Recents, enters `Idle`. |
| **7** | **`Safe Simulation Mode` (`safeSimulationEnabled == true`) enabled during any trigger** | All state transitions (`StealthRecord`, `SosCountdown`, `SosActive`, `SafetyTimerAlarm`, `AntiTheftAlarmFlash`, `AntiTheftLockMessage`, `AntiTheftCallbackCall`, `ChargerAlarm`, `ManualSiren`, `IntruderCapture`, `SafetyTimer`) execute identically so every workflow can be verified end-to-end. **Strict Suppressions:**<br>1. `SimulationSmsDecorator` blocks all `SmsManager` sends and logs `[SIMULATED SMS -> <number> (SIM <subId>)]: <body>` to `SimulationLogStore`.<br>2. `DirectCallDispatchGateway` blocks `TelecomManager.placeCall` / `ACTION_CALL` and logs `[SIMULATED CALL -> <number>]`.<br>3. `RemoteWipe` sets `simulatedOnly = true`, **skips** Keystore deletion and file erasure so real user evidence is never destroyed during testing, logs `[SIMULATED WIPE: Keystore & vault files preserved]`, and logs the simulated confirmation SMS. |
| **8** | **Android 14–16 `ForegroundServiceStartNotAllowedException` or missing `SYSTEM_ALERT_WINDOW` when triggered from lock screen** | In `src/direct`, lock-screen launches of `RecordingService` (`camera`) or `SosTrackingService` (`location`) route through `LockScreenTrampolineActivity` (`1x1` transparent) only when `Settings.canDrawOverlays(context) == true`. If `SYSTEM_ALERT_WINDOW` is missing, in `play` flavor, or if `startForegroundService()` throws `ForegroundServiceStartNotAllowedException` / `SecurityException`:<br>1. Catch exception cleanly and dispatch `SafetyEvent.FgsStartNotAllowed` (zero crash).<br>2. **For `StealthRecord`:** Abort acquisition, release any partial lease, remain in `Idle`, restore Recents, post a high-priority notification (*"Tap to start recording — overlay permission required for lock-screen start"*), and flag Readiness Shield.<br>3. **For `SosActive` / `SmsTrackStart`:** Do **not** abort emergency delivery; immediately run single-shot `LocationEngine.acquireBestFix()` (with last-known + Cell Tower fallback) and dispatch emergency SMS inside a bounded `20_000ms` WakeLock coroutine, transition to `SosActive` with `telemetry.activeHealthNotice` noting periodic tracking needs tap-to-promote, and post a high-priority actionable notification to elevate `SosTrackingService`.<br>4. **For `ChargerAlarm` (`play` API 31–36 without battery exemption):** If `AlarmService` (`mediaPlayback`) throws `ForegroundServiceStartNotAllowedException`, fall back cleanly to playing `USAGE_ALARM` directly inside already-running `WatchdogService` (`specialUse`) + post a high-priority notification opening `ChargerAlarmActivity` on tap. |

## 5. Concurrency & Persistence Rules

### 5.1 Serialized State Reducer & Non-Blocking Effect Model

`SafetyCoordinator` enforces deterministic concurrency without deadlocks or race conditions when simultaneous triggers arrive (for example, `BatteryEmergencyCutoff3Pct` + `SmsAlarmFlash` + `PowerButton4xTriggered` within the same millisecond):

1. **Single-Threaded Event Serialization:**
   - All callers invoke `SafetyCoordinator.dispatch(event: SafetyEvent)` (non-suspending, fire-and-forget safe from BroadcastReceivers using `goAsync()`).
   - Events enqueue into a bounded FIFO `Channel<SafetyEvent>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)` consumed by a single coroutine running on `Dispatchers.Default.limitedParallelism(1)` guarded by an internal `Mutex`.
   - Each event is reduced atomically against the current `SafetySnapshot`, incrementing `revision` monotonically and publishing the new `SafetySnapshot` via `MutableStateFlow.value = nextSnapshot`.
2. **Never Hold the Reducer Lock Across I/O:**
   - Slow or blocking hardware/storage operations (`RecordingEngine.stopAndFinalizeAtomic()`, `LocationEngine.acquireBestFix()`, `SmsManager` dispatch, `RemoteWipe` directory purge, `IntruderCapture` shutter) **never** execute inline inside the reducer `Mutex`.
   - Instead, the reducer atomically transitions into a state representing the in-flight work (`FlushingMedia`, `IntruderCapture`, `RemoteWipe`, or sets `telemetry.gpsActive = true`) and launches the side effect on an injected `CoroutineScope` (`Dispatchers.IO` or `NonCancellable + Dispatchers.IO`).
   - When the side effect finishes, it feeds a completion event (`MediaFlushCompleted`, `IntruderCaptureCompleted`, `RemoteWipeCompleted`, or `FgsStartNotAllowed`) back into the `Channel`.
3. **Idempotent Completion Matching:**
   - Completion events carry `sessionId` (or state discriminator). If an older side effect completes after a higher-priority preemption already superseded it, the reducer verifies `state.sessionId == event.sessionId` and ignores stale completions cleanly.
4. **Cooldown & Rate-Limit Authority:**
   - `CooldownGuard` updates `lastLocalTriggerAtElapsedMs` and `lastSosTriggeredAtElapsedMs` strictly inside the serialized reducer using monotonic `SystemClock.elapsedRealtime()` (immune to wall-clock / NTP / timezone jumps).
   - `SmsRateLimiter` (max `6` segments per `60_000ms`, `1_500ms` per-recipient spacing) is synchronized via its own `Mutex` inside `SmsEngine` so parallel telemetry bursts never exceed carrier or Android OS (30 SMS / 30 min) limits, while accommodating a full 3-contact Zero-URL 2-SMS SOS alert (`3 contacts x 2 single-segment SMS = 6 segments`).

### 5.2 Persisted Runtime State (`camnam_runtime_state.pb`)

`SafetyCoordinator` persists only the minimal durable state needed for process-death and reboot survival into Tink-encrypted `RuntimeStateRepo` (`filesDir/datastore/camnam_runtime_state.pb`):

```kotlin
package com.camnam.app.coordinator

data class PersistedRuntimeState(
    val safetyTimerMainDeadlineEpochMs: Long? = null,
    val safetyTimerGraceDeadlineEpochMs: Long? = null,
    val chargerAlarmArmed: Boolean = false,
    val lowBatteryAlertSentLatch: Boolean = false,
    val failedUnlockCount: Int = 0,
    val activeSosTrackingEndEpochMs: Long? = null,
    val activeSosTrackingIntervalMin: Int? = null,
    val activeAntiTheftTrackingEndEpochMs: Long? = null,
    val activeAntiTheftSender: String? = null,
    val activeAntiTheftSubId: Int? = null
)
```

### 5.3 Process-Death & Boot Recovery Protocol (`ProcessRestartReconcile`)

When Android restarts the process after an OEM kill, memory reclaim, app update (`MY_PACKAGE_REPLACED`), or device reboot (`BOOT_COMPLETED`), `BootCompletedReceiver` starts **only** `WatchdogService` (`foregroundServiceType="specialUse"`), catching `ForegroundServiceStartNotAllowedException` cleanly. On startup, `WatchdogService` loads `PersistedRuntimeState`, checks current `BatteryManager.EXTRA_PLUGGED`, and dispatches `SafetyEvent.ProcessRestartReconcile`:

1. **Always Restore Recents Visibility:** Because the new process starts in `SafetyState.Idle`, immediately execute `RecentsVisibilityController.restoreVisible()` so a prior crash during `StealthRecord` or `SosActive` never leaves the app permanently invisible in Recents.
2. **Orphaned Staging File Recovery (`vault/staging/`):** Launch a `Dispatchers.IO` sweep of `filesDir/vault/staging/*.mp4.tmp`:
   - Delete zero-byte or unreadable stubs immediately.
   - For non-empty orphaned chunks from a crashed recording, encrypt them into `filesDir/vault/media/<uuid>.cnv` (tagged in `vault_index.cnv` as recovered partial segment) and delete the `.tmp` staging file.
   - **Strict Android 15–16 Rule:** Never attempt to auto-restart `RecordingService` (`camera|microphone` FGS) during boot or background process recovery.
3. **Safety Timer Reconciliation:**
   - **Main deadline still in future (`now < mainDeadlineEpochMs`):** Restore `SafetyTimerStatus.Armed` in `TelemetryState` and re-schedule `AlarmManager.setAlarmClock()`.
   - **Main deadline passed, grace period still active (`mainDeadlineEpochMs <= now < graceDeadlineEpochMs`):** Restore `SafetyTimerStatus.GracePeriod`, schedule grace-expiry exact alarm, and immediately fire the high-priority check-in notification.
   - **Grace period expired `< 30 minutes` ago:** Immediately dispatch `SafetyEvent.SafetyTimerGraceExpired` (executes emergency SMS + best-effort location via parallel telemetry; promotes `SosTrackingService` only if Trampoline/SAW is available, otherwise posts actionable notification—never crashes with `ForegroundServiceStartNotAllowedException`).
   - **Grace period expired `>= 30 minutes` ago (stale, e.g. phone was powered off overnight):** Clear persisted timer deadlines, set `SafetyTimerStatus.Inactive`, and surface a missed-timer notice in the UI without firing a stale SOS.
4. **Armed Charger Alarm Reconciliation:**
   - If `persisted.chargerAlarmArmed == true` and `isDevicePluggedIn == true`: keep `telemetry.chargerAlarmArmed = true` and register `ChargerConnectionReceiver` dynamically in `WatchdogService`.
   - If `persisted.chargerAlarmArmed == true` and `isDevicePluggedIn == false` (device was unplugged while powered off or dead): reset `chargerAlarmArmed = false` in `RuntimeStateRepo` and `TelemetryState` so the phone does not sound a false siren on reboot.
5. **Active Tracking Session Reconciliation (2-Hour Cap):**
   - If `activeSosTrackingEndEpochMs` or `activeAntiTheftTrackingEndEpochMs` is still in the future (`now < endEpochMs`): restore the corresponding `TrackingSession` in `TelemetryState` for the remaining duration only.
   - **Illegal Background FGS Prevention:** Do **not** blindly invoke `startForegroundService(SosTrackingService)` from `BOOT_COMPLETED` on Android 15–16. Instead, schedule the next spaced fix via `WatchdogService` (`specialUse`) using `LockScreenTrampolineActivity` when `SYSTEM_ALERT_WINDOW` is granted; if unavailable, run bounded single-shot `LocationEngine` + SMS dispatch and post an actionable notification to resume foreground tracking.
   - If `endEpochMs <= now`: clear the expired tracking metadata from `RuntimeStateRepo`.
6. **Post-Boot SIM Verification (`direct` Flavor):**
   - `WatchdogService` triggers `SimMonitorGateway.verifyActiveSims()` once SIM state settles; any unrecognized SIM fingerprint dispatches `SafetyEvent.SimChangeDetected` as parallel telemetry.
