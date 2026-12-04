#!/usr/bin/env bash
# Installs the release APK on an emulator and checks the real flow end to end: today's picture with
# its explanation, picking another source, setting the wallpaper, the change at midnight to a
# different source, keeping a picture through a midnight, and letting the daily pictures back.
set -euo pipefail

PKG=com.dailywall.app
APK=app/build/outputs/apk/release/app-release.apk
ui() { python3 ci/ui.py "$@" 2>/dev/null || true; }

in_front() { adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | grep -q "$PKG"; }

# The action row says where the picture stands: "On your wallpaper", the "Set as wallpaper" button,
# or "Kept since ...". Errors replace the title. The date line reads e.g. "Today · Bing".
screen_text() { echo "date=$(ui text date) | row=$(ui text status)$(ui text apply)$(ui text kept_title) | title=$(ui text title)"; }

wait_status() { # <regex> <seconds>
  local s=""
  for _ in $(seq 1 "$(($2 / 3))"); do
    if [ -n "$(adb logcat -d -b crash)" ]; then echo "FAIL app crashed"; return 1; fi
    in_front || { echo "(app not in front, relaunching)"; adb shell am start -n "$PKG/.MainActivity" >/dev/null; sleep 2; }
    s=$(screen_text)
    if echo "$s" | grep -Eiq "$1"; then echo "screen: $s"; return 0; fi
    if echo "$s" | grep -Eq "title=(Couldn|Nothing new)"; then echo "FAIL screen: $s"; return 1; fi
    sleep 3
  done
  echo "FAIL timeout, last screen: '$s'"; return 1
}

show_picture() {
  echo "title:       $(ui text title)"
  echo "explanation: $(ui text explanation)"
  echo "date:        $(ui text date)"
  echo "credit:      $(ui text credit)"
  [ -n "$(ui text explanation)" ] || { echo "FAIL empty explanation"; exit 1; }
  # The resolution is no longer on screen; the app logs it with the enlargement the centred crop
  # needs on this screen ("current: src key WxH upscale U"). Above 1.75 looks soft.
  local line; line=$(adb logcat -d -s DailyWall:I | grep "current: " | tail -1 || true)
  if [ -z "$line" ]; then echo "resolution:  (no log line since the log was cleared)"; return 0; fi
  local up; up=$(echo "$line" | awk '{print $NF}')
  echo "resolution:  $(echo "$line" | grep -oE '[0-9]+x[0-9]+' | tail -1) (upscale ${up}x)"
  awk -v u="$up" 'BEGIN { exit !(u > 0 && u <= 1.75) }' || { echo "FAIL picture does not fit the screen sharply"; exit 1; }
}

# Prints a small JPEG of the screen as base64 into the log so the layout can be reviewed.
shot() {
  adb exec-out screencap -p > "shot-$1.png" || return 0
  python3 - "$1" <<'PY' || true
import base64, io, sys
from PIL import Image
name = sys.argv[1]
im = Image.open(f"shot-{name}.png").convert("RGB")
im.thumbnail((360, 800))
buf = io.BytesIO()
im.save(buf, "JPEG", quality=60)
data = base64.b64encode(buf.getvalue()).decode()
for i in range(0, len(data), 3000):
    print(f"B64 {name} {data[i:i + 3000]}")
print(f"B64END {name}")
PY
}

# Checksums of the wallpaper files the system stores (needs adb root, available on google_apis images).
wallpaper_ids() { adb shell 'md5sum /data/system/users/0/wallpaper* 2>/dev/null' | awk '{print $1}' | tr '\n' ' ' || true; }

# Waits until the app's log has <count> lines matching <regex>.
wait_log() { # <regex> <seconds> [count]
  for _ in $(seq 1 "$(($2 / 3))"); do
    if [ -n "$(adb logcat -d -b crash)" ]; then echo "FAIL app crashed"; return 1; fi
    local n; n=$(adb logcat -d -s DailyWall:I | grep -cE "$1" || true)
    if [ "$n" -ge "${3:-1}" ]; then adb logcat -d -s DailyWall:I | grep -E "$1" | tail -1; return 0; fi
    sleep 3
  done
  echo "FAIL timeout waiting for log '$1'"; return 1
}

wait_source() { # <source name> <seconds>: the date line names the source, e.g. "Today · Wikimedia"
  local d=""
  for _ in $(seq 1 "$(($2 / 3))"); do
    if [ -n "$(adb logcat -d -b crash)" ]; then echo "FAIL app crashed"; return 1; fi
    d=$(ui text date)
    if echo "$d" | grep -iq "$1"; then return 0; fi
    if ui text title | grep -q "^Nothing new"; then echo "FAIL $(ui text title)"; return 1; fi
    sleep 3
  done
  echo "FAIL timeout, date line: '$d'"; return 1
}

pick_source() { # <label start> [screenshot name]
  ui tap source
  sleep 2
  [ -z "${2:-}" ] || shot "$2"
  ui taptext "$1"
  sleep 2
}

relaunch() {
  adb shell input keyevent KEYCODE_HOME
  sleep 2
  adb shell am start -n "$PKG/.MainActivity" >/dev/null
  sleep 3
}

# Moves the emulator clock to 23:59:50 today, so the midnight alarm fires in about 10 seconds.
almost_midnight() {
  adb shell settings put global auto_time 0 || true
  adb shell 'date $(date +%m%d)2359$(date +%Y).50' >/dev/null
  echo "clock now: $(adb shell date)"
}

diag() {
  echo "== diagnostics =="
  adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" || true
  adb shell uiautomator dump /sdcard/ui.xml || true
  adb shell cat /sdcard/ui.xml | grep -o 'text="[^"]*" resource-id="[^"]*"' | head -30 || true
  echo "-- crash buffer --"
  adb logcat -d -b crash | head -80 || true
  echo "-- app log --"
  adb logcat -d | grep -E "DailyWall" | grep -vE "^\S+ \S+ +[0-9]+ +[0-9]+ W DailyWall: \s+at " | tail -60 || true
  echo "-- alarms --"
  adb shell dumpsys alarm | grep -A3 "$PKG" | head -20 || true
  adb logcat -d -s System.err:W | tail -30 || true
}
trap 'rc=$?; [ "$rc" -eq 0 ] || diag' EXIT

# Let the launcher finish its first-boot start-up so it does not cover the app.
sleep 20
adb shell input keyevent KEYCODE_HOME
sleep 3

adb root >/dev/null 2>&1 || true
adb wait-for-device
sleep 2

# Android shows a one-time "Viewing full screen" notice the first time an app hides the system
# bars; mark it as seen so it does not take the test's taps.
adb shell settings put secure immersive_mode_confirmations confirmed || true

adb install -r "$APK"
adb logcat -c
adb logcat -b crash -c
adb shell am start -W -n "$PKG/.MainActivity"

echo "== Day 1: first picture, set automatically =="
sleep 1
shot loading
wait_status "On your wallpaper" 120
wait_status "date=Today" 10
show_picture
sleep 4
shot main

ui tap image
sleep 2
ui taptext "Got it"
sleep 1
shot clean
[ -z "$(ui text title)" ] || echo "(note: title still in the view dump while hidden)"
ui tap image
sleep 2

ui tap explanation
sleep 1
shot expanded
[ -n "$(ui text less)" ] || { echo "FAIL story did not expand"; exit 1; }
ui tap less
sleep 1

ui tap settings
sleep 2
shot settings
[ -n "$(ui text done)" ] || { echo "FAIL settings sheet did not open"; exit 1; }
ui tap done
sleep 2

echo "== Another source by hand: Windows Spotlight =="
pick_source "Windows Spotlight" sheet-source
wait_source "Windows Spotlight" 120
wait_status "row=Set as wallpaper" 30
show_picture
sleep 4
shot spotlight
before=$(wallpaper_ids)
ui tap apply
wait_status "On your wallpaper" 60
after=$(wallpaper_ids)
echo "wallpaper ids before: $before / after: $after"
[ "$before" != "$after" ] || { echo "FAIL wallpaper did not change"; exit 1; }

echo "== Another source by hand: Wikimedia =="
pick_source "Wikimedia"
wait_source "Wikimedia" 120
show_picture
sleep 4
shot mixed
ui tap apply
wait_status "On your wallpaper" 60

echo "== Tomorrow's picture is prepared ahead =="
sleep 10
adb logcat -c
adb shell cmd jobscheduler run -f "$PKG" 1
wait_log "next ready" 120
sleep 5

echo "== Midnight: new picture from a different source, without network =="
day1=$(adb shell date +%F)
before=$(wallpaper_ids)
almost_midnight
wait_log "midnight: promoted" 60
sleep 6
after=$(wallpaper_ids)
day2=$(adb shell date +%F)
echo "date $day1 -> $day2, wallpaper ids before: $before / after: $after"
[ "$day1" != "$day2" ] || { echo "FAIL the date did not change"; exit 1; }
[ "$before" != "$after" ] || { echo "FAIL wallpaper did not change at midnight"; exit 1; }
adb logcat -d -s DailyWall:I | grep "midnight: promoted" | tail -1 | grep -q wikimedia \
  && { echo "FAIL same source two days in a row"; exit 1; }
relaunch
wait_status "date=Today.*row=On your wallpaper" 60
show_picture
sleep 4
shot midnight

echo "== Keep the picture: the next midnight changes nothing =="
ui tap keep
wait_status "row=Kept since" 30
sleep 3
shot kept
before=$(wallpaper_ids)
almost_midnight
wait_log "midnight alarm" 60 2
sleep 8
adb shell cmd jobscheduler run -f "$PKG" 1
sleep 15
after=$(wallpaper_ids)
echo "wallpaper ids before: $before / after: $after"
[ "$before" = "$after" ] || { echo "FAIL kept wallpaper was changed"; exit 1; }
relaunch
# The picture is from yesterday now, and still kept.
wait_status "date=Yesterday.*row=Kept since" 30

echo "== Stop keeping: daily pictures come back =="
ui tap keep
wait_status "date=Today.*row=On your wallpaper" 120
show_picture
after2=$(wallpaper_ids)
[ "$after" != "$after2" ] || { echo "FAIL wallpaper did not change after releasing"; exit 1; }

if [ -n "$(adb logcat -d -b crash)" ]; then
  adb logcat -d -b crash | head -60
  echo "FAIL app crashed"; exit 1
fi
echo "== what the app did =="
adb logcat -d -s DailyWall:I | grep -E "current:|next ready|midnight|pinned|wallpaper set" | tail -30 || true
adb shell pidof "$PKG" >/dev/null && echo "app still running"
echo "SMOKE TEST PASSED"
