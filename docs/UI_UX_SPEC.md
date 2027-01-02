# CamNam — UI/UX & Jetpack Compose Specification

**Document Status:** Final Specification v1.0 (Aligned with `PRD.md` v1.5 and `STATE_AND_INTERACTIONS.md` v1.0)  
**Date:** December 29, 2026  
**Platform:** Android (`minSdk = 29` / Android 10 to `targetSdk = 36` / Android 16)  
**UI Stack:** Jetpack Compose + Material 3 (`androidx.compose.material3`) + Type-Safe Navigation Compose  
**Clean-Room Posture:** 100% Green-Field Specification (Zero legacy UI or code references, zero network permissions, zero `AccessibilityService`)

---

## 1. Design System & Bilingual RTL/LTR Rules (Material 3 / Compose)

CamNam uses a **Dark-First, low-luminance Material 3** design system engineered for two opposing operational contexts: discreet, low-glare background capture where screen visibility must remain minimal, and high-stress emergencies where critical actions must be unmistakable within 1 second. Light mode is intentionally omitted in v1.0 to preserve uniform low-glare stealth behavior and guaranteed WCAG contrast across all safety states.

### 1.1 Color Tokens (Dark-First OLED Palette)

All body text enforces a minimum **WCAG AA contrast ratio of 4.5:1** (`>= 3:1` for large headlines and UI controls). Tokens live in `com.camnam.app.ui.theme.CamNamColors`.

| Token Name | Hex (`Color`) | Material 3 Role / Semantic Usage | Contrast Anchor |
| :--- | :--- | :--- | :--- |
| `SurfaceBase` | `0xFF0B0E12` | `background`, `surface` (OLED-friendly near-black) | Base |
| `SurfaceContainerLow` | `0xFF12161D` | `surfaceContainerLow` (grouped list containers) | Base +1 |
| `SurfaceContainer` | `0xFF181E27` | `surfaceContainer` (default card fill) | Base +2 |
| `SurfaceContainerHigh` | `0xFF202834` | `surfaceContainerHigh` (bottom sheets, dialogs, top bar) | Base +3 |
| `SurfaceContainerHighest` | `0xFF2A3444` | `surfaceContainerHighest` (pressed chips, active nav pill) | Base +4 |
| `Outline` | `0xFF394557` | `outline` (input borders, enabled toggles) | `>= 3.0:1` vs Base |
| `OutlineVariant` | `0xFF262F3D` | `outlineVariant` (1dp card borders, subtle dividers) | Structural |
| `OnSurface` | `0xFFF1F5F9` | `onSurface`, `onBackground` (primary text & icons) | `16.4:1` vs Base |
| `OnSurfaceVariant` | `0xFF94A3B8` | `onSurfaceVariant` (secondary labels, helper text) | `7.1:1` vs Base |
| `OnSurfaceDisabled` | `0xFF64748B` | Disabled text/icons (paired with `0.38f` container alpha) | Disabled |
| `Primary` | `0xFF38BDF8` | `primary` (interactive controls, selected chips, links) | `9.7:1` vs Base |
| `OnPrimary` | `0xFF042233` | `onPrimary` (label on primary filled buttons) | `9.2:1` vs Primary |
| `PrimaryContainer` | `0xFF0C354D` | `primaryContainer` (tonal CTA fill, selected segmented item) | Tonal |
| `OnPrimaryContainer` | `0xFFBAE6FD` | `onPrimaryContainer` (text/icon inside `PrimaryContainer`) | `9.4:1` |
| `StealthSurface` | `0xFF14181F` | Active `StealthRecord` card & discreet banner background | Low-glare |
| `StealthBorder` | `0xFF334155` | Subtle border for active stealth recording state | Low-glare |
| `StealthAccent` | `0xFF94A3B8` | Muted active indicator dot/text (avoids bright red beacon) | `6.1:1` vs StealthSurface |
| `SosCrimson` | `0xFFDC2626` | Primary Emergency SOS trigger & active SOS banner fill | High urgency |
| `SosCrimsonBright` | `0xFFEF4444` | High-contrast SOS outline & countdown ring | `5.3:1` vs Base |
| `OnSos` | `0xFFFFFFFF` | Text/icons on `SosCrimson` | `5.1:1` vs SosCrimson |
| `SosContainer` | `0xFF450A0A` | Tonal SOS warning card & active countdown surface tint | Tonal |
| `OnSosContainer` | `0xFFFECACA` | Text/icons inside `SosContainer` | `10.8:1` |
| `SimulationAmber` | `0xFFF59E0B` | Global persistent Safe Simulation top banner background | High visibility |
| `OnSimulationAmber` | `0xFF1C1200` | Text/icons on `SimulationAmber` | `9.5:1` |
| `SimulationContainer` | `0xFF452803` | Safe Simulation card tint on `S11` | Tonal |
| `OnSimulationContainer` | `0xFFFDE68A` | Text/icons inside `SimulationContainer` | `11.1:1` |
| `StatusReady` | `0xFF22C55E` | Readiness Green, "I'm Safe" (`SAFE_STOP`) CTA accent | `8.5:1` vs Base |
| `StatusReadyContainer` | `0xFF052E16` | Readiness Green pill & Safe-Stop tonal container | Tonal |
| `OnStatusReadyContainer` | `0xFFBBF7D0` | Text/icons inside `StatusReadyContainer` | `12.6:1` |
| `StatusWarning` | `0xFFEAB308` | Readiness Yellow (non-blocking OEM/warning check) | `9.9:1` vs Base |
| `StatusWarningContainer` | `0xFF422006` | Readiness Yellow pill container | Tonal |
| `OnStatusWarningContainer` | `0xFFFEF08A` | Text/icons inside `StatusWarningContainer` | `11.9:1` |
| `StatusError` | `0xFFEF4444` | Readiness Red (missing mandatory permission/blocker) | `5.3:1` vs Base |
| `StatusErrorContainer` | `0xFF450A0A` | Readiness Red pill container | Tonal |
| `OnStatusErrorContainer` | `0xFFFECACA` | Text/icons inside `StatusErrorContainer` | `10.8:1` |

### 1.2 Typography Scale & Offline Font Policy

- **Zero Downloadable Fonts:** Because `INTERNET` permission is strictly stripped from the manifest, CamNam must **never** use Google Fonts downloadable-font providers.
- **v1.0 Baseline Font Policy:** Use platform offline system fonts (`FontFamily.SansSerif` + system Noto Sans Arabic, with `FontFamily.Monospace` for technical tokens) to guarantee zero APK bloat and native Arabic shaping out of the box (optional static `.ttf` bundles in `res/font/` may replace these later without changing typography tokens).
- **Tabular Numerals (`tnum`):** All timers, countdowns, durations, battery percentages, and coordinates must apply `fontFeatureSettings = "tnum"` to prevent horizontal jitter during ticks.
- **Dynamic Type Scaling:** All screens must support Android font scaling up to `2.0x`. Buttons use `Modifier.heightIn(min = 48.dp)` (never fixed `height` that clips scaled text), and all screen bodies sit inside vertically scrollable containers.

| Style Token | Font Size | Line Height | Weight | Usage |
| :--- | :--- | :--- | :--- | :--- |
| `displayLarge` | `56sp` | `64sp` | `Bold` | SOS countdown digits, Safety Timer hero countdown (`tnum`) |
| `headlineMedium` | `24sp` | `32sp` | `SemiBold` | Screen titles, Lock-Screen Recovery header |
| `titleLarge` | `20sp` | `28sp` | `SemiBold` | Top App Bar title, dialog titles, major section headers |
| `titleMedium` | `16sp` | `24sp` | `SemiBold` | Card headers, list item primary titles |
| `bodyLarge` | `16sp` | `24sp` | `Normal` | Primary copy, privacy pledge, OEM step instructions |
| `bodyMedium` | `14sp` | `20sp` | `Normal` | Card descriptions, helper notes, empty states |
| `labelLarge` | `14sp` | `20sp` | `SemiBold` | Primary button labels, segmented control labels |
| `labelMedium` | `12sp` | `16sp` | `Medium` | Readiness pills, status chips, bottom nav labels |
| `labelSmall` | `11sp` | `16sp` | `Medium` | Media metadata, file sizes, simulation timestamps |
| `MonoCode` | `14sp` | `20sp` | `Medium` | Device codes, Ed25519 keys, SMS tokens, GPS/Cell IDs, ADB commands |

### 1.3 Spacing Grid, Touch Targets & Elevation Rules

- **Spacing Grid:** Strict `4dp` base grid (`4dp`, `8dp`, `12dp`, `16dp`, `20dp`, `24dp`, `32dp`).
  - Screen horizontal margin: `16dp` on compact widths (`< 600dp`), `24dp` on medium/expanded widths (`>= 600dp`).
  - Vertical spacing between major sections: `20dp`.
  - Vertical spacing between sibling cards: `12dp`.
  - Standard internal card padding: `16dp`.
- **Touch Target Minimums:**
  - Every interactive element (icon buttons, switches, chips, list rows, copy buttons) must enforce `>= 48dp x 48dp` via `Modifier.minimumInteractiveComponentSize()`.
  - Primary form/navigation CTAs: `heightIn(min = 52.dp)`.
  - High-stress safety triggers (Stealth Record trigger, SOS Trigger, Cancel SOS, "I'm Safe" `SAFE_STOP`, Silence Charger Alarm): `heightIn(min = 64.dp)` to `72.dp` with full-width tap surface.
- **Elevation & Shape Hierarchy:**
  - Dark mode relies on **tonal surface stepping** and `1dp` `OutlineVariant` strokes rather than drop shadows (`tonalElevation = 0.dp`, `shadowElevation = 0.dp` on cards).
  - Standard Cards: `RoundedCornerShape(16.dp)`, fill `SurfaceContainer`, border `1.dp` `OutlineVariant`.
  - Pills / Status Chips: `RoundedCornerShape(50)`.
  - Hero Action Buttons: `RoundedCornerShape(16.dp)`.
  - Modal Bottom Sheets & Dialogs: `SurfaceContainerHigh`, `RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)` (sheets) or `RoundedCornerShape(24.dp)` (dialogs).
  - Global Top Banners (Simulation Amber / Active SafetyState): Full-bleed edge-to-edge (`RectangleShape`) pinned directly below status bar insets.

### 1.4 Bilingual Arabic (RTL) & English (LTR) Mirroring Rules

1. **Locale & Direction Source of Truth:**
   - Language changes via `S12` (and `S01`) invoke `AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))` (`"en"` or `"ar"`).
   - Compose automatically sets `LocalLayoutDirection` (`LayoutDirection.Rtl` for Arabic, `LayoutDirection.Ltr` for English).
2. **Logical Layout Modifiers Only:**
   - Every Composable must use `start` / `end` (`padding(start = 16.dp, end = 16.dp)`, `Alignment.Start`, `Arrangement.Start`).
   - Absolute modifiers (`AbsoluteAlignment`, `absolutePadding`) are forbidden except inside explicit LTR isolation wrappers.
3. **Icon Mirroring Rules:**
   - **Auto-Mirrored (`Icons.AutoMirrored.Rounded.*`):** Back/forward navigation arrows, list disclosure chevrons (`KeyboardArrowRight`), export/exit arrows, reply arrows, undo/redo.
   - **Never Mirrored (`Icons.Rounded.*`):** Media playback controls (`PlayArrow`, `Pause`, `Stop`, `FiberManualRecord`), clocks/timers, shields, padlocks, camera/mic/torch/siren icons, checkmarks, SIM/battery icons, plus/minus.
4. **Strict LTR Isolation:**
   - Wrap the following data types in `CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr)` (and Unicode Left-to-Right Isolate `\u2066...\u2069` when interpolated inside Arabic strings or SMS/notification templates):
     - Phone numbers (`+20 100 123 4567`)
     - GPS coordinates (`30.044420, 31.235712`) and Cell Tower tuples (`MCC:602 MNC:01 LAC:1234 CID:56789`)
     - SMS command syntax & tokens (`<PIN> LOCATE`, `<PIN> TRACK`, `<PIN> ALARM`, `<PIN> LOCK <PHONE>`, `<PIN> CALL`, `<PIN> WIPE`, `<PIN> STATUS`, `<PIN> STOP`)
     - Deterministic device codes and Ed25519 activation codes (`XXXX-XXXX-XXXX-XXXX`, 16-char Crockford Base32)
     - Numeric PIN keypads (`1 2 3` / `4 5 6` / `7 8 9` / `0`), durations (`00:04:12`), and ADB commands.
5. **String-Resource Parity Rules:**
   - `res/values/strings.xml` (English) and `res/values-ar/strings.xml` (Arabic) must maintain **100% key parity**. Android Lint `MissingTranslation` and `ExtraTranslation` are configured as build-failing errors in CI.
   - Never concatenate translated fragments in Kotlin; use positional format specifiers (`%1$s`, `%2$d`).
   - Use `<plurals>` with full Arabic plural categories (`zero`, `one`, `two`, `few`, `many`, `other`) for counts (contacts, failed unlocks, recordings, minutes, readiness checks).
   - Outgoing SMS templates (`direct` flavor) follow the **Zero-URL 2-SMS Single-Segment Protocol** (never embedding `http://`/`https://` links so carrier anti-smishing firewalls and Google Messages spam filters never block alerts, even from unknown SIMs): **SMS #1** is strictly single-segment alert text (`<= 150` chars pure GSM-7 English by default, or `<= 70` chars UCS-2 Arabic when the optional Arabic SMS toggle is enabled); **SMS #2** sends pure copy-pasteable coordinates (`30.044420, 31.235712 (Acc 12m)`) or raw Cell Tower tuple (`CELL LTE MCC:602 MNC:01 LAC:1234 CID:56789`).
6. **Android 16 (`targetSdk = 36`) Mandatory UI Compliance:**
   - **Edge-to-Edge Without Opt-Out:** `windowOptOutEdgeToEdgeEnforcement` is disabled on API 36. `MainActivity`, `ChargerAlarmActivity`, and `RecoveryLockActivity` must call `enableEdgeToEdge()` and apply `WindowInsets.safeDrawing` / `systemBars` + `displayCutout` + `ime` padding explicitly.
   - **Predictive Back Enabled by Default:** Never override deprecated `onBackPressed()` or intercept `KeyEvent.KEYCODE_BACK`; use Compose `BackHandler` / `OnBackPressedDispatcher` (`OnBackInvokedCallback`) for every custom back flow (including lock-screen overlays and active countdowns).
   - **Arabic `elegantTextHeight` Line-Height:** Android 16 forces `elegantTextHeight` ON for Arabic script (`Noto Sans Arabic`). Never assign rigid fixed `height(...)` to text containers, buttons, or chips; always use `heightIn(min = ...)` so tall Arabic glyphs never clip.
   - **Large-Screen Resizability (`sw600dp+`):** Orientation/resizability locks are ignored on tablets and foldables on API 36; persist all safety/UI state in `ViewModel` + `SafetyCoordinator` (never `remember` alone).

---

## 2. Navigation Architecture & Flavor Visibility (`direct` vs. `play`)

### 2.1 Top-Level Navigation Structure

CamNam uses a **single-activity Jetpack Compose navigation graph** (`MainActivity`) backed by type-safe Kotlin `@Serializable` routes, paired with isolated external Activities only where Android OS lock-screen or trampoline contracts require them.

- **Phase 1 — First-Launch Gate:** On cold launch when onboarding or Vault PIN setup is incomplete, the start destination routes through `S01 (Onboarding)` -> `S02 (Offline License Activation)` -> `S03 (Vault PIN & Biometric Setup)` before entering `MainShell` (`popUpTo(S01) { inclusive = true }`).
- **Phase 2 — Main Shell (`Scaffold`):**
  - **Global Pinned Top Chrome (above every route inside `MainShell`):**
    1. **Safe Simulation Banner** (`SimulationAmber`, non-dismissible, visible whenever `telemetry.safeSimulationEnabled == true`, height `40dp`, tap "Exit" jumps to `S11`).
    2. **Active `SafetyState` / Timer / Health Banner** (visible whenever `state != Idle`, `telemetry.safetyTimer != Inactive`, or `telemetry.activeHealthNotice != null`).
  - **Adaptive Top-Level Navigation:**
    - Compact screens (`width < 600dp`): Compact Material 3 `NavigationBar` (`64dp` height + system nav insets) with **4 destinations**.
    - Expanded/Landscape screens (`width >= 600dp`): `NavigationRail` on the logical `Start` edge with the same 4 destinations.
    - **4 Top-Level Tabs (`direct` flavor):**
      1. **Record (`S04`)** — Home / Stealth Record Dashboard
      2. **Vault (`S05`)** — Encrypted Private Vault
      3. **SOS (`S06`)** — Emergency SOS & Live Tracking (hosts quick entry to `S07` Safety Timer)
      4. **Protect (`S08`)** — Anti-Theft Control Center (hosts quick entries to `S09` Battery Alerts, `S10` Readiness Shield, `S11` Safe Simulation)
    - **4 Top-Level Tabs (`play` flavor):**
      1. **Record (`S04`)** — Home / Stealth Record Dashboard
      2. **Vault (`S05`)** — Encrypted Private Vault
      3. **Timer (`S07`)** — Automatic Safety Timer (replaces `S06`, which is omitted in `play`)
      4. **Protect (`S08` Play-Safe)** — Charger Unplug Alarm, Manual Siren/Strobe, Readiness Shield (`S10`), Safe Simulation (`S11`)
  - **Global Top App Bar Actions (on all 4 top-level tabs):**
    - **Readiness Shield Pill (`S10`)** showing live Green / Yellow / Red status badge.
    - **Settings Icon (`S12`)** (`48dp` target).
  - **Detail & Modal Routes (Navigation Bar / Rail hidden):** `S07` (when opened from `S06` in `direct`), `S09` (`direct` only), `S10`, `S11`, `S12`, `VaultMediaViewer(fileId)`, `SosCountdownScreen` (`direct`), `SosActiveScreen` (`direct`).

### 2.2 Complete Navigation Graph (Mermaid)

```mermaid
flowchart TD
    Launch["App Launch (MainActivity)"] --> Gate{"Onboarding & Vault PIN Complete?"}
    Gate -- "No" --> S01["S01: Onboarding & Privacy Pledge"]
    S01 --> S02["S02: Offline License Activation"]
    S02 --> S03["S03: Vault PIN & Biometric Setup"]
    S03 --> MainShell["MainShell (Scaffold + Global Banners)"]
    Gate -- "Yes" --> MainShell

    subgraph TopLevel["Top-Level Navigation (BottomBar / NavRail)"]
        T1["Tab 1: S04 Home / Stealth Record"]
        T2["Tab 2: S05 Encrypted Private Vault"]
        T3["Tab 3: S06 Emergency SOS (direct) / S07 Timer (play)"]
        T4["Tab 4: S08 Anti-Theft Control Center"]
    end

    MainShell --> T1
    MainShell --> T2
    MainShell --> T3
    MainShell --> T4

    TopBar["Top App Bar (All Tabs)"] --> S10["S10: Readiness Shield Dashboard"]
    TopBar --> S12["S12: Settings & Neutral Presence"]
    MainShell --> TopBar

    T2 --> VaultGate["BiometricPrompt / Vault PIN Gate"]
    VaultGate --> VaultList["Vault Media List"]
    VaultList --> VaultPlayer["Modal: Secure In-App Player / Viewer"]

    T3 -- "direct: Timer Card" --> S07["S07: Automatic Safety Timer"]
    T3 -- "direct: Trigger SOS" --> SosCount["Modal: S06 SOS Countdown"]
    SosCount -- "Elapsed / Bypass" --> SosLive["Modal: S06 SOS Active Tracking"]

    T4 -- "direct only" --> S09["S09: Battery & Safe-Charging Alerts"]
    T4 --> S10
    T4 --> S11["S11: Safe Simulation Mode & Event Log"]

    S10 -- "Test Trigger" --> S11
    S12 -- "License Row" --> S02
    S12 -- "Change PIN" --> S03

    subgraph External["External & Lock-Screen Surfaces"]
        ExtWidgetRec["Widget (1x1): Quick Stealth Record"]
        ExtWidgetSos["Widget (1x1): 3-Tap SOS (direct)"]
        ExtQsTile["Quick Settings Tile: Record Toggle"]
        ExtNotif["Neutral FGS & Action Notifications"]
        ExtRecovery["Activity: RecoveryLockActivity (direct LOCK_MESSAGE)"]
        ExtCharger["Activity: ChargerAlarmActivity (Over Lock Screen)"]
        ExtTramp["Activity: 1x1 LockScreenTrampoline (direct Invisible)"]
    end

    ExtWidgetRec -. "Dispatches Event" .-> T1
    ExtQsTile -. "Dispatches Event" .-> T1
    ExtWidgetSos -. "Dispatches Event" .-> SosCount
    ExtNotif -. "Tap Opens Relevant Route" .-> MainShell
```

### 2.3 Flavor Visibility Matrix (`direct` vs. `play`)

Flavor differences are enforced at compile time via a `FlavorCapabilities` interface bound in `src/direct` and `src/play`. The `play` flavor **never renders disabled placeholders or broken links** for restricted features; omitted screens are not registered in the `NavHost`.

| Feature / UI Surface | `direct` Flavor (`src/direct`) | `play` Flavor (`src/play`) |
| :--- | :--- | :--- |
| **Bottom Nav Tab 3** | `S06` Emergency SOS & Live Tracking | `S07` Automatic Safety Timer (`SafetyTimerAlarm` local alarm + manual share prompt) |
| **`S04` 4x Power Lock-Screen Hint** | Visible (links to `S10` conflict guide & `S12`) | **Hidden** (zero trampoline / SAW references) |
| **`S05` Intruder Photos Filter Chip** | Visible (`All` / `Videos` / `Intruder Photos`) | **Hidden** (shows `All` / `Videos` only; no Device Admin) |
| **`S06` Emergency SOS & Live Tracking** | Full screen (up to 2 contacts via `ACTION_PICK` Phone URI, SMS, GPS tracking, Auto-Call, WhatsApp manual share) | **Route omitted & hidden** |
| **`S07` Automatic Safety Timer** | Accessible from `S06`; escalates to Full SOS (`P2` `SosActive`) | Promoted to Tab 3; escalates to `P2` `SafetyTimerAlarm` (local max-volume alarm + manual share prompt) |
| **`S08` SMS Anti-Theft (Keyword, 8 Command Cards, Multi-SIM note)** | Visible & active | **Completely hidden** |
| **`S08` Autonomous Defenses (Intruder 3-Fail, SIM Change, Uninstall Hardening, ADB/Shizuku GPS)** | Visible & active | **Completely hidden** |
| **`S08` Charger Unplug Alarm + Manual Siren & Strobe** | Visible & active | Visible & active (primary content of Tab 4; `ChargerAlarmActivity` opens via high-priority notification tap) |
| **`S09` Battery & Safe-Charging Alerts** | Route & `S08` entry card visible | **Route omitted & hidden** (3% video auto-save stays active automatically in `RecordingEngine`, noted in `S04`) |
| **`S10` Readiness Shield Checks** | All checks: Camera, Mic, Location, Notifications, Exact Alarm, DND, SMS, Call, Device Admin, SAW, FSI (API 34+), Restricted Settings (API 33–36), 4x Power Conflict, OEM Persistence | Play-safe checks only: Camera, Mic, Notifications, Exact Alarm, DND, Secure Lock Screen, OEM Persistence (Location, SMS, Call, Device Admin, SAW, FSI, Restricted Settings, 4x Power Conflict **hidden**) |
| **`S11` Safe Simulation Triggers** | All 7 triggers (4x Power, SOS, Simulated SMS, Safety Timer, Intruder, Low-Battery, Charger Unplug) | Play-safe triggers only (Safety Timer Expiry, Charger Unplug Alarm) |
| **`S12` 4x Power Button Action Selector** | Visible (`Stealth Record` / `SOS` / `Off`) | **Hidden** |
| **Home Widget: 3-Tap SOS** | Enabled in `src/direct/AndroidManifest.xml` | **Disabled / omitted** in `src/play` |
| **External: `RecoveryLockActivity` & `LockScreenTrampolineActivity`** | Enabled in `src/direct` | **Omitted** in `src/play` |

---

## 3. Complete Screen Inventory & Component Wireframes (S01 – S12)

Every screen below defines its exact route, purpose, entry points, Compose layout hierarchy, interactive components, and validation/empty/error states.

### S01 — Onboarding & Privacy Pledge

- **Route & Availability:** `Route.Onboarding` | `direct` & `play`
- **Purpose:** Establish CamNam's 100% offline privacy contract before requesting any permissions or configuration, and provide an immediate bilingual language switch.
- **Entry Points:** Cold launch when `onboardingCompleted == false`.
- **Layout Structure:**
  - `Scaffold` (no bottom bar)
  - `TopAppBar`: Trailing compact segmented toggle `EN | عربي` (`48dp` target) for immediate RTL/LTR switch.
  - `Column` (`verticalScroll`, `16dp` horizontal padding, `20dp` section gaps):
    - Hero Shield Emblem (`64dp` tinted `Primary`) + `headlineMedium` title ("100% Offline Personal Safety").
    - Three stacked `SurfaceContainer` pledge cards:
      1. **0% Internet Guarantee** — Explicitly states `INTERNET`, `ACCESS_NETWORK_STATE`, and `ACCESS_WIFI_STATE` are removed at build time; zero cloud, zero accounts, zero analytics.
      2. **Local Encrypted Vault** — Videos and intruder photos stay in app-private AES-256-GCM storage, invisible to Gallery.
      3. **Zero Banking Conflicts** — Uses a lightweight event-driven `specialUse` service with zero `AccessibilityService` usage.
    - Explicit OS transparency note (`bodyMedium`, `OnSurfaceVariant`): Android 12–16 system privacy dot and neutral service notification remain visible per OS rules.
  - Sticky Bottom Bar (`16dp` padding, navigation bar insets): Full-width `56dp` primary `Button` ("Start Setup").
- **Key Interactive Components:**
  - Language segmented toggle (`EN` / `العربية`) — switches locale live without losing scroll state.
  - "Start Setup" primary CTA -> navigates to `S02` (or `S03` if offline license is already verified).
- **Validation / Empty / Error States:** None (informational gate; zero permissions requested on `S01`).

### S02 — Offline License Activation

- **Route & Availability:** `Route.LicenseActivation(fromSettings: Boolean)` | `direct` & `play`
- **Purpose:** Display the user's deterministic device code and verify an offline Ed25519 activation code locally with zero network calls.
- **Entry Points:** `S01` ("Start Setup"), `S12` ("License & Offline Verification" row).
- **Layout Structure:**
  - `Scaffold` with `TopAppBar` (Back button shown when `fromSettings == true` or returning to `S01`).
  - `Column` (`verticalScroll`, `16dp` padding):
    - **Verification Status Card:** Pill badge (`Unverified` Neutral, `Activated — Ed25519 Verified` Green `StatusReadyContainer`, or `Invalid Signature` Red `StatusErrorContainer`).
    - **Device Code Card (`SurfaceContainer`):**
      - Label: "Your Deterministic Device Code".
      - LTR-isolated `MonoCode` box displaying `XXXX-XXXX-XXXX-XXXX` (16-char Crockford Base32) with trailing `48dp` **Copy** `IconButton`.
      - Helper text explaining the code is computed locally and never transmitted.
    - **Activation Code Input Card:**
      - `OutlinedTextField` (LTR forced, `MonoCode`, multi-line max 3 lines, auto-uppercase/trim whitespace) + trailing **Paste** `IconButton`.
      - Full-width `52dp` primary `Button` ("Verify Offline").
    - Secondary `TextButton` (when in onboarding): "Continue with Basic Mode" (proceeds to `S03` while keeping `Unverified` status visible in `S12`).
- **Key Interactive Components:**
  - Copy Device Code button (triggers clipboard write + `Snackbar` "Device code copied").
  - Paste button (reads clipboard into field).
  - "Verify Offline" button (runs local Ed25519 signature check against embedded public key on `Dispatchers.Default`).
- **Validation / Empty / Error States:**
  - Empty input -> "Verify Offline" disabled.
  - Malformed format -> inline `supportingText` error ("Enter a valid activation code").
  - Signature mismatch -> Red `StatusErrorContainer` inline alert ("Signature verification failed for this device code").
  - Already activated -> Input card replaced by Green verified summary card + "Continue" CTA (`S03` or back to `S12`).

### S03 — Vault PIN & Biometric Setup

- **Route & Availability:** `Route.VaultPinSetup(isChangeFlow: Boolean)` | `direct` & `play`
- **Purpose:** Create (or change) the local 6-digit Vault PIN and optionally enroll `BiometricPrompt` before entering the main app.
- **Entry Points:** `S02` (first-time setup), `S12` ("Change Vault PIN").
- **Layout Structure:**
  - `Scaffold` (protected with `FLAG_SECURE` to prevent screenshots).
  - `Column` (`horizontalAlignment = CenterHorizontally`, `16dp` padding):
    - Step indicator (`Step 1 of 2: Create 6-Digit PIN` -> `Step 2 of 2: Confirm PIN`).
    - 6 circular PIN dot indicators (filled `Primary` as digits are entered; shakes horizontally and flashes `StatusError` on mismatch).
    - Inline warning card (`SimulationContainer` tint): "100% offline — Your PIN is stored locally and cannot be recovered if forgotten."
    - Custom LTR-forced numeric keypad (`3x4` grid, `64dp` circular/rounded keys, digits `1–9`, `0`, and `Backspace`, `>= 48dp` targets).
    - **Biometric Enrollment Card** (shown after PIN confirmation succeeds):
      - `Switch` ("Unlock Vault with Fingerprint / Face") + device capability note.
      - Full-width `56dp` primary `Button` ("Finish Setup" -> `MainShell` `S04`, or "Save PIN" -> back to `S12`).
- **Key Interactive Components:**
  - Custom numeric keypad (avoids third-party keyboard logging of Vault PIN).
  - Biometric enrollment `Switch` (triggers live `BiometricPrompt` verification before saving `biometricEnabled = true`).
- **Validation / Empty / Error States:**
  - All-identical digits (`000000`–`999999`) -> rejected inline ("Choose a less predictable 6-digit PIN").
  - Confirmation mismatch -> clears confirmation dots, haptic error tick, displays "PINs do not match. Try again."
  - Hardware lacks biometrics or none enrolled (`BIOMETRIC_ERROR_NONE_ENROLLED` / `NO_HARDWARE`) -> Biometric toggle hidden/disabled with helper text ("No biometric enrolled in Android Settings").

### S04 — Home / Stealth Record Dashboard

- **Route & Availability:** `Route.RecordDashboard` (Tab 1) | `direct` & `play`
- **Purpose:** Primary control center for discreet background video recording, quick capture configuration, and at-a-glance readiness/state visibility.
- **Entry Points:** Bottom Nav / NavRail Tab 1, `Quick Stealth Record` Widget, `QS Tile`, Recording notification tap.
- **Layout Structure:**
  - `TopAppBar`: Neutral title ("CamNam" or user's neutral label), trailing **Readiness Shield Pill** (`S10`) and **Settings Icon** (`S12`).
  - `Column` (`verticalScroll`, `16dp` padding, `16dp` gaps):
    - **Health Notice Card** (conditional on `telemetry.activeHealthNotice != null`): Amber/Red dismissible banner (`UiDismissHealthNotice`) (e.g., *"Recording auto-saved at 3% battery"*, *"Storage below 250 MB"*, *"Overlay permission needed for lock-screen start"* with "Fix" CTA -> `S10`).
    - **Hero Stealth Record Card (`SurfaceContainer` when `Idle`, `StealthSurface` with `StealthBorder` when `StealthRecord`):**
      - Status row: Muted dot + `"Ready"` (`Idle`) OR muted `StealthAccent` dot + live LTR tabular chronometer `00:04:18` (`StealthRecord`) OR spinner + `"Finalizing & encrypting..."` (`FlushingMedia`).
      - Full-width `72dp` primary trigger button:
        - `Idle`: `Primary` button — **"Start Stealth Recording"** (`UiStartStealthRecord`).
        - `StealthRecord`: Discreet `SurfaceContainerHighest` + `StealthBorder` button — **"Stop & Encrypt Recording"** (`UiStopStealthRecord`).
        - `FlushingMedia`: Disabled button with `CircularProgressIndicator`.
      - Compact Recents status note during `StealthRecord`: `"Hidden from Recents while active"`.
    - **In-Session Torch Control** (elevated interactive row during `StealthRecord` when Rear lens has flash; disabled when Front lens or no flash): `Switch` **"Recording Flashlight (Camera2)"** (`UiToggleRecordingTorch`).
    - **Quick Capture Configuration Card** (all controls locked/read-only while `StealthRecord` or `FlushingMedia` is active, with subtle lock icon and `"Stop recording to change settings"` caption):
      - **Camera Lens:** `SingleChoiceSegmentedButtonRow` (`Rear` / `Front`).
      - **Resolution:** `FlowRow` of `FilterChip`s (`720p`, `1080p`, `4K`) — unsupported hardware resolutions omitted or badged `"Unsupported"`.
      - **Audio Capture:** `Switch` row (`Record Audio` — notes `camera|microphone` vs `camera`-only mode).
      - **Segment Duration:** `SingleChoiceSegmentedButtonRow` (`2 min` / `3 min` / `5 min` MP4 `moov` protection chunks).
    - **Pre-Flight Telemetry Strip (`SurfaceContainerLow`):** Two side-by-side compact metrics — Free Storage (LTR, green if `>= 250 MB`, red if `< 250 MB`) and Battery Level (LTR, notes automatic emergency save at `3%`).
- **Key Interactive Components:**
  - Hero Record/Stop button, In-Session Torch toggle, Lens/Resolution/Audio/Segmentation controls, Readiness Shield Pill (`S10`).
- **Validation / Empty / Error States:**
  - Missing Camera (or Mic when Audio is ON) permission -> Hero button changes to **"Grant Camera Permission"** -> deep-links to `S10`.
  - Free storage `< 250 MB` or battery `<= 3%` -> Hero Start button disabled with inline `StatusErrorContainer` reason.
  - Higher-priority mode active (`P1–P3`: `SosCountdown`, `SosActive`, `SafetyTimerAlarm`, `AntiTheft*`, `RemoteWipe`) -> Hero Start button disabled with reason `"Paused while higher-priority safety mode is active"`.
  - `FgsStartNotAllowed` -> Shows high-visibility inline card explaining lock-screen start requires `SYSTEM_ALERT_WINDOW` (`direct`) or foreground tap.

### S05 — Encrypted Private Vault

- **Route & Availability:** `Route.Vault` (Tab 2) + `Route.VaultPlayer(fileId: String)` | `direct` & `play`
- **Purpose:** Provide Biometric/PIN-gated access to AES-256-GCM encrypted videos and intruder photos with secure in-memory playback, deletion, and explicit user-confirmed export.
- **Entry Points:** Bottom Nav / NavRail Tab 2.
- **Layout Structure:**
  - **Window Security:** `FLAG_SECURE` applied unconditionally whenever `S05` or `VaultPlayer` is composed. Auto-locks immediately when the app moves to background (`ON_STOP`) or after `2 minutes` of inactivity.
  - **Locked State (`VaultLockGate`):**
    - Centered lock emblem, `"Private Vault Locked"`, primary `52dp` button **"Unlock with Biometrics"** (if enrolled) + embedded LTR 6-digit PIN pad fallback.
  - **Unlocked State (`Scaffold`):**
    - `TopAppBar`: `"Private Vault"` (or `"N selected"` contextual action bar in bulk-select mode with **Delete** and **Export** `48dp` icon buttons).
    - Filter `Row`: `FilterChip`s — `All`, `Videos`, and (`direct` only) `Intruder Photos`.
    - `LazyColumn` of encrypted media cards (`SurfaceContainer`):
      - Leading `72dp x 72dp` rounded thumbnail (decrypted in-memory, `ContentScale.Crop`, play badge for video / camera badge for photo).
      - Center metadata column: Date & time (LTR), Duration (`00:02:14`, LTR) or `"Intruder Photo"`, File size (`42.8 MB`, LTR), Lens pill (`Rear`/`Front`), optional amber `"Recovered"` badge (for `vault/staging/` crash-recovered segments).
      - Trailing `48dp` overflow menu (`Play/View`, `Export Unencrypted...`, `Delete`).
  - **Secure In-App Player / Viewer (`Route.VaultPlayer`):**
    - Full-screen dark canvas (`SurfaceBase`), Media3 `ExoPlayer` backed by in-memory decrypting `VaultDataSource` (`BaseDataSource`, zero plaintext temp files).
    - Transport controls (LTR-forced scrubber and play/pause/mute), top bar with Back, Export, and Delete buttons.
- **Key Interactive Components:**
  - `BiometricPrompt` / PIN gate, media filter chips, tap-to-play, long-press multi-select, Delete confirmation dialog, Export high-friction confirmation dialog -> Android SAF (`ACTION_CREATE_DOCUMENT`).
- **Validation / Empty / Error States:**
  - **5 Failed Vault PIN Attempts:** Locks PIN pad for `30` seconds with live countdown (`tnum`), never wipes vault (only authenticated `SmsRemoteWipe` wipes vault).
  - **Empty State:** Centered shield-vault icon, `"Vault is empty"`, explanation (`"Recordings and intruder photos are encrypted with AES-256-GCM and hidden from your Gallery"`), and tonal CTA **"Go to Stealth Record"** (`S04`).
  - **Remote Wipe Completed While Viewing:** Immediately clears list, closes player if open, and displays Empty State with snackbar `"Vault wiped"`.
  - **Decryption/Keystore Error:** Shows per-item error card (`"Unable to decrypt file"`) with option to delete corrupted entry; never crashes.

### S06 — Emergency SOS & Live Tracking

- **Route & Availability:** `Route.SosDashboard` (Tab 3 in `direct`), `Route.SosCountdown`, `Route.SosActive` | **`direct` flavor ONLY** (omitted in `play`)
- **Purpose:** Configure offline multi-contact SOS (SMS + GPS + Call + manual WhatsApp share), trigger emergencies with accidental-trigger protection, and manage active SOS tracking with a prominent "I'm Safe" stop.
- **Entry Points:** Bottom Nav Tab 3 (`direct`), `3-Tap SOS` Widget, 4x Power Button (when configured for SOS), Safety Timer escalation, SOS notification tap.
- **Layout Structure (Idle Configuration View):**
  - `TopAppBar`: `"Emergency SOS"`, Readiness Pill (`S10`), Settings (`S12`).
  - `Column` (`verticalScroll`, `16dp` padding):
    - **Hero SOS Trigger Button:** Full-width `68dp` `SosCrimson` (`#DC2626`) button — **"Trigger Emergency SOS"** (`UiTriggerSos`). Shows live `60s` cooldown timer if within global SOS cooldown.
    - **Emergency Contacts Card (Max 2):**
      - Up to 2 rows showing Contact Name + LTR phone number + **"Primary — Auto-Call"** badge on Contact #1 + remove/reorder buttons.
      - **"Add Emergency Contact (N/2)"** tonal button (opens custom `Intent.ACTION_PICK` with `CommonDataKinds.Phone.CONTENT_TYPE` — zero `READ_CONTACTS` permission — or manual phone entry dialog).
    - **SOS Behavior Card:**
      - Countdown duration chips: `3s` / `5s` / `10s`.
      - `Switch`: **"Instant Trigger (Bypass Countdown)"**.
      - `Switch`: **"Auto-Call Primary Contact (#1)"** + indented sub-switch **"Enable Speakerphone"**.
      - Tracking SMS interval chips: `5 min` / `10 min` / `15 min` + caption `"Live tracking stops automatically after 2 hours"`.
    - **Manual WhatsApp Share Card (`SurfaceContainerLow`):**
      - Explicit badge: `"Requires internet + manual tap"`.
      - Secondary button: **"Prepare WhatsApp SOS Message"** (opens pre-filled WhatsApp intent with last known coordinates; zero `INTERNET` permission used by CamNam).
    - **Automatic Safety Timer Entry Card:** Shows live `telemetry.safetyTimer` status (`Inactive` / `Armed` / `Grace Period`) and navigates to `S07`.
- **Layout Structure (`SosCountdown` Full-Screen Modal):**
  - Full-bleed `SosContainer` dark-crimson background.
  - Centered `displayLarge` (`56sp` `tnum`) countdown ring (`remainingSeconds`), subtitle `"Sending offline SOS SMS & calling Primary Contact"`.
  - Full-width `72dp` high-contrast `SurfaceContainerHighest` button: **"Cancel SOS"** (`UiCancelSosCountdown`).
  - Secondary `TextButton`: **"Send Immediately"** (`UiSendSosImmediately`).
- **Layout Structure (`SosActive` Full-Screen Modal):**
  - Full-bleed dark surface with `SosCrimson` top status bar (`"SOS ACTIVE — Hidden from Recents"`).
  - Status summary card: Elapsed duration (`tnum`), Contacts notified (`N/M` confirmed delivered + optional failed count), Auto-Call status, Last GPS fix time & accuracy (or `"Cell Tower Fallback: MCC/MNC/LAC/CID"` in LTR `MonoCode`), Remaining 2-hour tracking cap.
  - Massive `72dp` `StatusReady` (`#22C55E`) button with `OnPrimary` dark bold text: **"I'm Safe — Stop SOS"** (`UiSafeStop`). Caption below: `"Stops tracking and sends 1 reassurance SMS to notified contacts"`.
- **Validation / Empty / Error States:**
  - `0` contacts configured -> Hero SOS button disabled with `StatusWarningContainer` prompt ("Add at least 1 emergency contact to enable SOS").
  - Duplicate/invalid phone number -> Inline dialog validation error.
  - Active 60s global cooldown -> Button disabled with `"Cooldown: 42s"` (`tnum`).
  - Missing `SEND_SMS` or `CALL_PHONE` -> Inline red alert with deep-link to `S10`.

### S07 — Automatic Safety Timer

- **Route & Availability:** `Route.SafetyTimer` (Modal from `S06` in `direct`; Tab 3 in `play`) | `direct` & `play`
- **Purpose:** Schedule an exact background check-in timer for solo trips or meetings that escalates automatically if the user does not confirm safety within the grace window.
- **Entry Points:** `S06` Timer Card (`direct`), Bottom Nav Tab 3 (`play`), Global Safety Timer banner tap, Grace-period notification tap.
- **Layout Structure:**
  - **State A — `SafetyTimerStatus.Inactive`:**
    - Trip/Meeting Duration selector: Quick chips (`15m`, `30m`, `1h`, `2h`) + Hours/Minutes stepper (`5 min` to `12 hours`).
    - Check-in Grace Period selector: `SingleChoiceSegmentedButtonRow` (`1 min` / `2 min` / `5 min`).
    - Escalation preview card:
      - `direct`: `"If you don't check in during the grace window, CamNam will automatically trigger Full SOS (SMS + GPS + Call)."`
      - `play`: `"If you don't check in during the grace window, CamNam will sound a maximum-volume local alarm and open a manual share prompt."`
    - Full-width `56dp` primary button: **"Arm Safety Timer"** (`UiArmSafetyTimer`).
  - **State B — `SafetyTimerStatus.Armed`:**
    - Large centered `displayLarge` (`56sp` `tnum`) countdown to main deadline + exact check-in wall-clock time (LTR).
    - Tonal button: **"+15 min"** (`UiExtendSafetyTimer` — extends deadline cleanly).
    - Full-width `64dp` `StatusReady` button: **"I'm Safe — Disarm Timer"** (`UiCancelSafetyTimer`).
  - **State C — `SafetyTimerStatus.GracePeriod`:**
    - Pulsing `SimulationAmber` / `SosCrimson` urgency header: **"Check-In Required!"**
    - Large `56sp` `tnum` grace countdown (`00:48`) + active vibration/alert indicator.
    - Full-width `72dp` `StatusReady` button: **"I'm Safe — Confirm Now"** (`UiCancelSafetyTimer`).
- **Key Interactive Components:** Duration/grace pickers, Arm button, Extend `+15m` button, Disarm/"I'm Safe" button.
- **Validation / Empty / Error States:**
  - Missing `SCHEDULE_EXACT_ALARM` on Android 12–16 -> Warning banner at top with direct **"Allow Exact Alarms"** button (`S10` / OS settings).
  - `direct` flavor with 0 emergency contacts -> Arm button shows warning dialog linking to `S06` before arming.
  - Stale timer expired `>= 30 min` while device was powered off -> Shows informational notice `"Previous safety timer expired while device was off; no SOS was sent"`.

### S08 — Anti-Theft Control Center

- **Route & Availability:** `Route.AntiTheftCenter` (Tab 4) | `direct` (full) & `play` (shared protections only)
- **Purpose:** Unified hub for remote SMS anti-theft commands, autonomous hardware/SIM defenses (`direct`), and standalone public-charging & deterrence alarms (`direct` + `play`).
- **Entry Points:** Bottom Nav / NavRail Tab 4.
- **Layout Structure (`LazyColumn`, `16dp` padding, `12dp` card spacing):**
  - **Section 1 — Remote SMS Control (`direct` ONLY):**
    - **Secret SMS Keyword / PIN Card:** Masked `OutlinedTextField` (LTR, alphanumeric `4–16` chars, no spaces), visibility toggle, Save button.
    - **Command Reference Accordion / Cards (8 Commands):** Scannable cards with LTR `MonoCode` syntax + Copy example icon + concise effect description:
      1. `<KEY> LOCATE` — Single high-accuracy GPS fix (Cell Tower `MCC/MNC/LAC/CID` fallback).
      2. `<KEY> TRACK` — Periodic GPS SMS updates (2-hour hard cap).
      3. `<KEY> ALARM` — Max-volume `USAGE_ALARM` siren (overrides DND) + flashlight strobe.
      4. `<KEY> LOCK <PHONE>` — Locks screen immediately + displays lock-screen recovery number.
      5. `<KEY> CALL` — Silences any active alarm first, then calls sender back.
      6. `<KEY> WIPE` — Destroys Keystore key & permanently deletes all vault files (P1).
      7. `<KEY> STATUS` — Replies with battery %, charging state, operator name, active mode.
      8. `<KEY> STOP` — Halts active alarms, strobe, and tracking (P1).
    - **Multi-SIM Reply Affinity Note:** Compact info strip (`"Multi-SIM devices automatically reply using the exact SIM that received the command"`).
  - **Section 2 — Autonomous Defenses (`direct` ONLY):**
    - **Intruder Alert (3 Failed Unlocks):** `Switch` + Device Admin status badge + caption `"Sends location SMS + captures silent front photo (photo skipped if Stealth Recording is active)"`.
    - **SIM Change Detection Card:** Active status pill + list of enrolled known SIM slots/carriers (no ICCID shown) + **"Trust Current SIMs"** button.
    - **Uninstall Hardening Card:** `Switch` toggling Device Admin protection (`"Requires deactivation before CamNam can be uninstalled"`).
    - **Optional ADB / Shizuku Remote GPS Card:** Status pill (`Granted` Green / `Not Granted — Optional` Neutral), copyable LTR `MonoCode` ADB command (`adb shell pm grant com.camnam.app android.permission.WRITE_SECURE_SETTINGS`), and note that missing grant fails gracefully.
    - **Battery & Safe-Charging Alerts Row:** Navigation card -> `S09` showing current threshold (e.g., `"7% • Safe-Charging On"`).
  - **Section 3 — Standalone Protections (`direct` & `play` — Shared Core):**
    - **Charger Unplug Alarm Card:** Live power status pill (`Plugged In` / `Unplugged`), **"Arm Charger Alarm"** / **"Disarm"** `52dp` button (`UiArmChargerAlarm` / `UiDisarmChargerAlarm`), caption `"Triggers lock-screen siren requiring Biometric/PIN to silence"`.
    - **Manual Siren & Flashlight Strobe Card:** `Switch` (`"Include Flashlight Strobe"`) + full-width `52dp` button **"Sound Siren"** (`UiStartManualSiren`) / **"Stop Siren"** (`UiStopManualSiren`).
  - **Section 4 — Diagnostics & Testing (`direct` & `play`):**
    - Quick navigation cards to `S10` (Readiness Shield) and `S11` (Safe Simulation Mode).
- **Validation / Empty / Error States:**
  - Secret keyword `< 4` chars or contains spaces -> inline validation error; SMS commands stay inactive until a valid keyword is saved.
  - Charger Unplug Alarm tapped while `Unplugged` -> button disabled with helper text `"Connect charger first to arm"`.
  - Manual Siren tapped while P1–P4 mode is active -> button disabled with `"Unavailable while higher-priority mode is active"`.
  - Intruder Alert / Uninstall Hardening toggled without Device Admin -> launches system `ACTION_ADD_DEVICE_ADMIN` prompt directly.

### S09 — Battery & Safe-Charging Alerts

- **Route & Availability:** `Route.BatteryAlerts` | **`direct` flavor ONLY** (omitted in `play`)
- **Purpose:** Configure low-battery distress SMS alerts and automatic safe-charging reassurance messages, while transparently documenting the mandatory 3% video emergency auto-save.
- **Entry Points:** `S08` ("Battery & Safe-Charging Alerts" row).
- **Layout Structure:**
  - `TopAppBar`: Back button + `"Battery & Safe-Charging Alerts"`.
  - `Column` (`verticalScroll`, `16dp` padding):
    - **Low-Battery Distress Card:**
      - `Switch`: `"Send Low-Battery Distress SMS"`.
      - Discrete `Slider` (`5%` to `15%`, `10` steps, LTR value badge e.g. `10%`).
      - Status footer: `"Sends 2 short SMS (alert + raw coordinates, zero links) with battery % and last location to N emergency contacts"` + live latch badge (`"Standby"` vs `"Alert sent — resets on recharge"`).
    - **Safe-Charging Reassurance Card:**
      - `Switch` (enabled only when Low-Battery Distress is ON): `"Send Safe-Charging Reassurance SMS"`.
      - Description: `"Automatically sends 1 short reassurance SMS (zero links) when plugged into power after a low-battery alert."`
    - **Mandatory 3% Recording Protection Card (`SurfaceContainerLow`, Non-Toggleable):**
      - Shield/Battery icon + `"Emergency 3% Video Auto-Save (Always Active)"`.
      - Explains that if battery drops to `3%` during `StealthRecord`, CamNam immediately flushes the MP4 `moov` atom, encrypts the segment to the vault, and stops recording cleanly.
- **Validation / Empty / Error States:**
  - `0` emergency contacts configured -> Warning banner with **"Add Contacts"** CTA -> `S06`.
  - Missing `SEND_SMS` permission -> Red banner with **"Fix in Readiness Shield"** CTA -> `S10`.

### S10 — Readiness Shield Dashboard

- **Route & Availability:** `Route.ReadinessShield` | `direct` & `play` (checks dynamically filtered by flavor & Android API level)
- **Purpose:** Real-time pre-flight diagnostic checklist verifying permissions, special OS access, power-button conflict resolution, and OEM-specific background persistence.
- **Entry Points:** Top App Bar Readiness Shield Pill (from any tab), `S08`, inline permission/error CTAs across `S04`/`S06`/`S07`/`S09`.
- **Layout Structure:**
  - `TopAppBar`: Back button + `"Readiness Shield"` + trailing **"Re-check"** `IconButton`.
  - `LazyColumn` (`16dp` padding, `12dp` gaps):
    - **Summary Header Card:** Large traffic-light shield badge (`Ready` Green / `N Warnings` Yellow / `N Critical Blockers` Red), linear progress bar (`X / Y Ready`), and detected device summary (`Build.MANUFACTURER` + Android API version, LTR).
    - **Group 1 — Runtime Permissions:**
      - Rows for Camera, Microphone, Notifications (API 33+), and (`direct` only) Location (two-step Fine -> Background on API 29–30), SMS & Phone Call. Each row shows Green/Red dot + direct **"Fix"** `TextButton` (`48dp` target).
    - **Group 2 — Security & Special OS Access:**
      - Secure Lock Screen (`KeyguardManager.isDeviceSecure`) — deep-links to Security settings if unset.
      - Exact Alarms (`SCHEDULE_EXACT_ALARM`, API 31+; denied by default on API 34+) — deep-links to `ACTION_REQUEST_SCHEDULE_EXACT_ALARM`.
      - DND Override (`ACCESS_NOTIFICATION_POLICY`) — deep-links to `ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`.
      - *`direct` only:* Device Admin Active -> `ACTION_ADD_DEVICE_ADMIN`.
      - *`direct` only:* Display Over Other Apps (`SYSTEM_ALERT_WINDOW`) -> `ACTION_MANAGE_OVERLAY_PERMISSION` (notes requirement for API 34–36 lock-screen trampoline).
      - *`direct` only, API 34+:* Full-Screen Intent (`USE_FULL_SCREEN_INTENT`) -> `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT`.
      - *`direct` only, API 33–36 sideloaded APK:* **Restricted Settings Unlock Guide** expandable card (Device Admin on API 33+, SMS on API 35–36) with 3 numbered steps (`Open App Info` -> `Tap 3-dot menu` -> `Allow restricted settings`) + direct **"Open App Info"** button.
    - **Group 3 — 4x Power Button OS Gesture Conflict Guide (`direct` only):**
      - Interactive card with manual **"I've Disabled Conflicting Gestures"** confirmation checkbox (transitions Yellow -> Green):
        - Instructs disabling *Double-press Power for Camera* and *Double-press Side Key for Wallet/Apps*.
        - Explains 4 rapid presses (within `5s`) vs Android's built-in 5-press Emergency SOS.
        - Deep-link button **"Open Gestures Settings"** + **"Test in Safe Simulation"** (`S11`).
    - **Group 4 — OEM Persistence Guide (Auto-Selected by `Build.MANUFACTURER`):**
      - Horizontal `FilterChip` bar pre-selected to detected OEM (`Samsung`, `Xiaomi`, `OnePlus / Oppo`, `Realme`, `Motorola`, `Pixel`) so users on sub-brands can switch manually if needed.
      - Displays the **4 mandatory OEM switches** with exact OEM menu paths and direct intent shortcuts where supported:
        1. **Allow Background Activity / Unrestricted Battery** (deep-link to App Battery settings)
        2. **Allow Auto-Launch / Auto-Start** (Xiaomi/OnePlus/Oppo/Realme)
        3. **Disable "Pause app activity if unused"**
        4. **Lock in Recents** (with note that CamNam stays visible in Recents during Standby specifically so users can pin it)
      - Manual confirmation checkbox per OEM step + explicit OS disclaimer card explaining that manually tapping Android's **"Force Stop"** suspends all background receivers until next manual launch.
- **Validation / Empty / Error States:**
  - Automatically re-evaluates every check on `ON_RESUME` so returning from Android Settings updates status pills immediately without manual refresh.
  - If an OEM-specific deep-link Intent fails (`ActivityNotFoundException`), falls back cleanly to standard `ACTION_APPLICATION_DETAILS_SETTINGS`.

### S11 — Safe Simulation Mode & Event Log

- **Route & Availability:** `Route.SafeSimulation` | `direct` & `play`
- **Purpose:** Enable risk-free end-to-end testing of every CamNam trigger and state transition while strictly suppressing real outbound SMS, phone calls, and destructive vault wipes.
- **Entry Points:** `S08`, `S10` ("Test in Safe Simulation"), tapping the global persistent Safe Simulation amber banner.
- **Layout Structure:**
  - `TopAppBar`: Back button + `"Safe Simulation Mode"`.
  - `LazyColumn` (`16dp` padding, `12dp` gaps):
    - **Master Toggle Card (`SimulationContainer` when ON, `SurfaceContainer` when OFF):**
      - Large `Switch`: **"Enable Safe Simulation Mode"** (`UiSetSafeSimulationMode`).
      - Clear suppression guarantee list: `"Blocks all real SMS, blocks all real calls, preserves real vault files during Wipe tests."`
    - **One-Tap Test Triggers Grid (`2`-column grid of `SurfaceContainer` cards, enabled ONLY when Safe Simulation is ON):**
      - `4x Power Trigger` (`direct`)
      - `SOS Countdown & Active` (`direct`)
      - `Simulated SMS Command` (`direct` — opens bottom sheet picker for `LOCATE`, `TRACK`, `ALARM`, `LOCK`, `CALL`, `WIPE`, `STATUS`, `STOP`)
      - `Safety Timer Expiry` (shared)
      - `Intruder Alert (3x Fail)` (`direct`)
      - `Low-Battery Alert` (`direct`)
      - `Charger Unplug Alarm` (shared)
    - **Local Simulation Event Log Header:** Title `"Simulation Log"` + trailing **"Clear Log"** `TextButton`.
    - **Log Feed (`SimulationLogStore`):** Chronological cards displaying LTR timestamp + `MonoCode` entry (e.g., `[SIMULATED SMS -> +20100... (SIM 1)]: ...`, `[SIMULATED CALL -> ...]`, `[SIMULATED WIPE: Keystore & vault files preserved]`).
- **Validation / Empty / Error States:**
  - Safe Simulation OFF -> Test trigger cards visually muted (`0.45f` alpha) and tapping any trigger prompts `"Enable Safe Simulation Mode above to run safe tests"`.
  - Empty Log -> Centered muted icon + `"No simulated events recorded yet"`.

### S12 — Settings & Neutral Presence

- **Route & Availability:** `Route.Settings` | `direct` & `play`
- **Purpose:** Manage app language, neutral Foreground Service appearance, 4x Power Button action (`direct`), vault security, and offline verification details.
- **Entry Points:** Top App Bar Settings gear icon on all 4 main tabs.
- **Layout Structure (`LazyColumn`, `16dp` padding, `12dp` gaps):**
  - **Language Card:** `SingleChoiceSegmentedButtonRow` (`English (LTR)` / `العربية (RTL)`).
  - **Neutral Presence Card:**
    - Preset neutral title chips (`"System Sync"`, `"Device Care"`, `"Audio Service"`, `"Custom"`) + custom text input (`maxLength = 32`, warns if user types obvious words like `"Spy"` or `"CamNam"`).
    - Monochrome notification icon picker (`4` `48dp` neutral icon buttons: Gear, Shield, Sync, Note).
    - Live **Notification Preview Card** rendering the exact neutral notification appearance as seen in the shade.
  - **4x Power Button Action Card (`direct` ONLY):**
    - `SingleChoiceSegmentedButtonRow`: `Stealth Record` / `SOS` / `Off`.
    - Helper link: `"Configure OS Power-Button Conflict Guide"` -> `S10`.
  - **Vault Security Card:**
    - Row: **"Change Vault PIN"** -> `S03(isChangeFlow = true)` (requires current PIN/Biometric verification first).
    - `Switch`: **"Biometric Vault Unlock"**.
    - Read-only row: `"Auto-Lock Vault: Immediately on background or after 2 min inactivity"`.
  - **About & Offline Verification Card:**
    - Row: **"Offline License Status"** (`Verified` Green / `Basic Mode` Neutral) -> `S02(fromSettings = true)`.
    - **0% Internet Verification Box (`StatusReadyContainer`):** Lists `INTERNET`, `ACCESS_NETWORK_STATE`, and `ACCESS_WIFI_STATE` with `"Stripped from Manifest"` checkmarks.
    - Build metadata (LTR): Version name, Flavor (`direct` / `play`), Android API level.
- **Validation / Empty / Error States:**
  - Empty custom notification title -> falls back to `"System Sync"` with inline helper note.

---

## 4. External & Lock-Screen Surfaces

### 4.1 Lock-Screen Recovery Overlay (`RecoveryLockActivity` — `LOCK_MESSAGE`, `direct` only)

- **Trigger:** `SmsLockMessage` (P3) after `DevicePolicyManager.lockNow()`, launched via Full-Screen Intent (`USE_FULL_SCREEN_INTENT` on API 34+).
- **Window Flags:** `setShowWhenLocked(true)`, `setTurnScreenOn(true)`, `FLAG_SECURE`, `excludeFromRecents="true"`. Does **not** dismiss keyguard or expose app data.
- **UI Layout:**
  - Full-screen `SurfaceBase` (`#0B0E12`) with centered vertical layout (`24dp` padding).
  - `64dp` `SosCrimsonBright` lock/shield icon.
  - `headlineMedium`: `"Device Locked by Owner"`.
  - `bodyLarge` (`OnSurfaceVariant`): `"This device has been marked lost. Please contact the owner immediately:"`.
  - Oversized `SurfaceContainerHigh` card displaying the owner's recovery phone number in `28sp` bold LTR `MonoCode`.
  - Single `56dp` primary button: **"Call Owner"** (places call directly to `recoveryContact` only; zero access to dialpad or other contacts).
  - Dismissed automatically when `SmsStopAll`, `SmsCallbackCall`, `SmsRemoteWipe`, or successful device unlock occurs.

### 4.2 Charger Unplug Alarm Dismiss Screen (`ChargerAlarmActivity` — `ChargerAlarm`, Shared)

- **Trigger:** `ChargerDisconnected` while `telemetry.chargerAlarmArmed == true` and P1–P4 are `Idle`.
- **Flavor Launch Path:**
  - **`direct` flavor:** Launches `ChargerAlarmActivity` directly over the lock screen via Full-Screen Intent (`USE_FULL_SCREEN_INTENT`) alongside `AlarmService`.
  - **`play` flavor:** Plays max-volume `USAGE_ALARM` siren (using `WatchdogService`-hosted audio fallback if Android 12–16 blocks background `mediaPlayback` FGS) and posts a high-priority notification (*"Charger Unplugged — Tap to Verify & Silence"*) that opens `ChargerAlarmActivity` (`showWhenLocked="true"`) on tap without requiring `USE_FULL_SCREEN_INTENT`.
- **Window Flags:** `setShowWhenLocked(true)`, `setTurnScreenOn(true)`, `FLAG_KEEP_SCREEN_ON`, `FLAG_SECURE`.
- **UI Layout:**
  - Full-screen dark canvas with pulsing `SosCrimson` border/header (`"CHARGER UNPLUGGED"`).
  - Volume-locked `USAGE_ALARM` siren indicator.
  - Full-width `72dp` primary CTA: **"Verify Identity to Silence"** — invokes `BiometricPrompt` or inline LTR 6-digit Vault PIN pad.
  - **Dismissal Rule:** Hardware Back button and swipe gestures are intercepted; alarm silences **only** after `UiDismissChargerAlarmAuthenticated` succeeds (or if a higher-priority P1–P4 event preempts `ChargerAlarm`).

### 4.3 Home Screen Widgets & Quick Settings Tile (`DEC-01` — Widgets Only, Zero Launcher Shortcuts)

| Surface | Flavor | Visual States & Interaction Rules |
| :--- | :--- | :--- |
| **Quick Stealth Record Widget** (`1x1`, `56dp x 48dp`) | `direct` & `play` | Neutral dark tile (`SurfaceContainer`, `OutlineVariant` border) with neutral icon (matches `S12` neutral style). Click PendingIntent targets non-exported `QuickRecordWidgetActionReceiver` (`enforceIntentFilter` compliant).<br>- **Idle:** Muted icon + `"Record"`. Tap triggers background-safe confirm click haptic (`HapticCompat.performConfirmClick`) and dispatches `WidgetQuickRecordToggle` -> `StealthRecord`.<br>- **Active (`StealthRecord`):** Subtle `StealthAccent` border + `"Stop"`. Tap triggers confirm click haptic and dispatches `WidgetQuickRecordToggle` -> `FlushingMedia` -> `Idle`.<br>- **Busy (`FlushingMedia` / P1–P3):** Muted state; tap shows brief neutral toast without interrupting higher-priority mode. |
| **3-Tap SOS Widget** (`1x1`, `56dp x 48dp`) | `direct` ONLY | Compact dark `1x1` tile with `SosCrimson` accent border, optional `SIM` badge, and 3 small LTR progress dots (`○ ○ ○`). Click & reset PendingIntents target non-exported `Sos3TapWidgetActionReceiver` (`enforceIntentFilter` compliant).<br>- **Tap 1 / Tap 2 (within `2000ms` window):** Fills dots (`● ○ ○` -> `● ● ○`) with discreet background-safe light tick (`HapticCompat.performLightTick`); auto-resets after `2000ms` to prevent pocket triggers.<br>- **Tap 3:** Fills all dots (`● ● ●`), triggers strong alarm-usage double-pulse confirmation (`HapticCompat.performEmergencyConfirm`), and dispatches `WidgetSos3TapTriggered` (subject to 3s local debounce & 60s SOS cooldown). |
| **Quick Settings Tile (`CamNamTileService`)** | `direct` & `play` | Monochrome neutral icon from `S12`.<br>- **`Tile.STATE_INACTIVE` (`Idle`):** Label `"Record"` (or neutral alias), Subtitle `"Ready"`. Tap starts `StealthRecord`.<br>- **`Tile.STATE_ACTIVE` (`StealthRecord`):** Label `"Recording"`, Subtitle `"Tap to stop"`. Tap stops & encrypts.<br>- **`Tile.STATE_UNAVAILABLE`:** Shown during `FlushingMedia` (`"Saving..."`), P1–P3 active (`"Emergency Active"`), or missing Camera permission (`"Setup Required"`). |

> **Launcher Shortcuts Removed (`DEC-01`):** Dynamic and pinned launcher shortcuts are permanently removed across both flavors; `CamNamApplication` clears any legacy dynamic/pinned shortcuts on startup. `ExternalSurfaceSyncCoordinator` diff-gates foreground resume refreshes by state, camera permission, locale, Safe Simulation flag, and neutral presence (`ISS-16`).

### 4.4 Neutral Foreground Service Notifications & Invisible Trampoline

All persistent notifications use the user's neutral title and monochrome icon configured in `S12` (zero mentions of "stealth", "spy", or "hidden"), and wrap service contexts through `LocaleCompat.wrapContextForLocale(...)` before resolving channels, titles, subtitles, plurals, and action labels on Android 10–12 (`ISS-09`).

| Notification / Surface | Channel Importance | Content & Behavior |
| :--- | :--- | :--- |
| **Standby Watchdog (`WatchdogService` — `specialUse`)** | `IMPORTANCE_MIN` (silent, collapsed) | Neutral title (e.g., `"System Sync"`), subtitle `"Active"`, `setOngoing(true)`, zero action buttons, zero polling updates. |
| **Active Recording (`RecordingService` — `camera\|microphone` or `camera`)** | `IMPORTANCE_LOW` (silent, ongoing) | Neutral title, **native Android chronometer** (`setUsesChronometer(true)`, `setWhen(startedAtWallMs)` — strictly zero 1-second `notify()` or `file.length()` loops), single neutral `"Stop"` action (`UiStopStealthRecord`). |
| **Active SOS (`SosTrackingService` — `location`, `direct`)** | `IMPORTANCE_HIGH` (ongoing) | Title `"Emergency Active"`, subtitle `"Tracking active (N contacts notified)"`, prominent `"I'm Safe"` action (`UiSafeStop`). |
| **Safety Timer Grace / `FgsStartNotAllowed` Recovery** | `IMPORTANCE_HIGH` (heads-up) | **Grace Period:** `"Safety Check-In Required"` + `"I'm Safe"` action.<br>**FGS Blocked (API 34–36):** `"Action Required — Tap to Start"` (opens `MainActivity` to promote service cleanly). |
| **Silent Overlay & Lock-Screen Trampoline (`DirectTrampolineLaunchGateway` / `LockScreenTrampolineActivity`, `direct`)** | N/A (Invisible Overlay / Activity) | For location FGS (`StartSosTracking` / `StartAntiTheftTracking`), always attempts a silent `1x1` transparent `TYPE_APPLICATION_OVERLAY` first whenever `canDrawOverlays()` is true (`ISS-12`) to prevent unnecessary Activity flashes; falls back to non-exported `1x1` transparent `LockScreenTrampolineActivity` (`setShowWhenLocked(true)`, `excludeFromRecents="true"`, `FLAG_NOT_TOUCHABLE \| FLAG_NOT_FOCUSABLE`, zero animation). |

---

## 5. State-to-UI Mapping Matrix (Zero Overlap)

Every `SafetyState` emitted by `SafetyCoordinator` (`StateFlow<SafetySnapshot>`) maps deterministically to UI chrome, Recents visibility, enabled/locked controls, and preemption transitions.

### 5.1 Primary `SafetyState` Mapping

| `SafetyState` (Priority) | Global Active-Mode Banner | Recents Visibility (`recentsExcluded`) | Enabled Interactive Controls | Locked / Disabled Controls | Preemption UI Behavior |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`Idle`** (`P99`) | Hidden (unless `TelemetryState` banner active) | Visible (`false`) — allows OEM Lock in Recents | All flavor-eligible controls across `S04`–`S12` | In-session Recording Torch (`S04`); Charger Alarm Arm if unplugged (`S08`) | Baseline resting state; entering `Idle` dismisses all active-mode modals and restores Recents. |
| **`FlushingMedia`** (`Inherited P1–P4`) | `StealthSurface` banner: `"Finalizing & encrypting video..."` (with spinner, non-dismissible) | Preserved from prior state (`true`) until `Idle` | `"I'm Safe"` / `SmsRemoteWipe` (overrides `postFlushAction`) | `S04` Record Start/Stop, all capture settings, `S08` Manual Siren/Charger Arm, QS Tile (`UNAVAILABLE`) | Acts as visual bridge during `NonCancellable` MP4 `moov` flush. Transitions cleanly to `Idle` or preempting P1–P3 screen upon `MediaFlushCompleted`. |
| **`StealthRecord`** (`P4`) | Discreet `StealthSurface` banner: muted dot + native chronometer + `"Stop"` action | **Hidden (`true`)** | `S04` Stop button, `S04` Rear Torch toggle (`FLASH_MODE_TORCH`), `S06` SOS trigger (P2 preempts), `S07` Safety Timer arm/disarm, `S05` Vault browse | `S04` Lens/Resolution/Audio/Segment pickers; `S08` Manual Siren & Charger Arm (P5 blocked by P4) | If preempted by P1–P3, switches immediately to `FlushingMedia` banner (keeping Recents hidden for P2) before opening target P2/P3 modal. |
| **`SosCountdown`** (`P2`) | `SosCrimson` banner (if user navigates away): `"SOS in Ns — Tap to Cancel"` | Visible until `SosActive` (or stays `true` if escalated from `StealthRecord`) | `S06` **"Cancel SOS"** (`UiCancelSosCountdown`), **"Send Immediately"** (`UiSendSosImmediately`), `UiSafeStop` | `S04` Record Start, `S08` Manual Siren/Charger Arm, `S06` contact editing, QS Tile (`UNAVAILABLE`) | Full-screen `SosCountdown` modal overlays active tab. Canceling returns to `Idle`; expiry transitions directly to `SosActive` modal. |
| **`SosActive`** (`P2`) | `SosCrimson` banner: `"SOS ACTIVE • N contacts"` + `"I'm Safe"` action | **Hidden (`true`)** | **"I'm Safe" (`SAFE_STOP`)** across `S06` & global banner, `S05` Vault view | `S04` Record Start, `S06` contact/setting edits, `S08` all P3/P5 triggers, QS Tile (`UNAVAILABLE`) | Dominates P3–P5 (all lower triggers ignored silently). Preempted only by `UiSafeStop` / `SmsStopAll` (`Idle`) or `SmsRemoteWipe` (`RemoteWipe`). |
| **`SafetyTimerAlarm`** (`P2`, `play`) | `SosCrimson` banner: `"SAFETY TIMER ALARM"` + `"I'm Safe"` & `"Share"` actions | Visible (`false`) | **"I'm Safe"** (`UiSafeStop` / `UiCancelSafetyTimer`), manual share sheet | `S04` Record Start, `S08` P5 triggers, QS Tile (`UNAVAILABLE`) | Play-flavor P2 escalation; preempts P4/P5 cleanly and stops local alarm upon `"I'm Safe"`. |
| **`AntiTheftAlarmFlash`** (`P3`) | `SosContainer` / `SosCrimsonBright` banner: `"Anti-Theft Alarm Active"` + `"Stop"` | Visible (`false`) | `UiSafeStop`, `S06` SOS trigger (P2 preempts) | `S04` Record Start, `S08` Manual Siren & Charger Arm (P5), QS Tile (`UNAVAILABLE`) | If `SmsCallbackCall` arrives, alarm banner swaps seamlessly to `AntiTheftCallbackCall` after 200ms audio teardown. If P2 SOS triggers, opens `SosCountdown`/`SosActive`. |
| **`AntiTheftLockMessage`** (`P3`) | `SosContainer` banner (when unlocked): `"Recovery Lock Active"` + `"Dismiss"` | Visible (`false`) | `RecoveryLockActivity` **"Call Owner"**; `UiSafeStop` once unlocked | `S04` Record Start, `S08` P5 triggers, QS Tile (`UNAVAILABLE`) | Renders `RecoveryLockActivity` over lock screen via FSI. Dismissed automatically on `SmsStopAll`, `SmsCallbackCall`, `SmsRemoteWipe`, or P2 SOS. |
| **`AntiTheftCallbackCall`** (`P3`) | `SosContainer` banner: `"Anti-Theft Callback Active"` + `"Stop"` | Visible (`false`) | System call UI, `UiSafeStop`, P2 SOS | `S04` Record Start (Mic leased), `S08` P5 triggers, QS Tile (`UNAVAILABLE`) | Preempts `AntiTheftAlarmFlash` silently before dialing; preempted by P1 or P2. |
| **`ChargerAlarm`** (`P5`) | `SosCrimson` banner + `ChargerAlarmActivity` (FSI in `direct`; high-priority notification in `play`) | Visible (`false`) | Biometric / Vault PIN dismissal (`UiDismissChargerAlarmAuthenticated`) | Back/swipe dismissal; P5 Manual Siren | Immediately dismissed and silenced if any P1–P4 mode (including `StealthRecord`, `SosActive`, or `AntiTheft*`) preempts it. |
| **`ManualSiren`** (`P5`) | `SosContainer` banner: `"Manual Siren Active"` + `"Stop"` | Visible (`false`) | `S08` **"Stop Siren"** (`UiStopManualSiren`), any P1–P4 trigger | Charger Unplug Alarm trigger (P5 mutual exclusion) | Immediately silenced and torch turned off if any P1–P4 mode preempts it. |
| **`IntruderCapture`** (`P5`) | None (strictly silent, `< 1.5s` transient capture) | Visible (`false`) | All P1–P4 triggers (preempt immediately) | None (returns automatically to `Idle` on `IntruderCaptureCompleted`) | Aborted cleanly with zero UI disruption if P1–P4 triggers mid-shutter; skipped completely if `StealthRecord` is already active. |
| **`RemoteWipe`** (`P1`) | `SosCrimson` blocking modal/banner: `"Wiping Encrypted Vault..."` (or `"Simulating Vault Wipe..."` in Safe Simulation) | Restored to `false` on completion | None (atomic P1 execution; `UiSafeStop` is a no-op until completion) | All controls across app locked during wipe; QS Tile (`UNAVAILABLE`) | Preempts all P2–P5 modes (aborts `StealthRecord` with `discardStaging = true`). On `RemoteWipeCompleted`, returns to `Idle` and resets `S05` Vault to Empty State. |

### 5.2 Parallel `TelemetryState` Overlays (Non-Exclusive)

Because `TelemetryState` runs concurrently without holding Camera, Mic, Torch, or Alarm Audio leases, its indicators layer cleanly alongside any `SafetyState`:

- **`safeSimulationEnabled == true`:** Pins the non-dismissible `SimulationAmber` (`#F59E0B`) banner at the very top of `MainShell` above any active `SafetyState` banner (`"SAFE SIMULATION ACTIVE — No real SMS, calls, or wipes"` + `"Exit"`).
- **`safetyTimer == Armed`:** Displays a compact `PrimaryContainer` pill/sub-banner (`"Safety Timer: 24m left"` — tap opens `S07`).
- **`safetyTimer == GracePeriod`:** Escalates to a high-priority pulsing `SimulationAmber` banner (`"Check-In Required: 00:45"` + `"I'm Safe"` button) without interrupting active `StealthRecord` or `ChargerAlarm` until `SafetyTimerGraceExpired`.
- **`sosTrackingSession != null` or `antiTheftTrackingSession != null`:** Shows subtle GPS telemetry indicator inside active SOS/Anti-Theft cards (`"GPS Active • N updates sent"`).
- **`activeHealthNotice != null`:** Renders a dismissible inline warning card on `S04` (and `S10` if permission-related) until acknowledged (`UiDismissHealthNotice`) or resolved.
