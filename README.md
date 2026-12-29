# CamNam (`com.camnam.app`)

**100% Offline Android Personal Safety, Discreet Background Recording, Encrypted Private Vault & Anti-Theft Application.**

- **Platform:** Android 10–16 (`minSdk = 29`, `targetSdk = 36`, `compileSdk = 36`)
- **Stack:** Kotlin 2.1+, Coroutines/Flow, Jetpack Compose (Material 3, Dark-First OLED, Native Arabic RTL / English LTR), Hilt DI + KSP, Camera2 + MediaRecorder, Media3 ExoPlayer (offline-only), Android Keystore (AES-256-GCM streaming `.cnv`), Jetpack DataStore + Google Tink AEAD, Tink Ed25519 offline licensing.
- **Network Posture:** **Zero Network Permissions** (`INTERNET`, `ACCESS_NETWORK_STATE`, and `ACCESS_WIFI_STATE` are stripped via `tools:node="remove"` and enforced in CI via `aapt2`). Zero cloud accounts, zero telemetry, zero GMS location dependencies, zero `AccessibilityService`.

---

## Single-Repository Product Flavors

CamNam builds two flavors from a single codebase (`:app` module, `distribution` flavor dimension):

| Flavor | Channel | Capabilities |
| :--- | :--- | :--- |
| **`direct` (Primary)** | Direct APK / GitHub Releases / F-Droid | Complete offline safety suite: Stealth Background Video Recording & Encrypted Vault, Instant Offline SOS (Zero-URL 2-SMS + live tracking + automated call), SMS Anti-Theft (`LOCATE`, `TRACK`, `ALARM`, `LOCK`, `CALL`, `WIPE`, `STATUS`, `STOP`) with multi-SIM affinity, 4x Power Button lock-screen trigger (`1x1` trampoline), Intruder Alert (3 failed unlocks via Device Admin), SIM Change detection (`SubscriptionManager`), Low-Battery (`5%–15%`) & Safe-Charging SMS alerts, Safety Timer, Charger Unplug Alarm, Manual Siren/Strobe, Readiness Shield, Safe Simulation Mode, and optional ADB/Shizuku remote GPS. |
| **`play` (Optional)** | Google Play Store | Play-compliant build isolating all restricted permissions out of the merged manifest: Stealth Recording & Encrypted Vault, Automatic Safety Timer (local P2 alarm escalation), Charger Unplug Alarm (on-demand `WatchdogService`), Manual Siren/Strobe, Readiness Shield, and Safe Simulation Mode. Zero SMS, Call, Location, Device Admin, Overlay, Full-Screen Intent, Battery Optimization Exemption, `WRITE_SECURE_SETTINGS`, or Shizuku permissions. |

---

## Specification Suite (`docs/`)

All engineering work follows the clean-room specifications in this exact hierarchy:

1. [AGENTS.md](./AGENTS.md) — Execution constitution, non-negotiable red lines, and verification gates.
2. [docs/PRD.md](./docs/PRD.md) — Product vision, P1–P5 priority rules, functional & battery invariants.
3. [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md) — Package layout, flavors, engines, cryptography, manifests, and `CompatLayer`.
4. [docs/STATE_AND_INTERACTIONS.md](./docs/STATE_AND_INTERACTIONS.md) — `SafetyCoordinator` FSM, hardware leases, preemption, and edge-case matrix.
5. [docs/UI_UX_SPEC.md](./docs/UI_UX_SPEC.md) — Dark-first Material 3 tokens, `S01`–`S12` screen specs, external overlays, and EN/AR RTL rules.
6. [docs/BUILD_AND_TEST_PLAN.md](./docs/BUILD_AND_TEST_PLAN.md) — 5-phase build plan, unit/instrumented test matrix, and OEM QA matrix.
7. [docs/TASKS.md](./docs/TASKS.md) — Sequential one-task-per-session execution tracker (`T-01` → `T-44`).
8. [docs/PLAY_STORE_DECLARATIONS.md](./docs/PLAY_STORE_DECLARATIONS.md) — Google Play Console Data Safety & FGS policy declaration reference for the optional `play` flavor.

---

## Project Agent Skills (`.agents/skills/`)

Specialized project-level skills are checked in under `.agents/skills/` to keep automated engineering sessions aligned with CamNam's architecture:

- `camnam-task-runner` — Sequential `docs/TASKS.md` execution and dual-flavor verification gate.
- `camnam-android16-compliance` — Android 10–16 (`API 29–36`) platform, FGS, BAL, Safer Intents, 16 KB page size, and Play compliance guardrails.
- `camnam-vault-camera` — Headless `Camera2` + `MediaRecorder` lifecycle, atomic MP4 `moov` flush, and `.cnv` AES-256-GCM streaming crypto.
- `camnam-bilingual-rtl` — OLED Material 3 tokens, 100% EN/AR string & `<plurals>` parity, RTL mirroring, BiDi isolation, and Zero-URL 2-SMS rules.

---

## Build, Test & Verification Commands

*(Available once Phase 1 `T-01`–`T-03` Gradle scaffolding is created.)*

```bash
# Run JVM unit tests for both flavors
./gradlew testDirectDebugUnitTest testPlayDebugUnitTest

# Assemble debug APKs for both flavors
./gradlew assembleDirectDebug assemblePlayDebug

# Run automated APK invariant verification (zero network, no AccessibilityService, allowBackup=false, Play-clean manifest)
scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct
scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play

# Lint both flavors (enforces EN/AR MissingTranslation & ExtraTranslation parity)
./gradlew lintDirectDebug lintPlayDebug
```

### Release Signing (Fail-Fast Guard)

Release tasks (`assembleDirectRelease`, `assemblePlayRelease`, `bundlePlayRelease`) intentionally abort Gradle configuration if any required signing environment variable is missing (no debug-signing fallback is ever allowed):

```bash
export CAMNAM_KEYSTORE_PATH="/path/to/camnam-release.jks"
export CAMNAM_KEYSTORE_PASSWORD="..."
export CAMNAM_KEY_ALIAS="..."
export CAMNAM_KEY_PASSWORD="..."

./gradlew assembleDirectRelease bundlePlayRelease
```

---

## Core Security & Privacy Guarantees

- **Zero Internet Access:** Verified at compile time (`tools:node="remove"`) and post-build (`aapt2 dump permissions` & `xmltree`).
- **Encrypted App-Private Vault:** Every video and thumbnail is encrypted with a unique 256-bit DEK wrapped by a hardware-backed Android Keystore KEK (`AES/GCM/NoPadding`, StrongBox preferred with TEE fallback) inside `filesDir` with `.nomedia`. Plaintext media is never written to shared storage or `MediaStore`.
- **Zero-URL 2-SMS Single-Segment Protocol (`direct`):** Outbound location-bearing alerts never embed `http://`/`https://` links (preventing carrier anti-smishing blocks and spam quarantines). SMS #1 delivers concise alert text (`<= 70` chars Arabic UCS-2 / `<= 150` chars pure GSM-7 English); SMS #2 delivers copy-pasteable raw coordinates or Cell Tower IDs.
- **Four Battery Invariants:** Zero idle `PARTIAL_WAKE_LOCK`, zero continuous idle GPS, zero polling loops in `WatchdogService`, and native `setUsesChronometer(true)` recording notifications.
