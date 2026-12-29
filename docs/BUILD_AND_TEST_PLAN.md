# CamNam — Incremental Build, Verification & Release Sign-Off Plan

**Document Status:** Final Engineering Execution Plan v1.0 (Aligned with `PRD.md` v1.5, `ARCHITECTURE.md` v1.0, and `STATE_AND_INTERACTIONS.md` v1.0)  
**Date:** December 29, 2026  
**Platform:** Android (`minSdk = 29` / Android 10 to `targetSdk = 36` / Android 16)  
**Target Flavors:** `direct` (Primary Full-Feature APK) & `play` (Google Play Store Clean AAB/APK)  
**Clean-Room Posture:** 100% Green-Field Build (Zero legacy files, zero network permissions, zero `AccessibilityService`, zero deprecated cryptography)

---

## 1. 5-Phase Incremental Vertical-Slice Build Order

Every phase delivers a self-contained vertical slice that compiles cleanly and passes all unit tests for **both** `direct` and `play` flavors (`./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`). No phase may begin until the preceding phase's Exit Gates pass with zero warnings on security or flavor invariants.

### Phase 1 — Foundation, Product Flavors, CI & Security Core

#### Entry Criteria
- Clean Git repository initialized with zero legacy source files, zero network SDKs, and zero GMS dependencies.
- Local JDK 17+, Android SDK 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`), and `build-tools` containing `aapt2` installed.
- Release keystore environment contract defined (`CAMNAM_KEYSTORE_PATH`, `CAMNAM_KEYSTORE_PASSWORD`, `CAMNAM_KEY_ALIAS`, `CAMNAM_KEY_PASSWORD`).

#### Deliverables
1. **Gradle & Multi-Flavor Skeleton:**
   - `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml` (strict allowlist: Kotlin 2.1+, Jetpack Compose Material 3, Navigation Compose + `kotlinx-serialization-json`, Hilt DI + KSP, Jetpack DataStore, Google Tink `tink-android`, `androidx.biometric`, Media3 ExoPlayer offline-only, and `directImplementation` Shizuku API/Provider).
   - `app/build.gradle.kts` configuring `distribution` flavor dimension (`direct`, `play`), `buildFeatures { compose = true; buildConfig = true }`, `packaging { jniLibs { useLegacyPackaging = false } }` (16 KB page-size alignment), `IS_DIRECT_FLAVOR` `BuildConfig` flag, R8 minification/shrinking, APK Signature Scheme v2/v3, and the **fail-fast release signing guard** that throws `GradleException` when any `CAMNAM_KEYSTORE_*` env var is missing on a `*Release` task.
   - `app/src/main/AndroidManifest.xml` (explicit `tools:node="remove"` for `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`; `android:allowBackup="false"`, `android:fullBackupContent="false"`, `android:dataExtractionRules="@xml/data_extraction_rules"`, `android:enableOnBackInvokedCallback="true"`, `android:intentMatchingFlags="enforceIntentFilter"`; shared `SCHEDULE_EXACT_ALARM` & `RECEIVE_BOOT_COMPLETED`), `app/src/direct/AndroidManifest.xml` (SMS, Call, Location, Admin, SAW, FSI, Shizuku), and `app/src/play/AndroidManifest.xml` (defensive `tools:node="remove"` strip for all restricted + location permissions).
   - `com.camnam.app.gateway.*` interfaces (`FlavorCapabilities`, `SmsDispatchGateway`, `CallDispatchGateway`, `DeviceAdminGateway`, `SimMonitorGateway`, `TrampolineLaunchGateway`, `BatteryAlertGateway`, `RemoteGpsGateway`) wired via Hilt `com.camnam.app.di.FlavorBindingsModule` in both `src/direct` (clean temporary stubs until Phase 3) and `src/play` (`NoOpFlavorGateways`).
2. **CI Pipeline & Automated Invariant Gates:**
   - `.github/workflows/ci-verify.yml` and `scripts/verify_apk_invariants.sh` enforcing `aapt2` zero-network & `xmltree` component checks, `allowBackup=false`, Play-clean 14-permission + Device Admin `xmltree` checks, Gradle dependency allowlist guard, bilingual `<string>` + `<plurals>` parity, and fail-fast release signing guard.
3. **Security & Cryptography Core (`com.camnam.app.crypto.*` & `data/`):**
   - `KeystoreManager`: generates/manages `camnam_vault_kek_v1` (AES-256-GCM, StrongBox preferred with TEE fallback, `setInvalidatedByBiometricEnrollment(false)`).
   - `VaultCryptoEngine`, `VaultStreamFormat`, & `VideoThumbnailGenerator`: framed `CNV001` AES-256-GCM streaming encryption/decryption (64 KB chunks, per-file 256-bit DEK wrapped by KEK, deterministic `streamSalt || chunkIndex` 12-byte nonce, per-chunk AAD `CNV001 || chunkIndex || isFinalChunk`).
   - `PinHasher` (`PBKDF2WithHmacSHA256`, `210_000` iterations, 16-byte random salt, constant-time `MessageDigest.isEqual`) and `VaultAuthGate` (BiometricPrompt + 6-digit PIN fallback + `ON_STOP` / 2-minute inactivity auto-lock).
   - `EncryptedDataStoreFactory` backed by Tink `AndroidKeysetManager` (`android-keystore://camnam_datastore_kek_v1`) hosting `SecurityPreferencesRepo` (`camnam_security_prefs.pb`), `ConfigPreferencesRepo` (`camnam_config_prefs.pb`), and `RuntimeStateRepo` (`camnam_runtime_state.pb`).
   - `LicenseEngine`: deterministic `CAMNAM_DEV_V1` Crockford Base32 device code (`XXXX-XXXX-XXXX-XXXX`, 80-bit) + offline Tink `Ed25519Verify` signature validation.
4. **Deterministic `SafetyCoordinator` FSM (`com.camnam.app.coordinator.*`):**
   - Full Kotlin contracts from `docs/STATE_AND_INTERACTIONS.md`: `ModePriority` (P1–P5 + `IDLE`), `HardwareLease`, `TriggerSource`, `FlushReason`, `PostFlushAction` (including `EnterSafetyTimerAlarm`), `SafetyState` (including `FlushingMedia` & `SafetyTimerAlarm`), `SafetyEvent`, `TelemetryState`, `SafetySnapshot`, `CooldownGuard`, `RecentsVisibilityController`, and `PersistedRuntimeState`.
   - Serialized reducer (`Channel<SafetyEvent>(64)` + `Dispatchers.Default.limitedParallelism(1)` + `Mutex`) with non-blocking effect dispatch and `sessionId` idempotency matching.
   - `com.camnam.app.compat.*` base `CompatLayer` abstractions.

#### Exit Gates
- `./gradlew assembleDirectDebug assemblePlayDebug` succeeds with exit code `0`.
- `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest` passes 100% of Phase 1 unit tests (`SafetyCoordinatorTest`, `VaultCryptoEngineTest`, `PinHasherTest`, `LicenseEngineTest`, `CooldownGuardTest`).
- `scripts/verify_apk_invariants.sh` passes on both `direct` and `play` APKs.
- Dependency guard confirms zero occurrences of `security-crypto`, `play-services-location`, or network clients.
- Running `./gradlew assembleDirectRelease` without keystore env vars fails fast with `"FAIL-FAST SIGNING GUARD"`.

---

### Phase 2 — Core Shared Engines & Passive Watchdog

#### Entry Criteria
- All Phase 1 Exit Gates green.
- `SafetyCoordinator` FSM and `VaultCryptoEngine` verified on JVM and device/emulator Keystore.

#### Deliverables
1. **Unified Offline `LocationEngine` (`com.camnam.app.engine.location.*`):**
   - `LocationCompat` racing `FUSED_PROVIDER` + `GPS_PROVIDER` on API 31–36 and `GPS_PROVIDER` + `NETWORK_PROVIDER` on API 29–30 via dedicated `camnam-loc` `HandlerThread` and `callbackFlow` with guaranteed `removeUpdates()` in `awaitClose`.
   - `FixQualityScorer` enforcing bounded 12–15s acquisition window, `elapsedRealtimeNanos` freshness filter (`<= 30s`), composite score `accuracyMeters + (ageMs / 1000f) * 2.0f`, and early exit (`<= 15m` fresh or `<= 20m` after `6s`).
   - Deterministic fallback chain: best live fix -> recent last-known (`<= 10 min`) -> `CellTowerReader` (`TelephonyManager.requestCellInfoUpdate()` / `getAllCellInfo()` serving `NR`/`LTE`/`WCDMA`/`GSM` `MCC/MNC/LAC-TAC/CellID`).
2. **Event-Driven Passive Watchdog (`WatchdogService`) & Shared Boot Recovery:**
   - `WatchdogService` (`foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, `START_STICKY`, `stopWithTask="false"`).
   - **Flavor Lifecycle Rule:** In `direct` flavor, runs persistently 24/7 for 4x Power Button, SIM Change, Low-Battery alerts, and Charger Unplug protection; in `play` flavor, runs **on-demand ONLY while Charger Unplug Alarm is armed** (stopping itself immediately when disarmed so `play` satisfies Google Play's `specialUse` policy and achieves `0%` idle background footprint).
   - Dynamically registers `ChargerConnectionReceiver` (`ACTION_POWER_DISCONNECTED`), and when `FlavorCapabilities` enables them (`direct`), registers `ACTION_SCREEN_ON`/`OFF`, `BatteryAlertGateway` (two-stage `ACTION_BATTERY_LOW` gate), and `SimMonitorGateway` (`OnSubscriptionsChangedListener`).
   - Strictly zero polling loops, zero timers, zero continuous idle `ACTION_BATTERY_CHANGED`, and zero idle `PARTIAL_WAKE_LOCK`.
   - Shared `BootCompletedReceiver` (`directBootAware="false"`, `BOOT_COMPLETED` + `MY_PACKAGE_REPLACED` only) starts `WatchdogService` (`specialUse`) only when required (`direct`: always; `play`: only if `charger_alarm_armed == true`), wrapped in `try/catch(RuntimeException)`.
   - Executes `ProcessRestartReconcile` on startup: restores Recents visibility, sweeps and recovers/encrypts non-empty orphaned `vault/staging/*.mp4.tmp` chunks, re-arms pending `SafetyTimer` alarms, and calls `SimMonitorGateway.verifyActiveSims()` without launching illegal `camera|microphone` FGS on boot.
3. **Stealth `RecordingEngine` & `RecordingService` (`com.camnam.app.engine.recording.*`):**
   - `Camera2SessionController` binding `MediaRecorder` surface (`TEMPLATE_RECORD`), clamping resolution/FPS via `EncoderProfiles` (API 31+) / `CamcorderProfile` (API 29–30), and toggling flashlight strictly via `CaptureRequest.FLASH_MODE_TORCH`.
   - `ChunkSegmentManager` rolling 2–5 minute staging chunks (`filesDir/vault/staging/<sessionId>_<seq>.mp4.tmp`) via `setNextOutputFile()`, generating encrypted thumbnails via `VideoThumbnailGenerator`, and streaming-encrypting completed chunks to `filesDir/vault/media/<uuid>.cnv` via `VaultCryptoEngine`.
   - `StorageBatteryGuard` monitoring `< 250 MB` free storage (`StatFs`) and recording-scoped `ACTION_BATTERY_CHANGED` for `<= 3%` battery cutoff.
   - `stopAndFinalizeAtomic()` running inside `withContext(NonCancellable + Dispatchers.IO)` with `camnam:recording_flush` (`60_000ms` cap, released in `finally`) ensuring valid MP4 `moov` atom finalization and full `CameraDevice.onClosed()` wait (`<= 1_000ms`) before emitting `MediaFlushCompleted`.
   - Single ongoing notification with `.setUsesChronometer(true).setWhen(startMs).setOnlyAlertOnce(true)` (zero 1-second `notify()` or `file.length()` loops).
   - Dynamic `RecentsVisibilityController`: hides all tasks (`appTasks.forEach { it.setExcludeFromRecents(true) }`) on `StealthRecord` entry and restores `false` on `Idle`.
   - Media3 offline `VaultDataSource` (`BaseDataSource`) streaming seekable 64 KB decrypted frames directly in RAM without writing plaintext temp files.
4. **Pure-Kotlin `PowerTriggerEngine` (`com.camnam.app.engine.power.*`):**
   - Zero `android.*` imports; calibrated parameters (`requiredPresses = 4`, `windowMs = 5_000L`, `maxInterPressGapMs = 1_800L`, `duplicateDebounceMs = 180L`, `postTriggerCooldownMs = 4_000L`).
5. **Standalone Alarm & Shared Exact Safety Timer Engines:**
   - `SirenStrobeEngine` & `AlarmService` (`mediaPlayback`, `AudioAttributes.USAGE_ALARM`, optional DND override, `CameraManager.setTorchMode` strobe, plus `WatchdogService`-hosted audio fallback when API 31+ blocks background `mediaPlayback` FGS in `play`).
   - Shared `SafetyTimerEngine` + `SafetyTimerAlarmReceiver` (`src/main`) using `AlarmManager.setAlarmClock()` when `canScheduleExactAlarms() == true` (with `setAndAllowWhileIdle()` fallback when denied on API 34+), escalating to `SosActive` (`direct`) or `SafetyTimerAlarm` (`play`).

#### Exit Gates
- Both `direct` and `play` debug builds compile and pass all JVM unit tests (`PowerTriggerEngineTest`, `FixQualityScorerTest`, `LocationEngineTest`, `SafetyCoordinatorTest`, `BootReconcileTest`).
- `assembleDirectDebugAndroidTest` compiles `RecordingVaultInstrumentedTest` cleanly (and passes when executed on physical/emulator hardware: 5-second recording -> `.cnv` + `VaultDataSource` `moov` integrity + zero leaked WakeLocks).
- `aapt2` CI gate passes for both flavors.

---

### Phase 3 — `direct` Flavor Safety & Anti-Theft Engines

#### Entry Criteria
- All Phase 2 Exit Gates green.
- `RecordingEngine`, `LocationEngine`, and `WatchdogService` verified on JVM and build gates.

#### Deliverables
1. **`SmsEngine` & Multi-SIM Pipeline (`src/direct/.../sms/`):**
   - `SmsCommandParser`: constant-time PIN check (`MessageDigest.isEqual`), case-insensitive English + Arabic command aliases (`LOCATE`, `TRACK`, `ALARM`, `LOCK <contact>`, `CALL`, `WIPE`, `STATUS`, `STOP`), silent drop on unauthenticated or malformed SMS.
   - `SmsCommandReceiver`: `goAsync()` execution, `subscriptionId` extraction (`"subscription"` / `EXTRA_SUBSCRIPTION_INDEX`), dispatch to `SafetyCoordinator`.
   - `SmsEngine` & `SmsMessageFormatter`: Multi-SIM reply affinity via `CompatLayer.getSmsManager(context, subscriptionId)`, `SmsRateLimiter` (max `6` segments / `60_000ms` rolling window + `1_500ms` per-recipient spacing), and **Zero-URL 2-SMS Single-Segment formatting** (zero `http://`/`https://` links; SMS #1 alert strictly `<= 150` chars pure GSM-7 EN or `<= 70` chars UCS-2 AR; SMS #2 pure raw coordinates `LAT, LNG (Acc Xm)` or Cell Tower tuple).
   - `SimulationSmsDecorator` & `SimulationLogStore`: intercepts 100% of outbound SMS and calls when `safeSimulationEnabled == true`, logging formatted entries locally without touching `SmsManager` or `TelecomManager`.
2. **Instant Offline SOS (`src/direct/.../sos/` & `call/`):**
   - `SosTrackingService` (`foregroundServiceType="location"`): spaced single-shot `LocationEngine` fixes (`5 / 10 / 15 min`) up to 2-hour hard cap (`7_200_000ms`), multi-contact SMS dispatch (up to 3 contacts), `DirectCallDispatchGateway` (Contact #1 auto-call + speakerphone toggle + simulation guard), and `SAFE_STOP` single reassurance SMS.
3. **Device Admin & Intruder Capture (`src/direct/.../admin/` — completed BEFORE SMS command wiring):**
   - `CamNamDeviceAdminReceiver` (`device_admin_policies.xml`), `DirectDeviceAdminGateway` (`lockNow()`, `launchRecoveryOverlay()` contract wired to `RecoveryLockActivity` in Phase 4, uninstall hardening), and `IntruderPhotoCapture` (single-shot silent front Camera2 JPEG encrypted to `<uuid>_intruder.cnv`; skipped if `StealthRecord` is active).
4. **SMS Anti-Theft Command Handlers:**
   - `ALARM_FLASH` (P3), `LOCK_MESSAGE` (`DevicePolicyManager.lockNow()` + `RecoveryLockActivity` via `USE_FULL_SCREEN_INTENT`), `CALLBACK_CALL` (silences alarm + `200ms` settlement before dialing), `REMOTE_WIPE` (P1: destroys `camnam_vault_kek_v1`, deletes `vault/media`, `vault/thumbs`, `vault/staging`, `vault/index`, recreates `.nomedia`, verifies `0` files, replies on originating SIM; or skips deletion when `safeSimulationEnabled == true`), `STATUS`, and `STOP`.
5. **Autonomous SIM & Two-Stage Battery Protections (`src/direct/.../sim/`, `battery/`):**
   - `DirectSimMonitorGateway`: `SubscriptionManager.addOnSubscriptionsChangedListener` inside `WatchdogService` + post-boot verification (`subscriptionId`, `carrierId`, `simSlotIndex`, `mccString`, `mncString` — never `getIccId()` and zero static `SIM_STATE_CHANGED` receiver), triggers Zero-URL 2-SMS location alert on unrecognized SIM.
   - `BatteryAlertReceiver` & `DirectBatteryAlertGateway`: two-stage `ACTION_BATTERY_LOW` gate (triggers immediately if threshold is `15%`, or registers `ACTION_BATTERY_CHANGED` only once battery `<= 15%` until user's `5–15%` threshold triggers or charger connects) + single safe-charging reassurance SMS on `ACTION_POWER_CONNECTED` (latch persisted in `RuntimeStateRepo`).
6. **Android 14–16 `1x1` Lock-Screen Trampoline & Optional Remote GPS:**
   - `LockScreenTrampolineActivity` (`1x1` pixel transparent, `exported="false"`, `excludeFromRecents="true"`, `showWhenLocked="true"`, `turnScreenOn="false"`, `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_NO_LIMITS`, `BalCompat` opt-ins, zero nested `Intent` extras, `<= 250ms` `CompletableDeferred` FGS handoff, optional API 35+ transient `TYPE_APPLICATION_OVERLAY` for `location`/`mediaPlayback`, `finishAndRemoveTask()` with zero transition animation) + graceful fallback to `FgsStartNotAllowed` on `SecurityException` or missing `SYSTEM_ALERT_WINDOW`.
   - `ShizukuRemoteGpsGateway`: optional `WRITE_SECURE_SETTINGS` toggle via ADB or Shizuku with graceful status reporting when unavailable.

#### Exit Gates
- `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` passes 100%, including `SmsCommandParserTest`, `SmsMessageFormatterTest`, `SmsEngineTest`, `SimulationSmsDecoratorTest`, and `BootReconcileTest`.
- `scripts/verify_apk_invariants.sh` confirms `play` APK still has **zero** SMS, Call, Location, Device Admin, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT`, or Shizuku permissions.
- Safe Simulation Mode unit tests prove zero `SmsManager` / `TelecomManager` invocations and zero vault file deletions during simulated `WIPE`.

---

### Phase 4 — Jetpack Compose UI, Readiness Shield & External Surfaces

#### Entry Criteria
- All Phase 3 Exit Gates green.
- Every core engine and flavor gateway exposes reactive `StateFlow` state ready for Compose consumption.

#### Deliverables
1. **Material 3 Dark-First Compose UI (Canonical Screens `S01`–`S12` per `docs/UI_UX_SPEC.md`):**
   - `S01` **Onboarding & Privacy Pledge:** Bilingual `EN | عربي` switch, 0% Internet / Local Vault / Zero-Banking-Conflict pledge cards, OS privacy dot transparency note.
   - `S02` **Offline License Activation:** Deterministic `XXXX-XXXX-XXXX-XXXX` device code copy widget, offline Ed25519 activation code entry, basic-mode skip option.
   - `S03` **Vault PIN & Biometric Setup:** `FLAG_SECURE`, custom LTR 6-digit PIN keypad (avoiding keyboard logging), confirmation step, `BiometricPrompt` enrollment toggle.
   - `S04` **Home / Stealth Record Dashboard (Tab 1):** Health notice banner (`UiDismissHealthNotice`), Hero Start/Stop Stealth Recording button + chronometer, rear in-session Camera2 torch switch, locked-while-recording Lens/Resolution/Audio/Chunk controls, and Storage/Battery telemetry strip.
   - `S05` **Encrypted Private Vault (`+ VaultPlayer`, Tab 2):** `FLAG_SECURE`, `VaultLockGate` (Biometric + 6-digit PIN, auto-locks on `ON_STOP` or 2 min inactivity), filter chips (`All` / `Videos` / `direct`-only `Intruder Photos`), encrypted thumbnail list (`vault_index.cnv`), Media3 ExoPlayer backed by `VaultDataSource` (zero temp files), authenticated SAF `ACTION_CREATE_DOCUMENT` export, and delete.
   - `S06` **Emergency SOS & Live Tracking (`direct` ONLY, Tab 3 in `direct`):** Up to 3 emergency contacts picked via `Intent.ACTION_PICK` (`CommonDataKinds.Phone.CONTENT_TYPE`, zero `READ_CONTACTS`), countdown selector (`3/5/10s`) + bypass toggle, auto-call + speakerphone toggles, tracking interval (`5/10/15 min`), manual WhatsApp share note, `SosCountdown` (`UiCancelSosCountdown`, `UiSendSosImmediately`) & `SosActive` (`UiSafeStop`) modals. Completely omitted in `play`.
   - `S07` **Automatic Safety Timer (Modal from `S06` in `direct`; Tab 3 in `play`):** Duration + grace period configuration, `+15 min` extend (`UiExtendSafetyTimer`), active countdown, exact-alarm warning banner (`SCHEDULE_EXACT_ALARM`), and **"I'm Safe"** confirmation (`UiCancelSafetyTimer`). Escalates to `SosActive` (`direct`) or `SafetyTimerAlarm` (`play`).
   - `S08` **Anti-Theft Control Center (Tab 4 — Shared + `direct`-Gated):** In `direct`, hosts Secret SMS Keyword + 8 Command Reference cards + Multi-SIM note, Autonomous Defenses (Intruder 3-Fail, SIM Change, Uninstall Hardening, ADB/Shizuku GPS, `S09` row); in both `direct` and `play`, hosts Charger Unplug Alarm, Manual Siren & Strobe, and links to `S10`/`S11`.
   - `S09` **Battery & Safe-Charging Alerts (`direct` ONLY):** Low-battery distress SMS switch + `5–15%` slider + latch status (Zero-URL 2-SMS delivery), Safe-Charging Reassurance toggle, and non-toggleable 3% video auto-save explanation. Omitted in `play`.
   - `S10` **Readiness Shield Dashboard:** Live traffic-light pre-flight checklist filtered by flavor & API level: runtime permissions (no Location/SMS/Call in `play`), secure lock screen, `SCHEDULE_EXACT_ALARM`, DND override, (`direct` only: Device Admin, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT` API 34+, sideloaded `Restricted Settings` API 33–36 guide, 4x Power Button OS conflict guide), and `OemReadinessRegistry` persistence cards (`Build.MANUFACTURER`).
   - `S11` **Safe Simulation Mode & Event Log:** Global simulation toggle, persistent amber **Safe Simulation Active** banner across `MainShell`, flavor-filtered one-tap test trigger grid (including simulated SMS command picker), and live `SimulationLogStore` viewer.
   - `S12` **Settings & Neutral Presence:** Bilingual Arabic/English switch, Neutral FGS notification title & monochrome icon picker with live preview, `direct`-only 4x Power action (`Stealth Record` / `SOS` / `Off`), Vault security settings (`Change PIN`, Biometric toggle, `ON_STOP`/2m auto-lock), License status (`S02`), and 0% Internet verification box.
2. **Full Arabic (RTL) & English (LTR) Parity:**
   - Complete `res/values/strings.xml` and `res/values-ar/strings.xml` parity (`<string>` + `<plurals>`) with zero missing keys, native RTL layout mirroring (`android:supportsRtl="true"`, `LayoutDirection.Rtl`), `Icons.AutoMirrored.Rounded.*`, offline system fonts (`SansSerif` + system Noto Sans Arabic), and bilingual notification/SMS templates.
3. **External Android Surfaces:**
   - Lock-Screen Overlays: `RecoveryLockActivity` (`direct` SMS `LOCK` via FSI) and `ChargerAlarmActivity` (shared: FSI in `direct`, high-priority notification tap in `play`).
   - Home Screen Widgets (`AppWidgetProvider` + `RemoteViews`) & Pinned Shortcuts: `QuickRecordWidgetProvider` (shared) + `Sos3TapWidgetProvider` (`direct` only).
   - `CamNamTileService`: Quick Settings Tile using `TileCompat.startActivityAndCollapse()` (`PendingIntent` on API 34+, `Intent` on API 29–33).

#### Exit Gates
- Both `direct` and `play` flavors compile cleanly; UI smoke tests confirm zero dead buttons or restricted cards in `play`.
- String parity check script verifies 100% key match between `values/strings.xml` and `values-ar/strings.xml`.
- Visual RTL check confirms zero clipped labels, reversed progress bars, or broken directional icons in Arabic.
- Safe Simulation banner renders on all main screens whenever `safeSimulationEnabled == true`.

---

### Phase 5 — Hardening, Battery Audit & Real-Device OEM Sign-Off

#### Entry Criteria
- All Phase 4 Exit Gates green.
- Signed `directRelease` APK and `playRelease` AAB/APK generated using production release keystore.

#### Deliverables
1. **Preemption & Stress Suite Execution:** 100% pass across all 12 test cases in Section 3 on physical devices.
2. **12–24 Hour Battery & Power Soak Audit:** Executed via Section 4 `adb` protocol on at least two OEM devices (including one aggressive-kill OEM such as Xiaomi/OnePlus/Samsung).
3. **Android 10–16 & OEM Sign-Off Matrix:** Completed and signed off across all API tiers and OEM profiles in Section 5, including banking/e-wallet app coexistence verification.
4. **Release Artifact Hardening:**
   - R8/ProGuard verification on `directRelease` and `playRelease` (confirming Tink, DataStore, Ed25519, Hilt, and Media3 keep rules prevent runtime reflection/serialization crashes).
   - `apksigner verify --verbose --print-certs` confirming V2/V3 release signature (never debug keystore).
   - Final `scripts/verify_apk_invariants.sh` run on both release artifacts + SHA-256 checksum manifest archived in CI.

#### Exit Gates
- Zero P0/P1 defects open; 100% pass rate on Sections 2, 3, 4, and 5 gates.
- Battery soak meets every threshold in Section 4 (`0` idle WakeLocks, `0` idle GPS listeners, `0` network bytes, `< 1.0%` 24h standby drain).
- Release artifacts signed, verified, and archived.

---

## 2. Automated Test Suite & CI Verification Pipeline

### 2.1 Mandatory Automated Unit & Instrumented Test Suite

| Test Class | Layer / Runner | Target Component(s) | Mandatory Verification Cases |
| :--- | :--- | :--- | :--- |
| `SafetyCoordinatorTest` | JVM (`test`) | `SafetyCoordinator`, `RecentsVisibilityController` | 1. Strict P1 > P2 > P3 > P4 > P5 preemption across every pair.<br>2. `StealthRecord` preemption always routes through `FlushingMedia` and waits for matching `sessionId` before acquiring P1/P2/P3 leases.<br>3. Stale `MediaFlushCompleted` with mismatched `sessionId` is ignored.<br>4. P4 dominates `PasswordFailed(3)` (skips `IntruderCapture`, emits parallel telemetry).<br>5. `RecentsVisibilityController` sets `true` on `StealthRecord`/`SosActive`, preserves `true` across `FlushingMedia -> SosActive`, and restores `false` on `Idle`.<br>6. `ProcessRestartReconcile`: timer `< 30m` overdue escalates; `>= 30m` overdue clears; charger armed while unplugged resets to `false`; expired tracking cleared. |
| `PowerTriggerEngineTest` | JVM (`test`) | `PowerTriggerEngine` | 1. 4 presses within `5000ms` (gaps `<= 1800ms`) emits `Triggered`.<br>2. Press gap `> 1800ms` resets sequence to `count = 1`.<br>3. Duplicate event `< 180ms` after prior press emits `IgnoredDuplicate`.<br>4. Events within `4000ms` after `Triggered` emit `IgnoredCooldown`.<br>5. Total span `> 5000ms` prunes oldest timestamps accurately using virtual clock. |
| `CooldownGuardTest` | JVM (`test`) | `CooldownGuard` | 1. Local SOS trigger within `3000ms` dropped.<br>2. Global SOS re-trigger within `60000ms` dropped.<br>3. `SafetyTimerGraceExpired` bypasses 60s manual cooldown.<br>4. Monotonic `elapsedRealtime` immune to wall-clock jumps. |
| `FixQualityScorerTest` & `LocationEngineTest` | JVM (`test`) | `FixQualityScorer`, `LocationEngine`, `CellTowerReader` | 1. Composite score equals `accuracyMeters + (ageMs / 1000f) * 2.0f`.<br>2. Live fixes older than `30_000ms` rejected.<br>3. Early exit triggers immediately on fresh fix `<= 15.0m` or `<= 20.0m` after `6_000ms`.<br>4. Fallback selects recent last-known (`<= 600_000ms`) when live race times out.<br>5. Fallback formats serving `NR`, `LTE`, `WCDMA`, and `GSM` cells (`MCC/MNC/LAC-TAC/CellID`) when no coordinates exist; `removeUpdates()` always invoked in `finally`. |
| `SmsCommandParserTest`, `SmsMessageFormatterTest` & `SmsEngineTest` | JVM (`test`) | `SmsCommandParser`, `SmsMessageFormatter`, `SmsEngine`, `SmsRateLimiter` | 1. Constant-time PIN verification passes valid PIN and silently drops wrong/missing PIN.<br>2. Parses English & Arabic aliases for `LOCATE`, `TRACK`, `ALARM`, `LOCK <contact>`, `CALL`, `WIPE`, `STATUS`, `STOP`.<br>3. Multi-SIM reply routes strictly to incoming `subscriptionId` via `CompatLayer` (fallback to default when `INVALID_SUBSCRIPTION_ID`).<br>4. `SmsRateLimiter` caps bursts at `6` segments per `60_000ms` and enforces `1_500ms` spacing per recipient.<br>5. Zero-URL 2-SMS invariants: zero `http://`/`https://` URLs in any outbound SMS; EN alert SMS #1 strictly pure GSM-7 `<= 150` chars (no `±`/Unicode); AR alert SMS #1 strictly `<= 70` chars; coordinates/Cell SMS #2 `<= 70` chars. |
| `LicenseEngineTest` | JVM (`test`) | `LicenseEngine` | 1. `CAMNAM_DEV_V1` device code generation is deterministic and Crockford Base32 formatted (`XXXX-XXXX-XXXX-XXXX`).<br>2. Valid Ed25519 signature over `CAMNAM_LIC_V1\|<deviceCode>\|<tier>` passes.<br>3. Tampered tier, mismatched device code, or 1-bit flipped signature fails verification. |
| `VaultCryptoEngineTest` & `PinHasherTest` | JVM + Android (`androidTest`) | `VaultCryptoEngine`, `VaultStreamFormat`, `PinHasher` | 1. AES-256-GCM `CNV001` streaming round-trip matches original bytes for small (`< 64 KB`), exact (`64 KB`), and multi-chunk (`> 5 MB`) payloads.<br>2. Random-access seek at arbitrary byte offset decrypts exact slice without full-file decryption.<br>3. Tampering ciphertext, swapping chunk order, or truncating final chunk throws `AEADBadTagException` (AAD check).<br>4. `PinHasher` uses `PBKDF2WithHmacSHA256` (`210_000` iterations) with unique salts and constant-time comparison. |
| `SimulationSmsDecoratorTest` | JVM (`test`) | `SimulationSmsDecorator`, `DirectCallDispatchGateway`, `SafetyCoordinator` | 1. With `safeSimulationEnabled = true`, zero calls reach `SmsManager` or `TelecomManager`.<br>2. Formatted `[SIMULATED SMS ...]` and `[SIMULATED CALL ...]` entries appear in `SimulationLogStore`.<br>3. Simulated `SmsRemoteWipe` sets `simulatedOnly = true`, leaves `camnam_vault_kek_v1` intact, and deletes `0` real vault files. |
| `RecordingVaultInstrumentedTest` | Android (`androidTest`) | `RecordingEngine`, `VaultDataSource`, `KeystoreManager` | 1. 5-second recording produces valid encrypted `.cnv` with zero leftover `.mp4.tmp` staging files.<br>2. `VaultDataSource` decodes video metadata/duration via Media3 (`moov` atom intact).<br>3. Hardware Keystore KEK destruction (`RemoteWipe`) renders prior `.cnv` permanently undecryptable. |

### 2.2 GitHub Actions CI Verification Pipeline

Save the following workflow in `.github/workflows/ci-verify.yml`. Every PR and release tag must pass all jobs before merge or publication.

```yaml
name: CamNam CI — Build, Test & Security Invariants

on:
  push:
    branches: [ main, "release/*" ]
  pull_request:
    branches: [ main ]

jobs:
  verify-all:
    runs-on: ubuntu-latest
    timeout-minutes: 30
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"

      - name: Setup Gradle cache
        uses: gradle/actions/setup-gradle@v4

      - name: 1. Dependency Allowlist Guard (Zero Forbidden Libraries)
        run: |
          set -euo pipefail
          DEPS=$(./gradlew :app:dependencies --configuration directReleaseRuntimeClasspath --configuration playReleaseRuntimeClasspath --console=plain)
          FORBIDDEN_DEPS=(
            "androidx.security:security-crypto"
            "com.google.android.gms:play-services-location"
            "com.squareup.okhttp3"
            "com.squareup.retrofit2"
            "io.ktor:ktor-client"
            "com.google.firebase"
            "media3-datasource-okhttp"
            "media3-datasource-cronet"
          )
          for dep in "${FORBIDDEN_DEPS[@]}"; do
            if echo "$DEPS" | grep -q "$dep"; then
              echo "FAIL: Forbidden dependency found in runtime classpath: $dep"
              exit 1
            fi
          done
          echo "PASS: Zero forbidden dependencies detected."

      - name: 2. Fail-Fast Release Signing Guard Test
        run: |
          set -euo pipefail
          unset CAMNAM_KEYSTORE_PATH CAMNAM_KEYSTORE_PASSWORD CAMNAM_KEY_ALIAS CAMNAM_KEY_PASSWORD
          set +e
          OUTPUT=$(./gradlew assembleDirectRelease --console=plain 2>&1)
          EXIT_CODE=$?
          set -e
          if [ "$EXIT_CODE" -eq 0 ]; then
            echo "FAIL: assembleDirectRelease succeeded without release keystore env vars!"
            exit 1
          fi
          if ! echo "$OUTPUT" | grep -q "FAIL-FAST SIGNING GUARD"; then
            echo "FAIL: Expected FAIL-FAST SIGNING GUARD error message, got:"
            echo "$OUTPUT"
            exit 1
          fi
          echo "PASS: Fail-fast release signing guard aborted unsigned release cleanly."

      - name: 3. Bilingual Arabic/English String & Plurals Parity Check
        run: |
          python3 - << 'EOF'
          import xml.etree.ElementTree as ET, sys
          en_root = ET.parse('app/src/main/res/values/strings.xml').getroot()
          ar_root = ET.parse('app/src/main/res/values-ar/strings.xml').getroot()
          for tag in ('string', 'plurals'):
              en = {e.attrib['name'] for e in en_root.findall(tag) if e.attrib.get('translatable') != 'false'}
              ar = {e.attrib['name'] for e in ar_root.findall(tag)}
              missing_ar = sorted(en - ar)
              extra_ar = sorted(ar - en)
              if missing_ar or extra_ar:
                  print(f"FAIL: <{tag}> parity mismatch. Missing in ar: {missing_ar}; Extra in ar: {extra_ar}")
                  sys.exit(1)
              print(f"PASS: 100% Arabic/English <{tag}> parity verified ({len(en)} keys).")
          EOF

      - name: 4. Build Debug Artifacts & Run All JVM Unit Tests (direct & play)
        run: |
          ./gradlew assembleDirectDebug assemblePlayDebug \
            testDirectDebugUnitTest testPlayDebugUnitTest \
            --stacktrace

      - name: 5. Build Play AAB & Verify aapt2 Security/Flavor Invariants
        run: |
          set -euo pipefail
          AAPT2=$(find "$ANDROID_HOME/build-tools" -name "aapt2" | sort -V | tail -n 1)
          export PATH="$(dirname "$AAPT2"):$PATH"

          chmod +x scripts/verify_apk_invariants.sh
          scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct
          scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play

          # Also build play AAB and verify its merged base manifest
          ./gradlew bundlePlayDebug --stacktrace
          AAB_PATH="app/build/outputs/bundle/playDebug/app-play-debug.aab"
          unzip -p "$AAB_PATH" base/manifest/AndroidManifest.xml > /tmp/play_aab_manifest.pb
          if strings /tmp/play_aab_manifest.pb | grep -Eq "android\.permission\.(INTERNET|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|BIND_ACCESSIBILITY_SERVICE|READ_CONTACTS|SEND_SMS|RECEIVE_SMS|READ_SMS|CALL_PHONE|READ_PHONE_STATE|BIND_DEVICE_ADMIN|SYSTEM_ALERT_WINDOW|USE_FULL_SCREEN_INTENT|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS|WRITE_SECURE_SETTINGS|ACCESS_BACKGROUND_LOCATION|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION)|moe\.shizuku"; then
            echo "FAIL: Forbidden permission found inside Play AAB merged manifest!"
            exit 1
          fi
          echo "PASS: Play AAB manifest verified clean."
```

### 2.3 Exact `aapt2` Verification Commands (Local & Release)

Run these commands directly against both release APKs (`directRelease` and `playRelease`) before publishing any release tag:

```bash
# 1. Verify ZERO network permissions, ZERO READ_CONTACTS, & ZERO AccessibilityService (permissions + xmltree) in BOTH flavors
for APK in app-direct-release.apk app-play-release.apk; do
  aapt2 dump permissions "$APK" | grep -E "INTERNET|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|BIND_ACCESSIBILITY_SERVICE|READ_CONTACTS" \
    && { echo "FAIL: Forbidden permission in $APK"; exit 1; } || true
  aapt2 dump xmltree "$APK" --file AndroidManifest.xml | grep -E "BIND_ACCESSIBILITY_SERVICE|AccessibilityService" \
    && { echo "FAIL: Accessibility component/permission in $APK"; exit 1; } || echo "PASS: Offline & no-Accessibility verified ($APK)"
  aapt2 dump xmltree "$APK" --file AndroidManifest.xml | grep -q 'allowBackup(0x01010280)=(type 0x12)0x0' \
    || { echo "FAIL: allowBackup is not false in $APK"; exit 1; }
done

# 2. Verify ZERO SMS, Call, Location, Device Admin, Overlay, FSI, BatteryOpt, WriteSecure, or Shizuku in play
aapt2 dump permissions app-play-release.apk \
  | grep -E "SEND_SMS|RECEIVE_SMS|READ_SMS|CALL_PHONE|READ_PHONE_STATE|BIND_DEVICE_ADMIN|SYSTEM_ALERT_WINDOW|USE_FULL_SCREEN_INTENT|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS|WRITE_SECURE_SETTINGS|ACCESS_BACKGROUND_LOCATION|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|shizuku" \
  && { echo "FAIL: Play-restricted permission leaked"; exit 1; } || true
aapt2 dump xmltree app-play-release.apk --file AndroidManifest.xml | grep -E "BIND_DEVICE_ADMIN|BIND_ACCESSIBILITY_SERVICE" \
  && { echo "FAIL: Play-restricted component permission leaked"; exit 1; } || echo "PASS: Play manifest 100% clean"

# 3. Verify V2/V3 release signature (never debug keystore)
apksigner verify --verbose --print-certs app-direct-release.apk
apksigner verify --verbose --print-certs app-play-release.apk
```

---

## 3. Hardware Preemption & Edge-Case Verification Matrix

Every test case below maps directly to `STATE_AND_INTERACTIONS.md` Sections 2–5. Each case must record **PASS** on physical Android hardware before release sign-off.

| Test ID | Scenario / Conflict | Preconditions & Trigger Steps | Expected Deterministic Pass Criteria |
| :--- | :--- | :--- | :--- |
| `TC-PRE-01` | **3% Battery Cutoff Mid-Recording** | Start `StealthRecord` (audio on). Simulate battery drop via `adb shell dumpsys battery set level 3`. | 1. Transitions `StealthRecord -> FlushingMedia(BATTERY_EMERGENCY_3PCT) -> Idle`.<br>2. Staging `.mp4.tmp` encrypted to `.cnv` and deleted.<br>3. Decrypted playback via `VaultDataSource` plays to final second with valid `moov` atom.<br>4. `camnam:recording_flush` WakeLock released (`0` locks in `dumpsys power`).<br>5. Recents visibility restored; `activeHealthNotice` shown; recording does **not** auto-restart. |
| `TC-PRE-02` | **Low Storage (`< 250 MB`) Mid-Recording** | Start `StealthRecord` with `< 250 MB` free space in `/data`. | 1. `StorageBatteryGuard` triggers `FlushingMedia(LOW_STORAGE_CUTOFF) -> Idle`.<br>2. Segment saved and playable in Vault; health notice displayed; zero crash. |
| `TC-PRE-03` | **3rd Failed Unlock During `StealthRecord`** | `direct` flavor, Device Admin active, `StealthRecord` running with screen locked. Enter 3 consecutive wrong PINs/patterns. | 1. `StealthRecord` continues uninterrupted (P4 dominates P5).<br>2. Front camera is **never** opened (zero camera disconnect in `logcat`).<br>3. Parallel telemetry dispatches Intruder Alert location SMS to emergency contacts.<br>4. Unlocking with correct PIN resets `failedUnlockCount` to `0`. |
| `TC-PRE-04` | **`CALLBACK_CALL` Preempting `ALARM_FLASH`** | `direct` flavor. Send `<PIN> ALARM` via SMS -> confirm siren at max volume + torch strobe active. Send `<PIN> CALL` from same/authorized phone. | 1. Siren audio stops and `setTorchMode(false)` executes **before** dialing.<br>2. DND/alarm volume restored; `AlarmService` stops.<br>3. After `200ms` settlement, phone dials sender number cleanly.<br>4. Receiver hears ambient room audio with zero residual siren bleed. |
| `TC-PRE-05` | **SOS Preempting `StealthRecord`** | `StealthRecord` active (audio enabled, Recents excluded). Trigger SOS via 3-tap Widget or Safety Timer grace expiry. | 1. Enters `FlushingMedia(EnterSosActive)` while keeping Recents excluded (zero Recents flash).<br>2. MP4 `moov` flushes, Camera2/Mic close, `.cnv` saved and playable in Vault.<br>3. Only after `MediaFlushCompleted` does `SosActive` start `SosTrackingService`, send SOS SMS, and place Contact #1 voice call (zero mic conflict). |
| `TC-PRE-06` | **`ALARM_FLASH` Preempting `StealthRecord`** | `StealthRecord` active using rear camera. Send `<PIN> ALARM` SMS. | 1. `FlushingMedia` closes `CameraDevice` (`onClosed()` observed) and saves playable `.cnv`.<br>2. `AlarmService` starts siren and `CameraManager.setTorchMode(rearId, true)` succeeds with zero `CameraAccessException`. |
| `TC-PRE-07` | **`REMOTE_WIPE` (P1) Preempting All Modes** | Populate Vault with 2 encrypted videos. Start `StealthRecord` (and also test during `SosActive` & `AntiTheftAlarmFlash`). Send `<PIN> WIPE` from SIM 2. | 1. Active mode halts immediately; active recording staging file discarded without encryption.<br>2. `camnam_vault_kek_v1` deleted from Android Keystore.<br>3. `vault/media`, `vault/thumbs`, `vault/staging`, `vault/index` contain `0` files; `.nomedia` recreated.<br>4. Confirmation SMS replies strictly via **SIM 2** (`subscriptionId` affinity).<br>5. State returns to `Idle` and Recents visibility restored. |
| `TC-PRE-08` | **`SAFE_STOP` / `SMS STOP` (P1) Preempting Active Modes** | Run `SosActive` (after SOS SMS sent) and separately run `StealthRecord`. Tap **"I'm Safe"** (or send `<PIN> STOP`). | 1. `StealthRecord` flushes and saves playable `.cnv` before returning to `Idle`.<br>2. `SosTrackingService`, `AlarmService`, and Safety Timer all stop.<br>3. Exactly **one** reassurance SMS sent to notified contacts (zero reassurance SMS if canceled during `SosCountdown` before SOS was sent).<br>4. Recents visibility restored (`recentsExcluded = false`). |
| `TC-PRE-09` | **60s SOS Cooldown, 3s Local Debounce & 4x Power Guardrails** | Configure 4x Power for SOS. Press Power 4x -> SOS triggers. Immediately press 4x again at `t + 2s`, `t + 10s`, and `t + 65s`. | 1. Press at `t + 2s` rejected by `PowerTriggerEngine` `4000ms` cooldown & `3s` debounce.<br>2. Press at `t + 10s` rejected by `CooldownGuard` `60s` global SOS cooldown.<br>3. Press at `t + 65s` (after `SAFE_STOP` to `Idle`) accepted cleanly.<br>4. Total SMS count matches single SOS dispatch (zero duplicate spam). |
| `TC-PRE-10` | **Safe Simulation Mode Zero-External-Effect Guarantee** | Enable **Safe Simulation Mode** (verify persistent banner visible). Trigger: 4x Power SOS, Safety Timer expiry, SMS `LOCATE`/`ALARM`/`CALL`/`WIPE`, Intruder 3-fail, Low Battery. | 1. All state transitions and UI/local haptics execute end-to-end.<br>2. **Zero** real SMS sent (verified via carrier/SIM log & `dumpsys isms`).<br>3. **Zero** real voice calls placed.<br>4. Simulated `WIPE` logs `[SIMULATED WIPE: Keystore & vault files preserved]` and leaves all existing encrypted vault videos intact and playable.<br>5. Every suppressed event appears timestamped in `SimulationLogStore`. |
| `TC-PRE-11` | **Missing `SYSTEM_ALERT_WINDOW` / FGS Block on API 34–36** | On Android 14–16 (`direct`), revoke `Display over other apps`. Lock screen and trigger 4x Power (Record) and separately trigger SOS / SMS `TRACK`. | 1. Zero unhandled `ForegroundServiceStartNotAllowedException` or `SecurityException` crash.<br>2. For Record: stays in `Idle`, posts high-priority actionable notification to tap-to-start, flags Readiness Shield.<br>3. For SOS/Track: runs bounded `20_000ms` WakeLock single-shot `LocationEngine` + sends emergency SMS immediately, posts actionable notification to promote `SosTrackingService`. |
| `TC-PRE-12` | **Process Death & Reboot Reconciliation (`ProcessRestartReconcile`)** | Arm Safety Timer (Case A: expires in 5 min; Case B: expired 45 min ago while powered off) and arm Charger Alarm while unplugged during reboot; leave non-empty `.mp4.tmp` in `vault/staging/`. Reboot device. | 1. `BootCompletedReceiver` starts `WatchdogService` (`specialUse`) only; zero `camera`/`location` FGS started on boot.<br>2. Recents visibility restored to visible.<br>3. Orphaned `.mp4.tmp` encrypted into `vault/media/` and `.tmp` removed.<br>4. Case A timer re-armed via `setAlarmClock()`; Case B stale timer (`>= 30m`) cleared with missed-timer notice and zero false SOS.<br>5. Unplugged Charger Alarm disarmed (zero false siren on boot). |

---

## 4. Battery & Power Audit Protocol (`adb` Commands)

This audit proves CamNam's four battery invariants over a real **12–24 hour idle soak** with `WatchdogService` (`specialUse`) running continuously, plus a **5-minute active recording** notification check.

### 4.1 Pre-Soak Setup (Idle Standby Test)

1. Install `app-direct-release.apk`, complete Readiness Shield (including OEM persistence switches), enable `WatchdogService`, and confirm `SafetyState` is `Idle`.
2. Reset battery statistics and disconnect USB (or use Wireless ADB for non-charging inspection):
   ```bash
   adb shell dumpsys batterystats --reset
   adb shell dumpsys batterystats --enable full-wake-history
   ```
3. Unplug the device from USB/power and leave it undisturbed on battery (screen off, normal cellular standby) for **12 to 24 hours** (no CamNam triggers fired).

### 4.2 Post-Soak Inspection Commands

Reconnect ADB immediately after the 12–24 hour soak and run all four inspection commands:

```bash
# 1. Active WakeLock Audit (Must show ZERO locks for com.camnam.app in IDLE)
adb shell dumpsys power | grep -A 30 "Wake Locks:" | grep -i "camnam" || echo "PASS: 0 active WakeLocks"

# 2. Active & Historical Idle GPS Listener Audit (Must show ZERO active listeners for com.camnam.app)
adb shell dumpsys location | grep -i "com.camnam.app" || echo "PASS: 0 idle LocationManager listeners"

# 3. Full Batterystats Summary for com.camnam.app (WakeLocks, Alarms, CPU, Network, Drain)
adb shell dumpsys batterystats com.camnam.app

# 4. Machine-Readable Checkin Breakdown (Verify 0 network bytes & 0 partial wakelock ms)
adb shell dumpsys batterystats --checkin | grep "com.camnam.app"
```

### 4.3 Active Recording Zero-Polling Notification Audit (5-Minute Run)

Start `StealthRecord` for 5 minutes and verify Android's native chronometer is used with zero 1-second notification updates:

```bash
# Confirm ongoing RecordingService notification has usesChronometer=true
adb shell dumpsys notification --noredact | grep -A 35 "com.camnam.app" | grep -E "usesChronometer|when=|flags="

# Monitor notification posts over 60 seconds during active recording (must be 0 updates after initial start)
adb shell dumpsys activity service com.camnam.app/.service.RecordingService
adb logcat -d -s NotificationService:* | grep "com.camnam.app" | wc -l
```

### 4.4 Mandatory Pass Thresholds

| Audit Metric | Inspection Command | Strict Pass Threshold |
| :--- | :--- | :--- |
| **Active Idle `WakeLock`s** | `dumpsys power` (`Wake Locks:`) | **0** active `PARTIAL_WAKE_LOCK`s (`camnam:*`) in `IDLE` |
| **Cumulative Idle `Partial wakelock` Time (12–24h)** | `dumpsys batterystats com.camnam.app` | **`0 ms`** (max tolerance `< 500 ms` only if screen-on test occurred) |
| **Active Idle GPS / Location Listeners** | `dumpsys location` | **0** registered listeners (`FUSED`, `GPS`, or `NETWORK`) in `IDLE` |
| **Idle Wakeup Alarms (`AlarmManager`)** | `dumpsys batterystats com.camnam.app` (`Wakeup alarms`) | **0** wakeups when Safety Timer is disarmed |
| **Network Traffic (Mobile + Wi-Fi)** | `dumpsys batterystats com.camnam.app` (`Mobile network` / `Wi-Fi network`) | **`0 B`** sent, **`0 B`** received |
| **`WatchdogService` Standby CPU Time (24h)** | `dumpsys batterystats com.camnam.app` (`Proc com.camnam.app`) | **`< 2,000 ms`** total CPU over 24 hours |
| **Standby Battery Drain Attribution (24h)** | `dumpsys batterystats com.camnam.app` (`Estimated power use`) | **`< 1.0%`** of battery capacity over 24 hours |
| **Active Recording Notification Updates (60s)** | `dumpsys notification --noredact` | `usesChronometer=true`; **0** per-second `notify()` updates after initial post |

---

## 5. Android 10–16 & Real-Device OEM Sign-Off Matrix

### 5.1 Android API-Tier Verification Matrix (API 29–36)

| Verification Area | API 29–30 (Android 10–11) | API 31–33 (Android 12–13) | API 34–36 (Android 14–16) |
| :--- | :--- | :--- | :--- |
| **Vault Storage & SAF Export** | Files stored in `filesDir/vault/`; hidden from Gallery; SAF `ACTION_CREATE_DOCUMENT` exports cleanly after Biometric/PIN. | Same; zero `READ_MEDIA_VIDEO` requested. | Same; zero `READ_MEDIA_VISUAL_USER_SELECTED` requested. |
| **Offline `LocationEngine` Race** | `GPS_PROVIDER` + `NETWORK_PROVIDER` race (`getCurrentLocation` API 30 / `requestLocationUpdates` API 29) + Cell Tower fallback. | `FUSED_PROVIDER` + `GPS_PROVIDER` platform race (zero GMS) + Cell Tower fallback. | Same + `FOREGROUND_SERVICE_TYPE_LOCATION` enforced cleanly in `SosTrackingService`. |
| **Permissions & Restricted Settings** | Two-step background location prompt; notifications auto-allowed. | `POST_NOTIFICATIONS` runtime prompt (API 33); explicit `exported` flags verified; Restricted Settings guide shown on API 33 sideload. | Sideloaded `direct` APK detects blocked SMS/Admin behind `Restricted Settings` and deep-links to App Info; `canUseFullScreenIntent()` checked and deep-linked for `RecoveryLockActivity`. |
| **FGS Types & `BOOT_COMPLETED`** | Standard `startForeground()` succeeds. | `ServiceCompat.startForeground` + `MediaRecorder(context)` + `RECEIVER_EXPORTED` (API 33). | `WatchdogService` (`specialUse` + subtype property) survives >6h and starts cleanly on `BOOT_COMPLETED`; `camera|microphone` / `location` never started from boot; `1x1` trampoline promotes cleanly from lock screen. |
| **QS Tile, BAL & Intent Redirection** | `TileService.startActivityAndCollapse(Intent)` works cleanly. | Same. | `TileCompat` uses `PendingIntent` (no API 34 crash); `BalCompat` attaches `ActivityOptions` BAL opt-in; zero nested `Intent` extras & `FLAG_IMMUTABLE` verified on API 36. |
| **SIM Fingerprinting** | `SubscriptionManager` (`subscriptionId`, `carrierId`, `simSlotIndex`, `mcc/mnc`) detects SIM swap without `getIccId()`. | Same. | Same. |

### 5.2 Real-Device OEM Sign-Off Matrix

All six OEM profiles must be executed using the signed `directRelease` APK after completing the device-specific Readiness Shield checklist (`OemReadinessRegistry`).

| OEM & OS Skin | 4x Power from Locked Screen (`1x1` Trampoline) | Dynamic Recents Hiding vs. Idle **Lock in Recents** | Deep Doze Safety Timer Firing (`setAlarmClock`) | Sideloaded `Restricted Settings` Unlock (API 33–36) | Banking / E-Wallet Coexistence (Zero `AccessibilityService`) | Sign-Off Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Samsung (One UI)** | Side button double-press disabled via Readiness Shield; 4x Power starts `StealthRecord` silently with screen off via `1x1` trampoline. | Hidden in Recents during Recording/SOS; visible in `Idle` allowing **Keep open** lock + *Never auto sleeping apps*. | Fires on exact second after `adb shell dumpsys deviceidle force-idle`; escalates to SOS if unconfirmed. | App Info -> 3-dot menu -> *Allow restricted settings* unlocks SMS & Device Admin cleanly. | Zero Accessibility warning or block when launching banking & payment apps alongside active `WatchdogService`. | `[ ] PASS` |
| **Xiaomi / Redmi / POCO (HyperOS / MIUI)** | Double-press power gesture disabled; *Display pop-up windows while running in background* + *Autostart* enabled; 4x Power triggers silently from lock screen. | Hidden during Recording/SOS; visible in `Idle` allowing Recents **Lock** + Battery *No restrictions*. | Fires in Deep Doze without MIUI battery kill; triggers full grace alert & SOS escalation. | *Allow restricted settings* unlocks SMS/Admin; Readiness Shield reflects green checkmarks. | Zero Accessibility conflict with banking/wallet apps while `WatchdogService` runs. | `[ ] PASS` |
| **OnePlus / Oppo (OxygenOS / ColorOS)** | Double-click power for Camera/Wallet disabled; *Allow background activity* + *Allow auto launch* enabled; 4x Power triggers cleanly from locked screen. | Hidden during Recording/SOS; visible in `Idle` so user can **Lock** card in Recents and disable *Pause app activity if unused*. | Exact alarm wakes device from Deep Doze and escalates reliably. | *Allow restricted settings* unlocks SMS/Admin cleanly. | Zero Accessibility conflict with banking/wallet apps. | `[ ] PASS` |
| **Realme (Realme UI)** | Power double-press disabled; *Allow foreground & background activity* + *Auto-launch* enabled; 4x Power launches `1x1` trampoline cleanly. | Hidden during Recording/SOS; visible in `Idle` allowing Recents **Lock**. | Exact alarm fires on schedule in Deep Doze. | *Allow restricted settings* unlocks SMS/Admin cleanly. | Zero Accessibility conflict with banking/wallet apps. | `[ ] PASS` |
| **Motorola (My UX / Hello UI)** | *Double press power key* gesture disabled; Battery set to *Unrestricted*; 4x Power starts recording silently from lock screen. | Hidden during Recording/SOS; visible in `Idle`; *Manage app if unused* disabled. | Exact alarm fires in Deep Doze with zero delay. | *Allow restricted settings* unlocks SMS/Admin cleanly. | Zero Accessibility conflict with banking/wallet apps. | `[ ] PASS` |
| **Google Pixel (Stock Android 10–16)** | *Quickly open camera* disabled; 4-press timing verified distinct from 5-press Android Emergency SOS; `1x1` trampoline hands off `camera`/`location` FGS legally on Android 14–16. | Hidden during Recording/SOS; visible in `Idle`; Battery *Unrestricted* and *Pause app activity if unused* disabled. | `setAlarmClock()` fires reliably in Deep Doze across API 29–36. | *Allow restricted settings* (API 33–36) unlocks SMS/Admin + `USE_FULL_SCREEN_INTENT` toggle verified. | Zero Accessibility conflict with Google Wallet and banking apps. | `[ ] PASS` |

### 5.3 Release Go / No-Go Sign-Off Checklist

- [ ] All 5 build phases completed with zero `TODO` / `TBD` stubs in `src/main`, `src/direct`, or `src/play`.
- [ ] GitHub Actions CI (`ci-verify.yml`) green on release commit (`aapt2` zero-network, Play-clean manifest, zero forbidden dependencies, fail-fast signing guard, 100% Arabic/English string parity, 100% unit tests).
- [ ] All 12 hardware preemption & edge-case tests (`TC-PRE-01`–`TC-PRE-12`) marked **PASS**.
- [ ] 12–24 hour `adb` battery & power soak passed all 8 numeric thresholds in Section 4.4.
- [ ] All 3 API tiers (29–30, 31–33, 34–36) and 6 OEM profiles in Section 5 signed off with zero banking/e-wallet conflicts.
- [ ] `apksigner verify` confirms V2/V3 production release signature on `directRelease` APK and `playRelease` AAB/APK.
