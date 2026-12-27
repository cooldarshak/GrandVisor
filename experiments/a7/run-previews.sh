#!/usr/bin/env bash
set -euo pipefail
compact=false
switches=false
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
if [[ "${STAGE:-full}" == switches ]]; then
    switches=true
    cells=6
    rows=72
    upgrades=12
fi
adb install -r experiments/a7/build/outputs/apk/debug/*-debug.apk
sleep 15
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c
# Run through the public launcher on both device types. Keep the explicit
# low-RAM override because a 2 GiB emulator does not reliably set isLowRamDevice.
launcher=false
if [[ "$switches" == true && "$PROFILE" != tv31-lowram ]]; then
    launcher=true
    adb shell am start -W -n app.grandvisor.a7/.LabHome
    sleep 2
    adb shell input keyevent KEYCODE_DPAD_CENTER
    sleep 2
    if ! adb shell dumpsys activity activities | grep 'mResumedActivity.*PreviewScreen' >/dev/null; then
        # The first navigation key can be consumed leaving touch mode.
        adb shell input keyevent KEYCODE_DPAD_CENTER
    fi
else
    adb shell am start -W -n app.grandvisor.a7/.PreviewScreen --es profile "$PROFILE" --ez compact "$compact" --ez shortQueue "$short_queue" --ez switches "$switches"
fi
# Stream instead of relying on the device ring buffer for the longer runs.
adb logcat -v brief A7P:I AndroidRuntime:E '*:S' > a7.log &
logger=$!
trap 'kill "$logger" 2>/dev/null || true' EXIT
for ((i=0; i<350; i++)); do
    if grep -qE 'FINISHED|FATAL EXCEPTION' a7.log; then break; fi
    sleep 2
done
kill "$logger" 2>/dev/null || true
trap - EXIT
cat a7.log
grep -q FINISHED a7.log
test "$(grep -c 'BEGIN mode=' a7.log)" -eq "$cells"
test "$(grep -c 'END mode=' a7.log)" -eq "$cells"
if grep -q 'FAIL ' a7.log; then exit 1; fi
test "$(grep -c 'ROW mode=' a7.log)" -eq "$rows"
test "$(grep -c 'UPGRADE mode=' a7.log)" -eq "$upgrades"
if [[ "$switches" == true ]]; then
    test "$(grep -c 'ROW mode=.* queued=' a7.log)" -eq "$rows"
    test "$(grep -c 'POOL mode=moving' a7.log)" -eq "$upgrades"
fi
if [[ "$switches" == true && "${PROFILE:-}" == tv31-standard && -n "${RUNNER_TEMP:-}" ]]; then
    # Optional diagnostic. Keep a failed trace visibly separate from the score.
    timeout 100 bash experiments/a7/profile-switches.sh > profiler.log 2>&1 ||
        echo "::warning::Additional profiler capture failed. See profiler.log."
fi
