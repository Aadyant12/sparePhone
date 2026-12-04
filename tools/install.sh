#!/usr/bin/env bash
# Build, install and set up Deskhand on the phone over adb (USB debugging on).
#   tools/install.sh            build + install the debug APK, grant permissions, enable the accessibility service
#   tools/install.sh --desk     also: stay awake while charging, unrestricted battery
set -euo pipefail
cd "$(dirname "$0")/../android"
PKG=dev.deskhand
SVC="$PKG/$PKG.a11y.DeskhandAccessibilityService"

command -v adb >/dev/null || { echo "adb not found (Android Studio → SDK Manager → Platform-Tools, then add it to PATH)"; exit 1; }
adb get-state >/dev/null || { echo "no phone on adb: plug it in and accept the USB debugging prompt"; exit 1; }

./gradlew :app:installDebug

echo "Granting runtime permissions…"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell pm grant $PKG android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
adb shell pm grant $PKG android.permission.BLUETOOTH_ADVERTISE 2>/dev/null || true

echo "Enabling the accessibility service (keeps any you already have)…"
current=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
if [[ "$current" != *"$SVC"* ]]; then
  if [[ -z "$current" || "$current" == "null" ]]; then new="$SVC"; else new="$current:$SVC"; fi
  adb shell settings put secure enabled_accessibility_services "$new"
fi
adb shell settings put secure accessibility_enabled 1

if [[ "${1:-}" == "--desk" ]]; then
  echo "Desk mode: stay awake while charging (AC/USB/wireless), unrestricted battery…"
  adb shell settings put global stay_on_while_plugged_in 7
  adb shell dumpsys deviceidle whitelist +$PKG >/dev/null
  adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow || true
fi

adb shell am start -n $PKG/.ui.SettingsActivity >/dev/null
echo
echo "Installed. On the phone, the Deskhand screen shows the server address and token."
echo "Check from this laptop:  export DESKHAND=http://<phone-ip>:8790 DESKHAND_TOKEN=<token>; tools/dh.py health"
