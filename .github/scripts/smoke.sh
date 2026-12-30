#!/usr/bin/env bash
# Emulator smoke test: installs the debug APK, opens the library, Settings' Shutterkeep page and
# its link page, and hands LightCraft link codes it can't use (as Shutterkeep hands over a real one);
# then, with the test APK, runs the instrumented tests (Save to Shutterkeep end to end, on a
# library of folders made in the test). Fails on a crash or when a screen doesn't show.
#   .github/scripts/smoke.sh <apk> <output dir> [test apk]
set -u
APK=$1
OUT=$2
TEST_APK=${3:-}
PKG=io.github.artcraftandroid.lightcraft.debug
mkdir -p "$OUT"
FAIL=0

bounds_in() { # "x y" of the first element in $2 whose text or description is exactly $1 ($3 "last": the last, on top of the others)
  python3 - "$1" "$2" "${3:-}" <<'PY'
import re, sys
want, path, last = sys.argv[1], sys.argv[2], sys.argv[3] == "last"
found = None
try:
    xml = open(path, encoding="utf-8", errors="replace").read()
except OSError:
    sys.exit(0)
for node in re.findall(r"<node [^>]*>", xml):
    t = re.search(r' text="([^"]*)"', node); d = re.search(r' content-desc="([^"]*)"', node)
    if want in ((t.group(1) if t else None), (d.group(1) if d else None)):
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
        found = ((x1 + x2) // 2, (y1 + y2) // 2)
        if not last: break
if found: print(*found)
PY
}

raw_dump() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml "$OUT/ui.xml" >/dev/null 2>&1; }

dump() { # the screen, after waiting out an "isn't responding" dialog of the emulator's own apps
  raw_dump
  for _ in 1 2 3; do
    grep -qE "isn(&apos;|'|’)t responding" "$OUT/ui.xml" 2>/dev/null || return 0
    local b; b=$(bounds_in "Wait" "$OUT/ui.xml")
    [ -n "$b" ] || return 0
    local who; who=$(grep -o 'text="[^"]*responding[^"]*"' "$OUT/ui.xml" | head -1)
    echo "(${who:-an app is not responding}: tap Wait)" >&2
    case "$who" in *LightCraft*) touch "$OUT/lightcraft-anr" ;; esac
    adb shell input tap $b; sleep 3; raw_dump
  done
}

find_text() { # "x y" of the first (or, with "last", the last) element whose text or description is exactly $1
  dump
  bounds_in "$1" "$OUT/ui.xml" "${2:-}"
}

has_text() { # some element's text holds $1
  dump
  grep -qF "$1" "$OUT/ui.xml" 2>/dev/null
}

wait_text() { # wait up to $2 seconds for an element whose text holds $1
  for _ in $(seq 1 "$2"); do has_text "$1" && return 0; sleep 1; done
  return 1
}

tap_text() {
  local b
  b=$(find_text "$1" "${3:-}")
  if [ -n "$b" ]; then echo "tap '$1' at $b"; adb shell input tap $b; else echo "could not find '$1' on screen"; fi
  sleep "${2:-2}"
}

texts() { dump; grep -oE ' (text|content-desc)="[^"]+"' "$OUT/ui.xml" | head -40; }
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
alive() { adb shell pidof $PKG >/dev/null; }
expect() { # $1 on screen within $2 seconds, else fail with what is there
  if wait_text "$1" "$2"; then echo "ok: '$1'"; else echo "FAIL: '$1' not shown"; texts; FAIL=1; fi
}

adb install -r "$APK" || { echo "FAIL: install"; exit 1; }
# On a slow emulator its own apps (the home screen, Messages) freeze, and the system's box about it
# comes back over LightCraft as often as it is answered. No such boxes: a frozen app is closed
# instead. LightCraft freezing still fails the test (the log is searched for it at the end).
adb shell settings put global hide_error_dialogs 1
adb logcat -G 16M
adb logcat -c
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true

echo "===== the library ====="
adb shell am start -n $PKG/ai.storyteller.lightcraft.MainActivity
sleep 10
# a first-run permission question, if any
for b in "Allow" "Don’t allow" "Don't allow"; do [ -n "$(find_text "$b")" ] && tap_text "$b"; done
shot 01-library
alive || { echo "FAIL: LightCraft isn't running"; FAIL=1; }
expect "Photos" 30
expect "Albums" 5

echo "===== the Shutterkeep page, from Settings ====="
tap_text "Settings"
expect "Link to Shutterkeep" 10
shot 02-settings
tap_text "Link to Shutterkeep"
expect "own storage accounts" 5
shot 03-shutterkeep-page
# (the row of Settings below the page has the same words)
tap_text "Link to Shutterkeep" 2 last
expect "Get a code from Shutterkeep" 10
expect "Scan the code" 5
expect "Or paste it here" 5
shot 04-link-page
tap_text "Close"
adb shell input keyevent KEYCODE_BACK
sleep 2

echo "===== codes handed over by another app (as Shutterkeep does) ====="
hand_over() {
  adb shell am start -a android.intent.action.SEND -t text/plain \
    --es android.intent.extra.TEXT "$1" \
    -n $PKG/ai.storyteller.lightcraft.shutterkeep.LinkActivity
}
hand_over "shutterkeep-link:3:not-a-real-code"
expect "Link to Shutterkeep" 15
expect "isn't a link code from Shutterkeep" 15
shot 05-not-a-code
hand_over "shutterkeep-link:1:not-a-real-code"
expect "made by an older Shutterkeep" 15
tap_text "Close"

alive || { echo "FAIL: LightCraft stopped"; FAIL=1; }

if [ -n "$TEST_APK" ]; then
  echo "===== instrumented tests ====="
  adb install -r "$TEST_APK"
  adb shell am instrument -w $PKG.test/androidx.test.runner.AndroidJUnitRunner > "$OUT/instrumented.txt" 2>&1
  cat "$OUT/instrumented.txt"
  grep -q "^OK (" "$OUT/instrumented.txt" || {
    echo "FAIL: instrumented tests"; FAIL=1
    adb logcat -d | grep -E " Shutterkeep[A-Za-z]* *:|TestRunner" | tail -80 # what the app logged meanwhile
  }
  grep -q "OK (0 tests)" "$OUT/instrumented.txt" && { echo "FAIL: no instrumented test ran"; FAIL=1; }
fi

adb logcat -d > "$OUT/logcat.txt"
if grep -q "FATAL EXCEPTION" "$OUT/logcat.txt"; then
  echo "FAIL: crash"
  grep -A 30 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -60
  # what the background runs and Android's services did just before
  grep -m1 -B 400 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -E " WM-|ForegroundService|Bringing down service|$PKG.*(crash|died)" | tail -40 | cut -c1-260
  FAIL=1
fi
grep -E "ANR in|Input dispatching timed out" "$OUT/logcat.txt" | head -5
{ [ -f "$OUT/lightcraft-anr" ] || grep -q "ANR in $PKG" "$OUT/logcat.txt"; } && { echo "FAIL: LightCraft wasn't responding"; FAIL=1; }
[ "$FAIL" = 0 ] && echo "SMOKE TEST PASSED"
exit $FAIL
