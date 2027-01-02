# CamNam — Clean-Room System Architecture Specification

**Document Status:** Final Architecture Baseline v1.0 (Aligned with `PRD.md` v1.5)  
**Date:** December 29, 2026  
**Platform:** Android (`minSdk = 29` / Android 10 to `targetSdk = 36` / Android 16)  
**Language & UI Stack:** Kotlin 2.1+, Coroutines/Flow, Jetpack Compose (Material 3, RTL/LTR Native), Hilt DI  
**Network Posture:** 100% Offline (Zero Network Permissions, Zero Cloud, Zero GMS Dependencies)

---

## Architectural Invariants

Every package, service, and build script in CamNam enforces eight non-negotiable invariants derived from `PRD.md` v1.5:

1. **100% Clean-Room Implementation:** Every class, package, and interface is designed fresh under `com.camnam.app`. Zero legacy classes, files, or naming conventions are reused.
2. **Zero Network Permissions:** `INTERNET`, `ACCESS_NETWORK_STATE`, and `ACCESS_WIFI_STATE` are never declared and are explicitly stripped via `tools:node="remove"`. `android:allowBackup="false"` is enforced globally, and CI verifies the compiled APK via `aapt2`.
3. **Single-Repository Product Flavors:** `src/main` holds all shared core engines and Play-safe features; `src/direct` adds restricted telephony, Device Admin, SIM, battery-SMS, 4x Power lock-screen trampoline, and optional ADB/Shizuku features; `src/play` produces a clean Google Play manifest with zero restricted permissions.
4. **Zero `AccessibilityService`:** Persistent background monitoring runs via a lightweight, event-driven `specialUse` Foreground Service (`WatchdogService`), preventing conflicts with banking/e-wallet apps and avoiding the 6-hour `dataSync`/`mediaProcessing` FGS timeout.
5. **Zero Deprecated Cryptography:** `androidx.security:security-crypto` is strictly forbidden. Vault media uses direct Android Keystore + `javax.crypto.Cipher` (AES-256-GCM streaming). Sensitive settings and secrets use Jetpack DataStore encrypted via Google Tink AEAD (backed by Android Keystore).
6. **Four Battery Invariants:** Zero idle `PARTIAL_WAKE_LOCK`, zero continuous idle GPS (`requestLocationUpdates` never runs in `IDLE`), zero idle polling loops or timers in `WatchdogService`, and native `NotificationCompat.Builder.setUsesChronometer(true)` for recording elapsed time (no 1-second `notify()` or `file.length()` loops).
7. **Dynamic Recents Hiding:** Active services call `ActivityManager.appTasks.forEach { it.setExcludeFromRecents(true) }` exclusively while in `STEALTH_RECORD` or `SOS_ACTIVE`, and restore `setExcludeFromRecents(false)` upon returning to `IDLE` so OEM users can apply **Lock in Recents**.
8. **Verified Android 10–16 Platform APIs:** All FGS types, `BOOT_COMPLETED` restrictions, Background Activity Launch (BAL) opt-ins, `LocationManager` providers, `TileService` launches, and Android 16 Intent Redirection protections strictly match Android API 29–36 platform rules.

---

## 1. Repository, Gradle & Product Flavor Architecture

### 1.1 Repository & Package Hierarchy

CamNam uses a single Android application module (`:app`) with a `distribution` product flavor dimension (`direct` and `play`) and an optional pure-JVM `:core-domain` test boundary (or isolated pure-Kotlin `domain/` packages inside `:app/src/main` tested on the JVM without Robolectric).

```text
camnam/
├── .github/
│   └── workflows/
│       └── ci-verify.yml                  # Build, unit tests, and aapt2 manifest/permission gate
├── scripts/
│   └── verify_apk_invariants.sh           # Automated aapt2 verification for direct & play APKs
├── gradle/
│   └── libs.versions.toml                 # Version catalog (no GMS, no security-crypto, no OkHttp)
├── build.gradle.kts
├── settings.gradle.kts
└── app/
    ├── build.gradle.kts                   # Flavors (direct/play), fail-fast release signing guard
    ├── proguard-rules.pro                 # Keep rules for Tink, DataStore, Ed25519, Hilt
    └── src/
        ├── main/                          # SHARED CORE + PLAY-SAFE FEATURES
        │   ├── AndroidManifest.xml        # Base manifest + tools:node="remove" network blocks
        │   ├── res/                       # Bilingual strings (values/ & values-ar/), neutral icons
        │   └── java/com/camnam/app/
        │       ├── CamNamApplication.kt   # Hilt entry point, strict-mode debug setup, process scope
        │       ├── compat/                # Section 4: API 29–36 CompatLayer + OEM profiles
        │       │   ├── CompatLayer.kt
        │       │   ├── LocationCompat.kt
        │       │   ├── NotificationCompatExt.kt
        │       │   ├── ServiceCompatExt.kt
        │       │   ├── SimCompat.kt
        │       │   ├── TileCompat.kt
        │       │   ├── BalCompat.kt
        │       │   └── OemReadinessRegistry.kt
        │       ├── coordinator/           # P1–P5 mutual exclusion state machine
        │       │   ├── SafetyCoordinator.kt
        │       │   ├── SafetyState.kt
        │       │   ├── SafetyEvent.kt
        │       │   ├── HardwareLease.kt
        │       │   ├── CooldownGuard.kt
        │       │   └── RecentsVisibilityController.kt
        │       ├── crypto/                # Vault AES-256-GCM streaming + Tink DataStore + Ed25519
        │       │   ├── KeystoreManager.kt
        │       │   ├── VaultCryptoEngine.kt
        │       │   ├── VaultStreamFormat.kt
        │       │   ├── VaultDataSource.kt # Media3 BaseDataSource for zero-temp-file RAM playback
        │       │   ├── VideoThumbnailGenerator.kt
        │       │   ├── VaultAuthGate.kt
        │       │   ├── PinHasher.kt
        │       │   ├── EncryptedDataStoreFactory.kt
        │       │   └── LicenseEngine.kt
        │       ├── data/                  # Encrypted DataStore repos & vault file index
        │       │   ├── SecurityPreferencesRepo.kt
        │       │   ├── ConfigPreferencesRepo.kt
        │       │   ├── RuntimeStateRepo.kt
        │       │   ├── VaultRepository.kt
        │       │   └── SimulationLogStore.kt
        │       ├── di/                    # Hilt modules for shared engines
        │       │   ├── CoreEngineModule.kt
        │       │   ├── StorageModule.kt
        │       │   └── CoroutineScopesModule.kt
        │       ├── engine/
        │       │   ├── location/          # Unified offline LocationManager + Cell Tower fallback
        │       │   │   ├── LocationEngine.kt
        │       │   │   ├── LocationFix.kt
        │       │   │   ├── FixQualityScorer.kt
        │       │   │   └── CellTowerReader.kt
        │       │   ├── recording/         # Camera2 + MediaRecorder + atomic moov flush
        │       │   │   ├── RecordingEngine.kt
        │       │   │   ├── Camera2SessionController.kt
        │       │   │   ├── ChunkSegmentManager.kt
        │       │   │   ├── StorageBatteryGuard.kt
        │       │   │   └── RecordingConfig.kt
        │       │   ├── power/             # Pure-Kotlin 4x Power Button detector
        │       │   │   └── PowerTriggerEngine.kt
        │       │   ├── alarm/             # Siren audio (USAGE_ALARM) + standalone torch strobe
        │       │   │   └── SirenStrobeEngine.kt
        │       │   └── timer/             # Exact Safety Timer scheduler (shared play + direct)
        │       │       └── SafetyTimerEngine.kt
        │       ├── gateway/               # Flavor-agnostic contracts implemented in direct vs play
        │       │   ├── FlavorCapabilities.kt
        │       │   ├── SmsDispatchGateway.kt
        │       │   ├── CallDispatchGateway.kt
        │       │   ├── DeviceAdminGateway.kt
        │       │   ├── SimMonitorGateway.kt
        │       │   ├── TrampolineLaunchGateway.kt
        │       │   ├── BatteryAlertGateway.kt
        │       │   └── RemoteGpsGateway.kt
        │       ├── service/               # Play-safe foreground services & QS Tile
        │       │   ├── WatchdogService.kt
        │       │   ├── RecordingService.kt
        │       │   ├── AlarmService.kt
        │       │   └── CamNamTileService.kt
        │       ├── receiver/              # Shared dynamic/static receivers (boot, timer, charger)
        │       │   ├── BootCompletedReceiver.kt
        │       │   ├── SafetyTimerAlarmReceiver.kt
        │       │   └── ChargerConnectionReceiver.kt
        │       ├── widget/                # Shared AppWidgetProvider + RemoteViews
        │       │   └── QuickRecordWidgetProvider.kt
        │       └── ui/                    # Jetpack Compose screens, navigation, Readiness Shield
        │           ├── MainActivity.kt
        │           ├── theme/
        │           ├── navigation/
        │           ├── onboarding/        # S01, S02, S03
        │           ├── record/            # S04
        │           ├── vault/             # S05 + VaultPlayer
        │           ├── timer/             # S07
        │           ├── antitheft/         # S08 (shared Charger/Siren + flavor-gated direct sections)
        │           ├── alarm/             # ChargerAlarmActivity (shared lock-screen dismiss)
        │           ├── readiness/         # S10
        │           ├── simulation/        # S11
        │           └── settings/          # S12
        │
        ├── direct/                        # PRIMARY FLAVOR: FULL ANTI-THEFT, SMS, CALL, LOCATION, ADMIN
        │   ├── AndroidManifest.xml        # Adds SMS, Call, Location, Admin, SAW, FSI, Shizuku
        │   ├── res/xml/
        │   │   ├── device_admin_policies.xml
        │   │   └── widget_sos_3tap_info.xml
        │   └── java/com/camnam/app/
        │       ├── di/
        │       │   └── FlavorBindingsModule.kt
        │       ├── ui/
        │       │   ├── sos/               # S06, SosCountdownScreen, SosActiveScreen (direct only)
        │       │   └── antitheft/         # S09 BatteryAlertsScreen (direct only)
        │       ├── direct/
        │       │   ├── DirectCapabilities.kt
        │       │   ├── sms/
        │       │   │   ├── SmsEngine.kt
        │       │   │   ├── SmsCommandParser.kt
        │       │   │   ├── SmsMessageFormatter.kt     # Zero-URL 2-SMS single-segment formatter
        │       │   │   ├── SmsRateLimiter.kt
        │       │   │   ├── SimulationSmsDecorator.kt
        │       │   │   └── SmsCommandReceiver.kt
        │       │   ├── call/
        │       │   │   └── DirectCallDispatchGateway.kt
        │       │   ├── admin/
        │       │   │   ├── CamNamDeviceAdminReceiver.kt
        │       │   │   ├── DirectDeviceAdminGateway.kt
        │       │   │   ├── IntruderPhotoCapture.kt   # Single-shot silent front Camera2 JPEG
        │       │   │   └── RecoveryLockActivity.kt
        │       │   ├── sim/
        │       │   │   └── DirectSimMonitorGateway.kt # SubscriptionManager.OnSubscriptionsChangedListener
        │       │   ├── battery/
        │       │   │   ├── BatteryAlertReceiver.kt    # Two-stage ACTION_BATTERY_LOW gate
        │       │   │   └── DirectBatteryAlertGateway.kt
        │       │   ├── trampoline/
        │       │   │   ├── LockScreenTrampolineActivity.kt
        │       │   │   └── DirectTrampolineLaunchGateway.kt
        │       │   ├── sos/
        │       │   │   └── SosTrackingService.kt
        │       │   ├── widget/
        │       │   │   └── Sos3TapWidgetProvider.kt
        │       │   └── shizuku/
        │       │       └── ShizukuRemoteGpsGateway.kt
        │
        ├── play/                          # CLEAN GOOGLE PLAY FLAVOR (ZERO RESTRICTED PERMS)
        │   ├── AndroidManifest.xml        # Zero SMS, Call, Location, DeviceAdmin, SAW, or FSI perms
        │   └── java/com/camnam/app/
        │       ├── di/
        │       │   └── FlavorBindingsModule.kt
        │       └── play/
        │           ├── PlayCapabilities.kt
        │           └── NoOpFlavorGateways.kt   # Clean Unsupported/No-Op implementations
        │
        ├── test/                          # Fast JVM unit tests (PowerTrigger, Coordinator, Parser, Crypto)
        └── androidTest/                   # Instrumented tests (Keystore, Camera2, Vault roundtrip)
```

### 1.2 Clean Flavor Dependency Wiring

`src/main` never imports any class from `com.camnam.app.direct.*` or `com.camnam.app.play.*`. Instead, `src/main` depends exclusively on interfaces in `com.camnam.app.gateway.*`. Both `src/direct` and `src/play` provide a Hilt `@Module` with the identical class name `com.camnam.app.di.FlavorBindingsModule` (in Phase 1 `T-02`, `src/direct` temporarily binds clean no-op stubs until Phase 3 engines replace them one-by-one):

| Gateway Interface (`src/main`) | `src/direct` Implementation | `src/play` Implementation |
| :--- | :--- | :--- |
| `FlavorCapabilities` | `DirectCapabilities` (all flags `true`) | `PlayCapabilities` (SMS/Call/Location/Admin/SIM/Trampoline/PowerTrigger/Shizuku = `false`) |
| `SmsDispatchGateway` | `SimulationSmsDecorator(SmsEngine)` | `NoOpSmsDispatchGateway` (returns `Result.UnsupportedInFlavor`) |
| `CallDispatchGateway` | `DirectCallDispatchGateway` (with simulation guard) | `NoOpCallDispatchGateway` (opens `ACTION_DIAL` only if user taps) |
| `DeviceAdminGateway` | `DirectDeviceAdminGateway` (`DevicePolicyManager`, `launchRecoveryOverlay()`, `captureIntruderPhoto()`) | `NoOpDeviceAdminGateway` (`isActive = false`, no-op lock/overlay/capture) |
| `SimMonitorGateway` | `DirectSimMonitorGateway` (`startMonitoring(context)` / `stopMonitoring()` via `OnSubscriptionsChangedListener`, `verifyActiveSims()`) | `NoOpSimMonitorGateway` |
| `TrampolineLaunchGateway` | `DirectTrampolineLaunchGateway` (`1x1` Activity / transient API 35+ overlay) | `NoOpTrampolineLaunchGateway` (falls back to high-priority notification) |
| `BatteryAlertGateway` | `DirectBatteryAlertGateway` (`register(context)` / `unregister(context)` two-stage `ACTION_BATTERY_LOW` gate + safe-charge SMS) | `NoOpBatteryAlertGateway` (no-op) |
| `RemoteGpsGateway` | `ShizukuRemoteGpsGateway` (`WRITE_SECURE_SETTINGS`) | `NoOpRemoteGpsGateway` |

UI screens query `FlavorCapabilities` to hide or omit restricted cards (SMS Anti-Theft, SIM Change, Device Admin, Location checks) completely in `play` builds without dead buttons or broken intents.

### 1.3 Approved Dependency Stack (Strict Allowlist)

- **UI & Architecture:** `androidx.compose.*` (Material 3), `androidx.navigation:navigation-compose` (Type-Safe `@Serializable` routes), `androidx.lifecycle:lifecycle-runtime-compose`, `androidx.lifecycle:lifecycle-process`, `com.google.dagger:hilt-android` + KSP (`com.google.devtools.ksp`), `org.jetbrains.kotlinx:kotlinx-serialization-json` (for Navigation Compose routes, `vault_index.cnv`, and SIM fingerprint JSON).
- **Storage & Cryptography:** `androidx.datastore:datastore-preferences`, `com.google.crypto.tink:tink-android` (AEAD for DataStore + `Ed25519Verify` for offline license verification), `androidx.biometric:biometric`.
- **Media & Playback:** Platform `android.hardware.camera2`, `android.media.MediaRecorder`, `androidx.media3:media3-exoplayer` + `androidx.media3:media3-ui` (offline local `DataSource` only — zero `media3-datasource-okhttp` or `media3-datasource-cronet`).
- **Widgets & Contacts (Zero Extra Permissions):** Standard `AppWidgetProvider` + `RemoteViews` (zero Glance overhead). Emergency contact selection in `S06` uses a custom `ActivityResultContract` launching `Intent(Intent.ACTION_PICK).apply { type = ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE }` (temporary URI read grant — never `ActivityResultContracts.PickContact()` and never `READ_CONTACTS`).
- **Direct-Flavor Only:** `dev.rikka.shizuku:api` and `dev.rikka.shizuku:provider` (scoped strictly to `directImplementation`).
- **Explicitly Forbidden Dependencies:** `com.google.android.gms:play-services-location`, `androidx.security:security-crypto`, `okhttp`, `retrofit`, `ktor-client`, Firebase, Crashlytics, or any analytics SDK.

### 1.4 Fail-Fast Gradle Release Keystore Guard

In `app/build.gradle.kts`, release signing refuses any silent fallback to the debug keystore. If a release task is present in the Gradle task graph and any required signing variable is missing or blank, configuration fails immediately:

```kotlin
// app/build.gradle.kts
android {
    namespace = "com.camnam.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.camnam.app"
        minSdk = 29
        targetSdk = 36
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false // Android 16 / Play 16 KB ELF page-size compliance
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_DIRECT_FLAVOR", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_DIRECT_FLAVOR", "false")
        }
    }

    val releaseKeystorePath = System.getenv("CAMNAM_KEYSTORE_PATH")
    val releaseStorePass = System.getenv("CAMNAM_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("CAMNAM_KEY_ALIAS")
    val releaseKeyPass = System.getenv("CAMNAM_KEY_PASSWORD")

    val isReleaseRequested = gradle.startParameter.taskNames.any {
        it.contains("Release", ignoreCase = true)
    }

    if (isReleaseRequested) {
        val missing = buildList {
            if (releaseKeystorePath.isNullOrBlank()) add("CAMNAM_KEYSTORE_PATH")
            if (releaseStorePass.isNullOrBlank()) add("CAMNAM_KEYSTORE_PASSWORD")
            if (releaseKeyAlias.isNullOrBlank()) add("CAMNAM_KEY_ALIAS")
            if (releaseKeyPass.isNullOrBlank()) add("CAMNAM_KEY_PASSWORD")
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "FAIL-FAST SIGNING GUARD: Missing required release keystore env vars: " +
                    "${missing.joinToString(", ")}. Debug signing fallback is forbidden."
            )
        }
        if (!file(releaseKeystorePath!!).exists()) {
            throw GradleException(
                "FAIL-FAST SIGNING GUARD: Keystore file not found at $releaseKeystorePath"
            )
        }
    }

    signingConfigs {
        create("release") {
            if (!releaseKeystorePath.isNullOrBlank()) {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
                enableV1Signing = false // minSdk 29 uses APK Signature Scheme v2/v3
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}
```

### 1.5 Automated CI `aapt2` Verification Gate

Every PR and release build executes `scripts/verify_apk_invariants.sh` against both `direct` and `play` APKs. Note that component-level `android:permission` attributes (`BIND_ACCESSIBILITY_SERVICE`, `BIND_DEVICE_ADMIN`) do **not** appear in `aapt2 dump permissions`, so the script inspects **both** `aapt2 dump permissions` AND `aapt2 dump xmltree`:

```bash
#!/usr/bin/env bash
set -euo pipefail

APK_PATH="$1"
FLAVOR="$2" # "direct" or "play"

PERMS=$(aapt2 dump permissions "$APK_PATH")
MANIFEST=$(aapt2 dump xmltree "$APK_PATH" --file AndroidManifest.xml)

# 1. Universal Forbidden Permissions (Both Flavors)
UNIVERSAL_FORBIDDEN=(
  "android.permission.INTERNET"
  "android.permission.ACCESS_NETWORK_STATE"
  "android.permission.ACCESS_WIFI_STATE"
  "android.permission.BIND_ACCESSIBILITY_SERVICE"
  "android.permission.READ_CONTACTS"
)

for perm in "${UNIVERSAL_FORBIDDEN[@]}"; do
  if echo "$PERMS" | grep -q "$perm"; then
    echo "FAIL: Forbidden permission detected in $FLAVOR APK: $perm"
    exit 1
  fi
done

# 1b. Component-level Accessibility check in xmltree (Both Flavors)
if echo "$MANIFEST" | grep -Eq 'BIND_ACCESSIBILITY_SERVICE|AccessibilityService'; then
  echo "FAIL: Forbidden Accessibility component/permission detected in $FLAVOR APK manifest"
  exit 1
fi

# 2. Verify android:allowBackup="false"
if ! echo "$MANIFEST" | grep -q 'allowBackup(0x01010280)=(type 0x12)0x0'; then
  echo "FAIL: android:allowBackup must be explicitly false in $FLAVOR APK"
  exit 1
fi

# 3. Play-Flavor Restricted Permission & Component Gate (14 permissions + xmltree Device Admin)
if [[ "$FLAVOR" == "play" ]]; then
  PLAY_FORBIDDEN=(
    "android.permission.SEND_SMS"
    "android.permission.RECEIVE_SMS"
    "android.permission.READ_SMS"
    "android.permission.CALL_PHONE"
    "android.permission.READ_PHONE_STATE"
    "android.permission.BIND_DEVICE_ADMIN"
    "android.permission.SYSTEM_ALERT_WINDOW"
    "android.permission.USE_FULL_SCREEN_INTENT"
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
    "android.permission.WRITE_SECURE_SETTINGS"
    "android.permission.ACCESS_BACKGROUND_LOCATION"
    "android.permission.ACCESS_FINE_LOCATION"
    "android.permission.ACCESS_COARSE_LOCATION"
    "moe.shizuku.manager.permission.API_V23"
  )
  for perm in "${PLAY_FORBIDDEN[@]}"; do
    if echo "$PERMS" | grep -q "$perm"; then
      echo "FAIL: Play-restricted permission leaked into play APK: $perm"
      exit 1
    fi
  done
  if echo "$MANIFEST" | grep -q 'BIND_DEVICE_ADMIN'; then
    echo "FAIL: DeviceAdmin component/permission leaked into play APK manifest"
    exit 1
  fi
fi

echo "PASS: All aapt2 security and flavor invariants verified for $FLAVOR ($APK_PATH)"
```

---

## 2. Core Shared Engines (Contracts, Threading & Data Flow)

### 2.1 `SafetyCoordinator` — P1–P5 Hardware Arbitration & Preemption

`SafetyCoordinator` is a `@Singleton` state machine injected across all services, receivers, and ViewModels. It serializes all state transitions through a single `Mutex` on a dedicated single-threaded dispatcher (`Dispatchers.Default.limitedParallelism(1)`) to eliminate hardware races across Camera, Microphone, Torch, and Audio output.

#### State & Event Contracts (Canonical Source: `docs/STATE_AND_INTERACTIONS.md §1`)

```kotlin
enum class ModePriority(val rank: Int) {
    P1_WIPE_OR_SAFE_STOP(1),
    P2_SOS(2),
    P3_ANTI_THEFT(3),
    P4_STEALTH_RECORD(4),
    P5_STANDALONE(5),
    IDLE(99)
}

sealed interface SafetyState {
    val priority: ModePriority
    val requiredLeases: Set<HardwareLease>

    data object Idle : SafetyState
    data class FlushingMedia(
        val sessionId: String,
        val reason: FlushReason,
        val discardStaging: Boolean,
        val postFlushAction: PostFlushAction,
        val previousLeases: Set<HardwareLease>
    ) : SafetyState
    data class StealthRecord(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val lensFacing: CameraLens,
        val audioEnabled: Boolean,
        val torchEnabled: Boolean,
        val source: TriggerSource
    ) : SafetyState
    data class SosCountdown(
        val sessionId: String,
        val remainingSeconds: Int,
        val totalSeconds: Int,
        val source: TriggerSource
    ) : SafetyState
    data class SosActive(
        val sessionId: String,
        val startedAtElapsedMs: Long,
        val source: TriggerSource,
        val autoCallPlaced: Boolean,
        val notifiedContactsCount: Int
    ) : SafetyState
    data class SafetyTimerAlarm(
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean
    ) : SafetyState // P2 Play-flavor local escalation (max-volume alarm + manual share prompt)
    data class AntiTheftAlarmFlash(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long,
        val dndOverridden: Boolean
    ) : SafetyState
    data class AntiTheftLockMessage(
        val senderNumber: String,
        val subscriptionId: Int,
        val recoveryContact: String,
        val screenLocked: Boolean
    ) : SafetyState
    data class AntiTheftCallbackCall(
        val senderNumber: String,
        val subscriptionId: Int,
        val startedAtElapsedMs: Long
    ) : SafetyState
    data class ChargerAlarm(val triggeredAtElapsedMs: Long, val dndOverridden: Boolean) : SafetyState
    data class ManualSiren(val startedAtElapsedMs: Long, val torchEnabled: Boolean, val dndOverridden: Boolean) : SafetyState
    data class IntruderCapture(val failedAttemptCount: Int, val startedAtElapsedMs: Long) : SafetyState
    data class RemoteWipe(
        val senderNumber: String,
        val subscriptionId: Int,
        val simulatedOnly: Boolean,
        val startedAtElapsedMs: Long
    ) : SafetyState
}
```

#### Hardware Arbitration Matrix

| Priority | Active Mode | Hardware Leased | Preemption Behavior |
| :--- | :--- | :--- | :--- |
| **P1** | `RemoteWipe` / `SAFE_STOP` | None (Teardown all) | Immediately preempts P2–P5. Routes active P4 through `FlushingMedia` (`discardStaging = true` for wipe, `false` for safe stop), stops siren/torch/tracking, executes wipe or sends reassurance SMS, transitions to `Idle`, restores Recents visibility. |
| **P2** | `SosCountdown` / `SosActive` (`direct`) or `SafetyTimerAlarm` (`play`) | Call Mic (`direct`) / Alarm Stream (`play`) after flush | Preempts P3, P4, P5. First flushes & closes `RecordingEngine` via `FlushingMedia` (`NonCancellable + Dispatchers.IO`) so microphone is released cleanly, hides all tasks from Recents (`SosActive`), dispatches SOS SMS + `LocationEngine` tracking, then places automated call to Contact #1 (or sounds local alarm + manual share prompt in `play`). |
| **P3** | `AntiTheftAlarmFlash`, `AntiTheftLockMessage`, `AntiTheftCallbackCall` | Alarm Stream + `setTorchMode` OR Call Mic | Preempts P4, P5, and sibling P3 modes. Flushes `RecordingEngine` first so `CameraManager.setTorchMode()` never collides with an open Camera2 session. `AntiTheftCallbackCall` immediately silences `AntiTheftAlarmFlash` (+ 200ms audio settle) so surroundings are audible. |
| **P4** | `StealthRecord` | Camera2, Microphone (if enabled), Camera2 Torch | Preempts P5. Hides all app tasks from Recents (`appTasks.forEach { it.setExcludeFromRecents(true) }`). Releases all leases via atomic `FlushingMedia` on preemption, battery `<= 3%`, or low storage. |
| **P5** | `ChargerAlarm`, `ManualSiren`, `IntruderCapture` | Alarm Stream / Torch / Front Camera | Runs **only** when state is `Idle`. If 3rd failed unlock occurs during `StealthRecord`, skips front-camera capture and dispatches location SMS via parallel telemetry. |

**Allowed Parallel Telemetry:** `LocationEngine.acquireBestFix()` and `SmsDispatchGateway.sendSms()` do **not** require a `HardwareLease` and may run concurrently alongside `StealthRecord`, `AntiTheftAlarmFlash`, or `AntiTheftLockMessage`.

**Dynamic Recents Visibility (`RecentsVisibilityController`):** Triggered inside `SafetyCoordinator` on every state transition:
- Entering `StealthRecord` or `SosActive` (preserved across `StealthRecord -> FlushingMedia -> Sos*`): `activityManager.appTasks.forEach { it.setExcludeFromRecents(true) }`.
- Returning to `Idle` and on cold process start: `activityManager.appTasks.forEach { it.setExcludeFromRecents(false) }`.

---

### 2.2 `LocationEngine` — Unified High-Accuracy Offline Location

`LocationEngine` is the sole location provider for SOS, SMS locate/track, intruder alert, SIM change, and low-battery alerts (`direct` flavor; in `play`, location permissions are stripped and `LocationEngine` returns `Unavailable` cleanly if ever queried). It uses **only** platform `android.location.LocationManager` and `android.telephony.TelephonyManager` (zero `play-services-location`, zero `INTERNET`).

#### Acquisition Pipeline & Quality Scoring

```kotlin
sealed interface LocationOutcome {
    data class Coordinates(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float,
        val provider: String,
        val ageMs: Long,
        val isLastKnownFallback: Boolean
    ) : LocationOutcome

    data class CellTowerFallback(
        val radioType: String, // "NR", "LTE", "WCDMA", "GSM"
        val mcc: String,
        val mnc: String,
        val lacOrTac: Long,
        val cellId: Long,
        val signalDbm: Int?
    ) : LocationOutcome

    data class Unavailable(val reason: String) : LocationOutcome
}
```

1. **Parallel Provider Race (`LocationCompat`):**
   - **API 31–36:** Concurrently registers listeners on `LocationManager.FUSED_PROVIDER` and `LocationManager.GPS_PROVIDER` (whichever are enabled; degrades cleanly to `GPS_PROVIDER` on non-GMS AOSP devices).
   - **API 29–30:** Concurrently registers listeners on `LocationManager.GPS_PROVIDER` and `LocationManager.NETWORK_PROVIDER` (whichever are enabled).
   - Listeners execute on a dedicated `HandlerThread` (`camnam-loc`) bridged into a `callbackFlow` with guaranteed `removeUpdates()` in `awaitClose`.
2. **Accuracy-First Best-Fix Window & Countdown Warm-Up (`ISS-07` / `DEC-04`):**
   - Window duration defaults to `25_000ms` (configurable `12_000..35_000ms`) so offline indoor GNSS cold starts have sufficient time to lock.
   - During `SosCountdown` only (never in `IDLE`), `LocationEngine.startWarmUp()` primes platform providers and feeds any fresh lock directly into `acquireBestFix()`, tearing down immediately on cancel or timeout.
   - Every candidate `Location` is filtered for freshness using monotonic `elapsedRealtimeNanos` (`ageMs <= 30_000ms`) and bounded accuracy (`<= 500m` live; `<= 300m` last-known), rejecting wildly coarse readings while preserving accurate `~100m` indoor locks over Cell ID.
   - `FixQualityScorer` computes a composite score: `score = accuracyMeters + (ageMs / 1000f) * 2.0f` (lower is better).
3. **Tiered Early Exit:**
   - High-precision fresh fix (`ageMs <= 10_000ms`, `accuracyMeters <= 15.0f`) exits immediately.
   - Good fresh fix (`ageMs <= 10_000ms`, `accuracyMeters <= 20.0f`) exits once `6_000ms` elapsed.
   - Usable indoor fix (`ageMs <= 15_000ms`, `accuracyMeters <= 100.0f`) exits once `18_000ms` elapsed.
4. **Deterministic Fallback Chain:**
   - **Fallback 1 (Best Live Candidate):** Return the lowest-score live fix collected before window timeout (never overridden by stale cache).
   - **Fallback 2 (Recent Last-Known):** Query `getLastKnownLocation()` across all enabled providers; accept the best fix with `ageMs <= 600_000ms` (10 minutes) and `accuracyMeters <= 300m`, labeled `(Acc Xm, Last Ym)` in SMS #2.
   - **Fallback 3 (Raw Cell Tower Snapshot):** Call `TelephonyManager.requestCellInfoUpdate()` (API 29+) with a `2_000ms` timeout (falling back to `getAllCellInfo()`) and extract the registered serving cell (`isRegistered == true`) across `CellInfoNr`, `CellInfoLte`, `CellInfoWcdma`, and `CellInfoGsm` (`MCC`, `MNC`, `LAC/TAC`, `CellID`).
5. **Battery & Deep-Doze Invariant Enforcement (`ISS-11`):**
   - Single-shot calls (`acquireBestFix()`) and countdown warm-ups always unregister listeners in `finally`.
   - Active tracking sessions (`SosTrackingService` / SMS Track, hard immutable 2-hour cap) schedule spaced single-shot acquisitions (`5 / 10 / 15` minutes) via Doze-safe `AlarmManager` (`TrackingAlarmScheduler` using `setExactAndAllowWhileIdle` / `setAndAllowWhileIdle` on `ELAPSED_REALTIME_WAKEUP`), cancelling all alarms immediately on stop, expiry, or service destruction (zero idle alarms, zero continuous GPS stream).

---

### 2.3 `RecordingEngine` — Camera2 + MediaRecorder & Atomic Finalization

`RecordingEngine` executes inside `RecordingService` (`foregroundServiceType="camera|microphone"` when audio is enabled, or `camera` only when audio is disabled).

- **Camera2 + MediaRecorder Binding:**
  - Opens the selected lens (`LENS_FACING_BACK` or `LENS_FACING_FRONT`) via `CameraManager.openCamera()` on a dedicated `HandlerThread` (`camnam-cam2`).
  - Queries `StreamConfigurationMap` + `EncoderProfiles` (API 31+) / `CamcorderProfile` (API 29–30) to clamp the user's requested resolution (720p / 1080p / 4K) to a hardware-supported size and frame rate.
  - Configures `MediaRecorder` (`MediaRecorder(context)` on API 31+, `MediaRecorder()` on API 29–30) with `H264` / `HEVC` video encoder, optional `AAC` audio encoder, and binds `mediaRecorder.surface` to a `TEMPLATE_RECORD` `CaptureRequest.Builder`.
  - **In-Session Torch:** Toggles flashlight exclusively via `CaptureRequest.FLASH_MODE_TORCH` on the active `CameraCaptureSession` (never `CameraManager.setTorchMode`, which fails while the camera is open).
- **Chunked Segmentation (2–5 Minute Chunks) & Encrypted Thumbnails:**
  - Each chunk writes to a private staging file `filesDir/vault/staging/<sessionId>_<seq>.mp4.tmp`.
  - At the configured chunk duration (`maxDurationMs = 120_000..300_000ms`), `MediaRecorder.setNextOutputFile()` rolls seamlessly into the next staging file. Before deleting the staging chunk, `VideoThumbnailGenerator` extracts a single JPEG frame via `MediaMetadataRetriever` and encrypts it to `filesDir/vault/thumbs/<uuid>.thumb.cnv`, while `VaultCryptoEngine.encryptStagingChunk()` streams the MP4 into `filesDir/vault/media/<uuid>.cnv` and updates `vault_index.cnv`.
- **Atomic `moov` Finalization & Recording-Scoped Battery Guard:**
  - `StorageBatteryGuard` dynamically registers `ACTION_BATTERY_CHANGED` **strictly while `StealthRecord` is active** (unregistered in `finally`) to catch the `<= 3%` emergency cutoff, and checks `< 250 MB` free storage via `StatFs` at chunk boundaries and every 30s.
  - On stop, preemption, battery `<= 3%`, or low storage, `stopAndFinalizeAtomic()` runs inside `withContext(NonCancellable + Dispatchers.IO)`:
    1. Holds the active recording `PARTIAL_WAKE_LOCK` (`camnam:recording_flush`, capped timeout `60_000ms`).
    2. Stops `CameraCaptureSession.stopRepeating()` and `abortCaptures()`.
    3. Calls `mediaRecorder.stop()` (flushing the MP4 `moov` atom) and `mediaRecorder.release()`.
    4. Closes `CameraDevice` and waits up to `1_000ms` for `onClosed()`.
    5. Generates encrypted thumbnail + streams-encrypts the final staging chunk into `filesDir/vault/media/` (unless `discardStaging == true`) and deletes the staging file.
    6. Releases the `PARTIAL_WAKE_LOCK` in `finally`.
- **Zero-Polling Notification:**
  - `RecordingService` builds a single ongoing notification with `.setUsesChronometer(true).setWhen(System.currentTimeMillis()).setOnlyAlertOnce(true)` and neutral user-configured title/icon. Zero 1-second `notify()` or `file.length()` polling loops exist anywhere in the codebase.

---

### 2.4 `VaultCryptoEngine` — Streaming AES-256-GCM & Biometric/PIN Gate

`VaultCryptoEngine` provides zero-plaintext-in-shared-storage encryption using direct Android Keystore + `javax.crypto.Cipher` (strictly excluding `androidx.security:security-crypto`).

#### Streaming Framed Binary Format (`.cnv` — CamNam Vault File)

To support multi-gigabyte 4K videos in `O(1)` heap memory **and** seekable local playback via a custom Media3 `DataSource`, each `.cnv` file uses a deterministic framed AES-256-GCM layout:

| Offset / Section | Size | Contents |
| :--- | :--- | :--- |
| `Magic + Version` | `6 bytes` | ASCII `"CNV001"` (`0x43 0x4E 0x56 0x30 0x30 0x31`) |
| `KEK Wrap IV` | `12 bytes` | Random IV generated by Android Keystore when wrapping the file's DEK |
| `Wrapped DEK + Tag` | `48 bytes` | 32-byte random per-file AES-256 DEK encrypted by Keystore KEK (`AES/GCM/NoPadding`, 128-bit tag) |
| `Stream Salt` | `8 bytes` | Random per-file salt used to derive per-chunk 12-byte nonces |
| `Chunk Size` | `4 bytes` | Big-endian plaintext chunk size (`65_536` bytes = 64 KB) |
| `Encrypted Chunks [0..N]` | Variable | Each chunk = `ciphertext (<= 64 KB) || 16-byte GCM auth tag` |

- **Per-Chunk Nonce Construction:** `nonce[0..7] = streamSalt`, `nonce[8..11] = bigEndianUInt32(chunkIndex)`. Because `streamSalt` is unique per file and `chunkIndex` increments monotonically per chunk, a `(DEK, nonce)` pair can never repeat.
- **Per-Chunk AAD (Associated Authenticated Data):** `AAD = "CNV001" || bigEndianUInt32(chunkIndex) || byte(isFinalChunk ? 1 : 0)`. This cryptographically prevents chunk reordering, substitution, or silent truncation.
- **Zero-Copy Streaming Decryption:** `VaultDataSource` (implementing Media3 `BaseDataSource`) maps byte offset `pos` directly to `chunkIndex = pos / 65_536` and `offsetInChunk = pos % 65_536`, decrypting only the requested 64 KB frame on demand in RAM without ever writing a decrypted temporary file to disk.
- **Vault Access Gate (`VaultAuthGate`):**
  - Guards vault gallery listing, video playback, authenticated SAF export, and manual deletion.
  - Primary factor: `BiometricPrompt` with `Authenticators.BIOMETRIC_STRONG or Authenticators.BIOMETRIC_WEAK`.
  - Fallback factor: In-app **6-digit PIN** hashed via `PBKDF2WithHmacSHA256` (`210_000` iterations, 16-byte random salt) stored in encrypted DataStore and compared in constant time (`MessageDigest.isEqual`).
  - Session unlock expires automatically when the app moves to background (`ProcessLifecycleOwner` `ON_STOP`) **or** after 2 minutes of inactivity.

---

### 2.5 `SmsEngine` — Multi-SIM Affinity, Command Auth, Rate Limiter & Simulation

`SmsEngine` resides in `src/direct` and implements `SmsDispatchGateway`.

- **Command Authentication (`SmsCommandParser`):**
  - Expected format: `<SECRET_PIN> <COMMAND> [OPTIONAL_ARG]` (trimmed, whitespace-normalized).
  - Supported command tokens (case-insensitive, English + Arabic aliases supported): `LOCATE`, `TRACK`, `ALARM`, `LOCK <contact>`, `CALL`, `WIPE`, `STATUS`, `STOP`.
  - Compares incoming `<SECRET_PIN>` against the stored encrypted PIN using constant-time byte comparison (`MessageDigest.isEqual`). Unauthenticated or malformed SMS messages are silently ignored with zero reply (preventing oracle probing).
- **Multi-SIM Reply Affinity:**
  - `SmsCommandReceiver` extracts `subscriptionId` via `intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)` (and `SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX` on API 29+).
  - Outbound replies resolve `SmsManager` via `CompatLayer.getSmsManager(context, subscriptionId)`:
    - API 31–36: `context.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)`
    - API 29–30: `SmsManager.getSmsManagerForSubscriptionId(subId)`
  - Falls back to default SMS subscription if `subId == INVALID_SUBSCRIPTION_ID`.
- **Zero-URL 2-SMS Single-Segment Protocol (`SmsMessageFormatter`):**
  - Pure-Kotlin formatter ensuring outbound location-bearing alerts (SOS, Low-Battery, Intruder, SIM Change, `LOCATE`/`TRACK`) NEVER include `http://` or `https://` links (which carrier anti-smishing firewalls and Google Messages' offline spam filter routinely block or quarantine, especially from an unrecognized SIM during SIM Change).
  - Splits every location-bearing dispatch into **2 single-segment SMS** spaced by `1_500ms` per recipient:
    - **SMS #1 (Alert Body):** Strictly `<= 150` pure GSM-7 characters in English (sanitizing any non-GSM characters such as `±` or curly quotes that silently force 70-char UCS-2 multipart encoding) OR `<= 70` UCS-2 characters in Arabic. Contains event type, battery %, and status — zero URLs.
    - **SMS #2 (Location Payload):** Single-segment copy-pasteable raw coordinates `30.044420, 31.235712 (Acc 12m)` (GPS/Fused/Last-Known) or Cell Tower fallback `CELL LTE MCC:602 MNC:01 LAC:1234 CID:56789` — zero URLs.
  - Non-location replies (`STATUS`, `LOCK`, `WIPE`, `STOP`, Safe-Charging Reassurance) send a single zero-URL segment (`<= 150` GSM-7 EN / `<= 70` UCS-2 AR).
- **Outbound Burst Rate-Limiter (`SmsRateLimiter`):**
  - Token-bucket guard: maximum `6` outbound SMS segments per `60_000ms` rolling window across all triggers, plus `3_500ms` minimum spacing between consecutive sends to the same recipient. Because every SMS #1 and SMS #2 is strictly single-segment, dispatching to all 2 emergency contacts consumes `2 × 2 = 4` segments (leaving `2` segments of headroom within the `6/60s` cap for bounded retries or immediate Safe-Stop reassurance while remaining well below Android's 30 SMS / 30 min OS throttle). `smsManager.divideMessage()` remains a defensive safety net only.
- **Safe Simulation Mode (`SimulationSmsDecorator`):**
  - Wraps both `SmsEngine` and `DirectCallDispatchGateway`.
  - Before any `SmsManager.sendTextMessage` or `TelecomManager.placeCall` / `ACTION_CALL` executes, checks `configRepo.isSafeSimulationModeEnabled()`.
  - When enabled, strictly short-circuits the platform telephony call, appends a timestamped entry (`[SIMULATED SMS -> +201... (SIM 1)]: <body>` or `[SIMULATED CALL -> Contact #1]`) to `SimulationLogStore`, and returns `DispatchResult.Simulated`.

---

### 2.6 `PowerTriggerEngine` — Pure-Kotlin 4x Power Button Detector

`PowerTriggerEngine` has **zero Android framework imports** (`android.*`) so it executes in milliseconds under standard JUnit5 JVM tests with a virtual clock.

```kotlin
class PowerTriggerEngine(
    private val clockElapsedMs: () -> Long,
    private val requiredPresses: Int = 4,
    private val windowMs: Long = 5_000L,
    private val maxInterPressGapMs: Long = 1_800L,
    private val duplicateDebounceMs: Long = 180L,
    private val postTriggerCooldownMs: Long = 4_000L
) {
    sealed interface TriggerResult {
        data object IgnoredDuplicate : TriggerResult
        data object IgnoredCooldown : TriggerResult
        data class PressRecorded(val count: Int, val required: Int) : TriggerResult
        data class Triggered(val triggeredAtMs: Long) : TriggerResult
    }
    // Thread-safe via synchronized state:
    // 1. If now - lastTriggerMs < postTriggerCooldownMs -> IgnoredCooldown
    // 2. If now - lastAcceptedEventMs < duplicateDebounceMs -> IgnoredDuplicate
    // 3. If presses.isNotEmpty() && now - presses.last() > maxInterPressGapMs -> clear presses
    // 4. Append now; prune timestamps where now - ts > windowMs
    // 5. If presses.size >= requiredPresses -> clear presses, lastTriggerMs = now, return Triggered(now)
}
```

- **Integration with `CooldownGuard`:** When `PowerTriggerEngine` emits `Triggered`, `WatchdogService` forwards `SafetyEvent.PowerButton4xTriggered` to `SafetyCoordinator`. If the configured action is SOS, `CooldownGuard` additionally enforces the **60-second global SOS cooldown** and **3-second local trigger debounce** before dispatching any emergency action.

---

### 2.7 `LicenseEngine` — Offline Ed25519 Verification

`LicenseEngine` verifies offline activation codes with zero network calls and uniform API 29–36 compatibility via Google Tink's `Ed25519Verify` (`com.google.crypto.tink.subtle.Ed25519Verify`).

- **Deterministic Device Code:**
  - `rawId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)`
  - `digest = SHA-256("CAMNAM_DEV_V1:" + packageName + ":" + rawId)`
  - First 10 bytes (80 bits) encoded in Crockford Base32 (`XXXX-XXXX-XXXX-XXXX`, 16 chars, no prefix), displayed to the user for offline activation.
- **Activation Payload Format:**
  - `payload = "CAMNAM_LIC_V1|" + deviceCode + "|" + tierCode` (UTF-8 bytes).
  - Publisher signs `payload` offline with an Ed25519 private key producing a 64-byte signature, Base32/Base64Url-encoded into the activation code.
- **Local Verification:**
  - Embedded 32-byte Ed25519 public key constant inside `LicenseEngine` (initialized with a replaceable development public key for testing, swapped with the production public key prior to release signing).
  - `Ed25519Verify(PUBLIC_KEY_BYTES).verify(signatureBytes, payloadBytes)` validates the signature locally. On success, the verified license token is stored in Tink-encrypted DataStore.

---

## 3. Services, Receivers, Exact Alarms & Lock-Screen Trampolines

### 3.1 Complete Android Component Inventory

| Component | Flavor | Type / `foregroundServiceType` | `exported` | Permission Guard / Launch Mechanism | Lifecycle & Role |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `MainActivity` | `main` | Activity (`singleTask`) | `true` | `MAIN` / `LAUNCHER` | Compose UI host; excluded from Recents dynamically only during Recording/SOS. Diff-gates foreground external surface sync via `ExternalSurfaceSyncCoordinator.syncIfChanged()` (`ISS-16`). |
| `WatchdogService` | `main` | Service (`specialUse`) | `false` | `FOREGROUND_SERVICE_SPECIAL_USE`; started by `MainActivity` or `BootCompletedReceiver` | `START_STICKY`, `stopWithTask="false"`. In `direct`, runs persistently 24/7 hosting `ChargerConnectionReceiver`, `ACTION_SCREEN_ON/OFF` (with background-safe `HapticCompat` confirmation on 4x Power triggers), `BatteryAlertGateway` (two-stage `ACTION_BATTERY_LOW`), and `SimMonitorGateway` (`OnSubscriptionsChangedListener`). In `play`, runs **on-demand ONLY while Charger Unplug Alarm is armed** (stops itself immediately when disarmed to satisfy Google Play `specialUse` policy and keep idle battery at `0%`). Wraps notification context via `LocaleCompat.wrapContextForLocale(...)` (`ISS-09`). Also hosts `SirenStrobeEngine` fallback if `AlarmService` hits API 31+ BG FGS restrictions. Zero polling, zero idle WakeLock. |
| `RecordingService` | `main` | Service (`camera\|microphone`) | `false` | Started by `SafetyCoordinator` (direct from UI/Tile/Widget or via `LockScreenTrampolineActivity`) | Calls `ServiceCompat.startForeground` with `CAMERA \| MICROPHONE` (or `CAMERA` only if audio disabled). Owns `RecordingEngine` + locale-wrapped chronometer notification (`ISS-09`). |
| `AlarmService` | `main` | Service (`mediaPlayback`) | `false` | Started by `SafetyCoordinator` on Manual Siren, Safety Timer (`play`), Charger Unplug, or SMS `ALARM` | Plays `USAGE_ALARM` siren (DND override if granted) + `CameraManager.setTorchMode` strobe with locale-wrapped notifications (`ISS-09`). If background start throws `ForegroundServiceStartNotAllowedException` (e.g., `play` on `ACTION_POWER_DISCONNECTED`), `SafetyCoordinator` falls back cleanly to playing `SirenStrobeEngine` inside already-running `WatchdogService`. |
| `ChargerAlarmActivity` | `main` | Activity (Lock-Screen Dismiss) | `false` | `direct`: Full-Screen Intent (`USE_FULL_SCREEN_INTENT`); `play`: High-Priority Notification tap | `showWhenLocked="true"`, `turnScreenOn="true"`, `FLAG_SECURE`, `excludeFromRecents="true"`. Requires Biometric/PIN (`UiDismissChargerAlarmAuthenticated`) to silence `ChargerAlarm`. |
| `SosTrackingService` | `direct` | Service (`location`) | `false` | Started by `SafetyCoordinator` (via silent `1x1` transient overlay or Trampoline fallback; holds `ACCESS_BACKGROUND_LOCATION`) | Runs Doze-safe `AlarmManager` + `LocationEngine` fixes (`5/10/15 min`) up to 2 hours, dispatches periodic SOS/Track SMS automatically matching active app locale (`DEC-03`, `ISS-08`), wraps notification/plurals via `LocaleCompat.wrapContextForLocale(...)` (`ISS-09`), stops on `SAFE_STOP` or `STOP`. |
| `CamNamTileService` | `main` | `TileService` | `true` | `android.permission.BIND_QUICK_SETTINGS_TILE` | Toggles Quick Stealth Recording; uses `TileCompat.startActivityAndCollapse()` (`PendingIntent` on API 34+). |
| `QuickRecordWidgetProvider` | `main` | `AppWidgetProvider` | `true` | `APPWIDGET_UPDATE` (`RemoteViews`) | Neutral `1x1` (`56dp x 48dp`) home widget; click PendingIntent targets non-exported `QuickRecordWidgetActionReceiver` (`ISS-06`). |
| `QuickRecordWidgetActionReceiver` | `main` | BroadcastReceiver | `false` | Explicit `<intent-filter>` (`TOGGLE_RECORD`) | Handles Quick Record widget tap (`enforceIntentFilter` compliant, anti-spoofing), triggers `HapticCompat.performConfirmClick`, dispatches `WidgetQuickRecordToggle`. |
| `Sos3TapWidgetProvider` | `direct` | `AppWidgetProvider` | `true` | `APPWIDGET_UPDATE` (`RemoteViews`) | `1x1` (`56dp x 48dp`, `DEC-01`) 3-tap progress-dot widget (`2000ms` reset window); click/reset PendingIntents target non-exported `Sos3TapWidgetActionReceiver` (`ISS-06`). |
| `Sos3TapWidgetActionReceiver` | `direct` | BroadcastReceiver | `false` | Explicit `<intent-filter>` (`SOS_TAP`, `SOS_RESET`) | Handles 3-Tap SOS widget taps & reset timeouts (`enforceIntentFilter` compliant, anti-spoofing); triggers `performLightTick` on taps 1–2 and `performEmergencyConfirm` on tap 3 (`ISS-12`), dispatching `WidgetSos3TapTriggered`. |
| `BootCompletedReceiver` | `main` | BroadcastReceiver | `true` | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED` (`directBootAware="false"`) | Starts `WatchdogService` (`specialUse` only, catching `ForegroundServiceStartNotAllowedException`) unconditionally in `direct` and ONLY if `charger_alarm_armed == true` in `play`; triggers `ProcessRestartReconcile` (re-arming `SafetyTimer`, recovering `vault/staging/`), and invokes `SimMonitorGateway.verifyActiveSims()` (`direct` only). |
| `SafetyTimerAlarmReceiver` | `main` | BroadcastReceiver | `false` | Fired by `AlarmManager` exact alarm `PendingIntent` | Alerts user on main timer expiry; escalates on grace expiry to P2 `SosActive` (`direct`) or P2 `SafetyTimerAlarm` (`play`). |
| `LockScreenTrampolineActivity` | `direct` | Activity (`1x1` transparent) | `false` | Launched internally from `WatchdogService` / `SmsCommandReceiver` when `SYSTEM_ALERT_WINDOW` is granted | Isolated invisible trampoline promoting `RecordingService` (`camera\|microphone`) legally on Android 14–16 from locked screen, and fallback for `SosTrackingService` (`location`) if silent `1x1` transient overlay fails (`ISS-12`). |
| `RecoveryLockActivity` | `direct` | Activity (Full-Screen Intent) | `false` | Launched via `USE_FULL_SCREEN_INTENT` notification on SMS `LOCK` command | `showWhenLocked="true"`, `turnScreenOn="true"`, `FLAG_SECURE`, displays owner's recovery contact number over lock screen. |
| `SmsCommandReceiver` | `direct` | BroadcastReceiver | `true` | `android.permission.BROADCAST_SMS` (`SMS_RECEIVED`) | Uses `goAsync()`, parses/authenticates SMS via `SmsCommandParser`, forwards command + `subscriptionId` to `SafetyCoordinator`. |
| `CamNamDeviceAdminReceiver` | `direct` | `DeviceAdminReceiver` | `true` | `android.permission.BIND_DEVICE_ADMIN` | Overrides 3-arg `onPasswordFailed(context, intent, user)` / `onPasswordSucceeded(context, intent, user)` verifying `user == Process.myUserHandle()` (ignores Work Profile failures; triggers Intruder Alert on 3rd consecutive failure); backs `lockNow()` and uninstall hardening. |
| `DirectSimMonitorGateway` | `direct` | Runtime Listener (No static receiver) | N/A | `SubscriptionManager.addOnSubscriptionsChangedListener` inside `WatchdogService` (`READ_PHONE_STATE`) + post-boot check | Avoids blocked Android 8+ static `SIM_STATE_CHANGED` broadcast; compares active SIM fingerprints against stored known SIMs and dispatches location SMS on unrecognized SIM. |
| `BatteryAlertReceiver` | `direct` | BroadcastReceiver (Dynamic, Two-Stage) | `false` | Dynamically registered in `WatchdogService` via `BatteryAlertGateway`: `ACTION_BATTERY_LOW`, `ACTION_BATTERY_OKAY`, `ACTION_POWER_CONNECTED` in `IDLE`; if threshold is `15%`, fires immediately on `ACTION_BATTERY_LOW`; for `5–14%`, attaches `ACTION_BATTERY_CHANGED` **only** while battery `<= 15%` until user threshold or recharge | Zero idle CPU wakeups from 100%–16%; triggers Zero-URL 2-SMS low-battery distress alert at user threshold (`5–15%`) and single safe-charging reassurance SMS on subsequent power connect. |
| `ChargerConnectionReceiver` | `main` | BroadcastReceiver (Dynamic) | `false` | Dynamically registered in `WatchdogService` (`ACTION_POWER_DISCONNECTED`) | Triggers P5 Charger Unplug Alarm when user has armed Charger Protection mode. |

### 3.2 Android 14–16 Isolated `1x1` Lock-Screen Trampoline Flow

On Android 14–16 (API 34–36), two distinct OS restrictions apply to background Foreground Service starts:
1. **Background Start Exemption (API 35+):** Holding `SYSTEM_ALERT_WINDOW` alone no longer exempts background FGS starts unless the app either displays a **visible `TYPE_APPLICATION_OVERLAY` window** OR launches a **visible Activity** (which `SYSTEM_ALERT_WINDOW` still legally allows from the background).
2. **`while-in-use` Permission Check (API 34–36):** Starting a `camera` or `microphone` FGS from the background throws `SecurityException` unless the app has a **visible Activity** (or widget/notification tap exemption). A `location` FGS (`SosTrackingService`) may start from the background when `ACCESS_BACKGROUND_LOCATION` is granted and a background-start exemption is satisfied (e.g., visible Activity, visible `TYPE_APPLICATION_OVERLAY`, exact alarm, or battery optimization exemption).

CamNam solves this cleanly in `src/direct` when `Settings.canDrawOverlays(context)` (`SYSTEM_ALERT_WINDOW`) is granted:

1. **Trigger Arrival:** `WatchdogService` detects 4x Power Button presses (or `SmsCommandReceiver` receives `LOCATE`/`TRACK`, or 3-Tap SOS widget fires) from background or locked screen.
2. **Silent Overlay-First for Location FGS (`ISS-12`):** For `StartSosTracking` and `StartAntiTheftTracking`, `DirectTrampolineLaunchGateway` ALWAYS attempts a transient `1x1` transparent `TYPE_APPLICATION_OVERLAY` window first (removed unconditionally in `finally`) whenever `canDrawOverlays()` is true, preventing unnecessary `LockScreenTrampolineActivity` UI flashes across API 29–36 (screen on or off). Only if the silent overlay fails does it fall back to `LockScreenTrampolineActivity`.
3. **Trampoline Launch (Recording & Location Fallback):** `DirectTrampolineLaunchGateway` creates an **explicit** `Intent` targeting `LockScreenTrampolineActivity` with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NO_ANIMATION | FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS` and a short-lived opaque `requestToken` (never passing nested `Intent` extras, ensuring full Android 16 Intent Redirection compliance).
   - If launched via `PendingIntent` on API 34+, `BalCompat` attaches `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)` (and `setPendingIntentCreatorBackgroundActivityStartMode` on API 35+).
4. **Invisible `1x1` Window Configuration (`LockScreenTrampolineActivity.onCreate`):**
   - Theme: `@style/Theme.CamNam.Trampoline` (`windowIsTranslucent = true`, `windowBackground = @android:color/transparent`, `windowNoTitle = true`, `windowAnimationStyle = @null`).
   - Manifest: `android:exported="false"`, `android:excludeFromRecents="true"`, `android:taskAffinity=""`, `android:launchMode="singleInstance"`.
   - Runtime window attributes:
     ```kotlin
     setShowWhenLocked(true)
     setTurnScreenOn(false) // Silent stealth launch: do NOT wake screen
     window.apply {
         setLayout(1, 1)
         setGravity(Gravity.TOP or Gravity.START)
         addFlags(
             WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                 WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                 WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
         )
     }
     ```
5. **Foreground Handoff & Immediate Teardown:**
   - Inside `onResume()` (with an `onStart()` guard if the display is physically dark on an OEM that pauses immediately when `turnScreenOn == false`), the trampoline invokes `ContextCompat.startForegroundService()` for `RecordingService` (`camera|microphone`) or `SosTrackingService` (`location`), wrapped in `try/catch(IllegalStateException, SecurityException)`.
   - Waits up to `400ms` for the service's `CompletableDeferred` confirmation that `ServiceCompat.startForeground()` completed, then immediately calls `finishAndRemoveTask()` with zero transition animation (`overrideActivityTransition` on API 34+, `overridePendingTransition(0, 0)` on API 29–33).
6. **Graceful Degradation (No `SYSTEM_ALERT_WINDOW`, Dark-Screen `SecurityException`, or `play` Flavor):**
   - Any `ForegroundServiceStartNotAllowedException` or `SecurityException` is caught cleanly and dispatched as `SafetyEvent.FgsStartNotAllowed` (zero crash): for `StealthRecord`, posts a high-priority actionable notification and flags Readiness Shield; for `SosActive`/`SmsTrackStart`, immediately sends single-shot `LocationEngine` + SMS inside a dynamically budgeted telemetry WakeLock and posts an actionable notification to promote `SosTrackingService`.

### 3.3 Exact Alarms & `BOOT_COMPLETED` Compliance

- **Safety Timer (`SafetyTimerEngine` + `SafetyTimerAlarmReceiver` in `src/main`):**
  - On Android 14+ (API 34–36), `SCHEDULE_EXACT_ALARM` is **denied by default** on new installs (permitted by Google Play without special alarm-app category approval, unlike `USE_EXACT_ALARM`).
  - Always check `alarmManager.canScheduleExactAlarms()` on API 31+ before calling `AlarmManager.setAlarmClock(AlarmClockInfo(triggerAtMs, showIntent), operationPendingIntent)`.
  - If `canScheduleExactAlarms() == false`, prompt the user in `S07`/`S10` via `Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM` and fall back to `setAndAllowWhileIdle()` with a clear UI warning (never throwing `SecurityException`).
- **`BOOT_COMPLETED` Safety (Android 15–16):**
  - `BootCompletedReceiver` (`directBootAware="false"`, `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` only) **only** starts `WatchdogService` (`foregroundServiceType="specialUse"`), which is permitted from `BOOT_COMPLETED` on Android 15–16. It **never** launches `camera`, `microphone`, `mediaPlayback`, `dataSync`, `mediaProjection`, or `phoneCall` FGS from boot.
  - The start call is wrapped in `try { ContextCompat.startForegroundService(...) } catch (e: RuntimeException) { ... }` (covering `ForegroundServiceStartNotAllowedException` and `SecurityException`) so OEM boot policies can never cause a crash loop.

---

## 4. API-Tier `CompatLayer` & OEM Readiness Profiles

### 4.1 Versioned `CompatLayer` Abstractions

All OS version checks (`Build.VERSION.SDK_INT`) are strictly encapsulated inside `com.camnam.app.compat.*`. Core engines and UI screens never branch directly on SDK integers.

| Capability | API 29–30 (Android 10–11) | API 31–33 (Android 12–13) | API 34–36 (Android 14–16) |
| :--- | :--- | :--- | :--- |
| **Vault Storage & Export** | Private `filesDir` + SAF `ACTION_CREATE_DOCUMENT` for authenticated user export | Same (`filesDir` exempt from Scoped Storage & `MediaStore`) | Same; zero `READ_MEDIA_VIDEO` needed |
| **Offline Location Race** | `GPS_PROVIDER` + `NETWORK_PROVIDER`; `getCurrentLocation()` on API 30, `requestLocationUpdates()` on API 29 | `FUSED_PROVIDER` + `GPS_PROVIDER` via platform `LocationManager` | Same + `foregroundServiceType="location"` enforcement |
| **Notifications** | Runtime permission not required | `POST_NOTIFICATIONS` runtime permission required on API 33+ | Same + `setUsesChronometer(true)` ongoing FGS notification |
| **Full-Screen Intent** | Granted at install via manifest | Granted at install via manifest | Check `NotificationManager.canUseFullScreenIntent()`; deep-link `Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` |
| **Dynamic Receivers** | `context.registerReceiver(r, filter)` | `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED / RECEIVER_EXPORTED)` (API 33+) | Mandatory explicit export flag (`RECEIVER_EXPORTED` only for system broadcasts like `SCREEN_ON/OFF`, `RECEIVER_NOT_EXPORTED` for internal) |
| **Foreground Services** | `startForeground(id, notif)` | `ServiceCompat.startForeground(...)` + `MediaRecorder(context)` | Mandatory FGS type flags (`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, `CAMERA`, `MICROPHONE`, `LOCATION`, `MEDIA_PLAYBACK`) + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` |
| **Quick Settings Tile** | `startActivityAndCollapse(Intent)` | `startActivityAndCollapse(Intent)` | `startActivityAndCollapse(PendingIntent)` (API 34+ throws on `Intent` overload) |
| **PendingIntent BAL** | Default allowed | Default allowed | Explicit `ActivityOptions.setPendingIntentBackgroundActivityStartMode(...)` (API 34+) & creator opt-in (API 35+); `ALLOW_IF_VISIBLE` (API 36) for UI intents; `StrictMode.VmPolicy.Builder().detectBlockedBackgroundActivityLaunch()` in debug builds (API 36) |
| **Restricted Settings (Sideloaded APK)** | N/A | Restricted Settings introduced (API 33 — Device Admin / Accessibility) | Sideloaded `direct` APKs also lock SMS (`SEND_SMS`/`RECEIVE_SMS`) on API 35–36 until unlocked via App Info -> 3-dot menu -> *Allow restricted settings*; Readiness Shield covers API 33–36 and opens `ACTION_APPLICATION_DETAILS_SETTINGS` |
| **SIM Fingerprinting** | `SubscriptionManager.activeSubscriptionInfoList`: `subscriptionId`, `carrierId`, `simSlotIndex`, `mccString`, `mncString` (never `getIccId()`), monitored via `OnSubscriptionsChangedListener` + post-boot check | Same | Same |
| **Intent Redirection (API 36)** | Standard explicit intents | Standard explicit intents | Zero nested `Intent` extras anywhere; all internal components `exported="false"`; immutable `PendingIntent.FLAG_IMMUTABLE` everywhere |

### 4.2 OEM Persistence & Conflict Profiles (`OemReadinessRegistry`)

`OemReadinessRegistry` inspects `Build.MANUFACTURER.lowercase(Locale.ROOT)` and returns a prioritized list of actionable Readiness Shield cards with deep-link intents (falling back gracefully to `ACTION_APPLICATION_DETAILS_SETTINGS` if an OEM activity is absent):

| Manufacturer (`Build.MANUFACTURER`) | OS Skin | Mandatory Persistence & Conflict Checklist Items |
| :--- | :--- | :--- |
| `samsung` | One UI | 1. Battery -> **Unrestricted**.<br>2. Battery -> Background usage limits -> **Never auto sleeping apps** (add CamNam).<br>3. Advanced Features -> Side button -> **Disable Double press** (Camera/Wallet conflict).<br>4. Recents -> Tap app icon -> **Keep open** (Lock in Recents). |
| `xiaomi`, `redmi`, `poco` | HyperOS / MIUI | 1. App Info -> **Autostart** (Enable).<br>2. Battery saver -> **No restrictions**.<br>3. Other permissions -> **Display pop-up windows while running in the background**.<br>4. Additional settings -> Gesture shortcuts -> **Disable Double press power button**.<br>5. Recents -> Long-press card -> **Lock**. |
| `oneplus`, `oppo` | OxygenOS / ColorOS | 1. Battery usage -> **Allow background activity**.<br>2. Battery usage -> **Allow auto launch**.<br>3. App Info -> **Disable Pause app activity if unused**.<br>4. System settings -> Power button -> **Disable Double-click for Camera/Wallet**.<br>5. Recents -> 3-dot menu -> **Lock**. |
| `realme` | Realme UI | 1. App Management -> Battery usage -> **Allow foreground & background activity** + **Allow auto-launch**.<br>2. Disable **Pause app activity if unused**.<br>3. Disable Power button double-press shortcut.<br>4. Recents -> **Lock**. |
| `motorola` | My UX / Hello UI | 1. App Battery usage -> **Unrestricted**.<br>2. Gestures -> **Disable Double press power key**.<br>3. Disable **Manage app if unused**. |
| `google` (and AOSP fallback) | Pixel / Stock Android | 1. App battery usage -> **Allow background usage -> Unrestricted**.<br>2. App Info -> **Disable Pause app activity if unused**.<br>3. System -> Gestures -> **Disable Quickly open camera**.<br>4. Safety & emergency -> Note 4-press CamNam vs. 5-press Android Emergency SOS timing separation. |

---

## 5. Storage & Security Layout

### 5.1 App-Private Directory Structure (`context.filesDir`)

All CamNam data resides strictly inside `context.filesDir` (`0700` app-private sandbox) with `android:allowBackup="false"`, `android:dataExtractionRules="@xml/data_extraction_rules"` (API 31+), zero `WRITE_EXTERNAL_STORAGE` usage, and a `.nomedia` sentinel file so no media scanner indexes any subdirectory:

```text
/data/user/0/com.camnam.app/files/
├── .nomedia
├── datastore/
│   ├── camnam_security_prefs.pb           # Tink AEAD encrypted: Vault PIN hash/salt, SMS secret PIN, License token
│   ├── camnam_config_prefs.pb             # Tink AEAD encrypted: Onboarding, contacts (1–2), recording/timer/trigger settings
│   └── camnam_runtime_state.pb            # Tink AEAD encrypted: Known SIM fingerprints, latches, active timer/tracking deadlines
└── vault/
    ├── .nomedia
    ├── index/
    │   └── vault_index.cnv                # Tink AEAD encrypted kotlinx.serialization JSON index (id, createdAtEpochMs, durationMs, sizeBytes, mediaType, lensFacing, recovered)
    ├── media/
    │   ├── <uuid>.cnv                     # AES-256-GCM framed encrypted video chunks
    │   └── <uuid>_intruder.cnv            # AES-256-GCM encrypted intruder front-camera JPEG
    ├── thumbs/
    │   └── <uuid>.thumb.cnv               # AES-256-GCM encrypted JPEG thumbnail
    └── staging/
        └── <sessionId>_<seq>.mp4.tmp      # Ephemeral active recording chunk; deleted immediately after streaming encryption
```

### 5.2 Encrypted DataStore Schemas

All three DataStore files use a custom `EncryptedPreferencesSerializer` (or Tink `Aead` wrapping serialized byte payloads) backed by `AndroidKeysetManager` (`AES256_GCM` key template, master key URI `android-keystore://camnam_datastore_kek_v1`):

- **`camnam_security_prefs.pb`:** `vault_pin_hash_b64`, `vault_pin_salt_b64`, `vault_pin_iterations` (`210000`), `sms_secret_pin`, `biometric_enabled`, `license_device_code`, `license_signature_b64`, `license_verified_tier`.
- **`camnam_config_prefs.pb`:** `onboarding_completed`, `emergency_contact_1_name`, `emergency_contact_1_phone`, `emergency_contact_2_name`, `emergency_contact_2_phone`, `emergency_contact_3_name` *(legacy schema compatibility, capped to 2 active contacts)*, `emergency_contact_3_phone` *(legacy schema compatibility)*, `preferred_sms_subscription_id`, `sos_countdown_sec` (`3..10`), `sos_bypass_countdown`, `sos_auto_call_enabled`, `sos_speakerphone_enabled`, `sos_tracking_interval_min` (`5`/`10`/`15`), `rec_lens`, `rec_resolution`, `rec_audio_enabled`, `rec_chunk_minutes` (`2..5`), `power_4x_action` (`STEALTH_RECORD` / `SOS` / `OFF`), `intruder_alert_enabled`, `sim_change_alert_enabled`, `low_battery_alert_enabled`, `low_battery_threshold_pct` (`5..15`), `safe_charging_reassurance_enabled`, `sms_arabic_template_enabled`, `safe_simulation_mode_enabled`, `neutral_notification_title`, `neutral_notification_icon_id`, `power_conflict_guide_confirmed`, `oem_steps_confirmed_mask`.
- **`camnam_runtime_state.pb`:** `known_sim_fingerprints_json`, `low_battery_alert_sent_latch`, `safety_timer_main_deadline_epoch_ms`, `safety_timer_grace_deadline_epoch_ms`, `charger_alarm_armed`, `failed_unlock_count`, `active_sos_tracking_end_epoch_ms`, `active_sos_tracking_interval_min`, `active_anti_theft_tracking_end_epoch_ms`, `active_anti_theft_sender`, `active_anti_theft_sub_id`.

### 5.3 Android Keystore Key Lifecycle

| Keystore Alias | Algorithm & Spec | Purpose | Rotation / Invalidated Behavior |
| :--- | :--- | :--- | :--- |
| `camnam_vault_kek_v1` | `AES/GCM/NoPadding`, 256-bit, StrongBox preferred (`setIsStrongBoxBacked(true)` with `StrongBoxUnavailableException` fallback to TEE) | Wraps per-file 256-bit DEKs in `.cnv` headers | Never tied to biometric enrollment invalidation (`setInvalidatedByBiometricEnrollment(false)`) so adding a new fingerprint never permanently bricks existing vault videos; access is gated by `VaultAuthGate` + PIN fallback. |
| `camnam_datastore_kek_v1` | `AES/GCM/NoPadding`, 256-bit (via Tink `AndroidKeysetManager`) | Master KEK encrypting Tink keyset for DataStore files | Generated once on first launch; persisted exclusively in Android Keystore hardware-backed storage. |

### 5.4 Remote Vault Wipe (`REMOTE_WIPE`) Guarantees

When an authenticated SMS `WIPE` command arrives (P1 highest priority):

1. `SafetyCoordinator` immediately preempts any active mode (stopping `RecordingEngine` without encrypting the in-progress staging file, halting `AlarmService`/`SosTrackingService`).
2. **Cryptographic Erasure (Instant Irreversibility):** `KeystoreManager.deleteKey("camnam_vault_kek_v1")` destroys the hardware-backed Vault KEK in Android Keystore. Even on flash storage with wear-leveling, all existing `.cnv` files become mathematically unrecoverable immediately because every per-file DEK is wrapped exclusively by `camnam_vault_kek_v1`.
3. **Physical Deletion:** Recursively deletes every file inside `vault/media/`, `vault/thumbs/`, `vault/staging/`, and `vault/index/`, then recreates empty directories with `.nomedia`.
4. **Key Regeneration:** Lazily generates a fresh `camnam_vault_kek_v1` on the next future recording session.
5. **Verification & Confirmation:** Verifies `vault/media`, `vault/thumbs`, and `vault/staging` report `0` files, transitions `SafetyCoordinator` to `Idle`, and replies via the originating SIM `subscriptionId` with a wipe confirmation SMS.

---

## 6. Manifest Merging Strategy

Gradle merges `src/main/AndroidManifest.xml` with either `src/direct/AndroidManifest.xml` or `src/play/AndroidManifest.xml`. All three manifests declare `xmlns:tools="http://schemas.android.com/tools"` and explicitly strip network permissions. *(During incremental build in `docs/TASKS.md`, `T-02` registers base permissions, `<application>`, and `MainActivity`, while each subsequent task registers its own Service/Receiver/Activity/Widget as it is implemented so every commit builds cleanly.)*

### 6.1 `app/src/main/AndroidManifest.xml` (Shared Core — Final Target State)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- STRICT OFFLINE INVARIANT: Block transitive network permissions -->
    <uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" tools:node="remove" />

    <!-- Shared Core & Play-Safe Permissions (Zero SMS/Call/Location/Admin/Overlay/FSI) -->
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.VIBRATE" />
    <uses-permission android:name="android.permission.ACCESS_NOTIFICATION_POLICY" />
    <uses-permission android:name="android.permission.USE_BIOMETRIC" />
    <uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

    <uses-feature android:name="android.hardware.camera" android:required="false" />
    <uses-feature android:name="android.hardware.camera.flash" android:required="false" />

    <application
        android:name=".CamNamApplication"
        android:allowBackup="false"
        android:fullBackupContent="false"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:enableOnBackInvokedCallback="true"
        android:intentMatchingFlags="enforceIntentFilter"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@style/Theme.CamNam">

        <activity
            android:name=".ui.MainActivity"
            android:exported="true"
            android:launchMode="singleTask">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <!-- Shared Lock-Screen Charger Alarm Dismiss Activity -->
        <activity
            android:name=".ui.alarm.ChargerAlarmActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:launchMode="singleTop"
            android:showWhenLocked="true"
            android:turnScreenOn="true"
            android:theme="@style/Theme.CamNam" />

        <!-- Lightweight Event-Driven Passive Watchdog (Zero Polling, No 6h Timeout) -->
        <service
            android:name=".service.WatchdogService"
            android:exported="false"
            android:stopWithTask="false"
            android:foregroundServiceType="specialUse">
            <property
                android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="personal_safety_event_watchdog_screen_and_power_monitors" />
        </service>

        <!-- Stealth Background Video Recording Service -->
        <service
            android:name=".service.RecordingService"
            android:exported="false"
            android:stopWithTask="false"
            android:foregroundServiceType="camera|microphone" />

        <!-- Siren & Flashlight Strobe Service -->
        <service
            android:name=".service.AlarmService"
            android:exported="false"
            android:foregroundServiceType="mediaPlayback" />

        <!-- Quick Settings Tile -->
        <service
            android:name=".service.CamNamTileService"
            android:exported="true"
            android:icon="@drawable/ic_qs_tile_neutral"
            android:label="@string/qs_tile_label"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
            <intent-filter>
                <action android:name="android.service.quicksettings.action.QS_TILE" />
            </intent-filter>
        </service>

        <!-- Boot & App Update Recovery (Launches specialUse WatchdogService ONLY) -->
        <receiver
            android:name=".receiver.BootCompletedReceiver"
            android:exported="true"
            android:directBootAware="false">
            <intent-filter>
                <action android:name="android.intent.action.BOOT_COMPLETED" />
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
            </intent-filter>
        </receiver>

        <!-- Shared Exact Safety Timer Alarm Receiver -->
        <receiver
            android:name=".receiver.SafetyTimerAlarmReceiver"
            android:exported="false" />

        <!-- Shared Quick Stealth Record Home Screen Widget -->
        <receiver
            android:name=".widget.QuickRecordWidgetProvider"
            android:exported="true"
            android:label="@string/widget_quick_record_label">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/widget_quick_record_info" />
        </receiver>

        <!-- Internal Non-Exported Receiver for Quick Record Widget Click Action (Android 16/17 enforceIntentFilter) -->
        <receiver
            android:name=".widget.QuickRecordWidgetActionReceiver"
            android:exported="false">
            <intent-filter>
                <action android:name="com.camnam.app.widget.action.TOGGLE_RECORD" />
            </intent-filter>
        </receiver>
    </application>
</manifest>
```

### 6.2 `app/src/direct/AndroidManifest.xml` (Primary Full-Feature Flavor — Final Target State)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Direct-Flavor Telephony, Location, Anti-Theft & Trampoline Permissions -->
    <uses-permission android:name="android.permission.SEND_SMS" />
    <uses-permission android:name="android.permission.RECEIVE_SMS" />
    <uses-permission android:name="android.permission.CALL_PHONE" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
    <uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />
    <uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
    <uses-permission
        android:name="android.permission.WRITE_SECURE_SETTINGS"
        tools:ignore="ProtectedPermissions" />
    <uses-permission android:name="moe.shizuku.manager.permission.API_V23" />

    <uses-feature android:name="android.hardware.telephony" android:required="false" />

    <application>
        <!-- Isolated 1x1 Transparent Lock-Screen Trampoline (Android 14–16 FGS Handoff) -->
        <activity
            android:name=".direct.trampoline.LockScreenTrampolineActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:launchMode="singleInstance"
            android:showWhenLocked="true"
            android:turnScreenOn="false"
            android:taskAffinity=""
            android:theme="@style/Theme.CamNam.Trampoline" />

        <!-- Full-Screen Recovery Message Overlay on SMS LOCK Command -->
        <activity
            android:name=".direct.admin.RecoveryLockActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:launchMode="singleTop"
            android:showWhenLocked="true"
            android:turnScreenOn="true"
            android:theme="@style/Theme.CamNam.Recovery" />

        <!-- SOS & Anti-Theft Periodic Location Tracking Service -->
        <service
            android:name=".direct.sos.SosTrackingService"
            android:exported="false"
            android:stopWithTask="false"
            android:foregroundServiceType="location" />

        <!-- Incoming SMS Anti-Theft Command Receiver -->
        <receiver
            android:name=".direct.sms.SmsCommandReceiver"
            android:exported="true"
            android:permission="android.permission.BROADCAST_SMS">
            <intent-filter android:priority="999">
                <action android:name="android.provider.Telephony.SMS_RECEIVED" />
            </intent-filter>
        </receiver>

        <!-- Device Admin Receiver (Intruder Alert + Remote Lock + Uninstall Hardening) -->
        <receiver
            android:name=".direct.admin.CamNamDeviceAdminReceiver"
            android:exported="true"
            android:permission="android.permission.BIND_DEVICE_ADMIN">
            <meta-data
                android:name="android.app.device_admin"
                android:resource="@xml/device_admin_policies" />
            <intent-filter>
                <action android:name="android.app.action.DEVICE_ADMIN_ENABLED" />
                <action android:name="android.app.action.ACTION_PASSWORD_FAILED" />
                <action android:name="android.app.action.ACTION_PASSWORD_SUCCEEDED" />
            </intent-filter>
        </receiver>

        <!-- Direct-Only 1x1 3-Tap SOS Home Screen Widget -->
        <receiver
            android:name=".direct.widget.Sos3TapWidgetProvider"
            android:exported="true"
            android:label="@string/widget_sos_3tap_label">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/widget_sos_3tap_info" />
        </receiver>

        <!-- Internal Non-Exported Receiver for 3-Tap SOS Widget Actions (Android 16/17 enforceIntentFilter) -->
        <receiver
            android:name=".direct.widget.Sos3TapWidgetActionReceiver"
            android:exported="false">
            <intent-filter>
                <action android:name="com.camnam.app.direct.widget.action.SOS_TAP" />
                <action android:name="com.camnam.app.direct.widget.action.SOS_RESET" />
            </intent-filter>
        </receiver>

        <!-- Note: SIM hot-swap detection uses SubscriptionManager.OnSubscriptionsChangedListener
             inside WatchdogService + post-boot verifyActiveSims() (no static SIM_STATE_CHANGED). -->
    </application>
</manifest>
```

### 6.3 `app/src/play/AndroidManifest.xml` (Google Play Compliant Flavor)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Defensive Play Store Strip: Guarantee zero restricted permissions ever merge -->
    <uses-permission android:name="android.permission.SEND_SMS" tools:node="remove" />
    <uses-permission android:name="android.permission.RECEIVE_SMS" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_SMS" tools:node="remove" />
    <uses-permission android:name="android.permission.CALL_PHONE" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" tools:node="remove" />
    <uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" tools:node="remove" />
    <uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" tools:node="remove" />
    <uses-permission android:name="android.permission.WRITE_SECURE_SETTINGS" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" tools:node="remove" />
    <uses-permission android:name="moe.shizuku.manager.permission.API_V23" tools:node="remove" />

    <application />
</manifest>
```
