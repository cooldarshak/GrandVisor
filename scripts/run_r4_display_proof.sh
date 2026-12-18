#!/usr/bin/env bash
# Run only when physical validation is explicitly authorised.
# Requires the matching debug APK and test APK already installed on the device.
# Select the display mode in device settings beforehand; never force or assume it.
set -euo pipefail
if [[ $# != 6 ]]; then
  echo "Usage: bash $0 <50|60|120 Hz> <25|50 source fps> <MAP|TOWER|BOTH> <candidate> <block 1..6> <output-directory>" >&2
  exit 2
fi
hz=$1; fps=$2; scope=$3; candidate=$4; block=$5; output=$6
[[ "$hz" =~ ^(50|60|120)$ && "$fps" =~ ^(25|50)$ && "$scope" =~ ^(MAP|TOWER|BOTH)$ && "$candidate" =~ ^[0-9]+$ && "$block" =~ ^[1-6]$ ]] || exit 2
mkdir -p "$output"
adb shell getprop ro.build.version.sdk > "$output/api.txt"
adb shell getprop ro.product.cpu.abi > "$output/abi.txt"
adb shell dumpsys display > "$output/display-before.txt"
adb logcat -v threadtime -s PitwallOverlayTrial:I PitwallR4Soak:I '*:S' > "$output/observations.txt" &
logger=$!
trap 'kill "$logger" 2>/dev/null || true; wait "$logger" 2>/dev/null || true' EXIT
adb shell am instrument -w -e class app.grandvisor.OverlayProductionComparisonAndroidTest \
  -e overlayScope "$scope" -e overlayProof "full$fps" -e overlayRunKind repeat \
  -e overlayCandidate "$candidate" -e overlayBlock "$block" -e overlayExpectedHz "$hz" \
  app.grandvisor.test/androidx.test.runner.AndroidJUnitRunner | tee "$output/instrumentation.txt"
adb shell dumpsys display > "$output/display-after.txt"
tr -d '\r' < "$output/instrumentation.txt" | grep -Fxq 'OK (1 test)'
echo 'Instrumentation and observed refresh bounds passed. Physical scanout, protected playback and visual acceptance still require separate evidence.'
