#!/bin/bash
# Installs the built app on the connected device, runs its tests there, and drives it from here
# with Bloodwright.   android/test.sh RESULTS_DIR
set -u
out=${1:-results}
mkdir -p "$out"
apk=${APK_DIR:-apk}
adb install -r -g "$apk/app-debug.apk"
adb install -r "$apk/app-debug-androidTest.apk"
# An emulator's launcher that hangs would otherwise put its question over the app.
adb shell settings put global hide_error_dialogs 1
adb logcat -G 16M
adb logcat -c

timeout 1200 adb shell am instrument -w -e notClass app.bloodbrowser.AppTest#e1_agentAccess app.bloodbrowser.test/androidx.test.runner.AndroidJUnitRunner | tee "$out/tests.txt"

(timeout 240 adb shell am instrument -w -e wait true -e class app.bloodbrowser.AppTest#e1_agentAccess app.bloodbrowser.test/androidx.test.runner.AndroidJUnitRunner > "$out/agent-test.txt") &
for _ in $(seq 60); do
  token=$(adb logcat -d -s BloodAgent:I | sed -n 's/.*BloodAgent: //p' | tail -1)
  [ -n "$token" ] && break
  sleep 2
done
adb forward tcp:9222 tcp:9222
adb forward tcp:9223 tcp:9223
(cd android/agent && npm install --no-audit --no-fund >/dev/null && timeout 90 node check.mjs "$token" "$PWD/../../$out") 2>&1 | tee "$out/agent.txt"
agent=${PIPESTATUS[0]}
adb shell run-as app.bloodbrowser touch files/shots/done
wait
cat "$out/agent-test.txt"

adb exec-out run-as app.bloodbrowser tar -cf - -C files shots | tar -xf - -C "$out"
rm -f "$out/shots/done"
adb logcat -d > "$out/logcat.txt"
for f in browser/engine.log agent.log; do adb shell run-as app.bloodbrowser cat "files/$f" > "$out/$(basename "$f")" 2>/dev/null; done
# What the app and its engines said, short enough to read in the run's own log.
grep -E 'BloodTest|FATAL EXCEPTION|AndroidRuntime' "$out/logcat.txt" | grep -v 'avc:' | cut -c1-400 | head -80
grep -E ' (E|W) .*(Blood|chromium|cr_)' "$out/logcat.txt" | grep -v 'avc:' | cut -c1-300 | tail -40
for f in engine.log agent.log; do echo "== $f"; tail -25 "$out/$f" | cut -c1-300; done
grep -E 'app\.bloodbrowser|BloodTest|Blood|AndroidRuntime|chromium|cr_' "$out/logcat.txt" | grep -v 'avc:' | tail -6000 > "$out/log.txt"
rm -f "$out/logcat.txt"
# The APK that people download is built and signed elsewhere, so the tests above can't drive it.
# It is put on the device as a person would, given a page to open, and looked at from outside.
release=0
if [ -f "$apk/release.apk" ]; then
  adb uninstall app.bloodbrowser.test >/dev/null
  adb uninstall app.bloodbrowser >/dev/null
  adb install "$apk/release.apk" || release=1
  adb logcat -c
  adb shell am start -W -n app.bloodbrowser/.MainActivity -a android.intent.action.VIEW -d https://example.com/ | tail -3
  sleep 25
  adb exec-out screencap -p > "$out/shots/release-page.png"
  adb exec-out uiautomator dump /dev/tty > "$out/release-window.xml"
  # The menu's heading is the page's title, which only a page that loaded has.
  at=$(python3 -c "
import re, sys
m = re.search(r'content-desc=\"Menu\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"', open(sys.argv[1], errors='replace').read())
print((int(m[1]) + int(m[3])) // 2, (int(m[2]) + int(m[4])) // 2) if m else print('')" "$out/release-window.xml")
  [ -n "$at" ] && adb shell input tap $at
  sleep 3
  adb exec-out screencap -p > "$out/shots/release-menu.png"
  adb exec-out uiautomator dump /dev/tty > "$out/release-menu.xml"
  adb logcat -d > "$out/release-logcat.txt"
  echo "release apk: engine processes $(adb shell ps -A | grep -c blood), menu at '$at', title $(grep -o 'text="Example Domain"' "$out/release-menu.xml" | head -1)"
  grep -q 'text="Example Domain"' "$out/release-menu.xml" || release=1
  if grep -q 'FATAL EXCEPTION' "$out/release-logcat.txt"; then
    grep 'FATAL EXCEPTION' -A12 "$out/release-logcat.txt" | cut -c1-300
    release=1
  fi
  grep -E 'app\.bloodbrowser|Blood' "$out/release-logcat.txt" | grep -v 'avc:' | tail -300 > "$out/release-log.txt"
  rm -f "$out/release-logcat.txt"
  echo "release apk: $([ $release = 0 ] && echo works || echo FAILED)"
fi
grep -q '^OK' "$out/tests.txt" && grep -q '^OK' "$out/agent-test.txt" && [ "$agent" = 0 ] && [ "$release" = 0 ]
