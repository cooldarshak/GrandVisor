#!/usr/bin/env bash
set -euo pipefail
compact=false
short_queue=false
cells=6
rows=81
upgrades=8
if [[ "${STAGE:-full}" == compact || "${STAGE:-full}" == short ]]; then
    if [[ "$STAGE" == short ]]; then short_queue=true; fi
    compact=true
    cells=3
    rows=118
    upgrades=0
fi
adb install -r experiments/a7/build/outputs/apk/debug/*-debug.apk
sleep 15
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
adb shell am start -W -n app.grandvisor.a7/.PreviewScreen --es profile "$PROFILE" --ez compact "$compact" --ez shortQueue "$short_queue"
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
test "$(grep -c 'BEGIN mode=' a7.log)" -eq "$cells"
test "$(grep -c 'END mode=' a7.log)" -eq "$cells"
if grep -q 'FAIL ' a7.log; then exit 1; fi
test "$(grep -c 'ROW mode=' a7.log)" -eq "$rows"
test "$(grep -c 'UPGRADE mode=' a7.log)" -eq "$upgrades"
