#!/usr/bin/env bash
# Separate from measured trials. Profiling changes scheduling and GPU overhead.
set -euo pipefail
bin="$RUNNER_TEMP/graphics/android"
mkdir -p "$(dirname "$bin")"
curl --fail --silent --show-error --max-time 40 -L https://dl.google.com/android/cli/latest/linux_x86_64/android-cli -o "$bin"
echo "b212fd14721f4d8eb384da72901230546bc67277a211eb1f41ef32f964896981  $bin" | sha256sum -c -
chmod +x "$bin"
"$bin" --no-metrics --version
adb shell am force-stop app.grandvisor.a7
adb logcat -c
adb shell am start -W -n app.grandvisor.a7/.PreviewScreen --es profile "$PROFILE" --ez switches true --ez traceOnly true
"$bin" --no-metrics profiler systemtrace start --package=app.grandvisor.a7 --preset=graphics \
    --duration=32 --wait --output="$PWD/switch.perfetto-trace"
adb logcat -d -v brief A7P:I AndroidRuntime:E '*:S' > trace-run.log
test -s switch.perfetto-trace
