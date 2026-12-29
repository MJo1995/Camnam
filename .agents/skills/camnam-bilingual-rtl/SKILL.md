---
name: camnam-bilingual-rtl
description: Build CamNam Jetpack Compose UI screens (S01–S12), overlays, widgets, notifications, and SMS templates with dark-first OLED Material 3 tokens, strict 100% EN/AR string and plurals parity, RTL mirroring, BiDi LTR isolation, FLAG_SECURE, and Zero-URL 2-SMS formatting. Use whenever creating or editing UI, theme, strings.xml, or SMS templates.
---

# CamNam Dark-First UI, Bilingual EN/AR RTL & Zero-URL SMS Skill

Enforce every rule in `docs/UI_UX_SPEC.md` and `AGENTS.md §4` when creating or modifying Compose UI, Android XML resources, or outbound SMS templates.

## 1. Dark-First OLED Material 3 Tokens & Surfaces

- Use `CamNamColors` tokens exclusively (`SurfaceBase #0B0E12`, tonal surface stepping + `1dp` `OutlineVariant` strokes, zero drop shadows, `SosCrimson #DC2626`, `SimulationAmber #F59E0B`, WCAG AA contrast `>= 4.5:1`).
- Spacing strictly on the `4dp` grid; touch targets `>= 48dp` (`64–72dp` for hero safety triggers).
- Use `heightIn(min = ...)` (never rigid `height(...)`) on all text buttons, rows, chips, and banners so `2.0x` font scaling and Android 16 forced Arabic `elegantTextHeight` never clip text.
- Apply `WindowManager.LayoutParams.FLAG_SECURE` on Vault (`S05`), PIN (`S03` / auth dialog), and Lock-Screen Activities (`ChargerAlarmActivity`, `RecoveryLockActivity`).
- Typography: Offline system fonts only (`FontFamily.SansSerif` + platform `Noto Sans Arabic`). Never add downloadable Google Fonts. Use `fontFeatureSettings = "tnum"` on all timers, countdowns, and durations.
- Flavor Hygiene: Gate all `direct`-only tabs (`S06`), screens (`S09`), and anti-theft cards via `FlavorCapabilities`—never render disabled or grayed-out `direct` placeholders in `play`.

## 2. 100% EN/AR Resource Parity (`values/` + `values-ar/`)

- NEVER hardcode user-visible strings in Kotlin/Compose or XML.
- Add every string simultaneously to BOTH:
  - `app/src/main/res/values/strings.xml` (English)
  - `app/src/main/res/values-ar/strings.xml` (Arabic)
- Keep identical key names and positional format specifiers (`%1$s`, `%2$d`). Never concatenate translated fragments in Kotlin.
- For all counts (contacts, failed unlocks, recordings, minutes, readiness checks), use `<plurals>` with complete Arabic categories (`zero`, `one`, `two`, `few`, `many`, `other`).
- Verify zero `MissingTranslation` / `ExtraTranslation` lint errors before finishing any UI task.

## 3. Strict RTL Mirroring & BiDi LTR Isolation

- Use logical modifiers exclusively (`start`/`end`, `Alignment.Start`, `Arrangement.Start`). Never use `AbsoluteAlignment` or `absolutePadding` outside explicit LTR isolation wrappers.
- **Mirror (`Icons.AutoMirrored.Rounded.*`):** Back/forward arrows, list chevrons, export/exit arrows, reply/undo/redo arrows.
- **Never Mirror (`Icons.Rounded.*`):** Media controls (`PlayArrow`, `Pause`, `Stop`, `FiberManualRecord`), clocks, timers, shields, padlocks, camera/mic/torch/siren icons, checkmarks, battery/SIM icons, plus/minus.
- **Explicit LTR Wrappers:** Wrap phone numbers, GPS coordinates, Cell Tower tuples, SMS command syntax (`<PIN> LOCATE`), Device/License codes (`XXXX-XXXX-XXXX-XXXX`), PIN keypads (`1 2 3` ... `0`), timers (`00:04:12`), and ADB commands in `CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr)` and surround interpolated values inside Arabic text with Unicode isolates `\u2066...\u2069`.

## 4. Zero-URL 2-SMS Single-Segment Protocol (`direct` Templates)

When formatting or displaying outbound SMS templates (`SmsMessageFormatter` / `S06` / `S08` / `S09` / `S11`):
- **NEVER** include `http://` or `https://` URLs (carrier anti-smishing firewalls and Google Messages spam filters block/quarantine them, especially from unrecognized SIMs).
- **SMS #1 (Alert Body):** Strictly `<= 150` pure GSM-7 characters in English (zero non-GSM symbols like `±` or smart quotes that trigger 70-char UCS-2 mode) OR `<= 70` UCS-2 characters in Arabic.
- **SMS #2 (Location Payload, `1.5s` later):** Pure copy-pasteable coordinates `30.044420, 31.235712 (Acc 12m)` or Cell Tower fallback `CELL LTE MCC:602 MNC:01 LAC:1234 CID:56789` (`<= 70` chars, single segment, zero URLs).
