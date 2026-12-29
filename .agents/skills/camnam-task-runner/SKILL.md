---
name: camnam-task-runner
description: Execute one sequential task from docs/TASKS.md for CamNam with full spec verification, dual-flavor direct/play builds, JVM unit tests, and mandatory aapt2 permission and manifest invariant gates. Use whenever implementing any T-01 through T-44 slice.
---

# CamNam Sequential Task Runner

Use this workflow strictly whenever starting or completing a task from `docs/TASKS.md`.

## 1. Pre-Flight Checklist (Before Editing Any File)

1. Open `docs/TASKS.md` and identify the **first unchecked `[ ]` task** (unless the user explicitly requested a different task ID).
2. Read every referenced section in the task's `Refs:` line across:
   - `docs/PRD.md`
   - `docs/ARCHITECTURE.md`
   - `docs/STATE_AND_INTERACTIONS.md`
   - `docs/UI_UX_SPEC.md`
   - `docs/BUILD_AND_TEST_PLAN.md`
3. Verify flavor placement before writing any class or resource:
   - `src/main`: Shared core, Play-safe features, and `com.camnam.app.gateway.*` interfaces ONLY.
   - `src/direct`: SMS, Call, Location, Device Admin, SIM, Battery-SMS, 4x Power Trampoline, `ui/sos/`, Shizuku.
   - `src/play`: `NoOpFlavorGateways`, defensive permission strip manifest.
4. Never implement out-of-scope tasks or silently rename spec-defined symbols (`SafetyState`, `SafetyEvent`, `ModePriority`, `CamNamTileService`, screen routes `S01`–`S12`).

## 2. Implementation Guardrails

- **Pure-Kotlin Engine Rule:** Engines marked pure-Kotlin (`SafetyCoordinator`, `PowerTriggerEngine`, `FixQualityScorer`, `SmsCommandParser`, `SmsMessageFormatter`, `SmsRateLimiter`, `LicenseEngine`, `PinHasher`, `CooldownGuard`) must contain **zero `android.*` imports** and accept an injected virtual clock so JUnit tests run deterministically on JVM without Robolectric.
- **No Premature Manifest Leaks:** Register Services, Receivers, Activities, and Widgets in `AndroidManifest.xml` in the exact task that creates their classes so both `direct` and `play` compile cleanly at every commit.
- **No Hardcoded UI Strings:** Any user-visible string added in `src/main` or `src/direct` must be added simultaneously to `values/strings.xml` (EN) and `values-ar/strings.xml` (AR) with identical keys and positional placeholders (`%1$s`, `%2$d`).

## 3. Mandatory Done Gate (Run Before Claiming Completion)

Execute the task's exact `Done Gate:` command from `docs/TASKS.md`, plus the global dual-flavor gate once Gradle exists:

```bash
# 1. JVM tests for both flavors
./gradlew testDirectDebugUnitTest testPlayDebugUnitTest

# 2. Debug APK assembly for both flavors
./gradlew assembleDirectDebug assemblePlayDebug

# 3. APK invariant script (aapt2 permissions + xmltree + allowBackup=false + Play 14-permission strip)
scripts/verify_apk_invariants.sh app/build/outputs/apk/direct/debug/app-direct-debug.apk direct
scripts/verify_apk_invariants.sh app/build/outputs/apk/play/debug/app-play-debug.apk play
```

> Note on local VM SDK tools: if `aapt2` is not on `$PATH`, locate it via `ls -d /opt/android-sdk/build-tools/*/aapt2 | tail -n 1`.

## 4. Closing the Task

1. Mark the completed task `[x]` in `docs/TASKS.md` ONLY after every command in its `Done Gate` exits `0`.
2. Summarize changed files, test results, and verification outputs concisely.
3. Stop after the single task unless the user explicitly asked to continue to the next task.
