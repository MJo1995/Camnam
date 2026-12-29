# CamNam — AI-Agent Execution Tracker (`TASKS.md`)

> **Agent Execution Protocol**
> 1. Execute **exactly one** unchecked `[ ]` task per session in strict sequential order (`T-01` → `T-37`), unless the user explicitly overrides the target task.
> 2. Before editing any code, read `AGENTS.md` plus **only** the specification documents and sections cited in that task's **Refs** field.
> 3. Implement the full task scope and its required unit/instrumented tests cleanly with zero out-of-scope additions or `TODO` stubs.
> 4. Run the task's exact **Done Gate** command(s) and confirm a 100% pass with zero security, flavor, or lint regressions.
> 5. Flip `[ ]` to `[x]` for that single completed task, summarize the verification output, and **stop** immediately.

*(Canonical screen IDs `S01`–`S12` and external surfaces follow `UI_UX_SPEC.md` v1.0; state contracts follow `STATE_AND_INTERACTIONS.md` v1.0; flavor/engine architecture follows `ARCHITECTURE.md` v1.0; verification gates follow `BUILD_AND_TEST_PLAN.md` v1.0.)*

---

## Phase 1 — Foundation, Product Flavors, CI & Security Core

- [ ] **T-01: Initialize Clean-Room Gradle Skeleton, Dependency Allowlist & Fail-Fast Release Signing**
  - **Target:** `src/main` | `src/direct` | `src/play` (`settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `app/proguard-rules.pro`, `com.camnam.app.CamNamApplication`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.1)`, `ARCHITECTURE.md §1.1, §1.3, §1.4`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug` exits `0`, and running `./gradlew assembleDirectRelease` with unset `CAMNAM_KEYSTORE_*` env vars fails fast with `"FAIL-FAST SIGNING GUARD"`

- [ ] **T-02: Configure Multi-Flavor AndroidManifests & Flavor Gateway DI Contracts**
  - **Target:** `src/main` | `src/direct` | `src/play` (`AndroidManifest.xml` x3, `com.camnam.app.gateway.*`, `com.camnam.app.di.*`, `DirectCapabilities`, `PlayCapabilities`, `NoOpFlavorGateways`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.1)`, `ARCHITECTURE.md §1.2, §6.1–§6.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug` exits `0` with `tools:node="remove"` network blocks, `allowBackup="false"`, and Play-clean manifest stripping verified

- [ ] **T-03: Implement GitHub Actions CI Pipeline & Automated `aapt2` / Dependency / Parity Gates**
  - **Target:** `CI` (`.github/workflows/ci-verify.yml`, `scripts/verify_apk_invariants.sh`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.2), §2.2, §2.3`, `ARCHITECTURE.md §1.5`
  - **Done Gate:** `scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play` passes with exit `0` and dependency allowlist check finds zero forbidden libraries

- [ ] **T-04: Implement Hardware `KeystoreManager` & `CNV001` Streaming `VaultCryptoEngine`**
  - **Target:** `src/main` (`com.camnam.app.crypto.KeystoreManager`, `VaultCryptoEngine`, `VaultStreamFormat`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `ARCHITECTURE.md §2.4, §5.1, §5.3`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.VaultCryptoEngineTest"`

- [ ] **T-05: Implement `PinHasher`, `VaultAuthGate` & Tink-Encrypted DataStore Repositories**
  - **Target:** `src/main` (`com.camnam.app.crypto.PinHasher`, `VaultAuthGate`, `EncryptedDataStoreFactory`; `com.camnam.app.data.SecurityPreferencesRepo`, `ConfigPreferencesRepo`, `RuntimeStateRepo`, `VaultRepository`, `SimulationLogStore`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `ARCHITECTURE.md §2.4, §5.1–§5.3`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.PinHasherTest"`

- [ ] **T-06: Implement Offline Ed25519 `LicenseEngine`**
  - **Target:** `src/main` (`com.camnam.app.crypto.LicenseEngine`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `ARCHITECTURE.md §2.7`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.LicenseEngineTest"`

- [ ] **T-07: Implement Versioned API 29–36 `CompatLayer` & `OemReadinessRegistry`**
  - **Target:** `src/main` (`com.camnam.app.compat.CompatLayer`, `LocationCompat`, `NotificationCompatExt`, `ServiceCompatExt`, `SimCompat`, `TileCompat`, `BalCompat`, `OemReadinessRegistry`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.4), §5.1`, `ARCHITECTURE.md §4.1, §4.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [ ] **T-08: Implement Deterministic `SafetyCoordinator` FSM, `CooldownGuard` & `RecentsVisibilityController`**
  - **Target:** `src/main` (`com.camnam.app.coordinator.SafetyCoordinator`, `SafetyState`, `SafetyEvent`, `HardwareLease`, `CooldownGuard`, `RecentsVisibilityController`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 1.4 & Exit Gates), §2.1`, `ARCHITECTURE.md §2.1`, `STATE_AND_INTERACTIONS.md §1–§5`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.coordinator.SafetyCoordinatorTest" --tests "com.camnam.app.coordinator.CooldownGuardTest"`

---

## Phase 2 — Core Shared Engines & Passive Watchdog

- [ ] **T-09: Implement Unified Offline `LocationEngine`, `FixQualityScorer` & `CellTowerReader`**
  - **Target:** `src/main` (`com.camnam.app.engine.location.LocationEngine`, `LocationFix`, `FixQualityScorer`, `CellTowerReader`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.1), §2.1`, `ARCHITECTURE.md §2.2`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.engine.location.FixQualityScorerTest" --tests "com.camnam.app.engine.location.LocationEngineTest"`

- [ ] **T-10: Implement Pure-Kotlin `PowerTriggerEngine` (Zero Android Imports)**
  - **Target:** `src/main` (`com.camnam.app.engine.power.PowerTriggerEngine`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.4), §2.1`, `ARCHITECTURE.md §2.6`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.engine.power.PowerTriggerEngineTest"`

- [ ] **T-11: Implement Event-Driven `WatchdogService` (`specialUse`) & `ChargerConnectionReceiver`**
  - **Target:** `src/main` (`com.camnam.app.service.WatchdogService`, `com.camnam.app.receiver.ChargerConnectionReceiver`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.2)`, `ARCHITECTURE.md §3.1, §4.1`, `STATE_AND_INTERACTIONS.md` (`ProcessRestartReconcile`)
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [ ] **T-12: Implement `RecordingEngine`, `Camera2SessionController`, `ChunkSegmentManager` & `StorageBatteryGuard`**
  - **Target:** `src/main` (`com.camnam.app.engine.recording.RecordingEngine`, `Camera2SessionController`, `ChunkSegmentManager`, `StorageBatteryGuard`, `RecordingConfig`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.3)`, `ARCHITECTURE.md §2.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-13: Implement `RecordingService` (Chronometer FGS) & Media3 Offline `VaultDataSource`**
  - **Target:** `src/main` (`com.camnam.app.service.RecordingService`, `com.camnam.app.crypto.VaultDataSource`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.3 & Exit Gates), §2.1`, `ARCHITECTURE.md §2.3, §2.4, §3.1`
  - **Done Gate:** `./gradlew connectedDirectDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.camnam.app.RecordingVaultInstrumentedTest` (and `./gradlew assembleDirectDebug assemblePlayDebug`)

- [ ] **T-14: Implement Standalone `SirenStrobeEngine`, `AlarmService` & Play-Safe `SafetyTimerEngine`**
  - **Target:** `src/main` (`com.camnam.app.engine.alarm.SirenStrobeEngine`, `com.camnam.app.service.AlarmService`, `com.camnam.app.engine.timer.SafetyTimerEngine`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 2.5 & Exit Gates)`, `ARCHITECTURE.md §3.1, §3.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

---

## Phase 3 — `direct` Flavor Safety & Anti-Theft Engines

- [ ] **T-15: Implement `SmsCommandParser`, `SmsCommandReceiver`, `SmsEngine`, `SmsRateLimiter` & `SimulationSmsDecorator`**
  - **Target:** `src/direct` (`com.camnam.app.direct.sms.*`, `com.camnam.app.di.FlavorBindingsModule`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 3.1), §2.1`, `ARCHITECTURE.md §2.5, §3.1`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.sms.SmsCommandParserTest" --tests "com.camnam.app.direct.sms.SmsEngineTest" --tests "com.camnam.app.direct.sms.SimulationSmsDecoratorTest"`

- [ ] **T-16: Implement `SosTrackingService`, `DirectCallDispatchGateway` & `SafetyTimerAlarmReceiver`**
  - **Target:** `src/direct` (`com.camnam.app.direct.sos.SosTrackingService`, `com.camnam.app.direct.call.DirectCallDispatchGateway`, `com.camnam.app.direct.timer.SafetyTimerAlarmReceiver`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 3.2)`, `ARCHITECTURE.md §3.1, §3.3`
  - **Done Gate:** `./gradlew assembleDirectDebug testDirectDebugUnitTest`

- [ ] **T-17: Wire SMS Anti-Theft Command Handlers (`ALARM`, `LOCK`, `CALL`, `WIPE`, `STATUS`, `STOP`)**
  - **Target:** `src/direct` (`com.camnam.app.direct.sms.*`, `com.camnam.app.direct.admin.DirectDeviceAdminGateway`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 3.3), §2.1`, `ARCHITECTURE.md §2.1, §5.4`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.sms.SimulationSmsDecoratorTest" --tests "com.camnam.app.coordinator.SafetyCoordinatorTest"`

- [ ] **T-18: Implement Autonomous Protections (`CamNamDeviceAdminReceiver`, `SimStateReceiver`, `BatteryAlertReceiver`, `BootCompletedReceiver`)**
  - **Target:** `src/direct` (`com.camnam.app.direct.admin.*`, `com.camnam.app.direct.sim.*`, `com.camnam.app.direct.battery.*`, `com.camnam.app.direct.boot.*`, `res/xml/device_admin_policies.xml`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 3.4), §2.1`, `ARCHITECTURE.md §3.1, §3.3, §4.1`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.boot.BootReconcileTest"`

- [ ] **T-19: Implement Android 14–16 `1x1` `LockScreenTrampolineActivity` & `ShizukuRemoteGpsGateway`**
  - **Target:** `src/direct` (`com.camnam.app.direct.trampoline.*`, `com.camnam.app.direct.shizuku.ShizukuRemoteGpsGateway`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 3.5 & Exit Gates)`, `ARCHITECTURE.md §3.2, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

---

## Phase 4 — Jetpack Compose UI, Readiness Shield & External Surfaces

- [ ] **T-20: Implement Dark-First Material 3 Design System, Offline Fonts & `MainActivity` Navigation Shell**
  - **Target:** `src/main` (`com.camnam.app.ui.theme.*`, `com.camnam.app.ui.navigation.*`, `com.camnam.app.ui.MainActivity`)
  - **Refs:** `UI_UX_SPEC.md §1.1–§1.4, §2.1–§2.3, §5.1–§5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug` (with global Safe Simulation amber banner, active `SafetyState`/`TelemetryState` banner, and flavor-adaptive 4-tab `NavigationBar`/`NavigationRail` wired)

- [ ] **T-21: Author Complete Bilingual Arabic (RTL) & English (LTR) String Resources, Plurals & Neutral Icons**
  - **Target:** `src/main` (`app/src/main/res/values/strings.xml`, `app/src/main/res/values-ar/strings.xml`, neutral monochrome drawables)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 4.2 & Exit Gates), §2.2`, `UI_UX_SPEC.md §1.4`
  - **Done Gate:** `./gradlew lintDirectDebug lintPlayDebug` passes with zero `MissingTranslation`/`ExtraTranslation` errors and the AR/EN Python parity script in `BUILD_AND_TEST_PLAN.md §2.2` exits `0`

- [ ] **T-22: Build Onboarding, Offline License Activation & Vault PIN/Biometric Setup (`S01`, `S02`, `S03`)**
  - **Target:** `src/main` (`com.camnam.app.ui.onboarding.*` — `S01`, `S02`, `S03`)
  - **Refs:** `UI_UX_SPEC.md §2.1, §3 (S01, S02, S03)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-23: Build Home / Stealth Record Dashboard (`S04`)**
  - **Target:** `src/main` (`com.camnam.app.ui.record.*` — `S04`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S04), §5.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-24: Build Encrypted Private Vault & Secure In-App Media Player (`S05`, `VaultPlayer`)**
  - **Target:** `src/main` (`com.camnam.app.ui.vault.*` — `S05`, `VaultLockGate`, `VaultMediaViewer`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S05), §5.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-25: Build Emergency SOS Dashboard, Countdown & Active Tracking Modals (`S06`, `direct` only)**
  - **Target:** `src/direct` (`com.camnam.app.ui.sos.*` — `S06`, `SosCountdownScreen`, `SosActiveScreen`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S06), §5.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest` (confirming `S06` routes are omitted in `play`)

- [ ] **T-26: Build Automatic Safety Timer Screen (`S07`)**
  - **Target:** `src/main` (`com.camnam.app.ui.timer.*` — `S07`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S07), §5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-27: Build Anti-Theft Control Center (`S08`) & Battery / Safe-Charging Alerts (`S09`)**
  - **Target:** `src/main` | `src/direct` (`com.camnam.app.ui.antitheft.*` — `S08`, `S09`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S08, S09)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest` (confirming SMS/Admin/SIM/`S09` cards and routes are omitted in `play`)

- [ ] **T-28: Build Readiness Shield Dashboard (`S10`) with OEM Profiles & Conflict Guides**
  - **Target:** `src/main` (`com.camnam.app.ui.readiness.*` — `S10`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S10)`, `ARCHITECTURE.md §4.1, §4.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-29: Build Safe Simulation Mode & Event Log (`S11`) and Settings & Neutral Presence (`S12`)**
  - **Target:** `src/main` (`com.camnam.app.ui.simulation.*` — `S11`; `com.camnam.app.ui.settings.*` — `S12`)
  - **Refs:** `UI_UX_SPEC.md §2.3, §3 (S11, S12), §5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-30: Build Lock-Screen Overlays (`RecoveryLockActivity`, `ChargerAlarmActivity`) & Neutral FGS Notifications**
  - **Target:** `src/main` | `src/direct` (`com.camnam.app.direct.admin.RecoveryLockActivity`, `com.camnam.app.ui.alarm.ChargerAlarmActivity`, `NotificationCompatExt`)
  - **Refs:** `UI_UX_SPEC.md §4.1, §4.2, §4.4`, `ARCHITECTURE.md §3.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest`

- [ ] **T-31: Build External Surfaces — Home Widgets / Pinned Shortcuts & Quick Settings Tile (`CamNamTileService`)**
  - **Target:** `src/main` | `src/direct` (`com.camnam.app.service.CamNamTileService`, Quick Stealth Record Widget/Shortcut, `direct`-only 3-Tap SOS Widget/Shortcut)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 4.3 & Exit Gates)`, `UI_UX_SPEC.md §4.3`, `ARCHITECTURE.md §3.1, §4.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` + UI smoke test verifying RTL rendering, global Safe Simulation banner, and zero restricted/dead UI controls in `play`

---

## Phase 5 — Hardening, Battery Audit & Real-Device OEM Sign-Off

- [ ] **T-32: Harden Release R8/ProGuard Rules & Verify Signed `directRelease` / `playRelease` Artifacts**
  - **Target:** `src/main` | `src/direct` | `src/play` | `CI` (`app/proguard-rules.pro`, release APK & Play AAB)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5.4), §2.3, §5.3`, `ARCHITECTURE.md §1.4, §1.5`
  - **Done Gate:** `./gradlew assembleDirectRelease bundlePlayRelease assemblePlayRelease`, `scripts/verify_apk_invariants.sh` passes on both release APKs, and `apksigner verify --verbose --print-certs` confirms V2/V3 production signatures

- [ ] **T-33: Execute Hardware Preemption & Edge-Case Verification (`TC-PRE-01` – `TC-PRE-06`)**
  - **Target:** `src/main` | `src/direct` (Physical device verification: 3% battery, `< 250 MB` storage, 3x intruder during record, `CALL` vs `ALARM`, SOS vs record, `ALARM` vs record)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5.1), §3 (TC-PRE-01..TC-PRE-06)`
  - **Done Gate:** `TC-PRE-01` through `TC-PRE-06` all marked **PASS** on physical hardware with playable `.cnv` outputs, `0` leaked WakeLocks (`adb shell dumpsys power`), and zero camera/mic collisions in `logcat`

- [ ] **T-34: Execute Hardware Preemption & Edge-Case Verification (`TC-PRE-07` – `TC-PRE-12`)**
  - **Target:** `src/main` | `src/direct` (Physical device verification: `REMOTE_WIPE` SIM affinity, `SAFE_STOP`, 60s cooldown, Safe Simulation zero-external-effect, missing SAW/FGS block on API 34–36, reboot `ProcessRestartReconcile`)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5.1), §3 (TC-PRE-07..TC-PRE-12)`
  - **Done Gate:** `TC-PRE-07` through `TC-PRE-12` all marked **PASS** with `0` real SMS/calls in `dumpsys isms` during `TC-PRE-10` and `0` remaining vault files after real `TC-PRE-07` wipe

- [ ] **T-35: Execute 12–24 Hour `adb` Battery Soak & 5-Minute Chronometer Notification Audit**
  - **Target:** `src/direct` (Physical soak on `>= 2` OEMs including at least one aggressive-kill OEM)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5.2), §4.1–§4.4`
  - **Done Gate:** `adb shell dumpsys power`, `dumpsys location`, `dumpsys batterystats com.camnam.app`, and `dumpsys notification --noredact` pass all 8 numeric thresholds in `BUILD_AND_TEST_PLAN.md §4.4` (`0` idle WakeLocks/GPS/network bytes, `< 1.0%` 24h drain, `usesChronometer=true` with `0` per-second updates)

- [ ] **T-36: Complete Android API 29–36 Tier Verification & 6-OEM Real-Device Sign-Off Matrix**
  - **Target:** `src/direct` | `src/play` (API 29–30, 31–33, 34–36 + Samsung, Xiaomi/Redmi/POCO, OnePlus/Oppo, Realme, Motorola, Google Pixel)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5.3), §5.1, §5.2`
  - **Done Gate:** All 3 API tiers (`§5.1`) and all 6 OEM profiles (`§5.2`) marked `[x] PASS` with verified banking/e-wallet coexistence and zero `AccessibilityService` conflicts

- [ ] **T-37: Execute Final Release Go / No-Go Sign-Off & Archive SHA-256 Checksum Manifest**
  - **Target:** `CI` (Release tag verification & artifact archival)
  - **Refs:** `BUILD_AND_TEST_PLAN.md §1 (Phase 5 Exit Gates), §5.3`
  - **Done Gate:** Zero `TODO`/`TBD` stubs across `src/main`, `src/direct`, `src/play`; green `.github/workflows/ci-verify.yml` on release commit; all 6 items in `BUILD_AND_TEST_PLAN.md §5.3` checked; `sha256sum` manifest archived for `directRelease` APK and `playRelease` AAB/APK
