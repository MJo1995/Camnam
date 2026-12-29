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

# Resolve aapt2 from PATH or Android SDK build-tools
if command -v aapt2 >/dev/null 2>&1; then
  AAPT2_BIN="aapt2"
else
  SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
  AAPT2_BIN=$(find "$SDK_DIR/build-tools" -maxdepth 2 -type f -name "aapt2" 2>/dev/null | sort -V | tail -n 1 || true)
  if [[ -z "$AAPT2_BIN" || ! -x "$AAPT2_BIN" ]]; then
    echo "FAIL: aapt2 not found on PATH or under $SDK_DIR/build-tools" >&2
    exit 1
  fi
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

# 3. Play-Flavor Restricted Permission & Component Gate (14 permissions + FGS location + xmltree Device Admin)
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
fi

echo "PASS: All aapt2 security and flavor invariants verified for $FLAVOR ($APK_PATH)"
