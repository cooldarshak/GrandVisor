#!/usr/bin/env bash
set -euo pipefail
adb install -r experiments/a7/build/outputs/apk/debug/*-debug.apk
# Allow boot-time user, locale and display setup to settle on API 31.
sleep 15
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
adb shell am start -W -n app.grandvisor.a7/.Screen --es order "$ORDER"
for (( i=0; i<420; i++ )); do
    adb logcat -d -v brief A7:I AndroidRuntime:E '*:S' > a7.log
    if grep -qE 'FINISHED|FATAL EXCEPTION' a7.log; then break; fi
    sleep 2
done
cat a7.log
grep -q 'FINISHED' a7.log
if grep -q "FAIL " a7.log; then exit 1; fi
test "$(grep -c 'ROW arm=' a7.log)" -eq 120
test "$(grep -c 'BEGIN arm=' a7.log)" -eq 15
test "$(grep -c 'END arm=' a7.log)" -eq 15
