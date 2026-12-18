#!/system/bin/sh
# On a physical Android shell (aShell/Bugjaeger). Synthetic assets only.
# Requires the exact signed app + instrumentation APK to be installed already.
# Does NOT install, clear data, change refresh/DRM, or read protected content.
set -eu
[ "$#" -eq 7 ] || { echo "Usage: sh Pitwall-plan-i-clear.sh LABEL QUALITY FPS FEEDS SCOPE VARIANT HZ"; exit 2; }
label=$1; quality=$2; fps=$3; feeds=$4; scope=$5; variant=$6; hz=$7
case "$label:$variant" in *[!a-zA-Z0-9_:-]*|:*|*:) exit 2;; esac
case "$quality" in sd576|hd704|fhd1088) ;; *) exit 2;; esac
case "$fps" in 25|50) ;; *) exit 2;; esac
case "$feeds" in 1|4|8) ;; *) exit 2;; esac
[ "$quality:$feeds" != fhd1088:8 ] || exit 2
case "$scope" in OFF|MAP|TOWER|BOTH) ;; *) exit 2;; esac
case "$hz" in 50|60|120) ;; *) exit 2;; esac
[ "$(getprop ro.kernel.qemu)" != 1 ] || exit 2
case "$(getprop ro.product.cpu.abi)" in arm64*|armeabi*) ;; *) exit 2;; esac
[ "$(getprop ro.build.version.sdk)" -ge 31 ] || exit 2
command -v timeout >/dev/null || { echo "Android timeout command required"; exit 2; }
root="/sdcard/Download/Pitwall/Plan-I/clear-$label"
[ ! -e "$root" ] || { echo "Choose an unused capture label"; exit 2; }
mkdir -p "$root"
snap() {
  suffix=$1
  for pkg in app.grandvisor app.grandvisor.test; do
    paths=$(pm path "$pkg")
    [ "$(printf '%s\n' "$paths" | grep -c '^package:')" -eq 1 ] || exit 2
    path=$(printf '%s\n' "$paths" | sed 's/^package://')
    sha256sum "$path" | cut -d' ' -f1 > "$root/$pkg-$suffix.sha256"
  done
  for prop in ro.build.version.sdk ro.product.cpu.abi ro.product.model ro.build.fingerprint ro.kernel.qemu; do
    getprop "$prop" > "$root/$prop-$suffix.txt"
  done
  dumpsys display > "$root/display-$suffix.txt"
  dumpsys thermalservice > "$root/thermal-$suffix.txt" 2>&1 || true
  dumpsys meminfo app.grandvisor > "$root/meminfo-$suffix.txt" 2>&1 || true
}
snap before
printf 'quality=%s\nfps=%s\nfeeds=%s\nscope=%s\nvariant=%s\nhz=%s\nspeed=1\n' "$quality" "$fps" "$feeds" "$scope" "$variant" "$hz" > "$root/workload.txt"
# Clear synthetic benchmark replaces foreground app playback; user invokes it
# only while normal viewing is stopped. No logcat clearing or account access.
start=$(date '+%m-%d %H:%M:%S.000')
logcat -T "$start" -v threadtime -s PitwallFeedBench:I PitwallOverlayTrial:I GrandVisorSingleDecoder:I PitwallOverlayPerf:I PitwallPlanI:I PitwallHudPresent:I AndroidRuntime:E '*:S' > "$root/b0-$variant.log" &
logger=$!
trap 'kill "$logger" 2>/dev/null || true' EXIT HUP INT TERM
rc=0
timeout 240 am instrument -w -e class 'app.grandvisor.OverlayProductionComparisonAndroidTest#pairedProductionMapAndTowerTrialsWithClearVideo' \
  -e overlayScope "$scope" -e overlayProof "feeds$fps" -e overlayRunKind screen \
  -e feedCount "$feeds" -e feedQuality "$quality" -e feedCase "$variant" \
  -e planIHudMetrics true -e planIShortProtocol true -e planIIndependentBlock 0 -e overlayExpectedHz "$hz" \
  app.grandvisor.test/app.grandvisor.tiled.MinifiedNativeProofRunner > "$root/b0-$variant.txt" 2>&1 || rc=$?
sleep 1
kill "$logger" 2>/dev/null || true
wait "$logger" 2>/dev/null || true
trap - EXIT HUP INT TERM
printf '%s\n' "$rc" > "$root/instrumentation-exit.txt"
snap after
(cd "$root" && sha256sum ./* > /data/local/tmp/pitwall-plan-i-$$.sha256)
mv /data/local/tmp/pitwall-plan-i-$$.sha256 "$root/files.sha256"
echo "Capture: $root (clear fixture only; requires host revalidation)"
[ "$rc" -eq 0 ]
