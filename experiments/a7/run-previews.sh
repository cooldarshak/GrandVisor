#!/usr/bin/env bash
set -euo pipefail
adb install -r experiments/a7/build/outputs/apk/debug/*-debug.apk
sleep 15
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
adb shell am start -W -n app.grandvisor.a7/.PreviewScreen --es profile "$PROFILE"
# Stream instead of relying on the device ring buffer for the longer runs.
adb logcat -v brief A7P:I AndroidRuntime:E '*:S' > a7.log &
logger=$!
trap 'kill "$logger" 2>/dev/null || true' EXIT
for ((i=0; i<260; i++)); do
    if grep -qE 'FINISHED|FATAL EXCEPTION' a7.log; then break; fi
    sleep 2
done
cat a7.log
grep -q FINISHED a7.log
test "$(grep -c 'BEGIN mode=' a7.log)" -eq 5
test "$(grep -c 'END mode=' a7.log)" -eq 5
if grep -q 'FAIL ' a7.log; then exit 1; fi
test "$(grep -c 'ROW mode=' a7.log)" -eq 59
test "$(grep -c 'UPGRADE mode=' a7.log)" -eq 8
