#!/usr/bin/env bash
# The Android CLI graphics helper has no API 31 x86 TV binary. Record only
# the lab's marker track, CPU scheduling and FrameTimeline using Perfetto.
set -euo pipefail
recorder="$RUNNER_TEMP/record_android_trace"
curl --fail --silent --show-error --max-time 40 -L \
    https://raw.githubusercontent.com/google/perfetto/v59.1/tools/record_android_trace -o "$recorder"
echo "3ddaeac2c8071e079f7f76e002a880e0fc44a13a4d710817081e7223c9693388  $recorder" | sha256sum -c -
chmod +x "$recorder"
cat > "$RUNNER_TEMP/switches.pftxt" <<'CONFIG'
duration_ms: 40000
buffers { size_kb: 65536 fill_policy: RING_BUFFER }
data_sources { config { name: "linux.ftrace" ftrace_config {
  atrace_apps: "app.grandvisor.a7"
  atrace_categories: "gfx"
  atrace_categories: "video"
  atrace_categories: "audio"
  ftrace_events: "sched/sched_switch"
  ftrace_events: "sched/sched_waking"
  ftrace_events: "oom/oom_score_adj_update"
} } }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" process_stats_config {
  scan_all_processes_on_start: true
  proc_stats_poll_ms: 1000
} } }
CONFIG
adb shell am force-stop app.grandvisor.a7
adb logcat -c
adb shell am start -W -n app.grandvisor.a7/.PreviewScreen --es profile "$PROFILE" --ez switches true --ez traceOnly true
"$recorder" -n -c "$RUNNER_TEMP/switches.pftxt" -o "$PWD/switch.perfetto-trace"
adb logcat -d -v brief A7P:I AndroidRuntime:E '*:S' > trace-run.log
test -s switch.perfetto-trace
grep -q 'ROW mode=deadline96' trace-run.log
