#!/usr/bin/env bash
set -euo pipefail
report="${1:?Specify Android result path}"
sha256sum app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk > "$(dirname "$report")/phone-apk-identities.sha256"
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
cases="$(python3 scripts/plan_v_phone_instrumentation.py --list)"
adb shell am instrument -w -r -e class "$cases" app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner | tee "$report"
python3 scripts/plan_v_phone_instrumentation.py --verify "$report"
