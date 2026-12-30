#!/usr/bin/env bash
# Mandatory Android RenderNode and independent SurfaceView instrumentation.
# Never classify a failed test assertion as an emulator-startup retry.
set -euo pipefail

mode="${1:-full}"
case "$mode" in a4|full|tls-only|integration|smoke25|smoke25-both|smoke25-map|smoke25-tower-off|cadence50-release|long50|history-cadence|history50|cadence50|hud50|surface50|hud-map50|hud-tower50|hud-combined50|hud-map25|hud-tower25|hud-combined25|raw50|raw25|minified|full25-both|full25-map|full25-tower|full25-off|full50-both|full50-map|full50-tower|full50-off|route-soak|route-smoke) ;; *) echo "Unknown instrumentation mode: $mode" >&2; exit 2;; esac
report="${RUNNER_TEMP:?}/pitwall-rendernode-instrumentation.txt"
: > "$report"
if [[ -n "${PITWALL_GATE_LEDGER:-}" ]]; then : > "$PITWALL_GATE_LEDGER"; fi
apk="app/build/outputs/apk/debug/app-debug.apk"
tests="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
test -s "$apk"
test -s "$tests"
if [[ -n "${PITWALL_GATE_LEDGER:-}" ]]; then
  mkdir -p "$RUNNER_TEMP/pitwall-gate-reports"
  { printf "%s debug\n" "$(sha256sum "$apk" | cut -d" " -f1)"; printf "%s tests\n" "$(sha256sum "$tests" | cut -d" " -f1)";
    if [[ "${PITWALL_MINIFIED_NATIVE_PROOF:-0}" == 1 ]]; then
      benchmark="app/build/outputs/apk/benchmark/app-benchmark.apk"; test -s "$benchmark"
      printf "%s benchmark\n" "$(sha256sum "$benchmark" | cut -d" " -f1)"
    fi
  } > "$RUNNER_TEMP/pitwall-apk-identities.txt"
fi
timeout --kill-after=15s 120s adb wait-for-device
timing_report="${RUNNER_TEMP:?}/pitwall-gate-timings.tsv"
printf 'class\tscope\tproof\tseconds\tstatus\n' > "$timing_report"

# Collect independent test failures, but keep installation/boot prerequisites fatal.
# Every gate is mandatory; no failed assertion is converted to a passing build.
failed_gates=()
active_loggers=()
stop_active_loggers() {
  local pid
  for pid in "${active_loggers[@]}"; do kill "$pid" 2>/dev/null || true; done
  for pid in "${active_loggers[@]}"; do wait "$pid" 2>/dev/null || true; done
  active_loggers=()
}
trap stop_active_loggers EXIT
trap 'exit 130' INT TERM
finish_gates() {
  if (( ${#failed_gates[@]} > 0 )); then
    printf 'Mandatory instrumentation failed: %s\n' "${failed_gates[@]}" >&2
    return 1
  fi
}

# sys.boot_completed can become 1 before system_server's activity/package
# binders have stabilized. The Build 686 runner hit DeadObjectException
# immediately after an otherwise successful emulator boot. Require
# consecutive healthy activity and package-manager service probes.
services_verified=0
android_services_healthy() {
  [[ "$(timeout 10s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" == "1" ]] &&
    timeout 10s adb shell am get-current-user >/dev/null 2>&1 &&
    timeout 10s adb shell pm path android >/dev/null 2>&1
}
wait_for_android_services() {
  local attempt healthy=0
  # Recheck both services before every invocation; only repeat the full
  # three-sample boot guard when starting or recovering from a failed probe.
  if [[ "$services_verified" == 1 ]] && android_services_healthy; then return 0; fi
  services_verified=0
  for attempt in $(seq 1 45); do
    if android_services_healthy; then
      healthy=$((healthy + 1))
      if [[ "$healthy" -ge 3 ]]; then
        echo "Android services stable after $attempt checks."
        services_verified=1
        return 0
      fi
    else
      healthy=0
    fi
    sleep 2
  done
  echo "Android activity/package services did not become stable." >&2
  return 1
}

# Only an Android binder dying *before instrumentation reports any test*
# permits a single retry. Assertion failures, timeouts after tests start,
# missing footers and real crashes remain hard CI failures.
run_required_instrumentation() {
  local class_name="$1"
  local expected_footer="$2"
  local output="$3"
  local -a extra=()
  local runner=app.grandvisor.tiled.MinifiedNativeProofRunner
  local named_gate=false
  if [[ "$class_name" == app.grandvisor.tiled.AvcTemporalDecoderAndroidTest ||
        "$class_name" == app.grandvisor.tiled.AvcPhasedTransportAndroidTest ||
        "$class_name" == app.grandvisor.CampaignButtonsAndroidTest ]]; then
    named_gate=true
    extra+=(-r)
  fi
  if [[ $# -ge 4 ]]; then extra+=(-e overlayScope "$4"); fi
  if [[ $# -ge 5 ]]; then extra+=(-e overlayProof "$5"); fi
  if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]; then
    extra+=(-e pitwallClearEmulatorCodecProof true)
  fi
  if [[ "$class_name" == *R4RouteOwnershipSoakAndroidTest && "$mode" == route-smoke ]]; then extra+=(-e routeSoakSeconds 60); fi
  if [[ "$mode" == cadence50-release && "${5:-}" == cadence50 ]]; then extra+=(-e planJReleaseCadence true); fi
  local attempt rc diagnostic limit=300 gate_started=$SECONDS
  case "$class_name" in
    *OverlayProductionComparisonAndroidTest) limit=1200; if [[ "${5:-}" == full25 || "${5:-}" == full50 ]]; then limit=1800; fi ;;
    *PlanJProductionAndroidTest) limit=900 ;;
    *ArchiveStartupPlaybackAndroidTest) limit=900 ;;
    *SurfaceDecoderSceneInstrumentationTest) limit=600 ;;
    *MinifiedNativeRuntimeAndroidTest) limit=180 ;;
    *R4RouteOwnershipSoakAndroidTest) limit=1800; if [[ "$mode" == route-smoke ]]; then limit=480; fi ;;
  esac
  for attempt in 1 2; do
    wait_for_android_services || return 1
    echo "START instrumentation $class_name scope=${4:-} proof=${5:-} timeout=${limit}s attempt=$attempt"
    if [[ "$class_name" == *HudPanelParityAndroidTest ]]; then
      adb logcat -c || return 1
    fi
    rc=0
    timeout --signal=TERM --kill-after=15s "${limit}s" adb shell am instrument -w \
        -e class "$class_name" "${extra[@]}" \
        "app.grandvisor.test/$runner" \
        > "$output" 2>&1 || rc=$?
    if [[ "$class_name" == app.grandvisor.tiled.AvcTemporalDecoderAndroidTest ]]; then
      timeout 10s adb logcat -d -s GrandVisorAvcFixture:I '*:S' || true
    fi
    if [[ "$class_name" == app.grandvisor.scene.PickerPredecodeBenchmarkAndroidTest ]]; then
      timeout 10s adb logcat -d -s GrandVisorPickerBench:I '*:S' || true
    fi
    if [[ "$rc" == 0 ]]; then
      # A pipeline waits for both children. Process substitution here left a
      # tr child per case behind when the container init did not reap exits.
      if [[ "$(tr -d '\r' < "$output" | grep -Fxc "$expected_footer" || true)" == 1 ]] &&
         ! grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed' "$output"; then
        if [[ "$named_gate" == true ]]; then
          python3 - "$class_name" "$output" <<'PY' || return 1
from pathlib import Path
import re
import sys
from scripts.plan_v_phone_instrumentation import verify

name, output = sys.argv[1:]
source = Path("app/src/androidTest/java", *name.split(".")).with_suffix(".kt")
methods = re.findall(r"^\s*@Test\s+fun\s+(\w+)\(", source.read_text(), re.M)
required = {
    "app.grandvisor.tiled.AvcTemporalDecoderAndroidTest": {
        "moves1080pBetweenCamerasInMixedWideHeaderGroupsOnOneDecoder",
        "cancelledPresentationJoinsCodecProducerBeforeExtractorTeardown",
        "maplessTransportPlaylistsFeedOneDecoderAcrossSegmentBoundaries",
        "staggeredTransportGroupsKeepOriginalTimestampsOnOneDecoder",
    },
    "app.grandvisor.tiled.AvcPhasedTransportAndroidTest": {
        "keepsStaggeredPicturesAndRetiresOnlyAfterTheNextOriginalIdr",
    },
    "app.grandvisor.CampaignButtonsAndroidTest": {"fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback"},
}[name]
if not required.issubset(methods):
    raise ValueError("Missing required instrumentation case in " + name)
verify(Path(output).read_text(), [name + "#" + method for method in methods])
PY
        fi
        if [[ "$class_name" == *HudPanelParityAndroidTest ]]; then
          timeout 15s adb logcat -d -s PitwallPlanI:I '*:S' >> "$output" || return 1
          python3 "$(dirname "${BASH_SOURCE[0]}")/plan_i_functional.py" oracle "$output" || return 1
        fi
        cat "$output"
        if [[ -n "${PITWALL_GATE_LEDGER:-}" ]]; then
          cp "$output" "$RUNNER_TEMP/pitwall-gate-reports/${class_name##*.}-${4:-none}-${5:-none}.txt" || return 1
          printf '%s|%s|%s|%s\n' "${class_name##*.}" "${4:-}" "${5:-}" "$expected_footer" >> "$PITWALL_GATE_LEDGER"
        fi
        printf '%s\t%s\t%s\t%s\tPASS\n' "$class_name" "${4:-}" "${5:-}" "$((SECONDS-gate_started))" >> "$timing_report"
        return 0
      fi
    fi
    cat "$output"
    if [[ "$rc" == 124 || "$rc" == 137 ]]; then
      echo "INSTRUMENTATION_TIMEOUT $class_name after ${limit}s; hard failure, no retry" | tee -a "$output" >&2
      diagnostic="${RUNNER_TEMP:?}/pitwall-gate-timeout-${class_name##*.}-${4:-none}-${5:-none}.txt"
      {
        timeout 15s adb shell dumpsys activity || true
        timeout 15s adb shell pm list instrumentation || true
        timeout 15s adb logcat -d -s PitwallMinifiedProof:I PitwallHudSwappy:I AndroidRuntime:E TestRunner:I ActivityManager:I '*:S' || true
        timeout 15s adb shell ps -A || true
        timeout 15s adb logcat -d -t 1000 || true
      } > "$diagnostic" 2>&1
      timeout 15s adb shell am force-stop app.grandvisor.test || true
      timeout 15s adb shell am force-stop app.grandvisor || true
      services_verified=0
      printf '%s\t%s\t%s\t%s\tTIMEOUT\n' "$class_name" "${4:-}" "${5:-}" "$((SECONDS-gate_started))" >> "$timing_report"
      return 1
    fi
    if [[ "$attempt" == "1" ]] &&
       grep -Eq 'DeadObjectException|DeadSystemException|Can.t find service: activity' "$output" &&
       ! grep -q '^INSTRUMENTATION_STATUS_CODE:' "$output"; then
      echo "Activity service died before test startup; retrying once after rechecking boot."
      services_verified=0
      sleep 3
      continue
    fi
    diagnostic="$RUNNER_TEMP/pitwall-gate-failure-${class_name##*.}-${4:-none}-${5:-none}.txt"
    {
      timeout 15s adb logcat -b crash -d -v threadtime || true
      timeout 15s adb logcat -d -t 1500 -v threadtime || true
      timeout 15s adb shell dumpsys activity exit-info app.grandvisor || true
      timeout 15s adb shell dumpsys activity exit-info app.grandvisor.test || true
      timeout 15s adb shell dumpsys meminfo app.grandvisor || true
    } > "$diagnostic" 2>&1
    printf '%s\t%s\t%s\t%s\tFAIL\n' "$class_name" "${4:-}" "${5:-}" "$((SECONDS-gate_started))" >> "$timing_report"
    echo "Mandatory instrumentation $class_name did not pass." >&2
    return 1
  done
  return 1
}

run_tls_gate() {
  local sdk tls_report
  sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  [[ "$sdk" =~ ^[0-9]+$ ]]
  tls_report="${RUNNER_TEMP:?}/pitwall-tls-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.cast.local.PitwallTlsAndroidTest \
    'OK (2 tests)' "$tls_report"; then
    adb logcat -d -s PitwallTls:I '*:S' >> "$tls_report" || true
    failed_gates+=("PitwallTlsAndroidTest")
  fi
  cat "$tls_report" >> "$report"
}

run_g0_gate() {
  local sdk g0_report
  sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  [[ "$sdk" =~ ^[0-9]+$ ]]
  g0_report="${RUNNER_TEMP:?}/pitwall-g0-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.tiled.ArchitectureG0AndroidTest \
    'OK (4 tests)' "$g0_report"; then
    adb logcat -d -s PitwallG0:I '*:S' >> "$g0_report" || true
    failed_gates+=("ArchitectureG0AndroidTest")
  fi
  adb logcat -d -s PitwallG0:I '*:S' >> "$g0_report"
  cat "$g0_report"
  local ga_report
  ga_report="${RUNNER_TEMP:?}/pitwall-ga-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.tiled.ArchitectureGAAndroidTest \
    'OK (2 tests)' "$ga_report"; then
    adb logcat -d -s PitwallGA:I '*:S' >> "$ga_report" || true
    failed_gates+=("ArchitectureGAAndroidTest")
  fi
  adb logcat -d -s PitwallGA:I '*:S' >> "$ga_report"
  cat "$ga_report" >> "$report"
  cat "$ga_report"
  local gb_report="${RUNNER_TEMP:?}/pitwall-gb-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.tiled.ArchitectureGBAndroidTest \
    'OK (15 tests)' "$gb_report"; then
    adb logcat -d -s PitwallGB:I '*:S' >> "$gb_report" || true
    failed_gates+=("ArchitectureGBAndroidTest")
  fi
  adb logcat -d -s PitwallGB:I '*:S' >> "$gb_report"
  cat "$gb_report" >> "$report"
  cat "$gb_report"
  local v_timing_report="${RUNNER_TEMP:?}/pitwall-v-timing-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.tiled.NativePlanVTimingAndroidTest \
    'OK (4 tests)' "$v_timing_report"; then
    failed_gates+=("NativePlanVTimingAndroidTest")
  fi
  cat "$v_timing_report" >> "$report"
  cat "$v_timing_report"
  local v_digest_report="${RUNNER_TEMP:?}/pitwall-v-prefix-digest-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.tiled.NativePlanVPrefixDigestAndroidTest \
    'OK (1 test)' "$v_digest_report"; then
    failed_gates+=("NativePlanVPrefixDigestAndroidTest")
  fi
  cat "$v_digest_report" >> "$report"
  cat "$v_digest_report"
  local a2_abi_report="${RUNNER_TEMP:?}/pitwall-a2-shadow-abi-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.PlanA2NativeSessionShadowAndroidTest \
    'OK (8 tests)' "$a2_abi_report"; then
    failed_gates+=("PlanA2NativeSessionShadowAndroidTest")
  fi
  cat "$a2_abi_report" >> "$report"
  local a2_shadow_report="${RUNNER_TEMP:?}/pitwall-a2-shadow-observer-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.PlanA2SelectionShadowObserverAndroidTest \
    'OK (4 tests)' "$a2_shadow_report"; then
    failed_gates+=("PlanA2SelectionShadowObserverAndroidTest")
  fi
  cat "$a2_shadow_report" >> "$report"
}

wait_for_android_services
# Longer proof runs must retain start and terminal samples even if system logging is noisy.
adb logcat -G 16M >/dev/null 2>&1 || echo "Log buffer resize unavailable; raw proof inventory still required."
# Record actual guest resources, not just the requested AVD configuration.
# This is a constrained x86 Android TV functional/stress proxy, NOT TCL GPU/codec proof.
if [[ "${PITWALL_TEST_PROFILE:-}" == tv31-* ]]; then
  profile_report="${RUNNER_TEMP:?}/pitwall-emulator-profile.txt"
  sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  cpu="$(adb shell cat /sys/devices/system/cpu/online | tr -d '\r')"
  mem="$(adb shell cat /proc/meminfo | awk '/^MemTotal:/ {print $2; exit}' | tr -d '\r')"
  features="$(adb shell pm list features | tr -d '\r')"
  {
    echo "PROFILE=$PITWALL_TEST_PROFILE API=$sdk ABI=$abi CPU_ONLINE=$cpu MEMTOTAL_KIB=$mem"
    echo "ACCEL=${RENDERNODE_EMULATOR_ACCEL:-UNKNOWN} GPU=SWIFTSHADER TCL_HARDWARE_PROOF=NO"
    adb shell wm size
    adb shell wm density
    adb shell cat /proc/meminfo
    adb shell getprop ro.build.fingerprint
    echo "$features"
  } | tee "$profile_report"
  [[ "$sdk" == 31 && "$abi" == x86 ]]
  [[ "$cpu" == 0-1 || "$cpu" == 0,1 ]]
  [[ "$mem" =~ ^[0-9]+$ ]]
  case "$PITWALL_TEST_PROFILE" in
    tv31-lowram) (( mem >= 1000000 && mem <= 2200000 )) ;;
    tv31-standard) (( mem > 2200000 )) ;;
    *) exit 1 ;;
  esac
  grep -Fxq 'feature:android.software.leanback' <<< "$features"
fi
if [[ -n "${PITWALL_GATE_LEDGER:-}" ]]; then
  sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  cpu="$(adb shell cat /sys/devices/system/cpu/online | tr -d '\r')"
  mem="$(adb shell cat /proc/meminfo | awk '/^MemTotal:/ {print $2; exit}' | tr -d '\r')"
  printf '%s|%s|%s|%s|%s\n' "${PITWALL_TEST_PROFILE:?}" "$sdk" "$abi" "$cpu" "$mem" > "${RUNNER_TEMP:?}/pitwall-guest-identity.txt"
fi
baseline_package=""
if [[ -n "${PITWALL_G0_BASELINE_APK:-}" ]]; then
  sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  aapt="$sdk/build-tools/36.0.0/aapt"
  baseline_package="$("$aapt" dump badging "$PITWALL_G0_BASELINE_APK" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
  candidate_package="$("$aapt" dump badging "$apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
  [[ "$candidate_package" == app.grandvisor ]]
  [[ "$baseline_package" == app.grandvisor || "$baseline_package" == app.legacyviewer_custom || "$baseline_package" == app.pitlane_custom ]]
  # A new-package qualification requires an actually fresh target install.
  if [[ "$baseline_package" != "$candidate_package" ]]; then
    [[ -z "$(adb shell pm path "$candidate_package" | tr -d '\r')" ]]
  fi
  timeout --kill-after=15s 120s adb install -r "$PITWALL_G0_BASELINE_APK"
  adb shell "run-as $baseline_package sh -c 'mkdir -p files && printf g0-baseline > files/g0-upgrade-marker'"
fi
timeout --kill-after=15s 120s adb install -r "$apk"
timeout --kill-after=15s 120s adb install -r "$tests"
if [[ -n "$baseline_package" ]]; then
  [[ "$(adb shell run-as "$baseline_package" cat files/g0-upgrade-marker | tr -d '\r')" == "g0-baseline" ]]
  if [[ "$baseline_package" == app.grandvisor ]]; then
    echo "G0 signed upgrade/data retention PASS"
  else
    [[ -n "$(adb shell pm path "$baseline_package" | tr -d '\r')" ]]
    [[ -n "$(adb shell pm path app.grandvisor | tr -d '\r')" ]]
    adb shell run-as app.grandvisor test ! -e files/g0-upgrade-marker
    old_uid="$(adb shell pm list packages -U --user 0 "$baseline_package" | tr -d '\r' | awk -v pkg="package:$baseline_package" '$1 == pkg && $2 ~ /^uid:[0-9]+$/ { sub(/^uid:/, "", $2); print $2 }')"
    new_uid="$(adb shell pm list packages -U --user 0 app.grandvisor | sed -n 's/^package:app\.grandvisor uid:\([0-9][0-9]*\)[[:space:]]*$/\1/p' | tr -d '\r')"
    [[ "$old_uid" =~ ^[0-9]+$ && "$new_uid" =~ ^[0-9]+$ && "$old_uid" != "$new_uid" ]]
    echo "G0 separate install/package data isolation PASS (not an upgrade)"
  fi
  adb shell run-as "$baseline_package" rm files/g0-upgrade-marker
  if [[ "$mode" == full || "$mode" == integration || "$mode" == tls-only ]]; then run_g0_gate; fi
fi

run_overlay_comparison_gate() {
  local sdk overlay_comparison_report
  sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  overlay_comparison_report="${RUNNER_TEMP:?}/pitwall-overlay-comparison-api-$sdk-instrumentation.txt"
  if ! run_required_instrumentation \
    app.grandvisor.OverlaySpriteRendererAndroidTest \
    'OK (21 tests)' "$overlay_comparison_report"; then
    failed_gates+=("OverlaySpriteRendererAndroidTest")
  fi
  cat "$overlay_comparison_report" >> "$report"
}

run_plan_j_production_gate() {
  local output="${RUNNER_TEMP:?}/pitwall-plan-j-production-${PITWALL_TEST_PROFILE:-default}.txt"
  run_required_instrumentation app.grandvisor.PlanJProductionAndroidTest 'OK (7 tests)' "$output" || failed_gates+=("PlanJProductionAndroidTest")
  cat "$output" >> "$report"
}

run_extra_integration_gate() {
  local class_name="$1" count="$2" output
  output="${RUNNER_TEMP:?}/pitwall-extra-${class_name##*.}.txt"
  adb logcat -c
  run_required_instrumentation "$class_name" "$count" "$output" ||
      failed_gates+=("${class_name##*.}")
  case "$class_name" in
    *HevcSingleDecoderInstrumentationTest)
      adb logcat -d -s GrandVisorHevcProof:I '*:S' >> "$output"
      for asset in reassembled.mp4 reassembled_2x2.mp4; do
        pattern="SYNTHETIC_SINGLE_HARDWARE_DECODER_PASS asset=$asset decoder=.*hardwareAccelerated=true hardwareProof=PASS"
        if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]; then
          pattern="$pattern|SYNTHETIC_SINGLE_EMULATOR_DECODER_PASS asset=$asset decoder=.*hardwareAccelerated=false hardwareProof=NOT_TESTED"
        fi
        [[ "$(grep -Ec "$pattern" "$output" || true)" == 1 ]] || failed_gates+=("SingleDecoderEvidence")
      done ;;
    *HevcComposedPlaybackInstrumentationTest)
      adb logcat -d -s GrandVisorHevcMedia3:I '*:S' >> "$output"
      pattern='MEDIA3_COMPOSED_CMAF_PASS decoder=.*hardwareAccelerated=true hardwareProof=PASS'
      if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]; then
        pattern="$pattern|MEDIA3_COMPOSED_CMAF_EMULATOR_PASS decoder=.*hardwareAccelerated=false hardwareProof=NOT_TESTED"
      fi
      grep -Eq "$pattern" "$output" || failed_gates+=("ComposedDecoderEvidence") ;;
    *PickerPredecodeBenchmarkAndroidTest)
      adb logcat -d -s GrandVisorPickerBench:I '*:S' | tee -a "$output"
      grep -q 'PICKER_RESULT ready=\[n=20 .*early=\[n=4 .*decoders=1 releases=0 ' "$output" ||
        failed_gates+=("PickerPredecodeEvidence") ;;
    *ArchiveStartupPlaybackAndroidTest)
      adb logcat -d -s PitwallArchiveProof:I '*:S' >> "$output"
      for marker in ARCHIVE_MATCHED_SUMMARY ARCHIVE_VISIBLE_HANDOFF ARCHIVE_VISIBLE_ROLLBACK ARCHIVE_PROGRESSIVE_DECODE_PARITY; do
        grep -q "$marker" "$output" || failed_gates+=("$marker")
      done ;;
    *TvMultiviewNavigationAndroidTest)
      adb logcat -d -s GrandVisorTvInput:I '*:S' >> "$output"
      grep -q 'WIRELESS_PROGRAMME_OUTPUT_PROOF virtualDisplay=true decoders=1' "$output" ||
        failed_gates+=("WirelessProgrammeOutputEvidence") ;;
    *BakedCastEncodedAvAndroidTest)
      adb logcat -d -s PitwallCastProof:I '*:S' >> "$output"
      grep -q BAKED_REAL_AV_PROOF "$output" || failed_gates+=("BakedCastEncodedAvEvidence") ;;
  esac
  cat "$output" >> "$report"
}

run_tv_multiview_gate() {
  run_extra_integration_gate app.grandvisor.TvMultiviewNavigationAndroidTest 'OK (1 test)'
}

run_candidate_cast_gates() {
  run_extra_integration_gate app.grandvisor.cast.CastLifecycleAndroidTest 'OK (1 test)'
  if [[ "$PITWALL_TEST_PROFILE" == phone31 ]]; then
    run_extra_integration_gate app.grandvisor.scene.BakedCastEncodedAvAndroidTest 'OK (1 test)'
  fi
}

if [[ "$mode" == a4 ]]; then
  # Local synthetic data only. No account, protected streams or signing secrets.
  sha256sum "$apk" "$tests"
  for spec in Media3TimelinePreflightAndroidTest:2 PlanA2NativeSessionShadowAndroidTest:8 \
      PlanA2SelectionShadowObserverAndroidTest:4 OverlayRetainedRenderNodeAndroidTest:2 HudPanelParityAndroidTest:3; do
    name="${spec%:*}"
    count="${spec##*:}"
    expected="OK ($count tests)"
    if [[ "$count" == 1 ]]; then expected="OK (1 test)"; fi
    run_required_instrumentation "app.grandvisor.$name" "$expected" "$RUNNER_TEMP/$name.txt" || failed_gates+=("$name")
  done
  run_extra_integration_gate app.grandvisor.CampaignButtonsAndroidTest 'OK (1 test)'
  run_extra_integration_gate app.grandvisor.tiled.AvcTemporalDecoderAndroidTest 'OK (14 tests)'
  run_extra_integration_gate app.grandvisor.tiled.AvcPhasedTransportAndroidTest 'OK (1 test)'
  run_extra_integration_gate app.grandvisor.tiled.ArchiveSegmentDeliveryAndroidTest 'OK (2 tests)'
  run_extra_integration_gate app.grandvisor.tiled.HevcComposedPlaybackInstrumentationTest 'OK (1 test)'
  run_extra_integration_gate app.grandvisor.tiled.ArchiveStartupPlaybackAndroidTest 'OK (5 tests)'
  run_extra_integration_gate app.grandvisor.SingleFeedRelayoutAndroidTest 'OK (3 tests)'
  run_extra_integration_gate app.grandvisor.scene.FiveSourceSceneRelayoutAndroidTest 'OK (1 test)'
  run_extra_integration_gate app.grandvisor.scene.PickerPredecodeBenchmarkAndroidTest 'OK (1 test)'
  if [[ "${PITWALL_TEST_PROFILE:-}" == tv31-* ]]; then
    run_tv_multiview_gate
  fi
  case "${PITWALL_TEST_PROFILE:-}" in
    phone31|tv31-lowram|tv31-standard) run_candidate_cast_gates ;;
  esac
  finish_gates
  exit 0
fi

if [[ "$mode" == "tls-only" ]]; then
  run_overlay_comparison_gate
  run_plan_j_production_gate
  run_tls_gate
  finish_gates
  exit 0
fi

if [[ "$mode" == full || "$mode" == integration ]]; then
run_required_instrumentation \
  app.grandvisor.OverlayRetainedRenderNodeAndroidTest \
  'OK (2 tests)' "$report" || failed_gates+=("OverlayRetainedRenderNodeAndroidTest")

run_overlay_comparison_gate
run_plan_j_production_gate
fi

# Actual production map/tower Compose tree, native/GL foregrounds and clear
# synthetic two-camera HEVC playback. Relative emulator measurements only.
run_production_scope() {
  local scope="$1" expected="$2"
  shift 2
  local suffix=""
  if [[ "$scope" != "BOTH" ]]; then suffix="-$scope"; fi
  local production_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}$suffix.txt"
  adb logcat -c
  run_required_instrumentation \
    app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$production_report" "$scope" || failed_gates+=("OverlayProductionComparisonAndroidTest-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I PitwallAnr:I GrandVisorSingleDecoder:I MediaCodecVideoRenderer:I ExoPlayerImplInternal:W '*:S' >> "$production_report" || true
  local map_mode
  for map_mode in "$@"; do
    if [[ "$(grep -c "map=$map_mode fixture=22drivers_22rows_clear2tile scope=$scope" "$production_report" || true)" -ne "$expected" ]]; then
      echo "Expected $expected production renderer trials for $scope/$map_mode" >> "$production_report"
      failed_gates+=("OverlayProductionComparisonEvidence-$scope-$map_mode")
    fi
  done
  cat "$production_report" >> "$report"
}
# Separate invocations retain all raw trial rows even on a small logcat ring.
if [[ "$mode" == full || "$mode" == smoke25 || "$mode" == smoke25-both ]]; then
run_production_scope BOTH 6 TRACK EDGE PIT
fi
if [[ "$mode" == full || "$mode" == smoke25 || "$mode" == smoke25-map ]]; then
run_production_scope MAP 6 TRACK EDGE PIT
fi
if [[ "$mode" == full || "$mode" == smoke25 || "$mode" == smoke25-tower-off ]]; then
run_production_scope TOWER 6 TRACK
run_production_scope OFF 2 TRACK
fi

# Separate non-looping 50fps proof; the original 44 smoke trials are untouched.
# Start with OFF and both hybrid directions plus Compose on Track. The
# full50 instrumentation argument enables the complete long matrix separately.
run_long50_scope() {
  local scope="$1" expected="$2"
  local output="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-50FPS-$scope.txt"
  adb logcat -c
  run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$output" "$scope" long50 || failed_gates+=("OverlayProductionLong50-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$output" || true
  if [[ "$(grep -c "fixture=22drivers_22rows_clear_atlas50 scope=$scope" "$output" || true)" -ne "$expected" ]]; then
    failed_gates+=("OverlayProductionLong50Evidence-$scope")
  fi
  cat "$output" >> "$report"
}
if [[ "$mode" == full || "$mode" == long50 ]]; then
run_long50_scope OFF 1
run_long50_scope BOTH 3
run_long50_scope MAP 4
for foreground in FULL STATIC_ONLY DOTS_ONLY RETAINED; do
  if [[ "$(grep -c "scope=MAP .*foreground=$foreground .*proof=long50" "${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-50FPS-MAP.txt" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionTrackForegroundEvidence-$foreground")
  fi
done
run_long50_scope TOWER 2
for offscreen in true false; do
  if [[ "$(grep -c "scope=TOWER .*rowOffscreen=$offscreen .*proof=long50" "${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-50FPS-TOWER.txt" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionTowerOffscreenEvidence-$offscreen")
  fi
done
fi
if [[ "$mode" == full || "$mode" == history-cadence || "$mode" == history50 ]]; then
# Separate source-history proof: actual production samplers, not generated
# draw-time trigonometry or synthetic preformatted tower rows.
history_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-HISTORY50-BOTH.txt"
adb logcat -c
run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
  'OK (1 test)' "$history_report" BOTH history50 || failed_gates+=("OverlayProductionHistory50")
adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I PitwallNativeHotPath:I GrandVisorSingleDecoder:I '*:S' >> "$history_report" || true
for pair in "FULL true" "RETAINED false"; do
  read -r foreground offscreen <<< "$pair"
  if [[ "$(grep -c "scope=BOTH .*foreground=$foreground rowOffscreen=$offscreen .*proof=history50" "$history_report" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionHistory50Evidence-$foreground")
  fi
done
cat "$history_report" >> "$report"
fi
if [[ "$mode" == full || "$mode" == history-cadence || "$mode" == cadence50 || "$mode" == cadence50-release ]]; then
cadence_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-CADENCE50-BOTH.txt"
adb logcat -c
run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
  'OK (1 test)' "$cadence_report" BOTH cadence50 || failed_gates+=("OverlayProductionCadence50")
adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I PitwallNativeHotPath:I GrandVisorSingleDecoder:I '*:S' >> "$cadence_report" || true
for entry in "FULL 15000000 false" "FULL 30000000 false" "FULL 45000000 false" "SAMPLE_ONLY 15000000 false" "FULL 15000000 true"; do
  read -r foreground interval frozen <<< "$entry"
  if [[ "$(grep -c "scope=BOTH .*foreground=$foreground .*intervalNs=$interval frozen=$frozen proof=cadence50" "$cadence_report" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionCadence50Evidence-$foreground-$interval-$frozen")
  fi
done
cat "$cadence_report" >> "$report"
fi

if [[ "$mode" == full || "$mode" == hud50 || "$mode" == hud-map50 || "$mode" == hud-tower50 ]]; then
# Keep paired variants for one panel on the same independent guest.
scopes=(MAP TOWER)
if [[ "$mode" == hud-map50 ]]; then scopes=(MAP); fi
if [[ "$mode" == hud-tower50 ]]; then scopes=(TOWER); fi
for scope in "${scopes[@]}"; do
  atlas_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-ATLAS50-$scope.txt"
  adb logcat -c
  run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$atlas_report" "$scope" atlas50 || failed_gates+=("OverlayProductionAtlas50-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$atlas_report" || true
  max=7
  if [[ "$scope" == TOWER ]]; then max=8; fi
  for ordinal in $(seq 1 "$max"); do
    if [[ "$(grep -c "trial=$ordinal .*scope=$scope .*proof=atlas50 " "$atlas_report" || true)" -ne 1 ]]; then
      failed_gates+=("OverlayProductionAtlas50Evidence-$scope-$ordinal")
    fi
  done
  cat "$atlas_report" >> "$report"
done
fi
if [[ "$mode" == full || "$mode" == hud50 || "$mode" == hud-combined50 ]]; then
coord_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-COORD50-BOTH.txt"
adb logcat -c
run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
  'OK (1 test)' "$coord_report" BOTH coord50 || failed_gates+=("OverlayProductionCoordinator50")
adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$coord_report" || true
for trial in 1 2 3 4; do
  if [[ "$(grep -c "trial=$trial .*scope=BOTH .*proof=coord50 " "$coord_report" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionCoordinator50Evidence-$trial")
  fi
done
cat "$coord_report" >> "$report"
fi
if [[ "$mode" == full || "$mode" == surface50 || "$mode" == hud-combined50 ]]; then
for scope in MAP TOWER BOTH; do
  panel_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-SURFACE50-$scope.txt"
  adb logcat -c
  run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$panel_report" "$scope" surface50 || failed_gates+=("OverlayProductionSurface50-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$panel_report" || true
  max=1
  if [[ "$scope" == BOTH ]]; then max=2; fi
  for strategy in $(seq 0 "$max"); do
    if [[ "$(grep -c "scope=$scope .*proof=surface50 .*panelStrategy=$strategy " "$panel_report" || true)" -ne 1 ]]; then
      failed_gates+=("OverlayProductionSurface50Evidence-$scope-$strategy")
    fi
  done
  cat "$panel_report" >> "$report"
done
fi

if [[ "$mode" == full || "$mode" == hud25 || "$mode" == hud-map25 || "$mode" == hud-tower25 ]]; then
# Keep paired variants for one panel on the same independent guest.
scopes=(MAP TOWER)
if [[ "$mode" == hud-map25 ]]; then scopes=(MAP); fi
if [[ "$mode" == hud-tower25 ]]; then scopes=(TOWER); fi
for scope in "${scopes[@]}"; do
  atlas_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-ATLAS25-$scope.txt"
  adb logcat -c
  run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$atlas_report" "$scope" atlas25 || failed_gates+=("OverlayProductionAtlas25-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$atlas_report" || true
  max=7
  if [[ "$scope" == TOWER ]]; then max=8; fi
  for ordinal in $(seq 1 "$max"); do
    if [[ "$(grep -c "trial=$ordinal .*scope=$scope .*proof=atlas25 " "$atlas_report" || true)" -ne 1 ]]; then
      failed_gates+=("OverlayProductionAtlas25Evidence-$scope-$ordinal")
    fi
  done
  cat "$atlas_report" >> "$report"
done
fi
if [[ "$mode" == full || "$mode" == hud25 || "$mode" == hud-combined25 ]]; then
coord_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-COORD25-BOTH.txt"
adb logcat -c
run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
  'OK (1 test)' "$coord_report" BOTH coord25 || failed_gates+=("OverlayProductionCoordinator25")
adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$coord_report" || true
for trial in 1 2 3 4; do
  if [[ "$(grep -c "trial=$trial .*scope=BOTH .*proof=coord25 " "$coord_report" || true)" -ne 1 ]]; then
    failed_gates+=("OverlayProductionCoordinator25Evidence-$trial")
  fi
done
cat "$coord_report" >> "$report"
fi
if [[ "$mode" == full || "$mode" == surface25 || "$mode" == hud-combined25 ]]; then
for scope in MAP TOWER BOTH; do
  panel_report="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-SURFACE25-$scope.txt"
  adb logcat -c
  run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
    'OK (1 test)' "$panel_report" "$scope" surface25 || failed_gates+=("OverlayProductionSurface25-$scope")
  adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$panel_report" || true
  max=1
  if [[ "$scope" == BOTH ]]; then max=2; fi
  for strategy in $(seq 0 "$max"); do
    if [[ "$(grep -c "scope=$scope .*proof=surface25 .*panelStrategy=$strategy " "$panel_report" || true)" -ne 1 ]]; then
      failed_gates+=("OverlayProductionSurface25Evidence-$scope-$strategy")
    fi
  done
  cat "$panel_report" >> "$report"
done
fi

# Full matched pure and mixed renderer matrix, including all map shapes.
if [[ "$mode" == full || "$mode" == full25-* || "$mode" == full50-* ]]; then
  for family in full25 full50; do
    for scope in BOTH MAP TOWER OFF; do
      if [[ "$mode" != full && "$mode" != "$family-${scope,,}" ]]; then continue; fi
      output="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-$family-$scope.txt"
      adb logcat -c
      run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest 'OK (1 test)' "$output" "$scope" "$family" || failed_gates+=("FullRendererMatrix-$family-$scope")
      adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$output" || true
      expected=9
      if [[ "$scope" == BOTH ]]; then expected=15; elif [[ "$scope" == OFF ]]; then expected=1; fi
      if [[ "$(grep -c "fixture=22drivers_22rows_clear_atlas${family:4} scope=$scope .*proof=$family " "$output" || true)" -ne "$expected" ]]; then
        failed_gates+=("FullRendererMatrixEvidence-$family-$scope")
      fi
      cat "$output" >> "$report"
    done
  done
fi

# Complete opaque clear panel comparisons at both verified frame rates.
if [[ "$mode" == full || "$mode" == raw50 || "$mode" == raw25 ]]; then
  families=(raw50 raw25)
  if [[ "$mode" != full ]]; then families=("$mode"); fi
  for family in "${families[@]}"; do
    for scope in MAP TOWER BOTH; do
      output="${RUNNER_TEMP:?}/pitwall-overlay-production-${PITWALL_TEST_PROFILE:-default}-$family-$scope.txt"
      adb logcat -c
      run_required_instrumentation app.grandvisor.OverlayProductionComparisonAndroidTest \
        'OK (1 test)' "$output" "$scope" "$family" || failed_gates+=("OverlayProductionCompleteRaw-$family-$scope")
      adb logcat -d -s PitwallOverlayTrial:I PitwallOverlayPerf:I GrandVisorSingleDecoder:I '*:S' >> "$output" || true
      max=2
      if [[ "$scope" == BOTH ]]; then max=3; fi
      for ordinal in $(seq 1 "$max"); do
        if [[ "$(grep -c "trial=$ordinal .*scope=$scope .*proof=$family " "$output" || true)" -ne 1 ]]; then
          failed_gates+=("OverlayProductionCompleteRawEvidence-$family-$scope-$ordinal")
        fi
      done
      cat "$output" >> "$report"
    done
  done
fi

if [[ "$mode" == full || "$mode" == integration ]]; then
surface_report="${RUNNER_TEMP:?}/pitwall-surface-scene-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.scene.SurfaceDecoderSceneInstrumentationTest \
  'OK (2 tests)' "$surface_report" || failed_gates+=("SurfaceDecoderSceneInstrumentationTest")
cat "$surface_report" >> "$report"

# The clear TextureView is the production default and must be tested with the
# same real synthetic HEVC/MediaCodec/EGL pipeline as independent SurfaceView.
# Never mark the A/B code verified when only its optional renderer passed.
texture_report="${RUNNER_TEMP:?}/pitwall-texture-scene-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.scene.SingleDecoderSceneInstrumentationTest \
  'OK (1 test)' "$texture_report" || failed_gates+=("SingleDecoderSceneInstrumentationTest")
cat "$texture_report" >> "$report"

five_source_report="${RUNNER_TEMP:?}/pitwall-five-source-scene-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.scene.FiveSourceSceneRelayoutAndroidTest \
  'OK (1 test)' "$five_source_report" || failed_gates+=("FiveSourceSceneRelayoutAndroidTest")
cat "$five_source_report" >> "$report"

picker_report="${RUNNER_TEMP:?}/pitwall-picker-predecode-benchmark.txt"
run_required_instrumentation \
  app.grandvisor.scene.PickerPredecodeBenchmarkAndroidTest \
  'OK (1 test)' "$picker_report" || failed_gates+=("PickerPredecodeBenchmarkAndroidTest")
cat "$picker_report" >> "$report"

# Real clear shared-texture pixel check. An assumption skip on unsupported
# emulator EGL is capability evidence only, never a physical GPU pass.
async_report="${RUNNER_TEMP:?}/pitwall-async-latch-instrumentation.txt"
adb logcat -c
run_required_instrumentation \
  app.grandvisor.scene.SceneAsyncTextureLatchAndroidTest \
  'OK (1 test)' "$async_report" || failed_gates+=("SceneAsyncTextureLatchAndroidTest")
adb logcat -d -s PitwallLatchProof:I '*:S' >> "$async_report"
if ! grep -Eq "LATCH_PROOF_(ACTIVE|UNSUPPORTED)" "$async_report"; then failed_gates+=("SceneAsyncTextureLatchEvidence"); fi
cat "$async_report" >> "$report"

cast_report="${RUNNER_TEMP:?}/pitwall-baked-cast-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.scene.BakedCastCaptureAndroidTest \
  'OK (4 tests)' "$cast_report" || failed_gates+=("BakedCastCaptureAndroidTest")
adb logcat -d -s PitwallCast:V AndroidRuntime:E '*:S' >> "$cast_report" || true
cat "$cast_report" >> "$report"

panel_report="${RUNNER_TEMP:?}/pitwall-hud-panel-parity-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.HudPanelParityAndroidTest \
  'OK (3 tests)' "$panel_report" || failed_gates+=("HudPanelParityAndroidTest")
cat "$panel_report" >> "$report"

# Independent Android-runtime coverage for archive delivery and memory ownership.
# No synthetic hardware codec can substitute for physical F1/Widevine device evidence.
delivery_report="${RUNNER_TEMP:?}/pitwall-archive-delivery-instrumentation.txt"
run_required_instrumentation \
  app.grandvisor.tiled.ArchiveSegmentDeliveryAndroidTest \
  'OK (2 tests)' "$delivery_report" || failed_gates+=("ArchiveSegmentDeliveryAndroidTest")
cat "$delivery_report" >> "$report"

# Every authored runtime proof must have its own exact class/footer ledger entry.
# Keep the same order in serial and the integration shard.
run_extra_integration_gate app.grandvisor.tiled.HevcSingleDecoderInstrumentationTest 'OK (2 tests)'
run_extra_integration_gate app.grandvisor.tiled.HevcComposedPlaybackInstrumentationTest 'OK (1 test)'
run_extra_integration_gate app.grandvisor.tiled.ArchiveStartupPlaybackAndroidTest 'OK (5 tests)'
run_extra_integration_gate app.grandvisor.scene.BakedCastEncodedAvAndroidTest 'OK (1 test)'
run_extra_integration_gate app.grandvisor.cast.CastLifecycleAndroidTest 'OK (1 test)'
run_extra_integration_gate app.grandvisor.SingleFeedRelayoutAndroidTest 'OK (3 tests)'

run_tls_gate
fi
if [[ ( "$mode" == full || "$mode" == route-soak || "$mode" == route-smoke ) && "${PITWALL_MINIFIED_NATIVE_PROOF:-0}" == 1 ]]; then
  route_report="$RUNNER_TEMP/pitwall-extra-R4RouteOwnershipSoakAndroidTest.txt"
  adb logcat -c
  # Stream the relevant tag through the whole soak, rather than rely on
  # the finite device log ring surviving the ownership regression.
  route_log="$RUNNER_TEMP/pitwall-route-soak-stream.log"
  adb logcat -v brief -s PitwallR4Soak:I '*:S' > "$route_log" 2>&1 &
  route_logger=$!
  active_loggers+=("$route_logger")
  # Persist crash/kill/codec diagnostics continuously, not just the memory tag.
  adb logcat -b crash -b main -b system -v threadtime -s AndroidRuntime:E libc:F DEBUG:V ActivityManager:I lmkd:I lowmemorykiller:I MediaCodec:W SurfaceFlinger:W PitwallR4Stage:I '*:S' > "$RUNNER_TEMP/pitwall-route-soak-crashes.log" 2>&1 &
  crash_logger=$!
  active_loggers+=("$crash_logger")
  run_required_instrumentation app.grandvisor.R4RouteOwnershipSoakAndroidTest 'OK (1 test)' "$route_report" || failed_gates+=("R4RouteOwnershipSoakAndroidTest")
  stop_active_loggers
  cat "$route_log" >> "$route_report"
  if ! grep -q R4_ROUTE_SOAK_COMPLETE "$route_report"; then
    adb logcat -d -s PitwallR4Soak:I '*:S' >> "$route_report" || true
  fi
  if ! grep -q 'R4_ROUTE_SOAK_COMPLETE' "$route_report"; then failed_gates+=("R4RouteOwnershipSoakEvidence"); fi
  cat "$route_report" >> "$report"
fi
# Only the non-distributable proof job includes native libraries in benchmark.
# Full serial retains the original test order; parallel runs this on its own guest.
if [[ "$mode" == minified && "${PITWALL_MINIFIED_NATIVE_PROOF:-0}" != "1" ]]; then
  echo "Minified proof requires the proof-only native APK" >&2
  exit 2
fi
if [[ ( "$mode" == full || "$mode" == minified ) && "${PITWALL_MINIFIED_NATIVE_PROOF:-0}" == "1" ]]; then
  minified_report="${RUNNER_TEMP:?}/pitwall-minified-native-runtime.txt"
  benchmark="app/build/outputs/apk/benchmark/app-benchmark.apk"
  # Ensure no prior debug instrumentation or target process survives replacement.
  timeout 15s adb shell am force-stop app.grandvisor.test
  timeout 15s adb shell am force-stop app.grandvisor
  # Exercise production preferences/serialization before signed replacement.
  seed_report="$RUNNER_TEMP/pitwall-extra-R4UpgradeSeedAndroidTest.txt"
  run_required_instrumentation app.grandvisor.tiled.R4UpgradeSeedAndroidTest 'OK (1 test)' "$seed_report" || failed_gates+=("MinifiedUpgradeSeed")
  cat "$seed_report" >> "$report"
  timeout 15s adb shell am force-stop app.grandvisor.test
  timeout 15s adb shell am force-stop app.grandvisor
  if [[ ! -s "$benchmark" ]] ||
     ! timeout --kill-after=15s 120s adb install -r "$benchmark" >> "$report" 2>&1; then
    failed_gates+=("MinifiedNativeRuntimeInstall")
  else
    # Fresh process after installing same-signature non-debuggable benchmark.
    timeout 15s adb shell am force-stop app.grandvisor.test
    timeout 15s adb shell am force-stop app.grandvisor
    adb logcat -c
    run_required_instrumentation app.grandvisor.tiled.MinifiedNativeRuntimeAndroidTest \
      'OK (1 test)' "$minified_report" || failed_gates+=("MinifiedNativeRuntimeAndroidTest")
    adb logcat -d -s PitwallMinifiedProof:I PitwallHudSwappy:I AndroidRuntime:E '*:S' >> "$minified_report" || true
    if ! grep -q 'MINIFIED_NATIVE_RUNTIME_OK' "$minified_report"; then
      failed_gates+=("MinifiedNativeRuntimeEvidence")
    fi
    cat "$minified_report" >> "$report"
  fi
fi

finish_gates
