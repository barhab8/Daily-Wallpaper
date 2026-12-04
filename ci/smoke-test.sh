#!/usr/bin/env bash
# Installs the release APK on an emulator and checks the real flow end to end:
# load today's picture, show its explanation, set it as wallpaper, switch source, run the daily job.
set -euo pipefail

PKG=com.dailywall.app
APK=app/build/outputs/apk/release/app-release.apk
ui() { python3 ci/ui.py "$@" 2>/dev/null || true; }

in_front() { adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | grep -q "$PKG"; }

wait_status() { # <regex> <seconds>
  local s=""
  for _ in $(seq 1 "$(($2 / 3))"); do
    if [ -n "$(adb logcat -d -b crash)" ]; then echo "FAIL app crashed"; return 1; fi
    in_front || { echo "(app not in front, relaunching)"; adb shell am start -n "$PKG/.MainActivity" >/dev/null; sleep 2; }
    s=$(ui text status)
    if echo "$s" | grep -Eq "$1"; then echo "status: $s"; return 0; fi
    if echo "$s" | grep -q "Could not"; then echo "FAIL status: $s"; return 1; fi
    sleep 3
  done
  echo "FAIL timeout, last status: '$s'"; return 1
}

show_picture() {
  echo "title:       $(ui text title)"
  echo "explanation: $(ui text explanation)"
  echo "credit:      $(ui text credit)"
  [ -n "$(ui text explanation)" ] || { echo "FAIL empty explanation"; exit 1; }
}

# Checksums of the wallpaper files the system stores (needs adb root, available on google_apis images).
wallpaper_ids() { adb shell 'md5sum /data/system/users/0/wallpaper* 2>/dev/null' | awk '{print $1}' | tr '\n' ' ' || true; }

diag() {
  echo "== diagnostics =="
  adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" || true
  adb shell uiautomator dump /sdcard/ui.xml || true
  adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*" resource-id="[^"]*"' | head -30 || true
  echo "-- crash buffer --"
  adb logcat -d -b crash | head -80 || true
  echo "-- app log --"
  adb logcat -d | grep -E "DailyWall" | tail -40 || true
  adb logcat -d -s System.err:W | tail -30 || true
}
trap 'diag' ERR

# Let the launcher finish its first-boot start-up so it does not cover the app.
sleep 20
adb shell input keyevent KEYCODE_HOME
sleep 3

adb root >/dev/null 2>&1 || true
adb wait-for-device
sleep 2

adb install -r "$APK"
adb logcat -c
adb logcat -b crash -c
adb shell am start -W -n "$PKG/.MainActivity"

echo "== Nature source (Bing) =="
wait_status "Picture of" 90
show_picture

before=$(wallpaper_ids)
ui tap apply
wait_status "set as wallpaper" 60
after=$(wallpaper_ids)
echo "wallpaper ids before: $before / after: $after"
[ "$before" != "$after" ] || { echo "FAIL wallpaper did not change"; exit 1; }

echo "== Mixed source (Wikimedia) =="
ui tap source
sleep 2
wait_status "Picture of" 90
show_picture

echo "== Daily job =="
adb shell dumpsys jobscheduler | grep -A2 "$PKG" | head -5 || true
adb shell cmd jobscheduler run -f "$PKG" 1
sleep 20

adb exec-out screencap -p > screenshot.png || true
if [ -n "$(adb logcat -d -b crash)" ]; then
  adb logcat -d -b crash | head -60
  echo "FAIL app crashed"; exit 1
fi
adb shell pidof "$PKG" >/dev/null && echo "app still running"
echo "SMOKE TEST PASSED"
