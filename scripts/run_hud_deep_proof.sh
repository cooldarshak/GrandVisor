#!/usr/bin/env bash
set -euo pipefail
out="${RUNNER_TEMP:?}/hud-deep"
mkdir -p "$out"
adb_bounded() { timeout --kill-after=5s 30s adb "$@"; }
timeout --kill-after=5s 120s adb wait-for-device
adb_bounded logcat -G 16M >/dev/null 2>&1 || true
ready=0
for i in $(seq 1 15); do
  if [[ "$(timeout --kill-after=2s 5s adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]] && timeout --kill-after=2s 5s adb shell pm path android >/dev/null; then ready=1; break; fi
  sleep 2
done
[[ "$ready" == 1 ]] || { echo "Android guest unavailable"; exit 1; }
sdk="$(adb_bounded shell getprop ro.build.version.sdk | tr -d '\r')"
abi="$(adb_bounded shell getprop ro.product.cpu.abi | tr -d '\r')"
cpu="$(adb_bounded shell cat /sys/devices/system/cpu/online | tr -d '\r')"
mem="$(adb_bounded shell cat /proc/meminfo | awk '/^MemTotal:/ {print $2; exit}' | tr -d '\r')"
printf '%s|%s|%s|%s|%s\n' "${HUD_PROFILE:?}" "$sdk" "$abi" "$cpu" "$mem" > "$out/pitwall-guest-identity.txt"
timeout --kill-after=5s 120s adb install -r app/build/outputs/apk/debug/app-debug.apk
timeout --kill-after=5s 120s adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
blocks="${HUD_BLOCKS:?missing sealed HUD block selection}"
case "${HUD_KIND:?}:$blocks" in
  "repeat:1 2 3 4 5 6"|"thermal:1"|"thermal:2"|"endurance:0") ;;
  *) echo "Invalid HUD block selection: $HUD_KIND:$blocks"; exit 1 ;;
esac
for block in $blocks; do
  echo "HUD START profile=$HUD_PROFILE kind=$HUD_KIND block=$block $(date -u +%FT%TZ)"
  adb_bounded shell am force-stop app.grandvisor
  adb_bounded logcat -c
  adb logcat -v brief -s PitwallOverlayTrial:I '*:S' > "$out/block-$block.log" 2>&1 &
  logger=$!
  trap 'kill "$logger" 2>/dev/null || true; wait "$logger" 2>/dev/null || true' EXIT
  limit=300
  if [[ "$HUD_KIND" == thermal ]]; then limit=1500; elif [[ "$HUD_KIND" == endurance ]]; then limit=1200; fi
  rc=0
  timeout --signal=TERM --kill-after=15s "${limit}s" adb shell am instrument -w -e class app.grandvisor.OverlayProductionComparisonAndroidTest \
    -e overlayScope "$HUD_SCOPE" -e overlayProof "$HUD_FAMILY" -e overlayRunKind "$HUD_KIND" \
    -e overlayCandidate "$HUD_CHOSEN" -e overlayBlock "$block" \
    app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner > "$out/block-$block.txt" 2>&1 || rc=$?
  kill "$logger" 2>/dev/null || true
  wait "$logger" 2>/dev/null || true
  trap - EXIT
  cat "$out/block-$block.txt"
  [[ "$rc" == 0 ]]
  [[ "$(tr -d '\r' < "$out/block-$block.txt" | grep -Fxc 'OK (1 test)' || true)" == 1 ]]
  ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed' "$out/block-$block.txt"
  echo "HUD END profile=$HUD_PROFILE kind=$HUD_KIND block=$block $(date -u +%FT%TZ)"
done
