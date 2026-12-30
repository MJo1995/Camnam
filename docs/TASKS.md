# CamNam — AI-Agent Execution Tracker (`docs/TASKS.md`)

> **Agent Execution Protocol**
> 1. Execute **exactly one** unchecked `[ ]` task per session in strict sequential order (`T-01` → `T-44`), unless the user explicitly overrides the target task.
> 2. Before editing any code, read `AGENTS.md` plus **only** the specification documents and sections cited in that task's **Refs** field.
> 3. Implement the full task scope and its required unit/instrumented tests cleanly with zero out-of-scope additions or `TODO` stubs. Register each Android component in `AndroidManifest.xml` inside the task that creates it so every single commit compiles cleanly on **both** `direct` and `play`.
> 4. Run the task's exact **Done Gate** command(s) (including dual-flavor tests, debug APK assembly, and `scripts/verify_apk_invariants.sh` from `T-03` onward) and confirm a 100% pass with zero security, flavor, or lint regressions.
> 5. Flip `[ ]` to `[x]` for that single completed task, summarize the verification output, and **stop** immediately.
> 6. Tasks prefixed with **`[Manual / Physical Device QA]`** (`T-40`–`T-43`) require physical Android OEM devices and must be executed/signed off by the user on real hardware.

*(Canonical screen IDs `S01`–`S12` and external surfaces follow `docs/UI_UX_SPEC.md`; state contracts follow `docs/STATE_AND_INTERACTIONS.md`; flavor/engine architecture follows `docs/ARCHITECTURE.md`; verification gates follow `docs/BUILD_AND_TEST_PLAN.md`.)*

## Recommended Orchestrator Session Map (11 Clean Chats — 3–5 Tasks Each)

To keep context lean and accuracy at maximum without mid-session context bloat, run each slice below in its own fresh chat (1 commit per task, stopping cleanly at the slice boundary):

| Session | Task Slice | Tasks | Scope & Architectural Milestone |
| :--- | :--- | :---: | :--- |
| **Chat 1** | `T-01` → `T-03` | 3 | Gradle skeleton, multi-flavor manifests/gateway DI, CI & `aapt2` invariant gates |
| **Chat 2** | `T-04` → `T-07` | 4 | Keystore, `.cnv` `VaultCryptoEngine`, `PinHasher`, Tink DataStore repos, `VaultAuthGate`, `LicenseEngine` |
| **Chat 3** | `T-08` → `T-10` | 3 | API 29–36 `CompatLayer`, `SafetyCoordinator` FSM & full preemption matrix tests *(Phase 1 Complete)* |
| **Chat 4** | `T-11` → `T-13` | 3 | Unified `LocationEngine`, pure-Kotlin `PowerTriggerEngine`, `WatchdogService` & `BootCompletedReceiver` |
| **Chat 5** | `T-14` → `T-16` | 3 | `RecordingEngine`/Camera2, `RecordingService`/Media3 `VaultDataSource`, `AlarmService` & `SafetyTimer` *(Phase 2 Complete)* |
| **Chat 6** | `T-17` → `T-20` | 4 | Zero-URL 2-SMS parser/formatter/engine/simulation, `SosTrackingService`/Call, `DeviceAdmin` & `IntruderPhotoCapture` |
| **Chat 7** | `T-21` → `T-23` | 3 | SMS anti-theft wiring & `RemoteWipe`, SIM monitor & two-stage Battery alerts, `1x1` Trampoline & Shizuku *(Phase 3 Complete)* |
| **Chat 8** | `T-24` → `T-28` | 5 | Dark-first Material 3 theme/navigation, shared EN/AR strings & lint parity, screens `S01`–`S04` |
| **Chat 9** | `T-29` → `T-33` | 5 | Screens `S05`–`S09` (Vault + Media3 Player, SOS, Safety Timer, Anti-Theft Center, Battery Alerts) |
| **Chat 10** | `T-34` → `T-36` | 3 | Screens `S10`–`S12` (Readiness Shield + OEM profiles, Safe Simulation Mode, Settings & Neutral Presence) |
| **Chat 11** | `T-37` → `T-39` | 3 | Lock-screen overlays (`RecoveryLockActivity`, `ChargerAlarmActivity`), Widgets/QS Tile, R8 & signed release hardening *(Code Complete)* |
| **Device QA** | `T-40` → `T-44` | 5 | Physical OEM device QA (`T-40`–`T-43`) + Final Release Go/No-Go sign-off (`T-44`) |

---

## Phase 1 — Foundation, Product Flavors, CI & Security Core

- [x] **T-01: Initialize Clean-Room Gradle Skeleton, Dependency Allowlist, Fail-Fast Signing & Base Resources**
  - **Target:** `src/main` | `src/direct` | `src/play` (`settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml` incl. `kotlinx-serialization-json` + KSP, `app/build.gradle.kts` with `buildFeatures { compose = true; buildConfig = true }`, `app/proguard-rules.pro`, `com.camnam.app.CamNamApplication` with API 36 debug `StrictMode` BAL detection, minimal placeholder `com.camnam.app.ui.MainActivity`, `res/xml/data_extraction_rules.xml`, minimal paired `res/values/strings.xml` & `res/values-ar/strings.xml`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.1)`, `docs/ARCHITECTURE.md §1.1, §1.3, §1.4`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` exits `0`, and running `./gradlew assembleDirectRelease` with unset `CAMNAM_KEYSTORE_*` env vars fails fast with `"FAIL-FAST SIGNING GUARD"`

- [x] **T-02: Configure Base Multi-Flavor AndroidManifests & Flavor Gateway DI Contracts**
  - **Target:** `src/main` | `src/direct` | `src/play` (base `AndroidManifest.xml` x3 with permissions, `tools:node="remove"` network/Play strips, `allowBackup="false"`, `dataExtractionRules`, `CamNamApplication`, & `MainActivity` only; `com.camnam.app.gateway.*`; `com.camnam.app.di.*`; `DirectCapabilities` + clean temporary `direct` gateway stubs until Phase 3; `PlayCapabilities` + `NoOpFlavorGateways`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.1)`, `docs/ARCHITECTURE.md §1.2, §6.1–§6.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` exits `0` with `tools:node="remove"` network blocks, `allowBackup="false"`, zero location/restricted permissions in `play`, and clean Hilt injection on both flavors

- [x] **T-03: Implement GitHub Actions CI Pipeline & Automated `aapt2` (Permissions + `xmltree`) / Dependency / Parity Gates**
  - **Target:** `CI` (`.github/workflows/ci-verify.yml`, `scripts/verify_apk_invariants.sh`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.2), §2.2, §2.3`, `docs/ARCHITECTURE.md §1.5`
  - **Done Gate:** `scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play` passes with exit `0`, AR/EN `<string>` + `<plurals>` parity script passes, and dependency allowlist guard finds zero forbidden libraries

- [x] **T-04: Implement Hardware `KeystoreManager`, `CNV001` Streaming `VaultCryptoEngine` & `VideoThumbnailGenerator`**
  - **Target:** `src/main` (`com.camnam.app.crypto.KeystoreManager`, `VaultCryptoEngine`, `VaultStreamFormat`, `VideoThumbnailGenerator`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `docs/ARCHITECTURE.md §2.3, §2.4, §5.1, §5.3`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.VaultCryptoEngineTest" && ./gradlew assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-05: Implement `PinHasher`, `EncryptedDataStoreFactory` & Tink-Encrypted DataStore Repositories**
  - **Target:** `src/main` (`com.camnam.app.crypto.PinHasher`, `EncryptedDataStoreFactory`; `com.camnam.app.data.SecurityPreferencesRepo`, `ConfigPreferencesRepo`, `RuntimeStateRepo`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `docs/ARCHITECTURE.md §2.4, §5.1–§5.3`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.PinHasherTest" && ./gradlew assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-06: Implement `VaultAuthGate`, `VaultRepository` (`vault_index.cnv`) & `SimulationLogStore`**
  - **Target:** `src/main` (`com.camnam.app.crypto.VaultAuthGate`; `com.camnam.app.data.VaultRepository`, `SimulationLogStore`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.3)`, `docs/ARCHITECTURE.md §2.4, §5.1`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest && ./gradlew assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-07: Implement Offline Ed25519 `LicenseEngine`**
  - **Target:** `src/main` (`com.camnam.app.crypto.LicenseEngine` — deterministic `XXXX-XXXX-XXXX-XXXX` 80-bit Crockford Base32 device code + replaceable dev Ed25519 public key)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.3), §2.1`, `docs/ARCHITECTURE.md §2.7`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.crypto.LicenseEngineTest" && ./gradlew assembleDirectDebug assemblePlayDebug`

- [x] **T-08: Implement Versioned API 29–36 `CompatLayer` & `OemReadinessRegistry`**
  - **Target:** `src/main` (`com.camnam.app.compat.CompatLayer`, `LocationCompat`, `NotificationCompatExt`, `ServiceCompatExt`, `SimCompat`, `TileCompat`, `BalCompat`, `OemReadinessRegistry`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.4), §5.1`, `docs/ARCHITECTURE.md §4.1, §4.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-09: Implement Pure-Kotlin `SafetyCoordinator` FSM Contracts & `CooldownGuard`**
  - **Target:** `src/main` (`com.camnam.app.coordinator.ModePriority`, `HardwareLease`, `TriggerSource`, `SafetyState` incl. `FlushingMedia` & `SafetyTimerAlarm`, `SafetyEvent`, `TelemetryState`, `SafetySnapshot`, `PersistedRuntimeState`, `CooldownGuard`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.4), §2.1`, `docs/STATE_AND_INTERACTIONS.md §1, §5.2`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.coordinator.CooldownGuardTest" && ./gradlew assembleDirectDebug assemblePlayDebug`

- [x] **T-10: Implement Serialized `SafetyCoordinator` Reducer, `RecentsVisibilityController` & Full Preemption Matrix Tests**
  - **Target:** `src/main` (`com.camnam.app.coordinator.SafetyCoordinator`, `RecentsVisibilityController`, `SafetyCoordinatorTest`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 1.4 & Exit Gates), §2.1`, `docs/ARCHITECTURE.md §2.1`, `docs/STATE_AND_INTERACTIONS.md §1–§5`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.coordinator.SafetyCoordinatorTest" --tests "com.camnam.app.coordinator.CooldownGuardTest" && ./gradlew assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

---

## Phase 2 — Core Shared Engines & Passive Watchdog

- [x] **T-11: Implement Unified Offline `LocationEngine`, `FixQualityScorer` & `CellTowerReader`**
  - **Target:** `src/main` (`com.camnam.app.engine.location.LocationEngine`, `LocationFix`, `FixQualityScorer`, `CellTowerReader`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.1), §2.1`, `docs/ARCHITECTURE.md §2.2`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.engine.location.FixQualityScorerTest" --tests "com.camnam.app.engine.location.LocationEngineTest" && ./gradlew assembleDirectDebug assemblePlayDebug`

- [x] **T-12: Implement Pure-Kotlin `PowerTriggerEngine` (Zero Android Imports)**
  - **Target:** `src/main` (`com.camnam.app.engine.power.PowerTriggerEngine`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.4), §2.1`, `docs/ARCHITECTURE.md §2.6`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.engine.power.PowerTriggerEngineTest" && ./gradlew assembleDirectDebug assemblePlayDebug`

- [x] **T-13: Implement Event-Driven `WatchdogService` (`specialUse`), `ChargerConnectionReceiver` & Shared `BootCompletedReceiver`**
  - **Target:** `src/main` (`com.camnam.app.service.WatchdogService` — continuous 24/7 in `direct`, on-demand ONLY while Charger Alarm is armed in `play`; `com.camnam.app.receiver.ChargerConnectionReceiver`, `com.camnam.app.receiver.BootCompletedReceiver`, manifest entries in `src/main/AndroidManifest.xml`, `BootReconcileTest`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.2)`, `docs/ARCHITECTURE.md §3.1, §3.3, §4.1, §6.1`, `docs/STATE_AND_INTERACTIONS.md §5.3`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.receiver.BootReconcileTest" && ./gradlew assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-14: Implement `RecordingEngine`, `Camera2SessionController`, `ChunkSegmentManager` & `StorageBatteryGuard`**
  - **Target:** `src/main` (`com.camnam.app.engine.recording.RecordingEngine`, `Camera2SessionController`, `ChunkSegmentManager`, `StorageBatteryGuard` with recording-scoped `ACTION_BATTERY_CHANGED`, `RecordingConfig`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.3)`, `docs/ARCHITECTURE.md §2.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-15: Implement `RecordingService` (Chronometer FGS), Media3 Offline `VaultDataSource` & Instrumented Recording Test**
  - **Target:** `src/main` (`com.camnam.app.service.RecordingService`, `com.camnam.app.crypto.VaultDataSource`, `src/main/AndroidManifest.xml` service entry, `src/androidTest/.../RecordingVaultInstrumentedTest`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.3 & Exit Gates), §2.1`, `docs/ARCHITECTURE.md §2.3, §2.4, §3.1, §6.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug assembleDirectDebugAndroidTest testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play` *(device execution of `RecordingVaultInstrumentedTest` verified in `T-40`)*

- [x] **T-16: Implement `SirenStrobeEngine`, `AlarmService` (with `WatchdogService` Fallback) & Shared Exact `SafetyTimerEngine` + `SafetyTimerAlarmReceiver`**
  - **Target:** `src/main` (`com.camnam.app.engine.alarm.SirenStrobeEngine`, `com.camnam.app.service.AlarmService`, `com.camnam.app.engine.timer.SafetyTimerEngine`, `com.camnam.app.receiver.SafetyTimerAlarmReceiver`, manifest entries in `src/main/AndroidManifest.xml`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.5 & Exit Gates)`, `docs/ARCHITECTURE.md §3.1, §3.3, §6.1`, `docs/STATE_AND_INTERACTIONS.md §2.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

---

## Phase 3 — `direct` Flavor Safety & Anti-Theft Engines

- [x] **T-17: Implement Pure-Kotlin `SmsCommandParser`, `SmsMessageFormatter` (Zero-URL 2-SMS) & `SmsRateLimiter`**
  - **Target:** `src/direct` (`com.camnam.app.direct.sms.SmsCommandParser`, `SmsMessageFormatter` enforcing zero `http://`/`https://` URLs + `<= 150` pure GSM-7 EN / `<= 70` UCS-2 AR single-segment alerts + raw coordinates SMS #2, `SmsRateLimiter`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.1), §2.1`, `docs/ARCHITECTURE.md §2.5`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.sms.SmsCommandParserTest" --tests "com.camnam.app.direct.sms.SmsMessageFormatterTest" && ./gradlew testPlayDebugUnitTest assembleDirectDebug assemblePlayDebug`

- [x] **T-18: Implement `SmsEngine`, `SimulationSmsDecorator`, `SmsCommandReceiver` & SMS DI Binding**
  - **Target:** `src/direct` (`com.camnam.app.direct.sms.SmsEngine`, `SimulationSmsDecorator`, `SmsCommandReceiver`, `com.camnam.app.di.FlavorBindingsModule`, `src/direct/AndroidManifest.xml` receiver entry)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.1), §2.1`, `docs/ARCHITECTURE.md §2.5, §3.1, §6.2`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.sms.SmsEngineTest" --tests "com.camnam.app.direct.sms.SimulationSmsDecoratorTest" && ./gradlew testPlayDebugUnitTest assembleDirectDebug assemblePlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-19: Implement `SosTrackingService` & `DirectCallDispatchGateway`**
  - **Target:** `src/direct` (`com.camnam.app.direct.sos.SosTrackingService`, `com.camnam.app.direct.call.DirectCallDispatchGateway`, `src/direct/AndroidManifest.xml` service entry)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.2)`, `docs/ARCHITECTURE.md §2.2, §3.1, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-20: Implement Device Admin (`CamNamDeviceAdminReceiver`, `DirectDeviceAdminGateway`) & `IntruderPhotoCapture`**
  - **Target:** `src/direct` (`com.camnam.app.direct.admin.CamNamDeviceAdminReceiver` using 3-arg `onPasswordFailed`/`onPasswordSucceeded(context, intent, user)` checking `user == Process.myUserHandle()`, `DirectDeviceAdminGateway` with `RecoveryLockLauncher` contract, `IntruderPhotoCapture`, `src/direct/res/xml/device_admin_policies.xml`, `src/direct/AndroidManifest.xml` receiver entry)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.3)`, `docs/ARCHITECTURE.md §1.2, §3.1, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-21: Wire SMS Anti-Theft Command Handlers (`ALARM`, `LOCK`, `CALL`, `WIPE`, `STATUS`, `STOP`)**
  - **Target:** `src/direct` & `src/main` (`SafetyCoordinator` effect wiring for all 8 SMS commands, `RemoteWipe` cryptographic + physical purge with Safe Simulation guard)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.4), §2.1`, `docs/ARCHITECTURE.md §2.1, §5.4`, `docs/STATE_AND_INTERACTIONS.md §2–§4`
  - **Done Gate:** `./gradlew testDirectDebugUnitTest testPlayDebugUnitTest --tests "com.camnam.app.coordinator.SafetyCoordinatorTest" && ./gradlew testDirectDebugUnitTest --tests "com.camnam.app.direct.sms.SimulationSmsDecoratorTest" && ./gradlew assembleDirectDebug assemblePlayDebug`

- [x] **T-22: Implement `DirectSimMonitorGateway` (`OnSubscriptionsChangedListener`) & Two-Stage `BatteryAlertReceiver` / `DirectBatteryAlertGateway`**
  - **Target:** `src/direct` (`com.camnam.app.direct.sim.DirectSimMonitorGateway` — zero static `SIM_STATE_CHANGED`; `com.camnam.app.direct.battery.BatteryAlertReceiver` & `DirectBatteryAlertGateway` — two-stage `ACTION_BATTERY_LOW` gate for `5–15%` threshold; `FlavorBindingsModule` bindings)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.5), §2.1`, `docs/ARCHITECTURE.md §3.1, §4.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-23: Implement Android 14–16 `1x1` `LockScreenTrampolineActivity` & `ShizukuRemoteGpsGateway`**
  - **Target:** `src/direct` (`com.camnam.app.direct.trampoline.LockScreenTrampolineActivity`, `DirectTrampolineLaunchGateway`, `com.camnam.app.direct.shizuku.ShizukuRemoteGpsGateway`, `src/direct/AndroidManifest.xml` activity entry + trampoline theme)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 3.6 & Exit Gates)`, `docs/ARCHITECTURE.md §3.2, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

---

## Phase 4 — Jetpack Compose UI, Readiness Shield & External Surfaces

- [x] **T-24: Implement Dark-First Material 3 Design System, Offline System Typography & `MainActivity` Navigation Shell**
  - **Target:** `src/main` (`com.camnam.app.ui.theme.*`, `com.camnam.app.ui.navigation.*` `@Serializable` routes, `com.camnam.app.ui.MainActivity` `MainShell` with persistent Safe Simulation amber banner, active `SafetyState`/`TelemetryState` banner, and flavor-adaptive 4-tab `NavigationBar`/`NavigationRail`)
  - **Refs:** `docs/UI_UX_SPEC.md §1.1–§1.4, §2.1–§2.3, §5.1–§5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [x] **T-25: Author Shared Core Bilingual Strings (`<string>` + `<plurals>`), Neutral Monochrome Icons & Lint Parity Enforcement**
  - **Target:** `src/main` (`app/src/main/res/values/strings.xml`, `app/src/main/res/values-ar/strings.xml`, neutral monochrome drawables, `MissingTranslation`/`ExtraTranslation` lint error config in `app/build.gradle.kts`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 4.2 & Exit Gates), §2.2`, `docs/UI_UX_SPEC.md §1.4`
  - **Done Gate:** `./gradlew lintDirectDebug lintPlayDebug assembleDirectDebug assemblePlayDebug` passes with zero `MissingTranslation`/`ExtraTranslation` errors and the AR/EN `<string>` + `<plurals>` parity script exits `0`

- [x] **T-26: Build Onboarding & Privacy Pledge (`S01`) and Offline License Activation (`S02`)**
  - **Target:** `src/main` (`com.camnam.app.ui.onboarding.OnboardingScreen`, `LicenseActivationScreen`, ViewModel, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.1, §3 (S01, S02)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && ./gradlew lintDirectDebug lintPlayDebug`

- [x] **T-27: Build Vault PIN & Biometric Setup (`S03`)**
  - **Target:** `src/main` (`com.camnam.app.ui.onboarding.VaultPinSetupScreen` — `FLAG_SECURE`, custom LTR 6-digit keypad, `BiometricPrompt` enrollment, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.1, §3 (S03)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && ./gradlew lintDirectDebug lintPlayDebug`

- [x] **T-28: Build Home / Stealth Record Dashboard (`S04`)**
  - **Target:** `src/main` (`com.camnam.app.ui.record.*` — `S04`, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S04), §5.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-29: Build Encrypted Private Vault & Secure Media3 Player (`S05`, `VaultPlayer`)**
  - **Target:** `src/main` (`com.camnam.app.ui.vault.*` — `S05`, `VaultLockGate`, `VaultMediaViewer` backed by Media3 `ExoPlayer` + `VaultDataSource`, SAF export, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S05), §5.1`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-30: Build Emergency SOS Dashboard, Countdown & Active Tracking Modals (`S06`, `direct` only)**
  - **Target:** `src/direct` (`com.camnam.app.ui.sos.*` — `S06`, `SosCountdownScreen`, `SosActiveScreen`, custom `Intent.ACTION_PICK` `CommonDataKinds.Phone.CONTENT_TYPE` contact picker with zero `READ_CONTACTS`, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S06), §5.1`, `docs/ARCHITECTURE.md §1.3`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play` (confirming `S06` routes omitted in `play` and zero `READ_CONTACTS`)

- [x] **T-31: Build Automatic Safety Timer Screen (`S07`)**
  - **Target:** `src/main` (`com.camnam.app.ui.timer.*` — `S07`, `+15 min` `UiExtendSafetyTimer`, `SafetyTimerAlarm` `play` UI + manual share prompt, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S07), §5.1, §5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-32: Build Anti-Theft Control Center (`S08`)**
  - **Target:** `src/main` (`com.camnam.app.ui.antitheft.*` — `S08` shared Charger/Siren/Diagnostics + `FlavorCapabilities`-gated SMS/Admin/SIM/Shizuku sections, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S08)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` (confirming restricted cards omitted in `play`)

- [x] **T-33: Build Battery & Safe-Charging Alerts Screen (`S09`, `direct` only)**
  - **Target:** `src/direct` (`com.camnam.app.ui.antitheft.BatteryAlertsScreen` — `S09` with `5%–15%` slider & Zero-URL 2-SMS delivery copy, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S09)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest` (confirming `S09` route omitted in `play`)

- [x] **T-34: Build Readiness Shield Dashboard (`S10`) with OEM Profiles & Conflict Guides**
  - **Target:** `src/main` (`com.camnam.app.ui.readiness.*` — `S10`, flavor & API-filtered checks, API 33–36 Restricted Settings guide, 4x Power conflict guide, `OemReadinessRegistry` cards, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S10)`, `docs/ARCHITECTURE.md §4.1, §4.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-35: Build Safe Simulation Mode & Event Log (`S11`)**
  - **Target:** `src/main` (`com.camnam.app.ui.simulation.*` — `S11`, flavor-filtered trigger grid, simulated SMS bottom sheet picker, live `SimulationLogStore` feed, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S11), §5.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-36: Build Settings & Neutral Presence (`S12`)**
  - **Target:** `src/main` (`com.camnam.app.ui.settings.*` — `S12`, live bilingual switcher, neutral notification title/icon preview, `direct`-only 4x Power selector, Vault security, 0% Internet box, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §2.3, §3 (S12)`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest`

- [x] **T-37: Build Lock-Screen Overlays (`RecoveryLockActivity`, `ChargerAlarmActivity`) & Neutral FGS Notifications**
  - **Target:** `src/main` | `src/direct` (`com.camnam.app.direct.admin.RecoveryLockActivity` + wire `RecoveryLockLauncher`, `com.camnam.app.ui.alarm.ChargerAlarmActivity`, `NotificationCompatExt`, manifest entries in `src/main` & `src/direct`, EN/AR strings)
  - **Refs:** `docs/UI_UX_SPEC.md §4.1, §4.2, §4.4`, `docs/ARCHITECTURE.md §3.1, §6.1, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play`

- [ ] **T-38: Build External Surfaces — Home Widgets (`AppWidgetProvider` + `RemoteViews`), Pinned Shortcuts & `CamNamTileService`**
  - **Target:** `src/main` | `src/direct` (`com.camnam.app.service.CamNamTileService`, `com.camnam.app.widget.QuickRecordWidgetProvider`, `com.camnam.app.direct.widget.Sos3TapWidgetProvider`, widget XML/layouts, manifest entries, EN/AR strings)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 4.3 & Exit Gates)`, `docs/UI_UX_SPEC.md §4.3`, `docs/ARCHITECTURE.md §3.1, §4.1, §6.1, §6.2`
  - **Done Gate:** `./gradlew assembleDirectDebug assemblePlayDebug testDirectDebugUnitTest testPlayDebugUnitTest lintDirectDebug lintPlayDebug && scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct && scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play` + AR/EN `<string>` & `<plurals>` parity check passes + UI smoke test verifies RTL rendering, global Safe Simulation banner, and zero restricted/dead UI controls in `play`

---

## Phase 5 — Hardening, Battery Audit & Real-Device OEM Sign-Off

- [ ] **T-39: Harden Release R8/ProGuard Rules & Verify Signed `directRelease` / `playRelease` Artifacts**
  - **Target:** `src/main` | `src/direct` | `src/play` | `CI` (`app/proguard-rules.pro`, release APK & Play AAB, 16 KB page-size alignment check if native `.so` present)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 5.4), §2.3, §5.3`, `docs/ARCHITECTURE.md §1.4, §1.5`
  - **Done Gate:** `./gradlew assembleDirectRelease bundlePlayRelease assemblePlayRelease`, `scripts/verify_apk_invariants.sh` passes on both release APKs, and `apksigner verify --verbose --print-certs` confirms V2/V3 production signatures

- [ ] **T-40: `[Manual / Physical Device QA]` Execute `RecordingVaultInstrumentedTest` & Hardware Preemption Verification (`TC-PRE-01` – `TC-PRE-06`)**
  - **Target:** `src/main` | `src/direct` (Physical device verification: 5s encrypted recording + `VaultDataSource` playback, 3% battery, `< 250 MB` storage, 3x intruder during record, `CALL` vs `ALARM`, SOS vs record, `ALARM` vs record)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 2.3 & Phase 5.1), §3 (TC-PRE-01..TC-PRE-06)`
  - **Done Gate:** `connectedDirectDebugAndroidTest` passes `RecordingVaultInstrumentedTest`, and `TC-PRE-01` through `TC-PRE-06` all marked **PASS** on physical hardware with playable `.cnv` outputs, `0` leaked WakeLocks (`adb shell dumpsys power`), and zero camera/mic collisions in `logcat`

- [ ] **T-41: `[Manual / Physical Device QA]` Execute Hardware Preemption & Edge-Case Verification (`TC-PRE-07` – `TC-PRE-12`)**
  - **Target:** `src/main` | `src/direct` (Physical device verification: `REMOTE_WIPE` SIM affinity, `SAFE_STOP`, 60s cooldown, Safe Simulation zero-external-effect, missing SAW/FGS block on API 34–36, reboot `ProcessRestartReconcile`)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 5.1), §3 (TC-PRE-07..TC-PRE-12)`
  - **Done Gate:** `TC-PRE-07` through `TC-PRE-12` all marked **PASS** with `0` real SMS/calls in `dumpsys isms` during `TC-PRE-10` and `0` remaining vault files after real `TC-PRE-07` wipe

- [ ] **T-42: `[Manual / Physical Device QA]` Execute 12–24 Hour `adb` Battery Soak & 5-Minute Chronometer Notification Audit**
  - **Target:** `src/direct` (Physical soak on `>= 2` OEMs including at least one aggressive-kill OEM)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 5.2), §4.1–§4.4`
  - **Done Gate:** `adb shell dumpsys power`, `dumpsys location`, `dumpsys batterystats com.camnam.app`, and `dumpsys notification --noredact` pass all 8 numeric thresholds in `docs/BUILD_AND_TEST_PLAN.md §4.4` (`0` idle WakeLocks/GPS/network bytes, `< 1.0%` 24h drain, `usesChronometer=true` with `0` per-second updates)

- [ ] **T-43: `[Manual / Physical Device QA]` Complete Android API 29–36 Tier Verification & 6-OEM Real-Device Sign-Off Matrix**
  - **Target:** `src/direct` | `src/play` (API 29–30, 31–33, 34–36 + Samsung, Xiaomi/Redmi/POCO, OnePlus/Oppo, Realme, Motorola, Google Pixel)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 5.3), §5.1, §5.2`
  - **Done Gate:** All 3 API tiers (`§5.1`) and all 6 OEM profiles (`§5.2`) marked `[x] PASS` with verified banking/e-wallet coexistence and zero `AccessibilityService` conflicts

- [ ] **T-44: Execute Final Release Go / No-Go Sign-Off & Archive SHA-256 Checksum Manifest**
  - **Target:** `CI` (Release tag verification & artifact archival)
  - **Refs:** `docs/BUILD_AND_TEST_PLAN.md §1 (Phase 5 Exit Gates), §5.3`
  - **Done Gate:** Zero `TODO`/`TBD` stubs across `src/main`, `src/direct`, `src/play`; green `.github/workflows/ci-verify.yml` on release commit; all 6 items in `docs/BUILD_AND_TEST_PLAN.md §5.3` checked; `sha256sum` manifest archived for `directRelease` APK and `playRelease` AAB/APK
