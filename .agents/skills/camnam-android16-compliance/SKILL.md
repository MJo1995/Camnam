---
name: camnam-android16-compliance
description: Enforce Android 10–16 (minSdk 29, targetSdk 36) platform API constraints, Foreground Service and Background Activity Launch rules, Safer Intents, 16 KB page size compliance, DeviceAdminReceiver UserHandle safety, and Play flavor specialUse lifecycle rules in CamNam. Use whenever writing Services, Receivers, Activities, Manifests, Gradle configs, or CompatLayer code.
---

# CamNam Android 10–16 (`targetSdk = 36`) & Play Compliance Skill

Apply these verified Android API 29–36 rules across every Android component and `com.camnam.app.compat.*` helper.

## 1. Mandatory Android 16 (`targetSdk = 36`) Platform Rules

- **Edge-to-Edge Without Opt-Out:** API 36 disables `windowOptOutEdgeToEdgeEnforcement`. Call `enableEdgeToEdge()` in `MainActivity`, `ChargerAlarmActivity`, and `RecoveryLockActivity`, and apply `WindowInsets.safeDrawing` / `systemBars` + `displayCutout` + `ime` insets explicitly.
- **Predictive Back Enabled by Default:** Never override `onBackPressed()` or intercept `KeyEvent.KEYCODE_BACK`. Keep `android:enableOnBackInvokedCallback="true"` and handle all custom back flows via Compose `BackHandler` or `OnBackPressedDispatcher`.
- **Arabic `elegantTextHeight` Enforcement:** API 36 forces taller line-height for Arabic script. Never hardcode fixed `height(...)` on text buttons, chips, or banners—always use `heightIn(min = ...)`.
- **Large-Screen Resizability (`sw600dp+`):** Orientation and aspect-ratio locks are ignored on tablets/foldables. Hold all safety/UI state in `ViewModel` / `SafetyCoordinator` (never transient `remember` alone) and use adaptive `NavigationBar` (`< 600dp`) / `NavigationRail` (`>= 600dp`).
- **Safer Intents & Intent Redirection:** Declare `android:intentMatchingFlags="enforceIntentFilter"` on `<application>`. Never embed nested `Intent` extras in any `Intent` or `PendingIntent` (pass opaque short-lived tokens instead). Always use `PendingIntent.FLAG_IMMUTABLE`.
- **16 KB ELF Page Size Compliance:** Set `packaging { jniLibs { useLegacyPackaging = false } }` in `app/build.gradle.kts` and avoid unaligned native `.so` binaries.

## 2. Foreground Services (`FGS`) & Background Activity Launch (`BAL`)

- **`WatchdogService` (`specialUse`) Flavor Split:**
  - `direct`: Runs persistently 24/7 (`START_STICKY`, `stopWithTask="false"`) hosting `ChargerConnectionReceiver`, `ACTION_SCREEN_ON/OFF`, two-stage `BatteryAlertGateway`, and `SimMonitorGateway`.
  - `play`: Runs **on-demand ONLY while Charger Unplug Alarm is armed** and stops itself immediately when disarmed (prevents Google Play `specialUse` policy rejection and keeps idle drain at `0%`).
- **`BOOT_COMPLETED` Restriction (API 35+):** NEVER start `camera`, `microphone`, `location`, `mediaPlayback`, or `phoneCall` FGS from `BootCompletedReceiver`. Start `specialUse` `WatchdogService` ONLY (unconditionally in `direct`; ONLY if `charger_alarm_armed == true` in `play`), catching `ForegroundServiceStartNotAllowedException`. Keep `android:directBootAware="false"` and omit `LOCKED_BOOT_COMPLETED`.
- **`SYSTEM_ALERT_WINDOW` + `1x1` Trampoline (`direct`):** On API 35+, holding `SYSTEM_ALERT_WINDOW` alone no longer exempts background FGS starts—an active visible Activity (`LockScreenTrampolineActivity`) or visible `TYPE_APPLICATION_OVERLAY` window is required first. Attach `BalCompat` options (`MODE_BACKGROUND_ACTIVITY_START_ALLOWED` on API 34+, `setPendingIntentCreatorBackgroundActivityStartMode` on API 35+) on any `PendingIntent` that launches an Activity.
- **`ACTION_POWER_DISCONNECTED` Fallback (`play`):** Power-disconnect is not a background FGS exemption. If starting `AlarmService` (`mediaPlayback`) throws `ForegroundServiceStartNotAllowedException`, fall back cleanly to playing `SirenStrobeEngine` inside the already-running `WatchdogService` + posting a high-priority notification opening `ChargerAlarmActivity`.
- **5-Second `startForeground()` SLA:** Build notifications synchronously before any I/O and pass exact service types matching currently granted runtime permissions (e.g., `CAMERA` only when audio is disabled or `RECORD_AUDIO` is ungranted).

## 3. Forbidden / Deprecated API Replacements

- **Device Admin Failed Unlocks (`direct`):** Override the 3-argument `onPasswordFailed(context, intent, user: UserHandle)` and `onPasswordSucceeded(context, intent, user: UserHandle)` (2-arg is deprecated since API 26) and verify `user == Process.myUserHandle()` so Work Profile failures never trigger personal intruder alerts.
- **SIM Monitoring (`direct`):** NEVER register static `SIM_STATE_CHANGED` (blocked on API 26+) and NEVER call `getIccId()`. Use `SubscriptionManager.addOnSubscriptionsChangedListener` inside `WatchdogService` + post-boot verification using `(subscriptionId, carrierId, simSlotIndex, mccString, mncString)`.
- **Contact Picking (`direct`):** NEVER declare `READ_CONTACTS` and NEVER use `ActivityResultContracts.PickContact()` (which resolves `Contacts.CONTENT_URI` without phone numbers). Use a custom contract launching `Intent(Intent.ACTION_PICK).apply { type = ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE }`.
- **Battery Monitoring:** Never keep `ACTION_BATTERY_CHANGED` registered in `IDLE`. Use two-stage `ACTION_BATTERY_LOW` (~15%): if threshold == `15%`, fire immediately; if `5%–14%`, attach `ACTION_BATTERY_CHANGED` temporarily while `<= 15%` until threshold or recharge. Register `ACTION_BATTERY_CHANGED` during `StealthRecord` solely for the `<= 3%` emergency save cutoff.
- **Compat Isolation:** All `Build.VERSION.SDK_INT` checks belong exclusively in `com.camnam.app.compat.*`.
