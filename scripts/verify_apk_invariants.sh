#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 ]]; then
  echo "Usage: $0 <apk_path> <direct|play>" >&2
  exit 2
fi

APK_PATH="$1"
FLAVOR="$2" # "direct" or "play"

if [[ ! -f "$APK_PATH" ]]; then
  echo "FAIL: APK file not found: $APK_PATH" >&2
  exit 1
fi

if [[ "$FLAVOR" != "direct" && "$FLAVOR" != "play" ]]; then
  echo "FAIL: Invalid flavor '$FLAVOR' (expected 'direct' or 'play')" >&2
  exit 2
fi

# Resolve aapt2 and zipalign from PATH or Android SDK build-tools
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
if command -v aapt2 >/dev/null 2>&1; then
  AAPT2_BIN="$(command -v aapt2)"
else
  AAPT2_BIN=$(find "$SDK_DIR/build-tools" -maxdepth 2 -type f -name "aapt2" 2>/dev/null | sort -V | tail -n 1 || true)
  if [[ -z "$AAPT2_BIN" || ! -x "$AAPT2_BIN" ]]; then
    echo "FAIL: aapt2 not found on PATH or under $SDK_DIR/build-tools" >&2
    exit 1
  fi
fi

BUILD_TOOLS_DIR="$(dirname "$AAPT2_BIN")"
if [[ -x "$BUILD_TOOLS_DIR/zipalign" ]]; then
  ZIPALIGN_BIN="$BUILD_TOOLS_DIR/zipalign"
elif command -v zipalign >/dev/null 2>&1; then
  ZIPALIGN_BIN="$(command -v zipalign)"
else
  ZIPALIGN_BIN=$(find "$SDK_DIR/build-tools" -maxdepth 2 -type f -name "zipalign" 2>/dev/null | sort -V | tail -n 1 || true)
fi

PERMS=$("$AAPT2_BIN" dump permissions "$APK_PATH")
MANIFEST=$("$AAPT2_BIN" dump xmltree "$APK_PATH" --file AndroidManifest.xml)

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
    echo "FAIL: Forbidden permission detected in $FLAVOR APK: $perm" >&2
    exit 1
  fi
done

# 1b. Component-level Accessibility check in xmltree (Both Flavors)
if echo "$MANIFEST" | grep -Eq 'BIND_ACCESSIBILITY_SERVICE|AccessibilityService'; then
  echo "FAIL: Forbidden Accessibility component/permission detected in $FLAVOR APK manifest" >&2
  exit 1
fi

# 2. Verify android:allowBackup="false" (supports both legacy aapt2 "(type 0x12)0x0" and build-tools 36 "false")
if ! echo "$MANIFEST" | grep -Eq 'allowBackup\(0x01010280\)=(\(type 0x12\)0x0|false)'; then
  echo "FAIL: android:allowBackup must be explicitly false in $FLAVOR APK" >&2
  exit 1
fi

# 3. Play-Flavor Restricted Permission & Component Gate (14 permissions + FGS location + xmltree Device Admin & Direct widgets)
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
    "android.permission.FOREGROUND_SERVICE_LOCATION"
    "moe.shizuku.manager.permission.API_V23"
  )
  for perm in "${PLAY_FORBIDDEN[@]}"; do
    if echo "$PERMS" | grep -q "$perm"; then
      echo "FAIL: Play-restricted permission leaked into play APK: $perm" >&2
      exit 1
    fi
  done
  if echo "$MANIFEST" | grep -q 'BIND_DEVICE_ADMIN'; then
    echo "FAIL: DeviceAdmin component/permission leaked into play APK manifest" >&2
    exit 1
  fi
  if echo "$MANIFEST" | grep -Eq 'Sos3TapWidgetProvider|Sos3TapWidgetActionReceiver'; then
    echo "FAIL: Direct-only SOS widget receiver leaked into play APK manifest" >&2
    exit 1
  fi
fi

# 4. Android 16 / Play 16 KB ELF Page-Size Alignment Verification (whenever lib/*/*.so present)
TMP_SO_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_SO_DIR"' EXIT

SO_COUNT=$(python3 - "$APK_PATH" "$TMP_SO_DIR" << 'EOF'
import os, sys, zipfile

apk_path, out_dir = sys.argv[1], sys.argv[2]
count = 0
with zipfile.ZipFile(apk_path, 'r') as zf:
    for info in zf.infolist():
        if info.filename.startswith('lib/') and info.filename.endswith('.so') and not info.is_dir():
            dest = os.path.join(out_dir, info.filename)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with zf.open(info, 'r') as src, open(dest, 'wb') as dst:
                dst.write(src.read())
            count += 1
print(count)
EOF
)

if [[ "$SO_COUNT" -gt 0 ]]; then
  if ! command -v readelf >/dev/null 2>&1; then
    echo "FAIL: readelf not found on PATH; required to verify 16 KB ELF PT_LOAD alignment" >&2
    exit 1
  fi
  if [[ -z "${ZIPALIGN_BIN:-}" || ! -x "$ZIPALIGN_BIN" ]]; then
    echo "FAIL: zipalign not found beside aapt2 or on PATH; required for 16 KB APK alignment check" >&2
    exit 1
  fi

  python3 - "$TMP_SO_DIR" << 'EOF'
import os, re, subprocess, sys

so_root = sys.argv[1]
min_align = 0x4000
so_files = []
for root, _, files in os.walk(so_root):
    for f in sorted(files):
        if f.endswith('.so'):
            so_files.append(os.path.join(root, f))

for so_path in sorted(so_files):
    rel = os.path.relpath(so_path, so_root)
    proc = subprocess.run(['readelf', '-lW', so_path], capture_output=True, text=True, check=True)
    aligns = []
    for line in proc.stdout.splitlines():
        if re.match(r'^\s*LOAD\s+', line):
            align_val = int(line.split()[-1], 16)
            aligns.append(align_val)
            if align_val < min_align:
                print(f"FAIL: {rel} has PT_LOAD Align {hex(align_val)} (< 0x4000 / 16 KB)", file=sys.stderr)
                sys.exit(1)
    if not aligns:
        print(f"FAIL: {rel} has no PT_LOAD program headers", file=sys.stderr)
        sys.exit(1)
    print(f"  16KB ELF OK: {rel} (PT_LOAD Align: {', '.join(hex(a) for a in aligns)})")
EOF

  if ! ZIPALIGN_OUT=$("$ZIPALIGN_BIN" -c -P 16 4 "$APK_PATH" 2>&1); then
    echo "FAIL: zipalign -c -P 16 4 failed for $APK_PATH:" >&2
    echo "$ZIPALIGN_OUT" >&2
    exit 1
  fi
  echo "PASS: Verified $SO_COUNT native .so binaries (>= 16 KB PT_LOAD) and zipalign -P 16 4 for $FLAVOR ($APK_PATH)"
fi

echo "PASS: All aapt2 security, flavor, and 16 KB ELF invariants verified for $FLAVOR ($APK_PATH)"
