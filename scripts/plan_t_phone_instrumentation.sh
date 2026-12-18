#!/usr/bin/env bash
set -euo pipefail
report="${1:?Specify the Android result path}"
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
cases="app.grandvisor.SingleFeedRelayoutAndroidTest"
cases+=",app.grandvisor.tiled.ArchiveStartupPlaybackAndroidTest#visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder"
cases+=",app.grandvisor.scene.BakedCastCaptureAndroidTest#productionViewerLayersReuseMatchesFreshClearCapture"
adb shell am instrument -w -r -e class "$cases" app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner | tee "$report"
grep -Eq '^OK \(4 tests\)[[:space:]]*$' "$report"
