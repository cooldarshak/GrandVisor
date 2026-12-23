#!/usr/bin/env bash
set -euo pipefail

apk=app/build/outputs/apk/benchmark/app-benchmark.apk
benchmark_apk=macrobenchmark/build/outputs/apk/benchmark/macrobenchmark-benchmark.apk
runner=app.grandvisor.macrobenchmark/androidx.test.runner.AndroidJUnitRunner
surface="${1:-phone}"
[[ "$surface" == phone || "$surface" == tv ]]
mode="${STARTUP_PROFILE_MODE:-collect}"
case "$mode" in
    collect)
        classes=app.grandvisor.macrobenchmark.GrandVisorBaselineProfile
        duration=240
        expected=2
        arguments=()
        ;;
    compare)
        classes=app.grandvisor.macrobenchmark.GrandVisorStartupBenchmark,app.grandvisor.macrobenchmark.GrandVisorNavigationBenchmark
        duration=900
        expected=6
        arguments=(-e androidx.benchmark.suppressErrors EMULATOR)
        ;;
    *) exit 2 ;;
esac
remote="/sdcard/Android/media/app.grandvisor.macrobenchmark/a5-profile-$surface"
out="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/grandvisor-startup-profile/$surface"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

adb shell pm list features > "$scratch/features.txt"
if grep -q '^feature:android\.software\.leanback' "$scratch/features.txt"; then
    [[ "$surface" == tv ]]
else
    [[ "$surface" == phone ]]
fi
adb install -t "$apk"
adb install -t "$benchmark_apk"
adb shell "rm -rf '$remote' && mkdir -p '$remote'"
timeout "${duration}s" adb shell am instrument -w \
    -e class "$classes" "${arguments[@]}" \
    -e additionalTestOutputDir "$remote" "$runner" | tee "$scratch/instrumentation.txt"
grep -Eq "^OK \\($expected tests\\)$" < <(tr -d '\r' < "$scratch/instrumentation.txt")
adb pull "$remote/." "$scratch/profile"

shopt -s globstar nullglob
mkdir -p "$out"
if [[ "$mode" == collect ]]; then
    navigation=("$scratch/profile/"**/GrandVisorBaselineProfile_recordBrowseAndPlayerControls-baseline-prof.txt)
    startup=("$scratch/profile/"**/GrandVisorBaselineProfile_recordSignedOutStartup-startup-prof.txt)
    [[ ${#navigation[@]} == 1 && ${#startup[@]} == 1 && -s "${navigation[0]}" && -s "${startup[0]}" ]]
    LC_ALL=C sort -u "${navigation[0]}" "${startup[0]}" |
        awk '!/Lapp\/grandvisor\/[^;]*A5UiBenchmarkActivity/' > "$out/baseline-prof.txt"
    test -s "$out/baseline-prof.txt"
    cp "${startup[0]}" "$out/startup-prof.txt"
else
    reports=("$scratch/profile/"**/*-benchmarkData.json)
    [[ ${#reports[@]} == 1 && -s "${reports[0]}" ]]
    python3 - "${reports[0]}" <<'PY'
from json import load
from sys import argv

with open(argv[1], encoding="utf-8") as stream:
    runs = load(stream)["benchmarks"]
required = {f"{scenario}{arm}Profile"
            for scenario in ("cold", "warm", "navigation")
            for arm in ("Without", "WithPackaged")}
found = {
    run["name"] for run in runs
    if ("frameDurationCpuMs" if run["name"].startswith("navigation") else "timeToInitialDisplayMs")
    in (run.get("metrics", {}) | run.get("sampledMetrics", {}))
}
if required != found or len(runs) != len(required):
    raise SystemExit(f"Expected six measured startup/navigation arms. Found {sorted(found)}")
PY
    cp "${reports[0]}" "$out/benchmarkData.json"
fi
{
    printf 'Source %s\n' "$(git rev-parse HEAD)"
    printf 'Target %s\n' "$surface"
    printf 'Device %s\n' "$(adb shell getprop ro.build.fingerprint | tr -d '\r')"
    printf 'Scope signed-out startup, offline browse and player controls\n'
    printf 'Mode %s\n' "$mode"
    sha256sum "$apk" "$benchmark_apk"
} > "$out/provenance.txt"
