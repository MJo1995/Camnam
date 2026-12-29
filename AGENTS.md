# AGENTS.md — CamNam Execution Constitution

**Target:** CamNam (`com.camnam.app`) — 100% offline Android 10–16 (`minSdk = 29`, `targetSdk = 36`, `compileSdk = 36`) personal safety, stealth background recording, encrypted vault, and anti-theft app.  
**Stack:** Kotlin 2.1+, Coroutines/Flow, Jetpack Compose (Material 3, RTL/LTR), Hilt DI, Camera2 + MediaRecorder, Tink AEAD/Ed25519, Android Keystore.

---

## 1. Mission & Spec Hierarchy

Read the specification suite in this exact order before creating or editing any file:
1. `docs/PRD.md` — Product invariants, P1–P5 priority rules, functional & battery requirements.
2. `docs/ARCHITECTURE.md` — Package layout, flavors (`direct` / `play`), engines, manifests, `CompatLayer`.
3. `docs/STATE_AND_INTERACTIONS.md` — `SafetyCoordinator` FSM, hardware leases, preemption & edge-case matrix.
4. `docs/UI_UX_SPEC.md` — Dark-first Material 3 tokens, `S01`–`S12` screens, RTL/LTR rules, state-to-UI mapping.
5. `docs/BUILD_AND_TEST_PLAN.md` — 5-phase build order, OEM/API test matrix, and verification gates.
6. `docs/TASKS.md` — Sequential one-task-per-session execution tracker (`T-01` → final task) with exact targets, refs, and Done Gates.

### Non-Negotiable Ground Rules
- **100% Clean-Room Rule:** Write every file, class, and resource fresh from scratch under `com.camnam.app`. Never copy, port, import, or reference any previous or legacy repository.
- **Specs Are Law:** Never invent architecture, screens, permissions, or state transitions absent from the specs. If a spec conflict or blocker appears, stop and surface it explicitly instead of guessing.
- **Single-Repo Flavors:** Isolate shared core + Play-safe code in `src/main`; telephony/SMS/Call/Location/Device Admin/SIM/Battery-SMS/4x-Power trampoline/Shizuku in `src/direct`; Play-compliant no-op bindings in `src/play`.

---

## 2. Absolute Red Lines (Zero-Tolerance Bans)

Violating any item below is an automatic build failure:
- **Zero Network Permissions or SDKs:** NEVER add `INTERNET`, `ACCESS_NETWORK_STATE`, or `ACCESS_WIFI_STATE`. Keep all three stripped via `tools:node="remove"` in `src/main/AndroidManifest.xml`. NEVER add `okhttp`, `retrofit`, `ktor-client`, Firebase, Crashlytics, analytics SDKs, downloadable Google Fonts, or `media3-datasource-okhttp`/`cronet`.
- **No `AccessibilityService` or GMS Location:** NEVER declare `AccessibilityService` / `BIND_ACCESSIBILITY_SERVICE` (use event-driven `WatchdogService` with `foregroundServiceType="specialUse"`). NEVER add `com.google.android.gms:play-services-location`.
- **No Deprecated Crypto:** NEVER add `androidx.security:security-crypto` (`EncryptedFile` / `EncryptedSharedPreferences`). Use direct Android Keystore + `javax.crypto.Cipher` (AES-256-GCM `.cnv` streaming) for vault media, Jetpack DataStore + Google Tink AEAD (`AndroidKeysetManager`) for preferences, and Tink `Ed25519Verify` for offline licensing.
- **No Cloud Backup or Plaintext Shared Media:** NEVER set `android:allowBackup="true"` (must stay `android:allowBackup="false"`, `android:fullBackupContent="false"`, plus `android:dataExtractionRules` on API 31+). NEVER write plaintext vault videos, thumbnails, or intruder photos to shared storage or `MediaStore`—store strictly in `filesDir` with `.nomedia`; export only via explicit authenticated SAF (`ACTION_CREATE_DOCUMENT`).
- **No Idle Battery Drain or Polling:** NEVER acquire `PARTIAL_WAKE_LOCK` in `IDLE`. NEVER call continuous `requestLocationUpdates()` in `IDLE`. NEVER run polling loops or timers in `WatchdogService`. NEVER keep `ACTION_BATTERY_CHANGED` permanently registered in `IDLE` (use the two-stage `ACTION_BATTERY_LOW` gate; register `ACTION_BATTERY_CHANGED` only while `<= 15%` or during active `StealthRecord`). NEVER run 1-second notification `notify()` or `file.length()` polling loops during recording.
- **No Flavor Leakage:** NEVER leak `direct` permissions (`SEND_SMS`, `RECEIVE_SMS`, `READ_SMS`, `CALL_PHONE`, `READ_PHONE_STATE`, `BIND_DEVICE_ADMIN`, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WRITE_SECURE_SETTINGS`, `ACCESS_BACKGROUND_LOCATION`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, Shizuku), receivers, activities, or UI controls into `src/main` or `src/play`. `src/main` may depend ONLY on `com.camnam.app.gateway.*` interfaces and `FlavorCapabilities`.
- **No Release Debug-Signing Fallback:** NEVER allow release Gradle tasks to fall back to debug signing; abort configuration immediately if `CAMNAM_KEYSTORE_PATH`, `CAMNAM_KEYSTORE_PASSWORD`, `CAMNAM_KEY_ALIAS`, or `CAMNAM_KEY_PASSWORD` is missing.
- **No Forbidden OS Patterns:** NEVER call `getIccId()` (use `SubscriptionManager` fingerprints). NEVER register a static manifest receiver for `SIM_STATE_CHANGED` (blocked on Android 8+; use `SubscriptionManager.OnSubscriptionsChangedListener` + `BootCompletedReceiver`). NEVER declare `READ_CONTACTS` (use `Intent.ACTION_PICK` with `CommonDataKinds.Phone.CONTENT_TYPE`). NEVER start `camera`/`microphone`/`location`/`mediaPlayback`/`phoneCall` FGS from `BOOT_COMPLETED` (start `specialUse` `WatchdogService` only — persistently in `direct`, and ONLY while Charger Alarm is armed in `play` — catching `ForegroundServiceStartNotAllowedException`). NEVER override deprecated 2-arg `DeviceAdminReceiver.onPasswordFailed(context, intent)` (use 3-arg `(context, intent, user)` checking `user == Process.myUserHandle()`). NEVER pass nested `Intent` extras (API 36 Intent Redirection); enforce `android:intentMatchingFlags="enforceIntentFilter"` and always use `PendingIntent.FLAG_IMMUTABLE`.

---

## 3. Core Architecture & Concurrency Guardrails

- **Single Hardware Authority (`SafetyCoordinator`):** Route EVERY hardware-owning action (Camera2, Microphone, Camera2 Torch, Standalone Torch, Alarm Audio, Voice Call) through `@Singleton SafetyCoordinator.dispatch(SafetyEvent)` enforcing P1–P5 mutual exclusion (`P1` Wipe/Safe Stop > `P2` SOS/Timer Escalation > `P3` SMS `ALARM`/`LOCK`/`CALL` > `P4` Stealth Record > `P5` Charger Alarm/Manual Siren/Intruder Capture). NEVER bypass `SafetyCoordinator` from Compose UI, Widgets, QS Tiles, or Receivers.
- **Non-Blocking Serialized Reducer & Release-Before-Acquire:** Serialize all state transitions on `Dispatchers.Default.limitedParallelism(1)` via a bounded FIFO `Channel` + `Mutex`. NEVER hold the reducer lock across blocking I/O or hardware teardown—enter `FlushingMedia` or an async state, run I/O on `Dispatchers.IO`, and match completions by `sessionId`. Release prior leases before acquiring new ones (e.g., silence `AlarmService` + `setTorchMode(false)` + 200ms audio settle before `CALLBACK_CALL`; close Camera2 before `setTorchMode`; toggle recording torch only via `CaptureRequest.FLASH_MODE_TORCH`).
- **Mandatory Safe Simulation Interceptor:** Route ALL outbound SMS (`SmsDispatchGateway`), calls (`CallDispatchGateway`), and `RemoteWipe` executions through the `Safe Simulation Mode` interceptor (`SimulationSmsDecorator` / simulation guard). When enabled, block real `SmsManager` sends, calls, and Keystore/vault erasure, and append entries to `SimulationLogStore`.
- **Atomic MP4 `moov` Flush & Chronometer:** On recording stop, preemption, low storage (`< 250 MB`), or `<= 3%` battery cutoff, finalize `MediaRecorder` (`stopRepeating` → `abortCaptures` → `mediaRecorder.stop()` → close Camera2 → encrypt staging chunk unless `discardStaging == true`) inside `withContext(NonCancellable + Dispatchers.IO)` while holding the `camnam:recording_flush` `PARTIAL_WAKE_LOCK` (always released in `finally`). Recording notifications MUST use `setUsesChronometer(true)`.
- **Dynamic Recents Hiding:** Call `activityManager.appTasks.forEach { it.setExcludeFromRecents(true) }` directly from `SafetyCoordinator` / active service ONLY while in `StealthRecord` or `SosActive` (preserving exclusion across `StealthRecord → FlushingMedia → Sos*`). Restore `setExcludeFromRecents(false)` on entering `Idle` and on cold process start so OEM users can apply **Lock in Recents**.
- **Unified Offline `LocationEngine`:** Route ALL location consumers (SOS, SMS `LOCATE`/`TRACK`, Intruder Alert, SIM Change, Low-Battery) through `LocationEngine` using platform `LocationManager` only (`FUSED_PROVIDER` + `GPS_PROVIDER` on API 31–36; `GPS_PROVIDER` + `NETWORK_PROVIDER` on API 29–30), 12–15s best-fix quality window with early exit, recent last-known fallback (`<= 10 min`), and `TelephonyManager` Cell Tower (`MCC/MNC/LAC/CID`) fallback.
- **Compat Isolation & Anti-Spam:** Encapsulate all `Build.VERSION.SDK_INT` checks inside `com.camnam.app.compat.*`. Enforce `CooldownGuard` (60s global SOS cooldown, 3s local debounce via `elapsedRealtime()`), `SmsRateLimiter` (6 segments/60s, 1.5s per-recipient spacing), multi-SIM reply affinity via incoming `subscriptionId`, and the **Zero-URL 2-SMS Single-Segment Protocol** (never embed `http://`/`https://` links in outbound SMS; SMS #1 = alert text `<= 70` chars Arabic UCS-2 or `<= 150` chars pure GSM-7 English with zero non-GSM symbols like `±`; SMS #2 = pure raw coordinates or Cell Tower tuple).

---

## 4. UI, Compose & Bilingual RTL/LTR Rules

- **Dark-First Material 3 (`UI_UX_SPEC.md`):** Build `S01`–`S12` and external overlays using `CamNamColors` OLED tokens (`SurfaceBase #0B0E12`, `SosCrimson #DC2626`, `SimulationAmber #F59E0B`, WCAG AA `>= 4.5:1`), `4dp` spacing grid, tonal stepping + `1dp` `OutlineVariant` strokes (no drop shadows), `>= 48dp` touch targets (`64–72dp` for hero safety triggers), `heightIn(min = ...)` for `2.0x` font scaling & Android 16 forced Arabic `elegantTextHeight`, mandatory Edge-to-Edge (`enableEdgeToEdge()` + `WindowInsets.safeDrawing`), Predictive Back (`BackHandler` / `OnBackPressedDispatcher`, never `onBackPressed()`), and `FLAG_SECURE` on Vault, PIN, and Lock-screen surfaces.
- **Zero Hardcoded Strings (100% EN/AR Parity):** Add every user-visible string simultaneously to BOTH `app/src/main/res/values/strings.xml` (English) and `app/src/main/res/values-ar/strings.xml` (Arabic) with identical keys, positional format args (`%1$s`, `%2$d`), and Arabic `<plurals>` categories. Never concatenate translated strings in Kotlin.
- **Strict RTL/LTR Mirroring & Isolation:** Use logical modifiers (`start`/`end`) exclusively; never use `AbsoluteAlignment` outside explicit LTR wrappers. Use `Icons.AutoMirrored.Rounded.*` for directional arrows/chevrons; keep media, clocks, shields, locks, and camera icons unmirrored. Wrap phone numbers, GPS/Cell IDs, SMS command syntax, device/license codes, PIN keypads, timers (`fontFeatureSettings = "tnum"`), and ADB commands in `LocalLayoutDirection provides LayoutDirection.Ltr` (and `\u2066...\u2069` inside interpolated Arabic text).
- **Flavor-Clean Navigation & Offline Fonts:** Gate `direct`-only tabs, routes, and cards via `FlavorCapabilities`—never render disabled placeholders in `play`. Bundle static `.ttf` fonts or use system fonts only. Keep `packaging.jniLibs.useLegacyPackaging = false` for 16 KB page-size alignment.

---

## 5. Slice-by-Slice Coding & Testing Discipline

- **One Task per Session (`docs/TASKS.md`):** Follow `docs/TASKS.md` strictly in sequential order (`T-01` → final task), executing **exactly one** unchecked `[ ]` task per session unless explicitly overridden. Do not refactor unrelated modules, rename spec-defined symbols, or touch out-of-scope files silently.
- **Mandatory JVM Unit Tests per Pure-Kotlin Engine:** Do not advance past a slice until its pure-Kotlin engine (zero `android.*` imports, virtual clock injection) has passing JUnit tests covering edge cases:
  - `SafetyCoordinatorTest` — Full P1–P5 preemption matrix, `FlushingMedia`, `SafetyTimerAlarm` (`play` fallback), 3% battery cutoff, 3rd failed unlock during recording (SMS only, no front cam), `SmsCallbackCall` silencing `AntiTheftAlarmFlash`, `Safe Simulation Mode`, cooldowns, and `ProcessRestartReconcile`.
  - `PowerTriggerEngineTest` — 4 presses in `5000ms`, `1800ms` max gap, `180ms` duplicate debounce, `4000ms` post-trigger cooldown.
  - `FixQualityScorerTest` / `LocationEngineTest` — Accuracy + age scoring, early exit, stale fix rejection, fallback chain.
  - `SmsCommandParserTest`, `SmsRateLimiterTest` & `SmsMessageFormatterTest` — Constant-time PIN auth, 8 command tokens (EN/AR), silent drop on malformed/unauth SMS, 6/60s burst limit, zero `http://`/`https://` URLs, pure GSM-7 `<= 150` chars EN / `<= 70` chars AR single-segment alert + raw coordinates SMS #2.
  - `LicenseEngineTest` — Deterministic `XXXX-XXXX-XXXX-XXXX` device code generation, valid Ed25519 acceptance, tampered/wrong-device rejection.
- **Dual-Flavor Hygiene:** Every change to `src/main`, manifests, or resources must compile and pass tests on both `direct` and `play`.

---

## 6. Mandatory Pre-Completion Verification Gate

Before claiming ANY task or slice complete, execute ALL commands below and confirm exit code `0` with zero violations:

```bash
# 1. Run JVM unit tests for BOTH flavors
./gradlew testDirectDebugUnitTest testPlayDebugUnitTest

# 2. Assemble debug APKs for BOTH flavors
./gradlew assembleDirectDebug assemblePlayDebug

# 3. Verify ZERO network & Accessibility permissions (both permissions dump AND xmltree for component-level android:permission)
for APK in \
  app/build/outputs/apk/direct/debug/app-direct-debug.apk \
  app/build/outputs/apk/play/debug/app-play-debug.apk; do
  aapt2 dump permissions "$APK" | grep -E \
    'INTERNET|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|BIND_ACCESSIBILITY_SERVICE' \
    && { echo "FAIL: Forbidden permission in $APK"; exit 1; } || true
  aapt2 dump xmltree "$APK" --file AndroidManifest.xml | grep -E \
    'BIND_ACCESSIBILITY_SERVICE|AccessibilityService' \
    && { echo "FAIL: Accessibility component/permission in $APK"; exit 1; } || true
done

# 4. Verify ZERO SMS, Call, Location, DeviceAdmin, SAW, FSI, BatteryOpt, WriteSecure, or Shizuku in PLAY flavor
aapt2 dump permissions app/build/outputs/apk/play/debug/app-play-debug.apk | grep -E \
  'SEND_SMS|RECEIVE_SMS|READ_SMS|CALL_PHONE|READ_PHONE_STATE|BIND_DEVICE_ADMIN|SYSTEM_ALERT_WINDOW|USE_FULL_SCREEN_INTENT|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS|WRITE_SECURE_SETTINGS|ACCESS_BACKGROUND_LOCATION|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|shizuku' \
  && { echo "FAIL: Restricted permission leaked into play APK"; exit 1; } || true
aapt2 dump xmltree app/build/outputs/apk/play/debug/app-play-debug.apk --file AndroidManifest.xml | grep -E \
  'BIND_DEVICE_ADMIN|BIND_ACCESSIBILITY_SERVICE' \
  && { echo "FAIL: Restricted component permission leaked into play APK"; exit 1; } || echo "PASS: All permission gates clean"
```

When `scripts/verify_apk_invariants.sh` is present in the repo, also run it against both APKs (including `android:allowBackup="false"` verification) before concluding.
