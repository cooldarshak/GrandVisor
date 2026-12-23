#!/usr/bin/env bash
set -euo pipefail

apk=app/build/outputs/apk/benchmark/app-benchmark.apk
benchmark_apk=macrobenchmark/build/outputs/apk/benchmark/macrobenchmark-benchmark.apk
runner=app.grandvisor.macrobenchmark/androidx.test.runner.AndroidJUnitRunner
remote=/sdcard/Android/media/app.grandvisor.macrobenchmark/a5-profile
out="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/grandvisor-startup-profile"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

adb install -t "$apk"
adb install -t "$benchmark_apk"
adb shell "rm -rf '$remote' && mkdir -p '$remote'"
timeout 240s adb shell am instrument -w \
    -e class app.grandvisor.macrobenchmark.GrandVisorBaselineProfile \
    -e additionalTestOutputDir "$remote" "$runner" | tee "$scratch/instrumentation.txt"
grep -Eq '^OK \(1 test\)$' < <(tr -d '\r' < "$scratch/instrumentation.txt")
adb pull "$remote/." "$scratch/profile"

shopt -s globstar nullglob
baseline=("$scratch/profile/"**/*-baseline-prof.txt)
startup=("$scratch/profile/"**/*-startup-prof.txt)
[[ ${#baseline[@]} == 1 && ${#startup[@]} == 1 && -s "${baseline[0]}" && -s "${startup[0]}" ]]
mkdir -p "$out"
cp "${baseline[0]}" "$out/baseline-prof.txt"
cp "${startup[0]}" "$out/startup-prof.txt"
{
    printf 'Source %s\n' "$(git rev-parse HEAD)"
    printf 'Device %s\n' "$(adb shell getprop ro.build.fingerprint | tr -d '\r')"
    printf 'Scope signed-out startup and token form\n'
    sha256sum "$apk" "$benchmark_apk"
} > "$out/provenance.txt"
