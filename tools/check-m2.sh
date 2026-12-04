#!/usr/bin/env bash
# One-shot M1/M2 check: unit tests, rebuild + install, save the starter skills, run each 20 times.
# Writes everything to checks/m2-rerun.txt so it can be reviewed afterwards.
#   DESKHAND_TOKEN=<server token> tools/check-m2.sh
set -uo pipefail
cd "$(dirname "$0")/.."
mkdir -p checks
OUT=checks/m2-rerun.txt
: "${DESKHAND_TOKEN:?set DESKHAND_TOKEN to the server (admin) token from Deskhand → Settings}"
export DESKHAND=${DESKHAND:-http://localhost:8790}

{
  echo "== $(date)"
  echo "== phone date: $(adb shell date | tr -d '\r')"
  echo "== phone wifi: $(adb shell dumpsys wifi | grep -m1 'mWifiInfo' | tr -d '\r')"

  echo "== unit tests"
  (cd android && ./gradlew -q :app:testDebugUnitTest --rerun-tasks 2>&1 | tail -25) && echo "unit tests: pass" || echo "unit tests: FAIL"

  echo "== rebuild + install"
  tools/install.sh --desk || { echo "install failed"; exit 1; }
  sleep 4
  adb forward tcp:8790 tcp:8790
  for i in 1 2 3 4 5 6 7 8 9 10; do tools/dh.py health >/dev/null 2>&1 && break; sleep 2; done
  tools/dh.py health

  echo "== status";  tools/dh.py status
  echo "== m1-demo"; tools/dh.py m1-demo
  adb shell input keyevent KEYCODE_HOME

  echo "== save skills"
  tools/dh.py save skills/settings-battery.json
  tools/dh.py save skills/clock-next-alarm.json

  echo "== battery x20"; tools/dh.py reliability settings-battery 20
  echo "== alarm x20";   tools/dh.py reliability clock-next-alarm 20
  echo "== runs (latest)"; tools/dh.py runs | head -5
  echo "== saving trees of failed alarm runs"
  for id in $(tools/dh.py runs clock-next-alarm | awk '$4 != "pass" {print $1}' | head -3); do
    tools/dh.py getrun "$id" --trees > "checks/alarm-fail-$id.json" && echo "saved checks/alarm-fail-$id.json"
  done
} 2>&1 | tee "$OUT"

echo
echo "Saved to $OUT"
