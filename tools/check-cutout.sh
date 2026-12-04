#!/usr/bin/env bash
# Screenshots the Deskhand screen that is open on the phone in portrait and both landscape rotations,
# so you can check nothing sits under the camera cut-out (top-left punch hole in portrait on the
# Nothing Phone (1)). Open the dock first (then run again with the ✎ layout editor or Settings open).
#   tools/check-cutout.sh [out-dir]        default out-dir: checks/cutout
set -euo pipefail
out="${1:-checks/cutout}"
command -v adb >/dev/null || { echo "adb not found (Android Studio → SDK Manager → Platform-Tools, then add it to PATH)"; exit 1; }
adb get-state >/dev/null || { echo "no phone on adb: plug it in and accept the USB debugging prompt"; exit 1; }
mkdir -p "$out"

auto=$(adb shell settings get system accelerometer_rotation | tr -d '\r')
user=$(adb shell settings get system user_rotation | tr -d '\r')
restore() {
  adb shell settings put system user_rotation "${user/null/0}"
  adb shell settings put system accelerometer_rotation "${auto/null/1}"
}
trap restore EXIT

adb shell settings put system accelerometer_rotation 0
for r in 0 1 3; do
  adb shell settings put system user_rotation "$r"
  sleep 2
  adb exec-out screencap -p > "$out/rotation-$r.png"
  echo "$out/rotation-$r.png"
done
echo "Check each picture: the camera hole sits in a plain strip and no text or button is under it."
