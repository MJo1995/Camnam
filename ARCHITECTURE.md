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
        │       │   └── timer/             # Safety timer scheduler interface & Play-safe local logic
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
        │       ├── receiver/              # Shared dynamic/static receivers (charger unplug)
        │       │   └── ChargerConnectionReceiver.kt
        │       └── ui/                    # Jetpack Compose screens, navigation, Readiness Shield
        │           ├── MainActivity.kt
        │           ├── theme/
        │           ├── navigation/
        │           ├── vault/
        │           ├── record/
        │           ├── sos/
        │           ├── timer/
        │           ├── readiness/
        │           ├── simulation/
        │           └── settings/
        │
        ├── direct/                        # PRIMARY FLAVOR: FULL ANTI-THEFT, SMS, CALL, ADMIN
        │   ├── AndroidManifest.xml        # Adds SMS, Call, Admin, SAW, FSI, Boot, Exact Alarm
        │   ├── res/xml/
        │   │   └── device_admin_policies.xml
        │   └── java/com/camnam/app/
        │       ├── di/
        │       │   └── FlavorBindingsModule.kt
        │       ├── direct/
        │       │   ├── DirectCapabilities.kt
        │       │   ├── sms/
        │       │   │   ├── SmsEngine.kt
        │       │   │   ├── SmsCommandParser.kt
        │       │   │   ├── SmsRateLimiter.kt
        │       │   │   ├── SimulationSmsDecorator.kt
        │       │   │   └── SmsCommandReceiver.kt
        │       │   ├── call/
        │       │   │   └── DirectCallDispatchGateway.kt
        │       │   ├── admin/
        │       │   │   ├── CamNamDeviceAdminReceiver.kt
        │       │   │   ├── DirectDeviceAdminGateway.kt
        │       │   │   └── RecoveryLockActivity.kt
        │       │   ├── sim/
        │       │   │   ├── SimStateReceiver.kt
        │       │   │   └── DirectSimMonitorGateway.kt
        │       │   ├── battery/
        │       │   │   ├── BatteryAlertReceiver.kt
        │       │   │   └── DirectBatteryAlertGateway.kt
        │       │   ├── trampoline/
        │       │   │   ├── LockScreenTrampolineActivity.kt
        │       │   │   └── DirectTrampolineLaunchGateway.kt
        │       │   ├── boot/
        │       │   │   └── BootCompletedReceiver.kt
        │       │   ├── timer/
        │       │   │   └── SafetyTimerAlarmReceiver.kt
        │       │   ├── sos/
        │       │   │   └── SosTrackingService.kt
        │       │   └── shizuku/
        │       │       └── ShizukuRemoteGpsGateway.kt
        │
        ├── play/                          # CLEAN GOOGLE PLAY FLAVOR (ZERO RESTRICTED PERMS)
        │   ├── AndroidManifest.xml        # Zero SMS, Call, DeviceAdmin, SAW, or FSI permissions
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

`src/main` never imports any class from `com.camnam.app.direct.*` or `com.camnam.app.play.*`. Instead, `src/main` depends exclusively on interfaces in `com.camnam.app.gateway.*`. Both `src/direct` and `src/play` provide a Hilt `@Module` with the identical class name `com.camnam.app.di.FlavorBindingsModule`:

| Gateway Interface (`src/main`) | `src/direct` Implementation | `src/play` Implementation |
| :--- | :--- | :--- |
| `FlavorCapabilities` | `DirectCapabilities` (all flags `true`) | `PlayCapabilities` (SMS/Call/Admin/SIM/Trampoline/Shizuku = `false`) |
| `SmsDispatchGateway` | `SimulationSmsDecorator(SmsEngine)` | `NoOpSmsDispatchGateway` (returns `Result.UnsupportedInFlavor`) |
| `CallDispatchGateway` | `DirectCallDispatchGateway` (with simulation guard) | `NoOpCallDispatchGateway` (opens `ACTION_DIAL` only if user taps) |
| `DeviceAdminGateway` | `DirectDeviceAdminGateway` (`DevicePolicyManager`) | `NoOpDeviceAdminGateway` (`isActive = false`, no-op lock) |
| `SimMonitorGateway` | `DirectSimMonitorGateway` (`SubscriptionManager`) | `NoOpSimMonitorGateway` |
| `TrampolineLaunchGateway` | `DirectTrampolineLaunchGateway` (`1x1` Activity) | `NoOpTrampolineLaunchGateway` (falls back to high-priority notification) |
| `BatteryAlertGateway` | `DirectBatteryAlertGateway` (low-battery + safe-charge SMS) | `NoOpBatteryAlertGateway` (local notification only) |
| `RemoteGpsGateway` | `ShizukuRemoteGpsGateway` (`WRITE_SECURE_SETTINGS`) | `NoOpRemoteGpsGateway` |

UI screens query `FlavorCapabilities` to hide or omit restricted cards (SMS Anti-Theft, SIM Change, Device Admin) completely in `play` builds without dead buttons or broken intents.

### 1.3 Approved Dependency Stack (Strict Allowlist)

- **UI & Architecture:** `androidx.compose.*` (Material 3), `androidx.navigation:navigation-compose`, `androidx.lifecycle:lifecycle-runtime-compose`, `com.google.dagger:hilt-android`.
- **Storage & Cryptography:** `androidx.datastore:datastore-preferences`, `com.google.crypto.tink:tink-android` (AEAD for DataStore + `Ed25519Verify` for offline license verification), `androidx.biometric:biometric`.
- **Media & Playback:** Platform `android.hardware.camera2`, `android.media.MediaRecorder`, `androidx.media3:media3-exoplayer` (offline local `DataSource` only — zero `media3-datasource-okhttp` or `media3-datasource-cronet`).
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

Every PR and release build executes `scripts/verify_apk_invariants.sh` against both `directRelease` and `playRelease` APKs. Any violation fails the CI job with a non-zero exit code:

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
)

for perm in "${UNIVERSAL_FORBIDDEN[@]}"; do
  if echo "$PERMS" | grep -q "$perm"; then
    echo "FAIL: Forbidden permission detected in $FLAVOR APK: $perm"
    exit 1
  fi
done

# 2. Verify android:allowBackup="false"
if ! echo "$MANIFEST" | grep -q 'allowBackup(0x01010280)=(type 0x12)0x0'; then
  echo "FAIL: android:allowBackup must be explicitly false in $FLAVOR APK"
  exit 1
fi

# 3. Play-Flavor Restricted Permission Gate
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
  )
  for perm in "${PLAY_FORBIDDEN[@]}"; do
    if echo "$PERMS" | grep -q "$perm"; then
      echo "FAIL: Play-restricted permission leaked into play APK: $perm"
      exit 1
    fi
  done
fi

echo "PASS: All aapt2 security and flavor invariants verified for $FLAVOR ($APK_PATH)"
```

---

## 2. Core Shared Engines (Contracts, Threading & Data Flow)

### 2.1 `SafetyCoordinator` — P1–P5 Hardware Arbitration & Preemption

`SafetyCoordinator` is a `@Singleton` state machine injected across all services, receivers, and ViewModels. It serializes all state transitions through a single `Mutex` on a dedicated single-threaded dispatcher (`Dispatchers.Default.limitedParallelism(1)`) to eliminate hardware races across Camera, Microphone, Torch, and Audio output.

#### State & Event Contracts

```kotlin
enum class ModePriority(val rank: Int) {
    P1_WIPE_OR_SAFE_STOP(1),
    P2_SOS_ACTIVE(2),
    P3_ANTI_THEFT_ACTIVE(3),
    P4_STEALTH_RECORD(4),
    P5_STANDALONE_PROTECTION(5),
    IDLE(99)
}

sealed interface SafetyState {
    val priority: ModePriority

    data object Idle : SafetyState { override val priority = ModePriority.IDLE }
    data class StealthRecording(val sessionId: String, val startedAtElapsedMs: Long, val audioEnabled: Boolean) : SafetyState {
        override val priority = ModePriority.P4_STEALTH_RECORD
    }
    data class SosActive(val sessionId: String, val startedAtElapsedMs: Long, val trackingActive: Boolean) : SafetyState {
        override val priority = ModePriority.P2_SOS_ACTIVE
    }
    data class AntiTheftAlarmFlash(val senderNumber: String?, val subId: Int?) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT_ACTIVE
    }
    data class AntiTheftLockMessage(val recoveryContact: String) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT_ACTIVE
    }
    data class AntiTheftCallbackCall(val senderNumber: String) : SafetyState {
        override val priority = ModePriority.P3_ANTI_THEFT_ACTIVE
    }
    data class StandaloneProtection(val kind: StandaloneKind) : SafetyState {
        override val priority = ModePriority.P5_STANDALONE_PROTECTION
    }
    data object WipingVault : SafetyState { override val priority = ModePriority.P1_WIPE_OR_SAFE_STOP }
}
```

#### Hardware Arbitration Matrix

| Priority | Active Mode | Hardware Leased | Preemption Behavior |
| :--- | :--- | :--- | :--- |
| **P1** | `REMOTE_WIPE` / `SAFE_STOP` | None (Teardown all) | Immediately preempts P2–P5. Awaits `RecordingEngine.stopAndFinalizeAtomic()` if P4 was active, stops siren/torch/tracking, executes wipe or sends reassurance SMS, transitions to `Idle`, restores Recents visibility. |
| **P2** | `SOS_ACTIVE` / Timer Escalation | Audio Output / Call Mic (after flush) | Preempts P3, P4, P5. First flushes & closes `RecordingEngine` (`NonCancellable + Dispatchers.IO`) so microphone is released cleanly, hides all tasks from Recents, dispatches SOS SMS + `LocationEngine` tracking, then places automated call to Contact #1. |
| **P3** | `ALARM_FLASH`, `LOCK_MESSAGE`, `CALLBACK_CALL` | Alarm Stream + `setTorchMode` OR Call Mic | Preempts P4, P5, and sibling P3 modes. Flushes `RecordingEngine` first so `CameraManager.setTorchMode()` never collides with an open Camera2 session. `CALLBACK_CALL` immediately silences `ALARM_FLASH` so surroundings are audible. |
| **P4** | `STEALTH_RECORD` | Camera2, Microphone (if enabled), Camera2 Torch | Preempts P5. Hides all app tasks from Recents (`appTasks.forEach { it.setExcludeFromRecents(true) }`). Releases all leases via atomic flush on preemption, battery `<= 3%`, or low storage. |
| **P5** | Charger Alarm, Manual Siren/Flash, Intruder Photo | Alarm Stream / Torch / Front Camera | Runs **only** when state is `Idle`. If 3rd failed unlock occurs during `STEALTH_RECORD`, skips front-camera capture and dispatches location SMS via parallel telemetry. |

**Allowed Parallel Telemetry:** `LocationEngine.acquireFix()` and `SmsDispatchGateway.sendSms()` do **not** require a `HardwareLease` and may run concurrently alongside `STEALTH_RECORD`, `ALARM_FLASH`, or `LOCK_MESSAGE`.

**Dynamic Recents Visibility (`RecentsVisibilityController`):** Triggered inside `SafetyCoordinator` on every state transition:
- Entering `StealthRecording` or `SosActive`: `activityManager.appTasks.forEach { it.setExcludeFromRecents(true) }`.
- Returning to `Idle`: `activityManager.appTasks.forEach { it.setExcludeFromRecents(false) }`.

---

### 2.2 `LocationEngine` — Unified High-Accuracy Offline Location

`LocationEngine` is the sole location provider for SOS, SMS locate/track, intruder alert, SIM change, and low-battery alerts. It uses **only** platform `android.location.LocationManager` and `android.telephony.TelephonyManager` (zero `play-services-location`, zero `INTERNET`).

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
   - **API 31–36:** Concurrently registers listeners on `LocationManager.FUSED_PROVIDER` and `LocationManager.GPS_PROVIDER` (whichever are enabled).
   - **API 29–30:** Concurrently registers listeners on `LocationManager.GPS_PROVIDER` and `LocationManager.NETWORK_PROVIDER` (whichever are enabled).
   - Listeners execute on a dedicated `HandlerThread` (`camnam-loc`) bridged into a `callbackFlow` with guaranteed `removeUpdates()` in `awaitClose`.
2. **Bounded 12–15s Best-Fix Window:**
   - Window duration defaults to `15_000ms` (configurable `12_000..15_000ms`).
   - Every candidate `Location` is filtered for freshness using monotonic `elapsedRealtimeNanos` (`ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L`), rejecting fixes older than `30_000ms` during the live race.
   - `FixQualityScorer` computes a composite score: `score = accuracyMeters + (ageMs / 1000f) * 2.0f` (lower is better).
3. **Early Exit:**
   - The race terminates immediately and unregisters all listeners as soon as a fresh fix (`ageMs <= 10_000ms`) achieves `accuracyMeters <= 15.0f` (or `<= 20.0f` after `6_000ms` elapsed).
4. **Deterministic Fallback Chain:**
   - **Fallback 1 (Best Live Candidate):** Return the lowest-score fix collected before window timeout.
   - **Fallback 2 (Recent Last-Known):** Query `getLastKnownLocation()` across all enabled providers; accept the best fix with `ageMs <= 600_000ms` (10 minutes).
   - **Fallback 3 (Raw Cell Tower Snapshot):** Call `TelephonyManager.requestCellInfoUpdate()` (API 29+) with a `2_000ms` timeout (falling back to `getAllCellInfo()`) and extract the registered serving cell (`isRegistered == true`) across `CellInfoNr`, `CellInfoLte`, `CellInfoWcdma`, and `CellInfoGsm` (`MCC`, `MNC`, `LAC/TAC`, `CellID`).
5. **Battery Invariant Enforcement:**
   - Single-shot calls (`acquireBestFix()`) always unregister listeners in `finally`.
   - Active tracking sessions (`SosTrackingService` / SMS Track, max 2 hours) schedule spaced single-shot acquisitions (e.g., every 2–5 minutes) rather than holding a continuous high-frequency GPS stream.

---

### 2.3 `RecordingEngine` — Camera2 + MediaRecorder & Atomic Finalization

`RecordingEngine` executes inside `RecordingService` (`foregroundServiceType="camera|microphone"` when audio is enabled, or `camera` only when audio is disabled).

- **Camera2 + MediaRecorder Binding:**
  - Opens the selected lens (`LENS_FACING_BACK` or `LENS_FACING_FRONT`) via `CameraManager.openCamera()` on a dedicated `HandlerThread` (`camnam-cam2`).
  - Queries `StreamConfigurationMap` + `EncoderProfiles` (API 31+) / `CamcorderProfile` (API 29–30) to clamp the user's requested resolution (720p / 1080p / 4K) to a hardware-supported size and frame rate.
  - Configures `MediaRecorder` (`MediaRecorder(context)` on API 31+, `MediaRecorder()` on API 29–30) with `H264` / `HEVC` video encoder, optional `AAC` audio encoder, and binds `mediaRecorder.surface` to a `TEMPLATE_RECORD` `CaptureRequest.Builder`.
  - **In-Session Torch:** Toggles flashlight exclusively via `CaptureRequest.FLASH_MODE_TORCH` on the active `CameraCaptureSession` (never `CameraManager.setTorchMode`, which fails while the camera is open).
- **Chunked Segmentation (2–5 Minute Chunks):**
  - Each chunk writes to a private staging file `filesDir/vault/staging/<sessionId>_<seq>.mp4.tmp`.
  - At the configured chunk duration (`maxDurationMs = 120_000..300_000ms`), `MediaRecorder.setNextOutputFile()` rolls seamlessly into the next staging file. The completed staging chunk is immediately handed to `VaultCryptoEngine.encryptStagingChunk()` on `Dispatchers.IO`, generating `<uuid>.cnv` in `filesDir/vault/media/` and deleting the staging file.
- **Atomic `moov` Finalization:**
  - On stop, preemption, battery `<= 3%`, or low storage (`< 250 MB` free via `StatFs` checked at chunk boundaries and every 30s), `stopAndFinalizeAtomic()` runs inside `withContext(NonCancellable + Dispatchers.IO)`:
    1. Holds the active recording `PARTIAL_WAKE_LOCK` (`camnam:recording_flush`, capped timeout `60_000ms`).
    2. Stops `CameraCaptureSession.stopRepeating()` and `abortCaptures()`.
    3. Calls `mediaRecorder.stop()` (flushing the MP4 `moov` atom) and `mediaRecorder.release()`.
    4. Closes `CameraDevice`.
    5. Streams-encrypts the final staging chunk into `filesDir/vault/media/` and deletes the staging file.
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
  - Fallback factor: In-app PIN (6–8 digits) hashed via `PBKDF2WithHmacSHA256` (`210_000` iterations, 16-byte random salt) stored in encrypted DataStore and compared in constant time (`MessageDigest.isEqual`).
  - Session unlock expires automatically when the app moves to background (`ProcessLifecycleOwner` `ON_STOP`) or after 2 minutes of inactivity.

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
- **Outbound Burst Rate-Limiter (`SmsRateLimiter`):**
  - Token-bucket guard: maximum `6` outbound SMS segments per `60_000ms` rolling window across all triggers, plus `1_500ms` minimum spacing between consecutive sends to the same recipient. Multipart messages are split via `smsManager.divideMessage()`.
- **Safe Simulation Mode (`SimulationSmsDecorator`):**
  - Wraps both `SmsEngine` and `DirectCallDispatchGateway`.
  - Before any `SmsManager.sendTextMessage` or `TelecomManager.placeCall` / `ACTION_CALL` executes, checks `configRepo.isSafeSimulationModeEnabled()`.
  - When enabled, strictly short-circuits the platform telephony call, appends a timestamped entry (`[SIMULATED SMS -> +201... (SIM 1)]: <body >` or `[SIMULATED CALL -> Contact #1]`) to `SimulationLogStore`, and returns `DispatchResult.Simulated`.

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
  - First 10 bytes encoded in Crockford Base32 (`XXXX-XXXX-XXXX-XXXX`), displayed to the user for offline activation.
- **Activation Payload Format:**
  - `payload = "CAMNAM_LIC_V1|" + deviceCode + "|" + tierCode` (UTF-8 bytes).
  - Publisher signs `payload` offline with an Ed25519 private key producing a 64-byte signature, Base32/Base64Url-encoded into the activation code.
- **Local Verification:**
  - Embedded 32-byte Ed25519 public key constant inside `LicenseEngine`.
  - `Ed25519Verify(PUBLIC_KEY_BYTES).verify(signatureBytes, payloadBytes)` validates the signature locally. On success, the verified license token is stored in Tink-encrypted DataStore.

---

## 3. Services, Receivers, Exact Alarms & Lock-Screen Trampolines

### 3.1 Complete Android Component Inventory

| Component | Flavor | Type / `foregroundServiceType` | `exported` | Permission Guard / Launch Mechanism | Lifecycle & Role |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `MainActivity` | `main` | Activity (`singleTask`) | `true` | `MAIN` / `LAUNCHER` + Pinned Shortcuts | Compose UI host; excluded from Recents dynamically only during Recording/SOS. |
| `WatchdogService` | `main` | Service (`specialUse`) | `false` | `FOREGROUND_SERVICE_SPECIAL_USE`; started by `MainActivity` or `BootCompletedReceiver` | `START_STICKY`, `stopWithTask="false"`. Dynamically registers `ACTION_SCREEN_ON/OFF` and `ACTION_POWER_DISCONNECTED`. Zero polling, zero idle WakeLock. |
| `RecordingService` | `main` | Service (`camera\|microphone`) | `false` | Started by `SafetyCoordinator` (direct from UI/Tile or via `LockScreenTrampolineActivity`) | Calls `ServiceCompat.startForeground` with `CAMERA \| MICROPHONE` (or `CAMERA` only if audio disabled). Owns `RecordingEngine` + chronometer notification. |
| `AlarmService` | `main` | Service (`mediaPlayback`) | `false` | Started by `SafetyCoordinator` on Charger Unplug, Manual Siren, or SMS `ALARM` | Plays `USAGE_ALARM` siren (DND override if granted) + `CameraManager.setTorchMode` strobe. |
| `SosTrackingService` | `direct` | Service (`location`) | `false` | Started by `SafetyCoordinator` (via Trampoline if screen locked) | Runs spaced `LocationEngine` fixes up to 2 hours, dispatches periodic SOS/Track SMS, stops on `SAFE_STOP` or `STOP`. |
| `CamNamTileService` | `main` | `TileService` | `true` | `android.permission.BIND_QUICK_SETTINGS_TILE` | Toggles Quick Stealth Recording; uses `TileCompat.startActivityAndCollapse()` (`PendingIntent` on API 34+). |
| `LockScreenTrampolineActivity` | `direct` | Activity (`1x1` transparent) | `false` | Launched internally from `WatchdogService` / `SmsCommandReceiver` when `SYSTEM_ALERT_WINDOW` is granted | Isolated invisible trampoline promoting `RecordingService` (`camera`) or `SosTrackingService` (`location`) legally on Android 14–16 from locked screen. |
| `RecoveryLockActivity` | `direct` | Activity (Full-Screen Intent) | `false` | Launched via `USE_FULL_SCREEN_INTENT` notification on SMS `LOCK` command | `showWhenLocked="true"`, `turnScreenOn="true"`, displays owner's recovery contact number over lock screen. |
| `SmsCommandReceiver` | `direct` | BroadcastReceiver | `true` | `android.permission.BROADCAST_SMS` (`SMS_RECEIVED`) | Uses `goAsync()`, parses/authenticates SMS via `SmsCommandParser`, forwards command + `subscriptionId` to `SafetyCoordinator`. |
| `CamNamDeviceAdminReceiver` | `direct` | `DeviceAdminReceiver` | `true` | `android.permission.BIND_DEVICE_ADMIN` | Counts `onPasswordFailed` (triggers Intruder Alert on 3rd consecutive failure; resets on `onPasswordSucceeded`); backs `lockNow()` and uninstall hardening. |
| `SimStateReceiver` | `direct` | BroadcastReceiver | `true` | System `ACTION_SIM_STATE_CHANGED` | Compares active SIM fingerprints (`SubscriptionManager`) against stored known SIMs; dispatches location SMS on unrecognized SIM. |
| `BootCompletedReceiver` | `direct` | BroadcastReceiver | `true` | `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED` | Restarts `WatchdogService` (`specialUse` only), re-arms pending `SafetyTimer` alarms, triggers post-boot SIM check. Catches `ForegroundServiceStartNotAllowedException`. |
| `SafetyTimerAlarmReceiver` | `direct` | BroadcastReceiver | `false` | Fired by `AlarmManager` exact alarm `PendingIntent` | Alerts user on main timer expiry; escalates to P2 `SOS_ACTIVE` when grace period expires without `SAFE_STOP`. |
| `BatteryAlertReceiver` | `direct` | BroadcastReceiver | `false` | Dynamically registered in `WatchdogService` (`ACTION_BATTERY_LOW` / `ACTION_BATTERY_CHANGED` / `ACTION_POWER_CONNECTED`) | Triggers single low-battery distress SMS at threshold (5–10%) and single safe-charging reassurance SMS on subsequent power connect. |
| `ChargerConnectionReceiver` | `main` | BroadcastReceiver | `false` | Dynamically registered in `WatchdogService` (`ACTION_POWER_DISCONNECTED`) | Triggers P5 Charger Unplug Alarm when user has armed Charger Protection mode. |

### 3.2 Android 14–16 Isolated `1x1` Lock-Screen Trampoline Flow

On Android 14–16 (API 34–36), starting a `camera`, `microphone`, or `location` Foreground Service from a background service or BroadcastReceiver while the screen is locked throws `ForegroundServiceStartNotAllowedException` or `SecurityException` (and on Android 15+, holding `SYSTEM_ALERT_WINDOW` alone no longer exempts background FGS starts without a visible foreground Activity or overlay).

CamNam solves this cleanly in `src/direct` when `Settings.canDrawOverlays(context)` (`SYSTEM_ALERT_WINDOW`) is granted:

1. **Trigger Arrival:** `WatchdogService` detects 4x Power Button presses (or `SmsCommandReceiver` receives `LOCATE`/`TRACK`) while the device is locked.
2. **Trampoline Launch:** `DirectTrampolineLaunchGateway` creates an **explicit** `Intent` targeting `LockScreenTrampolineActivity` with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_NO_ANIMATION | FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS` and a short-lived opaque `requestToken` (never passing nested `Intent` extras, ensuring full Android 16 Intent Redirection compliance).
   - If launched via `PendingIntent` on API 34+, `BalCompat` attaches `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)` (and `setPendingIntentCreatorBackgroundActivityStartMode` on API 35+).
3. **Invisible `1x1` Window Configuration (`LockScreenTrampolineActivity.onCreate`):**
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
4. **Foreground Handoff & Immediate Teardown:**
   - Inside `onResume()`, while the app process is legally in `TOP` / `FOREGROUND_SERVICE` eligible state, the trampoline calls `ContextCompat.startForegroundService()` for `RecordingService` (`camera|microphone`) or `SosTrackingService` (`location`).
   - Waits up to `250ms` for the service's `CompletableDeferred` confirmation that `ServiceCompat.startForeground()` completed, then immediately calls `finishAndRemoveTask()` with zero transition animation (`overrideActivityTransition` on API 34+, `overridePendingTransition(0, 0)` on API 29–33).
5. **Graceful Degradation (No `SYSTEM_ALERT_WINDOW` or `play` Flavor):**
   - If `SYSTEM_ALERT_WINDOW` is not granted, `SafetyCoordinator` does not crash; it posts a high-priority actionable notification (or executes SMS/Alarm directly if no `camera`/`location` FGS promotion is required) and flags the missing switch in Readiness Shield.

### 3.3 Exact Alarms & `BOOT_COMPLETED` Compliance

- **Safety Timer (`SafetyTimerEngine`):**
  - Primary scheduling uses `AlarmManager.setAlarmClock(AlarmClockInfo(triggerAtMs, showIntent), operationPendingIntent)` for guaranteed Doze-exempt firing on Android 10–16.
  - Secondary fallback (if user disables exact alarms on API 31+ where `canScheduleExactAlarms() == false`) prompts the user in Readiness Shield via `Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM` and falls back to `setAndAllowWhileIdle()` with a clear UI warning.
- **`BOOT_COMPLETED` Safety (Android 15–16):**
  - `BootCompletedReceiver` **only** starts `WatchdogService` (`foregroundServiceType="specialUse"`), which is permitted from `BOOT_COMPLETED` on Android 15–16. It **never** launches `camera`, `microphone`, `mediaPlayback`, or `phoneCall` FGS from boot.
  - The start call is wrapped in `try { ContextCompat.startForegroundService(...) } catch (e: IllegalStateException) { ... }` (covering `ForegroundServiceStartNotAllowedException` and `SecurityException`) so OEM boot policies can never cause a crash loop.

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
| **PendingIntent BAL** | Default allowed | Default allowed | Explicit `ActivityOptions.setPendingIntentBackgroundActivityStartMode(...)` (API 34+) & creator opt-in (API 35+); `ALLOW_IF_VISIBLE` (API 36) for UI intents |
| **Restricted Settings (Sideloaded APK)** | N/A | Restricted Settings introduced (API 33) | Sideloaded `direct` APKs have SMS/Admin/Notification ops locked until user unlocks via App Info -> 3-dot menu -> *Allow restricted settings*; Readiness Shield detects denial and opens `ACTION_APPLICATION_DETAILS_SETTINGS` |
| **SIM Fingerprinting** | `SubscriptionManager.activeSubscriptionInfoList`: `subscriptionId`, `carrierId`, `simSlotIndex`, `mccString`, `mncString` (never `getIccId()`) | Same | Same |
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

All CamNam data resides strictly inside `context.filesDir` (`0700` app-private sandbox) with `android:allowBackup="false"`, zero `WRITE_EXTERNAL_STORAGE` usage, and a `.nomedia` sentinel file so no media scanner indexes any subdirectory:

```text
/data/user/0/com.camnam.app/files/
├── .nomedia
├── datastore/
│   ├── camnam_security_prefs.pb           # Tink AEAD encrypted: Vault PIN hash/salt, SMS secret PIN, License token
│   ├── camnam_config_prefs.pb             # Tink AEAD encrypted: Emergency contacts (1–3), recording/timer/trigger settings
│   └── camnam_runtime_state.pb            # Tink AEAD encrypted: Known SIM fingerprints, low-battery alert latch, active timer deadline
└── vault/
    ├── .nomedia
    ├── index/
    │   └── vault_index.cnv                # Tink AEAD encrypted JSON index (id, timestamp, durationMs, sizeBytes, mediaType)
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
- **`camnam_config_prefs.pb`:** `emergency_contact_1_name`, `emergency_contact_1_phone`, `emergency_contact_2_phone`, `emergency_contact_3_phone`, `sos_countdown_sec` (`3..10`), `sos_bypass_countdown`, `sos_auto_call_enabled`, `sos_speakerphone_enabled`, `sos_tracking_interval_min`, `rec_lens`, `rec_resolution`, `rec_audio_enabled`, `rec_torch_enabled`, `rec_chunk_minutes` (`2..5`), `power_4x_action` (`STEALTH_RECORD` / `SOS`), `low_battery_threshold_pct` (`5..10`), `safe_simulation_mode_enabled`, `neutral_notification_title`.
- **`camnam_runtime_state.pb`:** `known_sim_fingerprints_json`, `low_battery_alert_sent_latch`, `safety_timer_deadline_epoch_ms`, `safety_timer_grace_end_epoch_ms`, `charger_alarm_armed`, `failed_unlock_count`.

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

Gradle merges `src/main/AndroidManifest.xml` with either `src/direct/AndroidManifest.xml` or `src/play/AndroidManifest.xml`. All three manifests declare `xmlns:tools="http://schemas.android.com/tools"` and explicitly strip network permissions.

### 6.1 `app/src/main/AndroidManifest.xml` (Shared Core)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- STRICT OFFLINE INVARIANT: Block transitive network permissions -->
    <uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" tools:node="remove" />

    <!-- Shared Core & Play-Safe Permissions -->
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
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

    <uses-feature android:name="android.hardware.camera" android:required="false" />
    <uses-feature android:name="android.hardware.camera.flash" android:required="false" />

    <application
        android:name=".CamNamApplication"
        android:allowBackup="false"
        android:fullBackupContent="false"
        android:enableOnBackInvokedCallback="true"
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
    </application>
</manifest>
```

### 6.2 `app/src/direct/AndroidManifest.xml` (Primary Full-Feature Flavor)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Direct-Flavor Telephony, Anti-Theft, Exact Alarm & Trampoline Permissions -->
    <uses-permission android:name="android.permission.SEND_SMS" />
    <uses-permission android:name="android.permission.RECEIVE_SMS" />
    <uses-permission android:name="android.permission.CALL_PHONE" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
    <uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />
    <uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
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

        <!-- SIM Hot-Swap / Change Detector -->
        <receiver
            android:name=".direct.sim.SimStateReceiver"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.SIM_STATE_CHANGED" />
            </intent-filter>
        </receiver>

        <!-- Boot & App Update Recovery (Launches specialUse WatchdogService ONLY) -->
        <receiver
            android:name=".direct.boot.BootCompletedReceiver"
            android:exported="true"
            android:directBootAware="false">
            <intent-filter>
                <action android:name="android.intent.action.BOOT_COMPLETED" />
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
            </intent-filter>
        </receiver>

        <!-- Exact Safety Timer Alarm Receiver -->
        <receiver
            android:name=".direct.timer.SafetyTimerAlarmReceiver"
            android:exported="false" />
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
    <uses-permission android:name="moe.shizuku.manager.permission.API_V23" tools:node="remove" />

    <application />
</manifest>
```
