# Physical S22 protocol (no PC)
Use actual authorized replay, 1x, same source qualities, audio, layout and manually matched brightness. Switch rendering from Layout > Rendering or Settings > Advanced. Leave the phone unplugged, cool and use wireless shell (aShell/Bugjaeger). Do not compare charging or reduced-quality runs. Enable diagnostic logging. Start the existing shell capture with a unique label:
```sh
sh /sdcard/Download/Pitwall-start-v2.sh J01 memory
```
From Layout > Diagnostics choose the 2-minute screen or 5-minute energy/endurance test. Close controls; do not change configuration while measuring. After the window reports sealed:
```sh
sh /sdcard/Download/Pitwall-export-v2.sh J01
```
Export every rotated app diagnostic file from Download/Pitwall and the entire Pitwall-evidence-J01 folder. Repeat with unique labels. These commands reuse existing scripts; shell execution on the physical phone is not yet verified. Memory mode is intentional for comparable energy windows; separate system tracing can add overhead.
For functional coverage, use Layout > Diagnostics > Start 30-second functional check; the analyzer inventory is `python3 scripts/plan_j_compare.py --functional-inventory` (phase FUNCTIONAL). It includes every canonical named profile, 14 representative Custom vectors, all eight feed counts, four scopes and both refresh policies. The log identifies the actual exact representative Custom vector; a name supplied in a manifest cannot substitute for it. No requirement to manually measure every long energy permutation.
Run `python3 scripts/plan_j_compare.py --inventory` for the exact named workload grid, using supported routes/qualities only. Initial 4/8 BOTH screens first; 1 and isolated OFF/MAP/TOWER screens, intermediate 2/3/5/6/7 functional coverage. Three independent matched AB/BA blocks for shortlisted candidates; 300s energy, not 120s power proxy. Do not conflate 60 fixed and 120 adaptive.
Comparison manifest example (each block requires two rows with original and candidate; actual captureId comes from log):
```json
{"captures":[{"bundle":"Pitwall-evidence-J01","logs":["J01-log.txt"],"captureId":"1234-5678-J1","profile":"J-MOB-00","candidate":"J-MOB-02","block":"B1","phase":"SCREEN","feeds":4,"scope":"BOTH","displayPolicy":"60_FIXED","sourceSha":"<40-character CI source SHA>","apkSha256":"<64-character APK digest>","observations":"PASS"}]}
```
Obtain the exact source SHA and APK SHA-256 from the successful CI artifact provenance, not from a later branch head. Every manifest row must match the app-embedded source SHA and start/end APK hash.
After exporting all log segments, seal them once with `python3 scripts/plan_j_seal.py --root evidence --manifest evidence/manifest.json --output evidence/sealed.json`. Keep the original manifest and raw logs. Run `python3 scripts/plan_j_compare.py --root evidence --manifest evidence/sealed.json`. Reports exact APK and app/shell identity, independently recomputed battery method, matched replay/source/geometry/display, CPU and memory, decoder/UI proxies and owner visual pass/fail, with rejected reasons. Nonoverlapping power observations are not a universal performance verdict; actual physical scanout and full matrix acceptance remain separate. Thresholds in code are screening rules, not owner-approved release targets. No auto promotion.


## Optional in-app enhanced diagnostics (Shizuku)

Start Shizuku using wireless debugging, enable diagnostic logging, then Layout > Diagnostics > Enable enhanced Shizuku diagnostics. Grant the permission in the Shizuku dialog. When Ready, use the ordinary 30s, 120s or 300s recording buttons. The app takes bounded shell snapshots before/after the measured interval and writes them to the same Download/Pitwall rotated logs. Wait for the saved toast before sharing all log segments. Startup/seek: wait for the action-window toast before opening replay/seeking. In the host comparison manifest, omit `bundle` to validate the embedded shell records; the APK hash/source, capture ID, workload, visual observation and log seal are still required. No manual aShell commands for this path. If Shizuku is unavailable or identity commands fail, the app still records ordinary logs; formal qualification cannot substitute absent evidence. Optional Record separate 60-second system trace writes a bounded .pftrace alongside the logs; do not run during timed battery capture. No automatic Java/native heap dumps. Physical verification pending.


### Advanced Shizuku memory profiling

Layout > Diagnostics includes **Record 90-second native allocation trace** and **Record 25-second Java object graph**, in addition to the 60-second system trace. Enable Shizuku and diagnostic logging first. These are separate from the normal 30s/2m/5m timed measurements; run one at a time. Keep playing the selected workload while tracing. On successful export, share the .pftrace file and all relevant app log segments from Download/Pitwall. Verify exact source, trace SHA-256, PID and actual producer coverage with `scripts/plan_j_trace_export.py`; unavailable or restricted producers are not zero use. The Java graph can pause the app and native sampling can change performance. Do not use them for energy rankings. No manually entered aShell command is required for this collection path. Full raw renderer raster memory caps and physical verification remain.


### One-click physical benchmark

Use an entitled race replay extending beyond 1:06:30, selected feeds at 1x with Rust single decoder, overlapping or other desired layout, map and tower enabled, local viewer, diagnostic logging on, 2 GiB free space and a sufficiently charged unplugged phone. Layout > Diagnostics > Run all 7 mobile renderers automatically; grant Shizuku once. Leave the app visible and the layout/feed selections unchanged. The app seeks to 1:00:00 before each diagnostic, verifies real active playback, records all seven diagnostics sequentially for original then the six fixed candidates. Native/ART/system traces are separate from timed measurements. Unsupported diagnostics are marked; a stopped or failed run is incomplete, not ranked. Safety stops at critical thermal state, low battery or low space. The 2-minute lifecycle phase automatically tests seeking; true cold startup and visual observation remain separate acceptance items. Minimum raw recording time is 86m55s plus settling, snapshots and seeks. Share pitwall-auto-*.json, all rotated logs and referenced .pftrace files from Download/Pitwall. Use scripts/plan_j_auto_summary.py for inventory; existing physical and trace analyzers qualify actual evidence. The app restores the previous profile after a normal stop/finish; process kill is an interrupted run. No manual aShell commands required. Advanced traces may still be unavailable on vendor builds, and the exact error is now logged.


**Build 1044 physical correction:** do not reuse the failed automated run. The runner now waits for actual committed rewind, decoder frame progression, and stabilisation before starting each capture. Battery/endurance is five minutes; all other durations unchanged. The formal energy comparison requires at least 300 seconds and still rejects inconsistent battery gauges. Trace/visual qualification remains separate.


## D01–D16 diagnostics recovery (after Build 1045)

The new diagnostic transport starts an authenticated shell job, polls short status transactions, reads bounded chunks, checks the byte count and SHA-256, and retires the job. No trace file descriptor crosses Binder. A five-second system preflight checks transport and target packet coverage before the full schedule; it is extra preparation, not one of the 49 stages. Native, Java and system traces still require the scheduled 90/25/60 seconds and independent host producer validation. A failure stops automatic testing promptly with the actual stage and error. Share the summary and every log/trace. Do not repeat the full schedule when preflight or an advanced stage fails.

The Resume incomplete benchmark action is deliberately limited to the same running app process, diagnostic log session, source/APK digest, replay/layout, environment and effective route. Prior successful stages retain original run and capture IDs; prior traces must still exist and match their hash. Reused evidence is inventory only and must be audited with the original logs and summaries; not a matched performance or energy trial. Starting a new benchmark discards the in-memory checkpoint. Process death, logging restart or identity change requires a fresh run. Do not reuse Build 1045 results in the corrected APK.

The battery screen records 300 seconds. Raw charge/current/energy estimates remain visible, but inconsistent gauges do not produce a selected energy or average power. A roughly 1000x discrepancy is marked suspect, not corrected using an assumed Samsung conversion. Keep the phone unplugged, fixed brightness and refresh policy for comparison, and collect matched independent AB/BA trials. Manufacturer-specific gauge accuracy and all three real producers still require physical verification.


## D17–D26: renderer-wise continuation (supersedes same-process-only resume above)

Use **Verify all 3 advanced diagnostics only** first. It checks one system probe (5 seconds), native probe (35 seconds) and Java capture (25 seconds). Then use **Run / resume all 7 mobile renderers**. Each successful compatible stage is checkpointed before the next begins. A crash or compatible APK update does not erase completed stages. Start fresh explicitly discards the progress index, not exported evidence. Do not delete the app or clear its data if you want to retain the private checkpoint.

Under Download/Pitwall/Benchmark, each J-MOB-00 through J-MOB-06 directory contains renderer-specific logs, trace exports and versioned progress JSON marked PARTIAL or COMPLETE with count out of seven. Retain all files; incomplete traces are labelled separately and never counted as passing. Keep original source/APK identity for analysis. A changed renderer/playback code fingerprint or changed stage collection method invalidates affected reuse; repeated trials still require fresh runs for ranking. The 1046 native trace remains independent evidence but cannot be automatically imported into a new journal.


**Current trace ceiling:** 1 GiB per native, Java and system trace, including probes; supersedes earlier caps. Full capture durations remain 90/25/60 seconds and verification 35/25/5 seconds. Allow at least 2.125 GiB free before each trace (two file copies plus headroom); total exported advanced traces can reach 21 GiB across all seven renderers, plus logs. Actual size varies. Keep enough space; the benchmark preserves prior completed stages if storage runs low.


## D27: compressed evidence

Advanced recordings (including verification probes) now export as .pftrace.gz in the renderer folder, unless a verified raw fallback is needed. The 1 GiB limit applies to uncompressed trace data; recording durations are unchanged. Closed renderer log segments become .log.gz with .integrity.json sidecars. Keep the archives, sidecars, PARTIAL/COMPLETE manifests and run summary together. Raw and compressed sizes and SHA-256 are distinct. Existing raw files remain readable; do not manually decompress or delete files to resume. The raw log is retained if compression fails; active logs are never compressed. Actual storage savings vary. Host plan_j_trace_export.py, plan_j_physical.py and plan_j_compare.py read gzip evidence directly.


## D28–D35: resume after interruption

Use **Run / resume all 7 mobile renderers**, even if the progress indicator is empty. Wait until the replay layout is in the intended orientation, with identical feeds, qualities, map/tower geometry and playback settings. The controller waits for stable geometry, ignores non-visible z-counter changes, tolerates at most one layout-coordinate unit of drift, and scans saved renderer manifests for valid evidence. It preserves original APK provenance, verifies raw/compressed hashes and resumes at the first missing or invalid stage. A new run still checks the diagnostic service and actual renderer route. The old Start fresh label means a fresh measurement sequence; it no longer destroys the prior journal before the first new successful stage, and exported evidence is never auto-deleted. Genuine workload changes are reported by field. Keep all .pftrace.gz, renderer .log.gz, integrity JSON and PARTIAL/COMPLETE files in place; physical recovery is only possible when these survive. New APK must have compatible workload and measurement contracts.


## One-button collection (revised after Build 1049)

Use Run / resume all 7 mobile renderers from a recorded replay. App logging starts automatically if disabled; Shizuku permission is requested if needed. Leave the phone unplugged and keep the replay visible. The controller recovers available verified completed stages, restores compatible saved quality where offered, and otherwise preserves evidence from different workloads while measuring the current one. Adaptive brightness is recorded, not a reason to cancel collection. Do not interpret adaptive-brightness measurements as controlled energy comparisons.

Each advanced producer uses the already proven shell Perfetto configuration and bounded compressed export. Timed app windows gather the initial snapshot before seeking, then start after replay readiness. Per-stage receipt JSON and renderer manifests are saved under Download/Pitwall/Benchmark/J-MOB-00 through J-MOB-06. COLLECTED_UNQUALIFIED means files/logs were collected but cannot count as verified comparable stages; only valid stages are skipped on resume. Other stages continue after failures when diagnostic retirement is confirmed. Preserve all renderer files, including receipts and archive integrity sidecars, if requesting investigation. No aShell commands required. A valid build and physical validation are separate.

## Production mobile renderer after selection

Normal mobile startup uses J-MOB-03 GLES + HWUI. The old Rust engine switch is removed: Rust is always requested, with existing explicit compatibility fallback reporting. To repeat experimental comparisons, enable Settings > Diagnostics > Developer rendering experiments, then use the Rendering/Diagnostics player tabs. Turning developer mode off or restarting restores 03. The all-renderer benchmark remains available only in developer mode; individual traces and timed diagnostic recordings remain available normally when diagnostic logs are enabled. No existing trace files are deleted. Prior physical checkpoints may be incompatible with the new source-workload fingerprint: keep evidence for analysis, and revalidate before reuse. TV rendering settings remain independent and physically unqualified.
