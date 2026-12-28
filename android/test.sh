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
grep -q '^OK' "$out/tests.txt" && grep -q '^OK' "$out/agent-test.txt" && [ "$agent" = 0 ]
