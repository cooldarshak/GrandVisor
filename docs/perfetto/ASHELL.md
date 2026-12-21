# S22 Ultra: phone-only aShell measurement of Pitwall playback

**Current checkpoint (24 November 2026):** Build 839 GREEN (prior repository actions/runs/45391665766), source `5090df55`. Native multifeed, map/tower and caption appearance have been observed on phone and TV; TV three-feed stability, Pitwall TLS and baked Google Cast buffering remain open. Physical/release acceptance is not implied by CI. The [current master ledger](../PITWALL_PERFORMANCE_AUDIT_PLAN.md) supersedes historical coding percentages and pending instructions below.

No `adb` command, PC, uninstall or root access is required when aShell has
the device-shell permissions that previously allowed `perfetto` and `logcat`.
If the device rejects a Perfetto data source, report the error; do not turn
off Android security protections or downgrade the trace silently.

## Native heap reliability follow-up after Build 901

The v4 native-only capture disconnected with a client buffer overrun after one snapshot. Use
[pitwall-heap-only-v5.cfg](pitwall-heap-only-v5.cfg) for the next isolated heap capture.
It uses 128 KiB fixed sampling, 32 MiB producer shared memory, 90 seconds and
10-second dumps. Do not block the playback client or combine this with GPU/ftrace.
This is a diagnostic candidate, not a guarantee of capture success. The increased
profiler buffer affects profiled memory; keep separate unprofiled PSS observations.

Save the exact config to /sdcard/Download and install it in the previously working
shell directory. Start before opening the replay, capture the actual PID, then
copy the trace after 90 seconds. Use unique filenames for every run.

```sh
cp /sdcard/Download/pitwall-heap-only-v5.cfg /data/misc/perfetto-configs/
pidof app.grandvisor
perfetto --background-wait --txt -c /data/misc/perfetto-configs/pitwall-heap-only-v5.cfg -o /data/misc/perfetto-traces/pitwall-v5-rust-on.perfetto-trace
# Open the same replay immediately; after 90 seconds:
cp /data/misc/perfetto-traces/pitwall-v5-rust-on.perfetto-trace /sdcard/Download/
```

On the analysis side, use the actual process PID, not the example:

```sh
python scripts/check_pitwall_memory_trace.py TRACE --strict-heap --pid 14022 --min-snapshots 8
```

Reject timeout/overrun/disconnected captures rather than interpreting missing
samples as a memory improvement. Verify the native ELF build ID and stack
coverage separately. Use an independent system graphics/FrameTimeline capture
and package memory dump for graphics attribution; heap-only capture cannot
measure vendor GPU/codec ownership. Never lower video quality or disable security
to make the profiler pass. If config is rejected, report the precise error.

## Native allocation-site capture (Build 886 follow-up)

The supplied traces have no native heap allocation stacks. Start this dedicated
90-second capture **before opening the replay**, since heapprofd observes
allocations while profiling is active, not allocations made earlier. Use a
fresh app process at the browse screen, enable diagnostics, select the desired
engine and keep identical quality (1080p + 3 x 480p), layout, tower/map, speed,
temperature and refresh settings for both runs. Keep Android protections intact.

Save [capture-memory.sh](capture-memory.sh) from the exact tested commit to
`/sdcard/Download/capture-memory.sh`. With Pitwall at the browse screen, paste:

```sh
sh /sdcard/Download/capture-memory.sh start rust
```

Return to Pitwall immediately and open the replay. After 90 seconds, while
playback is still active, return to aShell and paste:

```sh
sh /sdcard/Download/capture-memory.sh collect rust
```

Export the matching app log and the three named Download files. Repeat from a
fresh process with `kotlin` in both commands. If startup fails, share the
exact shell error and producer report; do not replace the capture with a
general system trace. The script embeds the versioned config, tests heapprofd
producer availability and collects package-scoped meminfo/layer names. A
producer being listed does not establish successful profiling of the target.
SurfaceFlinger/GPU data are optional device-dependent evidence; a missing
producer or counter is not zero usage. The capture is diagnostic, not a
controlled unprofiled PSS acceptance run.

The analyst must first run
`python scripts/check_pitwall_memory_trace.py TRACE --require-heap`.
A ProfilePacket is necessary, not sufficient; verify the app PID,
sampled allocation callstacks, and native symbols/build ID against the
exact build's architecture-g0-apk-symbols CI artifact (device ABI).
Use Perfetto native heap flamegraphs to attribute retained/allocated bytes
to actual callsites. Correlate process stats, gpu_mem_total (if supported),
SurfaceFlinger layers and frame timeline, decoderInputSurfaceId and
decoderAtlas logs. GPU counters may not be supported on this device;
do not infer vendor decoder/graphics allocation sizes from PSS categories.
Do not add JVM/native/cache/graphics figures together as they overlap.

## Before the capture

1. Install the newest green **signed** Debug APK over the current build.
   Keep the app's saved login and preferences. Do not uninstall it.
2. Enable Pitwall's in-app diagnostic logging and keep Single Decoder selected.
3. Open the **same archive and playback position** as Build 573. Use four feeds:
   1080p primary + three 540p secondary renditions where available. Confirm
   the **actual** resolutions and one hardware HEVC decoder in Pitwall's log.
4. Use the **TV** player layout, timing tower **ON**, track map **ON**.
   Keep the screen at 120 Hz. Avoid switching layout or seeking during this test.
5. Play normally for 30 seconds before starting the trace. Keep the phone
   unlocked, note its temperature/charging state, and avoid screen recordings
   during the trace. A 60-second trace is the measurement interval.

## Commands to paste in aShell

Download the GrandVisor configuration. For a particular APK, replace
`rustnativev2` with its source commit in the URL.

```sh
curl -fL -o /sdcard/Download/pitwall-50fps.cfg https://raw.githubusercontent.com/cooldarshak/GrandVisor/rustnativev2/docs/perfetto/pitwall-50fps.cfg
```

If `curl` is unavailable, open the URL in your phone browser and save the
file as `/sdcard/Download/pitwall-50fps.cfg`. Check the file before starting.
Older copies that enable `android.log` can record unrelated apps' messages
and private system logs. Use the updated configuration without that source
and record the configuration revision alongside the APK revision.

Then, while the **four feeds are already playing**, stream Perfetto's binary
output to a file opened by the shell. This avoids Android's restriction on
letting the Perfetto process itself open files in `/sdcard/Download`:

```sh
capture_start=$(date '+%m-%d %H:%M:%S.000')
cat /sdcard/Download/pitwall-50fps.cfg | perfetto --txt -c - -o - > /sdcard/Download/pitwall-next-50fps.perfetto-trace
```

Keep a space after `-o` and use the full `.perfetto-trace` filename. This
command requires the selected Perfetto producers to be available on the device.

This should run for **60 seconds** and return to the aShell prompt. The actual
trace must contain `android.surfaceflinger.frametimeline`. The file could be
hundreds of MB; wait for it to finish before sharing it. If `perfetto` refuses
to stream to the shell's output file, try the system trace directory. Give it a
new name if a previous capture already exists:

```sh
capture_start=$(date '+%m-%d %H:%M:%S.000')
cat /sdcard/Download/pitwall-50fps.cfg | perfetto --txt -c - -o /data/misc/perfetto-traces/pitwall-next-50fps.perfetto-trace
cp /data/misc/perfetto-traces/pitwall-next-50fps.perfetto-trace /sdcard/Download/pitwall-next-50fps.perfetto-trace
```

If shell access is denied, stop and send the exact error. Do not rerun with
an unrelated 64 MiB default trace since it loses most of the measurement.

In the same shell, collect queue warnings since the capture started. The
selected system tags can include other apps.

```sh
logcat -d -T "${capture_start:?Missing capture start time}" -v time -s BufferQueueProducer:E BufferQueueConsumer:E SurfaceTexture:W SurfaceFlinger:W > /sdcard/Download/pitwall-next-queue.txt
```

Use the in-app export button for redacted GrandVisor diagnostics. Review the
trace and queue log locally before sharing. They can include other apps'
processes, window titles and device identifiers. Remove unrelated details,
signed URLs and credentials. If you cannot review or safely redact the binary
trace, share only the relevant timing rows after reviewing the CSV export.

## What to test after the first 60 seconds

Repeat the same replay at the same quality and refresh mode in this order:

1. Four feeds + tower + map, TV layout: 60 seconds, **first priority**.
2. Four feeds + both overlays off: 60 seconds.
3. Four feeds + tower only: 60 seconds.
4. Four feeds + map only: 60 seconds.
5. With both overlays restored, seek forward and backward, pause/resume,
   switch audio, and confirm only **one hardware decoder** remains. Do not
   include this interaction test in a steady-state benchmark interval.
6. When phone playback passes, repeat the same playback and D-pad/back/focus
   flow on the TCL Android TV. Use shorter Perfetto captures on low-memory TVs.

For each test report how it looks to you: smooth / occasional judder /
continuous jitter / freezes, along with the actual feed resolutions. Do not
assume scene texture callback counts equal physically presented video frames.

## Reproducible comparison, performed after receiving the traces

Use `scripts/analyze_pitwall_overlay_ab.py` on the analysis computer (`pip
install perfetto`). It reads real Perfetto scheduler slices, named overlay
traces and **app** FrameTimeline data. Windows use seconds relative to the
first scheduler event in the trace, **not** the video time or wall-clock time.
Only select steady intervals, excluding toggle and startup transitions.

```sh
python scripts/analyze_pitwall_overlay_ab.py pitwall-overlay-ab.perfetto-trace \
  --window OFF:5:19 --window MAP:21:35 \
  --window BOTH:37:53 --window TOWER:55:59
```

The intervals above are only an example. Select actual on/off boundaries in
the captured trace; never use those example numbers blindly for a new capture.
For separate 60-second traces, run the tool against each trace separately and
compare like-for-like steady windows. Verify equal source resolutions, decoded
video FPS, 120 Hz mode, single decoder and similar device temperature first.

To track CMAF GC without confusing initial warmup with steady playback:

```sh
python scripts/analyze_pitwall_runtime.py pitwall-app-export.log.txt --build 1.0.583
```

Replace `1.0.583` with the **installed** version. The analyzer ignores the
first three segment compositions when reporting steady median allocations,
GC counts, compose and rewrite time. App deadline misses, codec throughput,
GL submission and physical video presentation are different metrics. A green
CI build or fewer app deadline misses alone is not a video smoothness PASS.


## Controlled release-quality endurance matrix (P2.6)

Run a full **10-minute authorized playback session** for each of OFF, MAP,
TOWER and BOTH, first at **1.0x**, then at **1.5x**. Keep the same F1 event,
source renditions, feed count, decoder preference, device display refresh mode,
DRM entitlement and layout across cases. Do not attribute thermal drift or
feed changes to an overlay. Start with the S22 Ultra, repeat on the TCL 55C655
with Software DRM **ON**, and separately exercise clear/protected and Pitwall Cast
where permitted. Never turn off security, recording or overlays to pass a gate.

For each ten-minute interval, export the app diagnostic log and take a 60-second
Perfetto trace **during steady playback**. Record temperature/charging conditions,
actual mode shown by `SCENE_DISPLAY_MODE` / `SURFACE_SCENE_DISPLAY_MODE`,
decoder type, real source dimensions and effective playback rate. Benchmark
APKs produced by green CI include a physical-only
`sustainedAuthorizedPlaybackTenMinutes` instrumentation test. It deliberately
requires the already-authorized viewer on screen and does not insert credentials.

Export the Perfetto `actual_frame_timeline_slice` CSV with
`docs/perfetto/frame_timeline_export.sql`, then create a local JSON manifest
containing **eight runs** per device and playback configuration. A sample
single-run entry (repeat for the other seven overlays/speeds):

```json
{
  "runs": [{
    "label": "S22-4feed-1x-off",
    "overlay": "OFF",
    "speed": 1.0,
    "device": "SM-S908E",
    "build": "1.0.2000",
    "content_id": "same-authorized-session",
    "source_profile": "verified-source-dimensions-and-fps",
    "decoder_mode": "SINGLE",
    "protection": "CLEAR_HEVC",
    "delivery": "PHONE",
    "feed_count": 4,
    "display_hz": 120.0,
    "thermal_start": 0,
    "thermal_end": 1,
    "app_log": "s22-off-1x.log.txt",
    "timeline_csv": "s22-off-1x.csv"
  }]
}
```

Then run `python scripts/pitwall_acceptance_matrix.py captures.json --json`.
Its validator refuses an incomplete or mixed-quality matrix, missing measured
app frames, less than 600 seconds of real app diagnostics, or less than 45 seconds
of FrameTimeline capture. Reports include app slow-frame percentage,
SurfaceFlinger app/video layer lateness, frozen frames, HEVC process-wide
allocations, GC, foreground request p95, queue timeout rate and thermal statuses.
It reports `NO_INDEPENDENT_VIDEO_LAYER` for clear TextureView when there is no
separate SurfaceView layer; **that is not a video presentation PASS**.

The comparison program cannot independently prove source-to-scanout picture
identity, protected Widevine functionality, true 50fps video presentation,
A/V sync, or TCL/Cast parity. All of these still require on-device validation.
A script exit status or successful CI build never closes a physical release gate.

## Batch 1: Media3 1.11.1 clear video presentation A/B

The **Experimental clear-video SurfaceView (A/B)** toggle is in
**Settings > Diagnostics**, defaults **OFF**, and applies only to
**clear single-decoder composed HEVC**. OFF = existing TextureView; ON =
unprotected `ProtectedDecoderSceneView(protectedOutput=false)` with the same
one codec input, one GLES atlas and a separate SurfaceFlinger output.
Authorized protected playback stays on its existing protected output.
During baked Cast, replay clipping or external-display capture Pitwall
automatically chooses capture-compatible TextureView; an EGL failure of the
experimental clear SurfaceView automatically disables the toggle without
changing SINGLE/MULTIPLE preference. Do not confuse this setting with
Widevine security or a new decoder.

Record paired **OFF and ON** real F1 sessions with the same device, build,
content ID, selected feeds, source rendition caps and actual dimensions,
atlas geometry, thermal conditions, display refresh, playback position,
speed, map/tower and audio. Do both **1.0x and 1.5x** after a 30-second warmup;
use at least 60 seconds of genuine Perfetto FrameTimeline per short A/B and
repeat stable scenarios for 10 minutes before hardware acceptance.
Check the app log for:
`F1_SCENE_UI_BOUND ... backend=CLEAR_ARCHIVE renderer=TextureView`
and
`F1_SCENE_UI_BOUND ... backend=CLEAR_ARCHIVE renderer=SurfaceView clearSurfaceAB=true`.
Collect `SINGLE_DECODER_SCENE` or `SURFACE_DECODER_SCENE` five-second stage
summaries and trace counters:
`PitwallTextureSceneLatched5s`, `PitwallTextureSceneGlSubmits5s`,
`PitwallSurfaceSceneLatched5s`, `PitwallSurfaceSceneGlSubmits5s`.
All four are **GL-side counts only**, not actual video scanout. Export
`docs/perfetto/frame_timeline_export.sql` and inspect true video
SurfaceView layer IDs separately from app-window HWUI. Preserve
camera identity, correct captions, map/tower, one active decoder,
seek/recovery, secure output and Cast parity. Never infer displayed 50/75 fps
from codec drops=0, GLES submissions or late app-window frames alone.
Keep the surface experiment OFF by default until a physical A/B proves an
advantage without feature regressions.


### Root-cause bundle (Build 901 follow-up)
Copy capture-root-cause.sh from this directory to Download. Start on the browse screen with diagnostic logging off, then run each phase using the same fresh label:

    sh /sdcard/Download/capture-root-cause.sh start rust902
    # enable diagnostics, open same replay, play 95s
    sh /sdcard/Download/capture-root-cause.sh graphics rust902
    # return to playback, wait 65s
    sh /sdcard/Download/capture-root-cause.sh java rust902
    # return to playback, wait 30s
    sh /sdcard/Download/capture-root-cause.sh collect rust902
    # stop playback, wait 20s, disable diagnostics to flush
    sh /sdcard/Download/capture-root-cause.sh idle rust902

Upload the generated Pitwall-evidence-rust902.tar.gz. Use a new run label each time. Keep feed, quality, speed, refresh, renderer and engine settings constant, record these in the report. Do not run two profilers simultaneously. Trace files contain device/process metadata; review before sharing. No raw Java object field data or video content is requested. Unsupported producer, missing log segment, wrong PID, truncated trace or GPU counters missing is incomplete evidence, never zero. Native check: python scripts/check_pitwall_memory_trace.py <native trace> --strict-heap --pid <pid> --min-snapshots 3 (see --help for exact CLI). Use Perfetto Java heap graph dominators/retaining references and FrameTimeline, including trace stats, for attribution. Build 901 v4 heap capture cannot establish native callsite totals. Use unprofiled paired runs for actual acceptance metrics.

### Build 919 capture correction (M59)
The November 28 manual capture exported no native, Java or continuous system trace. A nonempty local config alone does not prove the CLI read it. Use a named config under /data/misc/perfetto-configs, verify staged bytes and capture status and preserve errors. Both legacy scripts now use named configs. For the two-command unlimited-playback procedure, use the revised Pitwall-start-v2.sh and Pitwall-export-v2.sh supplied with this handover; they explicitly attempt the CPU producer even if the query is empty. Validate actual trace coverage after export. A missing producer is not evidence of zero allocations. Heap capture may perturb playback; preserve separate system/heap runs when validating physical latency.

### Versioned manual capture (M59)

Copy both `Pitwall-start-v2.sh` and `Pitwall-export-v2.sh` from this branch into Download. Start the app before capture. Run `sh /sdcard/Download/Pitwall-start-v2.sh LABEL memory` (or `system`, `native`, `java` for separate diagnostic runs), then `sh /sdcard/Download/Pitwall-export-v2.sh LABEL` whenever finished. Use unique labels and export the redacted in-app logs separately. No fixed playback duration is required to stop; trace duration/file caps can cause an early stop, which the validator marks incomplete. Do not compare profiled and unprofiled PSS as an optimization result. On host run `python scripts/check_pitwall_diagnostic_bundle.py PATH --trace-processor PATH_TO_TRACE_PROCESSOR_SHELL` (processor required for system and Java). Native packet coverage additionally requires exact-build symbol analysis. Missing producer coverage, denied permissions, mismatched APK/PID or incomplete export is not zero usage or a physical PASS. Android shell access to named config/trace directories and detached mode must be validated on each device.

### Plan I capture identity (2026-12-03)

Use the latest matching `Pitwall-start-v2.sh` and `Pitwall-export-v2.sh` on each target, with a unique label per renderer, feed count, HUD scope, delivery route and refresh policy. For initial clear/entitled comparisons at 1x use `sh /sdcard/Download/Pitwall-start-v2.sh LABEL memory`, then `sh /sdcard/Download/Pitwall-export-v2.sh LABEL` after the 120-second observation. For separate frame-timeline/thermal or heap diagnostics use the appropriate mode only; do not combine profiles or infer unsupported counters. Longer inherited ownership/thermal tests are separate. Send the named capture directory and the in-app redacted logs, not login credentials. Display dumps may include connected-device names; review for personal identifiers before sharing. The Plan I physical verifier checks stable start/end APK, PID and shell identity, rejects emulators and does not certify panel scanout or entitlement. Actual controller-only, receiver draw, reconnect and screen-off require owner-authorized Google Cast/Pitwall Cast sessions.
