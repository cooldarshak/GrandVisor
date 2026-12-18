#!/usr/bin/env bash
set -euo pipefail
n="${1:?feeds}"
[[ "$n" =~ ^[1-8]$ ]]
device="${2:-phone}"
[[ "$device" == phone || "$device" == tv ]]
if [[ "$device" == tv ]]; then
  adb shell pm list features | tr -d '\r' | grep -Fx feature:android.software.leanback
fi
out="${RUNNER_TEMP:?}/plan-j-playback"
mkdir -p "$out"
apk=app/build/outputs/apk/debug/app-debug.apk
tests=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
sha256sum "$apk" "$tests" > "$out/apk-identities.sha256"
timeout 120s adb wait-for-device
timeout 120s adb install -r "$apk"
timeout 120s adb install -r "$tests"
adb logcat -c
# Stream only the proof tag while the matrix is executing, rather than rely
# on the finite device logcat ring retaining the first feed/profile rows.
adb logcat -v threadtime -s PitwallPlanJ:I > "$out/plan-j-playback.log" &
logpid=$!
trap 'kill "$logpid" 2>/dev/null || true; wait "$logpid" 2>/dev/null || true' EXIT
set +e
timeout --kill-after=15s 1500s adb shell am instrument -w -r -e class app.grandvisor.PlanJPlaybackMatrixAndroidTest -e planJFeeds "$n" -e planJDevice "$device" -e pitwallClearEmulatorCodecProof true app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner > "$out/instrumentation.txt" 2>&1
rc=$?
set -e
sleep 1
kill "$logpid" 2>/dev/null || true
wait "$logpid" 2>/dev/null || true
trap - EXIT
cat "$out/instrumentation.txt"
# Always retain renderer failure stacks and the final main-thread state, even
# when instrumentation stops before its first case ledger is emitted.
adb logcat -d -v threadtime -s PitwallOverlayPerf:W AndroidRuntime:E > "$out/renderer-errors.log" || true
test "$rc" = 0
python3 -c 'import sys;sys.path.insert(0,"scripts");from plan_j_release_gate import verify_plan_j_playback;from pathlib import Path;verify_plan_j_playback(Path(sys.argv[1]).read_text(errors="replace"))' "$out/instrumentation.txt"
python3 scripts/plan_j_playback_coverage.py "$n" "$out/plan-j-playback.log" "$out/coverage.json" "$device"
# A1 full-fixture gate on both device classes, separate from the existing
# profile matrix/footer and the short phone-candidate build.
if [[ ( "$device" == phone && "$n" == 5 ) || ( "$device" == tv && "$n" == 4 ) ]]; then
  set +e
  timeout --kill-after=15s 180s adb shell am instrument -w -r \
    -e class app.grandvisor.A1ComposedRelayoutAndroidTest#fiveToOneKeepsMapAndTowerAndRestoresCorrectDirectPicture \
    -e pitwallClearEmulatorCodecProof true app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner \
    > "$out/a1-composed-relayout.txt" 2>&1
  a1_rc=$?
  set -e
  cat "$out/a1-composed-relayout.txt"
  # Only this offline synthetic fixture writes this diagnostic image.
  if adb shell run-as app.grandvisor test -s cache/a1-relayout-last.png; then
    adb exec-out run-as app.grandvisor cat cache/a1-relayout-last.png > "$out/a1-relayout-last.png" || true
  fi
  adb logcat -d -v threadtime -s TestRunner:I PitwallPlayback:I PitwallLayout:I AndroidRuntime:E > "$out/a1-relayout-logcat.txt" || true
  test "$a1_rc" = 0
  python3 -c 'import sys;sys.path.insert(0,"scripts");from plan_j_release_gate import verify_a1_relayout;from pathlib import Path;verify_a1_relayout(Path(sys.argv[1]).read_text(errors="replace"))' "$out/a1-composed-relayout.txt"
fi
