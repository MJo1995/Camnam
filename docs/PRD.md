# CamNam — Product Requirements Document (PRD)

**Document Status:** Final Baseline v1.5 (Locked — Clean-Room AI-Ready SDD Spec)  
**Date:** December 29, 2026  
**Platform:** Android (`minSdk = 29` / Android 10 to `targetSdk = 36` / Android 16)  
**Network Posture:** 100% Offline (Zero Internet Permissions)

## 1. Product Vision & Core Invariants

CamNam is a privacy-first, 100% offline Android personal safety, discreet evidence-recording, and anti-theft application. It is engineered from scratch (100% clean-room rebuild, zero legacy code reuse) to run reliably across Android 10–16 devices from all major OEMs (Samsung One UI, Xiaomi HyperOS/MIUI, OnePlus/Oppo ColorOS/OxygenOS, Realme, Motorola, and Google Pixel) without accounts, cloud servers, ads, or analytics.

### Non-Negotiable Engineering Invariants

1. **Zero Network Permissions:** The application must never declare `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, or `ACCESS_WIFI_STATE`. All three must be explicitly stripped via `tools:node="remove"` in `AndroidManifest.xml` to block transitive library permissions and verified automatically in CI builds using `aapt2`.
2. **100% Local Data Ownership:** All recorded videos, intruder photos, configuration settings, emergency contacts, and event logs remain exclusively on the device in encrypted app-private storage with `android:allowBackup="false"`.
3. **Exclusive Active Modes (Mutual Exclusion):** To eliminate hardware race conditions (camera, microphone, flashlight, audio routing) across diverse Android OEMs, only **one** active hardware-owning mode may run at a time, governed by a deterministic priority hierarchy (`SafetyCoordinator`). Non-conflicting telemetry (GPS location reads and SMS dispatch) may run alongside active modes.
4. **Zero-Conflict Background Architecture (`specialUse` FGS, No `AccessibilityService`):** CamNam uses a lightweight `specialUse` Foreground Service (`WatchdogService`) rather than `AccessibilityService`. This guarantees **zero conflict with banking, e-wallet, and payment apps** that block third-party Accessibility services, avoids Android 17 Advanced Protection Accessibility lockouts, and imposes no 6-hour FGS timeout.
5. **Battery-First Engineering:** Permissions alone consume 0% battery; all background listeners must remain strictly event-driven with zero idle `WakeLock`s and zero continuous idle GPS polling.

## 2. Distribution, Modularity & Product Flavors

Because SMS, Call, Device Admin, and Full-Screen Intent permissions face strict Google Play Store policy restrictions, the codebase must isolate restricted features into clean modular source sets within a single repository from day one:

| Flavor / Source Set | Distribution Channel | Scope |
| :--- | :--- | :--- |
| `src/main` (Shared Core) | Shared by both flavors | Shared core engines (`SafetyCoordinator`, `LocationEngine`, `VaultCryptoEngine`, `WatchdogService`) + Play-safe features (stealth vault recording, manual siren/flash, charger unplug alarm, local safety timer, readiness shield, safe simulation mode) |
| `direct` (`src/direct` — Primary) | Direct APK / GitHub Releases / F-Droid | Complete feature set adding SMS anti-theft, SOS SMS/Call, Device Admin intruder alert & remote lock, SIM change detection, battery SMS alerts, 4x Power trigger with `1x1` trampoline, and optional ADB/Shizuku remote GPS |
| `play` (`src/play` — Optional) | Google Play Store | Clean store-compliant build whose merged manifest contains zero SMS, Call, Location, Device Admin, Overlay, or Full-Screen Intent permissions |

## 3. Exclusive Active Modes & Priority Hierarchy

CamNam separates lightweight persistent monitoring from heavy hardware execution:

- **Passive Watchdog (`WatchdogService` — `specialUse` FGS):** Lightweight, event-driven service hosting dynamic receivers (`ACTION_SCREEN_ON/OFF` for 4x Power Button, charger disconnect) alongside static system receivers (SMS commands, SIM state changes, failed unlock attempts, boot/update, exact safety-timer alarms).
- **Exclusive Active Modes:** Managed by a single central `SafetyCoordinator` state machine. When a higher-priority mode triggers, the coordinator safely persists and terminates any lower-priority active mode before acquiring hardware.

| Priority | Active Mode | Preempts | Hardware Arbitration & Conflict Rules |
| :--- | :--- | :--- | :--- |
| **P1 (Highest)** | **Remote Vault Wipe (`REMOTE_WIPE`) / I'm Safe (`SAFE_STOP`)** | All active modes | Immediately stops any recording, alarm, strobe, or tracking, executes wipe or sends reassurance SMS, and returns to `IDLE` |
| **P2** | **Emergency SOS (`SOS_ACTIVE`) / Safety Timer Escalation** | P3, P4, P5 | Flushes and closes any active stealth video segment first (via `NonCancellable + Dispatchers.IO`), dispatches SOS SMS + GPS tracking, then places automated call (avoiding microphone conflict with recording) |
| **P3** | **Active SMS Anti-Theft (`ALARM_FLASH`, `LOCK_MESSAGE`, `CALLBACK_CALL`)** | P4, P5 (and mutually exclusive within P3) | Flushes/stops stealth video first; `CALLBACK_CALL` immediately silences `ALARM_FLASH` so surroundings are audible; `ALARM_FLASH` uses `CameraManager.setTorchMode` cleanly since camera is closed |
| **P4** | **Stealth Background Recording (`STEALTH_RECORD`)** | P5 | Exclusive owner of Camera, Microphone, and Camera2 Flash (`FLASH_MODE_TORCH`); hides all app tasks from Recents; flushes and finalizes segment immediately upon preemption, low storage, or battery <= 3% |
| **P5 (Lowest)** | **Standalone Protections (Charger Alarm, Manual Siren/Flash, Intruder Photo)** | None | Runs only when P1–P4 are `IDLE`; if 3 failed password attempts occur during `STEALTH_RECORD`, sends location SMS only and skips front-camera capture to preserve ongoing video |

**Allowed Parallel Telemetry:** Background GPS reads (via the unified `LocationEngine`) and SMS dispatch may operate concurrently with `LOCK_MESSAGE`, `ALARM_FLASH`, or `STEALTH_RECORD` because they do not contend for camera, microphone, or audio output.

## 4. Functional Requirements

### FR-01: Stealth Background Video Recording & Encrypted Vault

- **FR-01.1 Background Capture:** Record silent video with the screen off, device locked, or app closed via a `camera|microphone` (or `camera`-only when audio is disabled) Foreground Service.
- **FR-01.2 Recording Controls & Low-Overhead Notification:** Support front or rear camera selection, configurable resolution up to 4K (bounded by device hardware capability), optional audio capture, optional flashlight/torch (controlled inside the Camera2 capture session), and automatic file segmentation (e.g., 2–5 minute chunks) to protect MP4 `moov` atom integrity. Display elapsed time via Android's native `setUsesChronometer(true)` rather than 1-second `notify()` and `file.length()` polling loops.
- **FR-01.3 Dynamic Hide from Recents (Active Recording & SOS Only):** When `STEALTH_RECORD` or `SOS_ACTIVE` starts, immediately hide **all** app tasks from Android Recents directly from the service (`ActivityManager.appTasks.forEach { it.setExcludeFromRecents(true) }`) so starting via Widget, Tile, or 4x Power Button hides any open `MainActivity` task as well. Restore Recents visibility when returning to `IDLE` so OEM users (OnePlus/ColorOS, Xiaomi, Samsung) can lock the app card in Recents (**Lock in Recents**) during standby.
- **FR-01.4 Encrypted Private Vault:** Store all recordings inside app-private storage (`filesDir`), completely invisible to system Gallery and `MediaStore`. Encrypt media files using **Android Keystore + `javax.crypto.Cipher` (AES-256-GCM)** (strictly excluding deprecated `androidx.security:security-crypto`).
- **FR-01.5 Vault Access Control:** Lock vault playback, export, and deletion behind `BiometricPrompt` (fingerprint/face) with fallback to an in-app PIN.
- **FR-01.6 Emergency Auto-Save & Safe Flush:** Monitor available storage and battery level during recording; when free storage drops below a safe threshold or battery reaches **3%**, immediately finalize, flush the MP4 `moov` atom inside `NonCancellable + Dispatchers.IO`, encrypt, and shut down cleanly.

### FR-02: Instant Offline Emergency SOS

- **FR-02.1 Multi-Contact SMS Dispatch (Zero-URL 2-SMS Protocol):** Send an immediate offline SMS distress alert to up to **2 user-configured emergency contacts** using a carrier-safe **2-SMS single-segment format with zero `http://`/`https://` URLs** (avoiding carrier anti-smishing firewalls and Google Messages spam filtering): **SMS #1** contains the concise alert text (`<= 70` chars Arabic UCS-2 or `<= 150` chars pure GSM-7 English), and **SMS #2** (spaced `3.5s` later) contains pure raw GPS coordinates (`LAT, LNG (Acc Xm)`) or raw Cell Tower identifiers (`MCC/MNC/LAC/CID`).
- **FR-02.2 Location & Live Tracking:** Acquire precise GPS coordinates via the unified high-accuracy `LocationEngine` for the initial 2-SMS alert and send periodic single-segment coordinate-update SMS messages for up to **2 hours** (configurable `5 / 10 / 15` min interval).
- **FR-02.3 Automated Call & WhatsApp Option:** Automatically place a voice call (`CALL_PHONE`) to Emergency Contact #1 with an optional speakerphone toggle. Provide a secondary WhatsApp share action (explicitly noted in UI as requiring device internet connectivity and user confirmation tap).
- **FR-02.4 Accidental Trigger Protection:** Display a configurable cancellation countdown (e.g., 3–10 seconds) before executing SOS, with an option to bypass for instant triggers, plus a shared cooldown and burst-protection guard (60-second global SOS cooldown + 3-second local trigger debounce) to prevent accidental SMS spam.
- **FR-02.5 "I'm Safe" Cancellation:** Provide a prominent **"I'm Safe" (`SAFE_STOP`)** control that stops tracking immediately and sends a single reassurance SMS to all notified contacts.

### FR-03: Automatic Safety Timer

- **FR-03.1 Timer Configuration:** Allow users to set a trip/meeting duration plus a short check-in grace period before departure.
- **FR-03.2 Exact Background Escalation:** Schedule expiration using `AlarmManager` (`setAlarmClock()` / `setExactAndAllowWhileIdle()` with `SCHEDULE_EXACT_ALARM`) so it fires reliably even in Deep Doze or with the screen locked.
- **FR-03.3 Escalation Flow:** Alert the user when the main timer expires; if "I'm Safe" is not confirmed within the grace period, automatically escalate to **FR-02 (Full SOS)** (`direct`) or local max-volume alarm + manual share prompt (`play`).

### FR-04: Offline SMS Anti-Theft Remote Control

- **FR-04.1 Authentication & Parsing:** Listen for incoming SMS (`RECEIVE_SMS`) from any phone number containing the user's configured secret keyword/PIN + command token. Ignore malformed or unauthenticated messages silently.
- **FR-04.2 Multi-SIM Reply Affinity:** Reply automatically via the **same SIM subscription (`subscriptionId`)** that received the incoming command.
- **FR-04.3 Remote Command Set:**
  - **Locate / Track:** Reply via the Zero-URL 2-SMS single-segment format (status text + pure raw GPS coordinates `LAT, LNG` via the unified `LocationEngine`, zero web links); if GPS fix fails within timeout, fall back to raw Cell Tower data (`MCC`, `MNC`, `LAC/TAC`, `CellID`) from `TelephonyManager.getAllCellInfo()` so the owner can resolve the approximate tower externally without requiring internet on the stolen phone. Support continuous periodic tracking mode.
  - **Alarm & Flash:** Trigger maximum-volume alarm (`AudioAttributes.USAGE_ALARM`, overriding Silent/DND via `ACCESS_NOTIFICATION_POLICY`) paired with flashlight strobe.
  - **Lock & Recovery Message:** Immediately lock the screen (`DevicePolicyManager.lockNow()`) and display a full-screen recovery overlay/intent showing the owner's chosen contact number.
  - **Callback Call:** Automatically dial the command sender's number (preempting any active alarm) so the owner can listen to surroundings.
  - **Remote Vault Wipe:** Permanently delete all encrypted vault videos and thumbnails and reply with confirmation.
  - **Status Report:** Reply with battery percentage, charging status, active SIM/network operator name, and current CamNam mode.
  - **Stop All:** Immediately halt any active alarm, strobe, or tracking session.

### FR-05: Autonomous Anti-Theft Protections

- **FR-05.1 Intruder Alert:** Using `DeviceAdminReceiver.onPasswordFailed`, track consecutive failed screen-unlock attempts. On the **3rd failed attempt**, immediately send the device's location via Zero-URL 2-SMS to emergency contacts, plus capture an optional local front-camera photo (skipped if `STEALTH_RECORD` is active).
- **FR-05.2 SIM Change Detection:** Persist known SIM fingerprints using `SubscriptionManager` (`subscriptionId`, `carrierId`, `simSlotIndex` — avoiding Android 10+ restricted `getIccId()`). Upon detecting an unrecognized SIM after boot or hot-swap, automatically send a Zero-URL 2-SMS location alert to emergency contacts from the new SIM so the thief's number is exposed without triggering unknown-sender URL spam blocks.
- **FR-05.3 Charger Unplug Alarm:** User-armed mode for public charging (cafes, airports). On `ACTION_POWER_DISCONNECTED`, trigger a maximum-volume alarm over the lock screen that can only be dismissed via Biometric or PIN.
- **FR-05.4 Uninstall Hardening:** Utilize active Device Admin status to require explicit deactivation before uninstallation.
- **FR-05.5 Advanced Remote GPS (Optional):** Support remote GPS enablement for power users who grant `WRITE_SECURE_SETTINGS` once via ADB or Shizuku; fail gracefully with a clear status note if not granted.

### FR-06: Battery & Safe-Charging Alerts

- **FR-06.1 Low-Battery Distress:** When battery drops to a user-configured critical threshold (**5%–15%**), send a Zero-URL 2-SMS distress alert (SMS #1: battery percentage alert `<= 70` AR / `<= 150` GSM-7 EN; SMS #2: pure raw coordinates or Cell Tower fallback) to emergency contacts.
- **FR-06.2 Safe-Charging Reassurance:** When the device is subsequently connected to power (`ACTION_POWER_CONNECTED`) after a low-battery alert, automatically send **one** single-segment reassurance SMS to confirm the phone is charging safely.

### FR-07: Core 4x Power Trigger, Quick Shortcuts, Siren & Background Persistence

- **FR-07.1 Core 4x Power Button Trigger (Primary Feature):** Detect 4 rapid presses of the physical Power Button via a framework-independent, unit-tested Kotlin state machine (`requiredPresses = 4`, total window `5000ms`, max inter-press gap `1800ms`, duplicate event debounce `180ms`, post-trigger cooldown `4000ms`) fed by `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF` inside `WatchdogService`. Support configurable silent action (Stealth Recording or SOS) with zero visible popup or sound.
- **FR-07.2 Power-Button Conflict Onboarding:** During setup and inside the Readiness Shield, display a dedicated conflict-resolution guide instructing the user to disable competing OS power-button gestures (e.g., *Double-press Power for Camera*, *Double-press Side Key for Wallet/Apps*) and clearly separate the 4-press timing from Android's built-in 5-press Emergency SOS.
- **FR-07.3 Android 14–16 Lock-Screen Trampoline Escalation:** When `SYSTEM_ALERT_WINDOW` is granted, route 4x Power Button triggers through an isolated, non-exported `1x1`-pixel transparent trampoline Activity (`setShowWhenLocked(true)`, `excludeFromRecents="true"`, `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`, zero animation) so Android 14–16 legally grants `FOREGROUND_SERVICE_TYPE_CAMERA` and `FOREGROUND_SERVICE_TYPE_LOCATION` from a locked screen without waking or unlocking the device.
- **FR-07.4 Best-Effort Persistence & OEM Survival:** Run `WatchdogService` (`specialUse` FGS) with `START_STICKY`, `android:stopWithTask="false"`, and boot/package-replace restart hooks (with clean error handling for Android 15–16 background FGS start restrictions). Pair this with mandatory OEM onboarding in Readiness Shield (`Allow background activity`, `Allow auto launch`, disable `Pause app activity if unused`, and `Lock in Recents`) so OEM battery managers do not terminate the service.
- **FR-07.5 Additional Quick Triggers & Siren:** Provide pinned Home Screen shortcuts (Quick Stealth Record + 3-tap SOS), a Quick Settings Tile in the notification shade, and a standalone one-tap Emergency Siren + Flashlight strobe utility.
- **FR-07.6 Neutral Presence:** Use a neutral, user-customizable notification title/icon for required Foreground Services.

### FR-08: Readiness Shield, Safe Simulation Mode & Offline Activation

- **FR-08.1 Readiness Shield Dashboard:** Real-time pre-flight checklist verifying all required runtime permissions, Device Admin state, secure lock screen (`KeyguardManager.isDeviceSecure`), DND override, `SYSTEM_ALERT_WINDOW`, Full-Screen Intent permission (Android 14+), Restricted Settings unlock (Android 13–16 sideloaded APKs: Device Admin on API 33+, SMS on API 35–36), **Power Button gesture conflict check**, and **OEM-specific persistence steps** tailored via `Build.MANUFACTURER` (Samsung, Xiaomi, OnePlus/Oppo, Pixel).
- **FR-08.2 Safe Simulation Mode:** Global toggle allowing users to test every workflow (4x Power trigger, SOS countdown, simulated SMS commands, safety timer expiry, intruder alert, low-battery alert) with on-screen logs and local feedback while strictly suppressing all real outbound SMS and phone calls.
- **FR-08.3 Offline License Activation:** Unlock full functionality using an offline activation code verified locally via asymmetric cryptography (**Ed25519** public key embedded in the app, signed against a deterministic device code).

## 5. Android 10–16 Compatibility, Security, Location & Power Budget

### 5.1 API-Tier Compatibility Strategy

| Android Version Tier | Key OS Constraints | Mandatory Implementation Pattern |
| :--- | :--- | :--- |
| **Android 10 – 11 (API 29–30)** | Scoped Storage, separate `ACCESS_BACKGROUND_LOCATION`, `getIccId()` restricted | Store vault in `filesDir`; two-step location permission flow; `SubscriptionManager` SIM fingerprinting |
| **Android 12 – 13 (API 31–33)** | Mandatory green Camera/Mic privacy dot, `android:exported` required, `POST_NOTIFICATIONS` runtime permission (API 33), `LocationManager.FUSED_PROVIDER` introduced (API 31), Restricted Settings introduced (API 33) | Explicit `exported` flags on all components; request notification permission in Readiness Shield; leverage system `FUSED_PROVIDER` without GMS library; never promise hiding OS privacy dot |
| **Android 14 – 16 (API 34–36)** | Strict `foregroundServiceType` enforcement; no `camera`/`microphone`/`mediaPlayback`/`phoneCall` FGS launch from `BOOT_COMPLETED`; `PendingIntent` BAL blocked by default; `USE_FULL_SCREEN_INTENT` restricted; sideloaded SMS/Admin blocked behind `Restricted Settings`; `SCHEDULE_EXACT_ALARM` denied by default; Intent Redirection hardening (API 36) | Run `WatchdogService` as `specialUse` FGS; promote to `camera`/`location` via `1x1` transparent trampoline with `SYSTEM_ALERT_WINDOW`; guided `Restricted Settings`, `Full-Screen Intent`, `Exact Alarm`, and OEM persistence onboarding in Readiness Shield |

### 5.2 Security & Storage Architecture

- **Vault Media Encryption:** Direct **Android Keystore + `javax.crypto.Cipher` (AES-256-GCM)** streaming encryption; zero plaintext video files written to shared storage.
- **Sensitive Preferences:** **Jetpack DataStore + Google Tink (AEAD)** or direct Android Keystore encryption for PIN hashes, secret SMS keywords, emergency contacts, and license state.
- **Zero Deprecated Crypto:** Strictly exclude `androidx.security:security-crypto` (`EncryptedFile` / `EncryptedSharedPreferences`).
- **Release Signing Guard:** Enforce permanent release keystore verification in Gradle/CI (refuse silent fallback to debug signing).

### 5.3 High-Accuracy Offline Location Standard

- All location-dependent features (SOS, SMS anti-theft locate/track, intruder alert, SIM change, low-battery alert) must consume a single unified **`LocationEngine`** built on platform `LocationManager` (zero `INTERNET` permission, zero Google Play Services dependency, full non-GMS device compatibility).
- The engine must target the highest available precision by rejecting stale/low-accuracy readings via a bounded best-fix quality window (early exit on high-accuracy fix) and falling back cleanly to last known recent coordinates plus raw Cell Tower identifiers (`MCC/MNC/LAC/CID`) when indoor GNSS fails.

### 5.4 Battery Efficiency & Power Budget (Non-Functional Invariants)

1. **Zero Idle WakeLocks:** `PARTIAL_WAKE_LOCK` is strictly forbidden during standby (`IDLE`). It may only be acquired during active video recording or brief critical bursts (MP4 `moov` flush, SOS SMS dispatch) and must be released immediately on completion.
2. **Zero Continuous Idle GPS:** Never call `requestLocationUpdates()` in standby. Use on-demand single-shot location fixes for alerts, and use spaced intervals only during active SOS or anti-theft tracking sessions.
3. **Event-Driven Watchdog:** `WatchdogService` must execute zero polling loops or timers while idle; it only reacts to OS broadcasts (`ACTION_SCREEN_ON/OFF`, power events, two-stage `ACTION_BATTERY_LOW`).
4. **Low-Overhead Recording UI:** Use Android's native `setUsesChronometer(true)` in the recording notification instead of 1-second notification updates and disk-size polling.

## 6. Explicit Limitations & Out-of-Scope Boundaries

To maintain engineering honesty and clear user expectations, the following OS-level boundaries are explicitly documented:

1. **Manual "Force Stop" & Aggressive OEM Recents Kills:** Android's kernel-level **"Force Stop"** puts any non-system app into the `STOPPED` state where no receiver, alarm, or job can run until the user manually launches the app again. On aggressive OEMs (OnePlus/ColorOS, Oppo, Xiaomi), swiping from Recents without **Lock in Recents + Auto-Launch + Allow Background Activity** can terminate the process similarly; Readiness Shield must guide users through all 4 OEM switches.
2. **System Privacy Indicator Dot & FGS Notification:** On Android 12–16, the OS-level green dot for active Camera/Microphone usage cannot be hidden by non-root applications, and an active Foreground Service requires a visible (neutral) notification.
3. **Offline Cell Tower Coordinates:** Without internet access, CamNam sends raw Cell Tower identifiers (`MCC/MNC/LAC/CID`); converting them to map coordinates occurs on the recipient's device unless an optional local tower database is bundled in a future release.
4. **WhatsApp Automation:** CamNam can launch a pre-filled WhatsApp intent without holding `INTERNET` permission, but sending requires network connectivity on the device and manual user confirmation.
5. **Cloud Sync / Web Portal:** Strictly out of scope to preserve the 0% network permission guarantee.

## 7. Clean-Room Engineering Patterns (Distilled from Field Experience — Zero Code Reuse)

> **Clean-Room Implementation Rule:** Do **not** copy, port, or reference source files from any previous or legacy repository. Implement every capability below fresh from scratch inside the new architecture, applying these field-proven behavioral rules and permanently avoiding prior pitfalls.

### Field-Proven Behaviors to Implement Fresh
1. **Pure-Kotlin 4-Press Detection Algorithm:** Build a framework-independent, unit-tested press detector with calibrated timing (`4` presses within a `5000ms` total window, `1800ms` maximum gap between consecutive presses, `180ms` duplicate-event debounce, and `4000ms` post-trigger cooldown) so rapid presses register reliably without false positives.
2. **Invisible `1x1` Lock-Screen Trampoline Handoff:** Implement non-exported, zero-animation, `1x1`-pixel transparent trampoline activities (`setShowWhenLocked(true)`, `excludeFromRecents="true"`, `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`) with a brief foreground handoff window so Android 14–16 permits starting `camera` and `location` Foreground Services cleanly from a locked screen.
3. **Atomic MP4 `moov` Finalization:** When recording stops, is preempted, or hits the 3% battery / low-storage cutoff, finalize `MediaRecorder` inside a `NonCancellable` coroutine on `Dispatchers.IO` while holding the recording WakeLock until the MP4 `moov` atom is completely written, preventing corrupted/unplayable video files.
4. **Anti-Spam & Duplicate-Dispatch Guardrails:** Enforce a 60-second global SOS cooldown, a 3-second local trigger debounce for power-button SOS, and an outbound SMS burst rate-limiter so panic taps or repeated triggers never flood contacts or carrier limits.
5. **Fail-Fast Release Signing Guard:** Configure Gradle release builds to abort immediately with a clear error if release keystore environment variables are missing, preventing accidental debug-signed release builds.
6. **Full Arabic (RTL) & English (LTR) Parity:** Design every screen, string resource, icon direction, and notification template for native bilingual RTL/LTR mirroring from day one.

### Prior Pitfalls Explicitly Eliminated
1. **Unencrypted Vault & Missing 3% Battery Auto-Save:** Eliminate plaintext vault files and guarantee AES-256-GCM encryption + Biometric/PIN gating + automatic finalize-and-save at `<= 3%` battery.
2. **UI-Only Recents Hiding:** Never hide only `appTasks.firstOrNull()` from an Activity; always hide every task (`appTasks.forEach { it.setExcludeFromRecents(true) }`) directly from the active service during Recording/SOS, and restore visibility in `IDLE`.
3. **1-Second Notification & Disk Polling Loops:** Eliminate per-second `notify()` and `file.length()` polling; use Android's native `setUsesChronometer(true)` and event/interval-based storage checks.
4. **Incomplete Offline Manifest Stripping:** Strip all three permissions (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`) via `tools:node="remove"` rather than only `ACCESS_NETWORK_STATE`.
5. **Fragmented Feature Coordination:** Replace ad-hoc trigger helpers with the single deterministic P1–P5 `SafetyCoordinator`.

## 8. Complete AI-Ready Engineering Blueprint (7 Core Files)

To enable an AI coding agent to build CamNam consistently from scratch without hallucinating architecture, UI layouts, or breaking invariants, the repository spec suite consists of **`AGENTS.md`** in the repository root plus **6 focused specification files in `docs/`**:

1. **`docs/PRD.md`** *(Locked — v1.5)* — Product requirements, P1–P5 mutual exclusion, Android 10–16 & battery invariants, and clean-room field-proven behavioral rules.
2. **`docs/ARCHITECTURE.md`** *(Aligned)* — Package/module structure (`src/main` / `src/direct` / `src/play`), shared core engines (`SafetyCoordinator`, `LocationEngine`, `SmsEngine`, `VaultCryptoEngine`, `RecordingEngine`), services/trampolines, `CompatLayer`, and CI checks.
3. **`docs/STATE_AND_INTERACTIONS.md`** *(Aligned)* — Formal `SafetyCoordinator` finite state machine (`SafetyState`, `SafetyEvent`, preemption transitions, and edge-case matrix).
4. **`docs/UI_UX_SPEC.md`** *(Aligned)* — Complete Jetpack Compose design system (dark-first palette, typography, spacing, Arabic RTL + English LTR rules), navigation graph, every screen wireframe/component spec (`S01`–`S12`), and external overlays / Widgets / QS Tile states.
5. **`docs/BUILD_AND_TEST_PLAN.md`** *(Aligned)* — 5-phase incremental build order paired with the Android 10–16 & OEM test matrix, hardware preemption tests, `dumpsys batterystats` battery checks, and `aapt2` CI verification.
6. **`docs/TASKS.md`** *(Aligned)* — Granular, dependency-ordered sequential execution tracker (`T-01` → final sign-off) with strict Done Gates per commit.
7. **`AGENTS.md`** *(Repository Root)* — Strict execution constitution for AI coding agents (clean-room rule, forbidden libraries/permissions, coding conventions, mandatory unit tests, no-regression verification gate before every commit).
