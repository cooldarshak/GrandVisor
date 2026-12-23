#!/usr/bin/env bash
set -euo pipefail

apk=app/build/outputs/apk/benchmark/app-benchmark.apk
benchmark_apk=macrobenchmark/build/outputs/apk/benchmark/macrobenchmark-benchmark.apk
runner=app.grandvisor.macrobenchmark/androidx.test.runner.AndroidJUnitRunner
surface="${1:-phone}"
[[ "$surface" == phone || "$surface" == tv ]]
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
timeout 240s adb shell am instrument -w \
    -e class app.grandvisor.macrobenchmark.GrandVisorBaselineProfile \
    -e additionalTestOutputDir "$remote" "$runner" | tee "$scratch/instrumentation.txt"
grep -Eq '^OK \(2 tests\)$' < <(tr -d '\r' < "$scratch/instrumentation.txt")
adb pull "$remote/." "$scratch/profile"

shopt -s globstar nullglob
navigation=("$scratch/profile/"**/GrandVisorBaselineProfile_recordBrowseAndPlayerControls-baseline-prof.txt)
startup=("$scratch/profile/"**/GrandVisorBaselineProfile_recordSignedOutStartup-startup-prof.txt)
[[ ${#navigation[@]} == 1 && ${#startup[@]} == 1 && -s "${navigation[0]}" && -s "${startup[0]}" ]]
mkdir -p "$out"
LC_ALL=C sort -u "${navigation[0]}" "${startup[0]}" |
    awk '!/Lapp\/grandvisor\/[^;]*A5UiBenchmarkActivity/' > "$out/baseline-prof.txt"
test -s "$out/baseline-prof.txt"
cp "${startup[0]}" "$out/startup-prof.txt"
{
    printf 'Source %s\n' "$(git rev-parse HEAD)"
    printf 'Target %s\n' "$surface"
    printf 'Device %s\n' "$(adb shell getprop ro.build.fingerprint | tr -d '\r')"
    printf 'Scope signed-out startup, offline browse and player controls\n'
    printf 'Variant profileable benchmark with source names\n'
    sha256sum "$apk" "$benchmark_apk"
} > "$out/provenance.txt"
