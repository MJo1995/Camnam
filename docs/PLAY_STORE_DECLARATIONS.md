# CamNam (`play` Flavor) — Google Play Console Policy & Declaration Reference

**Scope:** Applies strictly to the optional **`play`** product flavor (`app/src/play`, built via `bundlePlayRelease`). The primary **`direct`** flavor is distributed outside Google Play (Direct APK / GitHub Releases / F-Droid) and is not subject to Google Play restricted-permission policies.

---

## 1. Data Safety Form ("Zero Data Collected / Zero Data Shared")

Because the `play` APK strips `INTERNET`, `ACCESS_NETWORK_STATE`, and `ACCESS_WIFI_STATE` via `tools:node="remove"` (verified by `aapt2` in CI) and contains zero analytics, crash reporters, ads, accounts, or cloud SDKs:

- **Does your app collect or share any of the required user data types?** → **No.**
- **Is all of the user data collected by your app encrypted in transit?** → N/A (zero network transmission).
- **Backup & Cloud Sync:** `android:allowBackup="false"`, `android:fullBackupContent="false"`, and `android:dataExtractionRules="@xml/data_extraction_rules"` (excluding all local files and encrypted DataStore preferences from cloud backup and device-to-device transfer).
- **Local Storage Security:** All user recordings remain strictly inside app-private `filesDir` encrypted via Android Keystore + AES-256-GCM (`.cnv`), gated by `BiometricPrompt` + 6-digit PIN, and exported only when the user explicitly initiates Android SAF (`ACTION_CREATE_DOCUMENT`).

---

## 2. Permissions Excluded from `play` Flavor (CI-Verified)

`scripts/verify_apk_invariants.sh` fails the build if ANY of the following permissions or components appear in the merged `play` manifest (`aapt2 dump permissions` + `aapt2 dump xmltree`):

- Network: `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`
- Accessibility: `BIND_ACCESSIBILITY_SERVICE`, `AccessibilityService`
- Telephony / SMS / Call: `SEND_SMS`, `RECEIVE_SMS`, `READ_SMS`, `CALL_PHONE`, `READ_PHONE_STATE`, `READ_CONTACTS`
- Location: `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`
- Special / Privileged: `BIND_DEVICE_ADMIN`, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WRITE_SECURE_SETTINGS`, `moe.shizuku.manager.permission.API_V23`

---

## 3. Foreground Service (FGS) Console Declarations (`play` Flavor)

Every Foreground Service type declared in `play` maps strictly to an explicit, user-initiated action with a persistent, non-dismissible notification:

| Service | `foregroundServiceType` | User Trigger & Visible Benefit | Play Console Justification Summary |
| :--- | :--- | :--- | :--- |
| `RecordingService` | `camera` \| `microphone` (conditional on audio toggle) | User taps **Start Recording** in `S04`, Home Widget, or Quick Settings Tile. | Continues user-initiated private safety video/audio recording into the local encrypted vault while the screen is off or locked; displays a persistent ongoing notification with live chronometer and **Stop** action. |
| `AlarmService` | `mediaPlayback` | User taps **Sound Siren** (`S08`), armed **Charger Unplug Alarm** triggers, or armed **Safety Timer** (`S07`) expires without check-in. | Plays an audible personal-safety alarm (`AudioAttributes.USAGE_ALARM`) with optional flashlight strobe until explicitly silenced by the user; displays an ongoing notification with **Stop / Unlock** action. |
| `WatchdogService` | `specialUse` | **On-demand ONLY** when user explicitly arms **Charger Unplug Alarm** (`S08`); stopped automatically immediately upon disarming (never runs idle 24/7 in `play`). | Listens for Android's dynamic-only `Intent.ACTION_POWER_DISCONNECTED` broadcast while the user has explicitly armed public-charging theft protection (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`). No standard FGS type covers physical power-disconnect monitoring while charging unattended, and `WorkManager` cannot react instantaneously to charger unplugging. |

### Required Play Console Reviewer Demo Video Checklist (`play`)
1. Show `S04` → tap **Start Recording** → lock screen → verify ongoing chronometer notification → tap **Stop** → unlock encrypted vault (`S05`) to play back the saved recording.
2. Show `S08` → plug in charger → tap **Arm Charger Alarm** (showing `WatchdogService` armed notification) → unplug charger → show high-priority alarm notification + `AlarmService` siren → authenticate to silence and show `WatchdogService` stopping cleanly when disarmed.
3. Show `S07` → set a 1-minute Safety Timer → allow expiry → show local `SafetyTimerAlarm` alert and **I'm Safe** stop control.

---

## 4. Exact Alarm & Platform Compliance (`play` Flavor)

- **`SCHEDULE_EXACT_ALARM` (User-Facing Safety Timer `S07`):** Used exclusively for the user-configured Safety Check-In Timer (`AlarmManager.setAlarmClock()`). Unlike `USE_EXACT_ALARM`, `SCHEDULE_EXACT_ALARM` is user-grantable and Play-compliant for personal safety timers; if denied on Android 14+, the app degrades gracefully to `setAndAllowWhileIdle()` and surfaces an actionable warning in `S10` (Readiness Shield).
- **16 KB ELF Page Size Compliance:** `packaging.jniLibs.useLegacyPackaging = false` is enforced in `app/build.gradle.kts`, and `play` relies on pure Kotlin/Java/AndroidX/Tink libraries with zero unaligned native `.so` binaries.
- **Android 16 (`targetSdk = 36`) Behavior Compliance:** Full edge-to-edge (`enableEdgeToEdge()` + `WindowInsets.safeDrawing`), Predictive Back (`enableOnBackInvokedCallback="true"` + `BackHandler`), adaptive `NavigationBar`/`NavigationRail` for `sw600dp+` large screens, and `android:intentMatchingFlags="enforceIntentFilter"`.
