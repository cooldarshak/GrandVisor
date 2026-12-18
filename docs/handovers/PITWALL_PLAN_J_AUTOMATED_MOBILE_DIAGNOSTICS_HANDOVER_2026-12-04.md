# Pitwall / the predecessor project: Plan J mobile automated diagnostics handover

**Date:** 2026-12-04, India (IST)  
**Purpose:** Paste this entire document as the starting prompt in a new chat. Continue the existing project, not a new architecture or a fresh investigation.

## 1. First task in the new chat

Connect to the existing private GitHub repository `cooldarshak/the predecessor project`, branch `feature/architecture-g-rust-stitching`. Read the current branch HEAD, this handover, the consolidated performance audit plan and Plan J documents. The source checkpoint is commit `efd1c2b6f2842d88668dbb35bd02a57b303a3cb0`, Build 1045. The handover itself is a subsequent documentation-only commit. Do not mistake that documentation commit for the APK source SHA.

At handover, the workflow-dispatch run 1045 (prior repository actions/runs/47316557197) was verified COMPLETED / SUCCESS: 60 jobs, 29 success, 31 intentionally skipped, zero failures; final APK regression and publication gate succeeded; all eight actual playback shards and all listed critical correctness jobs succeeded. Check again if the user asks for current status, because another chat could have changed the branch. Verify actual artifact availability and exact source before giving an APK link; workflow success alone is not proof of a particular artifact's availability.

Next priority is the user's physical test of the corrected unattended benchmark on the S22 Ultra. If the user provides new logs, immediately analyze them against the source/build identity and the evidence contract below. If no new test results are available, give the brief actual status and physical testing instructions, not speculative code changes or another unsolicited build. If a failure is reported, investigate all failed paths and correct the real issue in a consolidated batch. Do not choose a renderer or mark physical acceptance complete prematurely. Do not touch main.

## 2. Project context and non-negotiable constraints

- App name Pitwall / the predecessor project, Kotlin/Compose, Media3, Rust JNI native HEVC stitching. Android phone and Android TV, Android 12/API 31+ only. Architecture G is selected: native low-copy HEVC/CMAF stitching, bounded arenas and JNI direct buffers, legitimate F1 TV entitlement and Widevine, one composed stream / decoder / output in single-decoder mode. Preserve multi-decoder option as well. Rust is intended production default; benchmark Rust at 1x only.
- User is a lead business analyst, not a developer, and works from a phone, not a PC. Physical devices: Samsung Galaxy S22 Ultra SM-S908E (latest physical logs Android 16/API 36, adaptive 120Hz), TCL 55C655 low-RAM Android TV (Android 12 class, software DRM ON). Do not require manual aShell commands for routine benchmark collection. Shizuku shell permission is an optional explicit, read-only diagnostics route, not root or DRM bypass.
- Highest UI priorities are Track Map and Timing Tower; Pit Circle lower priority. Free resizing, dragging, unlocking, translucency and arbitrary overlapping map/tower/video/radio/captions/chrome are core product features, not invalid layouts. Preserve Featured, free, snap, split/grid, TV and saved named layouts. Never force docking, locking, opacity=1, hiding overlays or changing layout merely to activate a renderer. Correct stacking, input, scrolling and DPAD matter. Map labels never overlap track; angled callouts retain constant size, name below underline, stable positions and smooth movement; allow small dots and single-finger resize. Tower min width 100dp, height adjustable, changed rows only where supported.
- Preserve login/entitlement, DRM, captions, audio and commentary, per-feed quality and real selected resolution, playback/seek, controls, Google Cast and Pitwall Cast including baked map/tower/captions. Preserve all original functionality and performance. No shortcut or changing test tolerance to obtain green.
- Plan I collected broad comparative evidence (builds 1015 onward through 1031). Do not restart that architecture research. User authorized Plan J mobile first; TV physical selection/optimization follows qualified mobile evidence and explicit scope. Mobile was visually acceptable even at eight feeds, but memory, GC, frame deadlines and battery require evidence. TV map/tower slow even with one feed; video-only multifeed plays; Pitwall Cast map can lag. Google Cast previously buffered. Do not infer physical TV success from emulator success.
- Consolidated implementation and commits; no 2% incremental coding loops. CI target strict under 15 minutes total where achievable, 60-second CI performance measurements, 1x playback; reuse unchanged valid evidence only with exact source/provenance and dependencies; do not rerun irrelevant stable jobs. Distinguish CI measurements from physical diagnostic durations. Report actual wall time, not summed parallel worker durations. Never claim a 15-minute target met without measuring. No autonomous monitoring promise.

## 3. Authoritative repository references (read before changes)

1. `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` (sole consolidated engineering ledger; recent entries describe 1039–1044 physical recovery and are authoritative over older proposed designs).
2. `docs/PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md` (Plan J overall scope).
3. `docs/handovers/PITWALL_PLAN_J_MOBILE_FIRST_IMPLEMENTATION_AND_PHYSICAL_DIAGNOSTICS_2026-12-03.md` (earlier handover).
4. `docs/PITWALL_PLAN_J_MOBILE_PHYSICAL_GUIDE_2026-12-03.md` (latest physical guide includes 5-minute revision).
5. `docs/PITWALL_PLAN_J_MOBILE_CHECKPOINT_2026-12-04.md`, `docs/PITWALL_PLAN_J_PHONE_FEEDBACK_2026-12-04.md`, `docs/PITWALL_PLAN_J_MOBILE_SURFACE_COMPATIBILITY_2026-12-04.md`, `docs/PITWALL_PLAN_J_RELEASE_CI_2026-12-04.md`.
6. `.github/workflows/android-debug-apk.yml`, `scripts/pitwall_change_contract.py`, `scripts/plan_j_playback_coverage.py`, `scripts/plan_j_release_gate.py` if present (verify exact names against tree), associated tests.

Use actual current source, not outdated file names or assumptions. Kotlin production files under `app/src/main/java/app/the predecessor project/`; tests under app/src/test and app/src/androidTest. Search by basename if relocated.

## 4. Build history and fixes in this conversation

| Build | Evidence / failure | Action |
|---|---|---|
| 1037 | Physical named-profile activation failures on overlapping Featured layout; text stacking, partial diagnostics | Source fixes for settings text and viewer interaction; identified independent topmost surface constraints |
| 1038 | Failed pre-Gradle change contract | Update consolidated performance ledger as well as tests for production changes |
| 1039 | Compiled; all eight playback jobs including 64 overlap cases passed; API31/API36 correctness failed HWUI first-draw timeout | Embedded ComposeView/HWUI frame-commit proof, Shizuku read-only snapshots and 60s system trace; next-frame scheduling fix |
| 1040 | Phone correctness and playback passed; TV baked Cast seek pixel mismatch | Transparent TextureView production raw GLES, layered combined composition, advanced native/ART traces, strict 176 overlap cases; Cast seek generation/source readiness gates added next |
| 1041 | Cast seek test passed; low-RAM TV legacy independent HWUI surface recreation timed out | Fix bounded callback rearm and retirement in both independent and embedded hosts |
| 1042 | Green; physical named experimental profiles activated, advanced diagnostics still failed | Add automated benchmark and detailed Shizuku errors, improve snapshots and battery-gauge qualification |
| 1043 | Compiled, correctness passed; overlapping 5/7-feed shards FIRST_DRAW_TIMEOUT | Correct genuine late-commit starvation race in both hosts; preserve epoch/root/lease identity |
| 1044 | Installed physical build 1.0.2088, source c1018646; automated run saved zero stages | Deferred seek race identified; repair commit efd1c2b6, 5-minute endurance authorized |
| 1045 | Green, exact source efd1c2b6; 29 success, 31 skipped, 0 failed across 60 jobs | All existing 912 playback cases and new production seek regression retained; physical test outstanding |

Important immutable anchors:
- 1039: `50001684964639d5d33eae0f16ce5f828a23ff3a`; run 47280159417.
- 1040: `71ce84331b7e90facfd1c167f68c706ddb889483`; run 47286119964.
- 1041: `35c6dd13f291dec3e5df906b7c239b7f35649635`; run 47290132261.
- 1042: `e123b039445c8c11d6f7b4c84c49af74653ff8c9`; run 47294766128.
- 1043: `e3c3b9e8bcf6b67af295dd861760447dceda5d3c`; run 47303519159.
- 1044: `c1018646a356d989ba14194070c75f4782a10204`; run 47309711673.
- 1045: `efd1c2b6f2842d88668dbb35bd02a57b303a3cb0`; run 47316557197.
- 1045 precommit validation: 443 Python host tests passed, 19/19 Android compatibility guard reviews, coordinated change contract clean, 11 files modified. CI later green. Do not confuse these with physical trace success.

## 5. Renderer inventory and overlap guarantees

Canonical registry: `PlanJProfileRegistry.kt`. Seven fixed mobile choices, in automatic order:

| ID | Name | Actual requested design |
|---|---|---|
| J-MOB-00 | Current / Original / Standard | Saved legacy route |
| J-MOB-01 | Granular Hybrid | GLES map, HWUI tower, coordinated clock, row offscreen disabled |
| J-MOB-02 | Retained Compose | Retained map, Compose tower |
| J-MOB-03 | GLES + HWUI | GLES map, HWUI tower |
| J-MOB-04 | Game Engine + HWUI | GLES atlas + instancing, coordinated clock, fine tower, HWUI |
| J-MOB-05 | Compose + HWUI | Compose map, HWUI tower |
| J-MOB-06 | GLES + Atlas + Plain Native | GLES atlas map, plain Native tower; NOT instancing |
| J-MOB-07 | Custom Configuration | Not a fixed eighth candidate; not in unattended seven-profile schedule |

TV submenu J-TV-00 baseline, 01 preferred granular, 02 GLES/HWUI, 03 GLES+Atlas+Instancing+Native, 04 optimized game engine/HWUI, 05 Native+HWUI, 07 Custom. Some TV IDs alias the same mobile vector; canonicalize and avoid double-counting. TV-specific vectors available for cross-device evaluation; unattended runner currently phone-only. Original and Custom explicit Compose are not interchangeable.

Production `PlanJEmbeddedHwui.kt` uses actual embedded ComposeView hardware drawing, painter readiness (`PlanJHostedDrawProof`) and real registerFrameCommitCallback. `HudPanelSurface.kt` retains older independent surface proof/harness. Both hosts register commit before requesting next frame; rearm stale observer/callback after bounded 500ms; accept late valid callbacks for same live epoch/root, reject retired hosts, cancel on release. `PlanJRenderScope.kt` logs missing first-draw role, pending proof and leases, drains offered proof before timeout. Keep 15s scene / 10s legacy deadlines; do not fake proof. Older direct surface paths are research/legacy, not the production solution for arbitrary overlap.

`OverlaySpriteRenderer.kt`, `TrackMap.kt`, `Laptop.kt`, `HudTowerTextCapture.kt`, `PlanJMapHost.kt`, `Viewer.kt`: production raw GLES uses transparent TextureView acquisition evidence plus real GL flags. Combined uses shared timing clock and separately stacked window layers, NOT a single shared EGL context or a topmost rectangle. Native full raster still bounded by actual asset/memory caps, unsupported GL flags explicit fallback. Correct coordinate transform via localPositionOf. No forced docking action. Pixel/gesture parity on real devices still requires verification.

Cast generation fix: `BakedViewerRevisions.kt`, `BakedOwnedSpriteCanvas.kt`, `Laptop.kt`, `Viewer.kt` ensure current map clock and tower sample source/epoch readiness, sprite geometry/source match; stale root frames cannot be reused following seek. Existing strict pixel tolerance unchanged. Preserve all related tests, including `BakedCastCaptureAndroidTest`, `HudPanelParityAndroidTest`.

## 6. Latest physical failure: exact evidence and why

User uploaded:
- `pitwall-20261204-101404-287.log.txt` (first segment)
- `pitwall-20261204-102405-155.log.txt` (second segment)
- `pitwall-auto-5479-182674445.json` (run summary)

These user files are NOT being copied into GitHub. Obtain from conversation/Project file access or user reattachment when needed; no fabricated raw evidence or leaked account data. Summary schema 1; PID 5479; run ID 5479-182674445; Build 1044, version 1.0.2088; source c1018646a356d989ba14194070c75f4782a10204; Android 16 SM-S908E; three feeds, 1x, single Rust atlas, Featured, both overlays, Shizuku ready. Requested quality labels P1080, P480, P540 (do not confuse requested with actual decoded dimensions). One hardware HEVC decoder c2.qti.hevc.decoder. Start battery 86%, recorded thermal 2.

49 planned, 33 attempted, 32 explicit failures, zero saved, 17 remaining/interrupted including 33rd attempted stage. Final reason STOPPED: Playback workload changed. All 32 completed attempts: Playback position did not advance, captureId null; old qualification string SAVED_NOT_RANKED was misleading because saved=false. This is no usable benchmark, NOT poor renderer performance and NOT evidence that all 32 Shizuku commands failed. No diagnostic started. The user noticed tests switching too quickly.

Source audit: old `settle()` called `app.seekTo(3600000)`, then accepted the OLD position because it was still within the broad target interval and player was active. Archive seeks coalesce for 80ms. The benchmark took an initial position before the rewind actually dispatched. Example first NATIVE stage started at uptime 182689177; actual discontinuity approximately 88ms later, from 3613298 to 3600000ms. Next 15s were insufficient to exceed stale initial position by 3s. Repeated across stages. Log segment 2 lines 26–51 show a later actual seek from 3614467 to 3600000 at uptime 183217577, frame at 183218459, READY after 902ms, then sample position 3607518 and 3609524 with positive rendered-frame deltas (lines 108–109, 124–125); GL submit ~50fps, not scanout. There are real BufferQueue timeout/GC/UI deadline warnings too; do not conflate with benchmark admission race.

1045 change:
- `AppState.kt`: main-thread benchmarkSeekDispatch incremented only after local seek actually dispatched in seekToNow, benchmarkSeekPending from real ControlSeekBatch, benchmarkPlaybackOwner from leaderTile.
- `PlanJAutoSchedule.kt`: seekCommitted requires newer dispatch, no pending seek, target range and active player/renderer. progressed requires +3000ms and >=2 additional rendered output buffers.
- `PlanJAutoBenchmark.kt`: log SEEK_REQUEST / SEEK_COMMITTED; capture owner/position/frame baseline only after committed gate; post-seek progression 20s deadline; 10s settle after progression with same owner/dispatch. Remove duplicate first rewind; same committed-seek gate for lifecycle. READY and actual duration logged, FAILED_NOT_RANKED for failure.
- New real playback regression in each existing 1–8-feed shard `PlanJPlaybackMatrixAndroidTest.kt`: establish position 21s, queue rewind to 8s (old position still in allowed range), reject predispatch readiness, verify post-rewind frames and progression with actual player; preserve 912 original cases. JVM `PlanJAutoScheduleTest.kt` tests deferred gate. Host `test_plan_j_auto_summary.py` tests schedule/source contract.
- Battery changed 600 -> 300 seconds in schedule, manual UI, logger accepted durations, physical comparison threshold and guide. Keep older 600s records parseable; never mix unequal workload windows as matched without suitable normalization and explicit qualification.
- CI green establishes emulator regression passed; does NOT establish complete unattended orchestration or producer coverage on Samsung. Dispatch is not itself physical frame presentation. If physical issue recurs, compare actual owner, seek dispatch identity, discontinuity/first-frame and READY state, not just wait longer.

## 7. Unattended flow (latest authorized schedule)

User opens one entitled recorded race replay, selects feeds/quality/layout (may overlap), enables both Track Map and tower, Rust single decoder, 1x, local foreground full screen, logging on, >=2 GiB free storage, unplugged sufficiently charged phone, grants Shizuku once. Replay must extend beyond 1:06:30. Layout > Diagnostics > Run all 7 mobile renderers automatically. No manually entering 49 commands. App restores original renderer on finish/stop, process kill is interruption. Do not require manual profile switching.

For each of J-MOB-00 through J-MOB-06 sequentially, verify actual activation (not requested profile alone), seek to anchor 3600000ms, wait for actual seek dispatch, ready player and decoder; establish baseline, require 3s media progression and fresh decoder frames, then 10s warmup. Complete each diagnostic before starting the next, with another seek and same readiness before each stage except first already settled activation. Endurance has additional 60s trace-free quiet period and another rewind/settle. Preliminary snapshots and logger warmup are extra, not included in duration. Actual measured start can be later than 1:00:00 due to warmup and snapshots; do not claim identical exact first media frame unless verified. No concurrent expensive traces and timed windows.

| Stage | Per renderer | Across 7 |
|---|---:|---:|
| Native allocation heapprofd | 90s | 630s |
| Java object graph | 25s | 175s |
| Perfetto system | 60s | 420s |
| Functional | 30s | 210s |
| Performance | 120s | 840s |
| Battery/endurance | 300s | 2100s |
| Seek recovery | 120s | 840s |
| Total | 745s = 12m25s | 5215s = 86m55s |

49 stages, 35 minutes less than old 121m55s. Actual wall time longer; no exact finish promise. 10s is preparation, NOT the actual benchmark. During lifecycle window seek to 1:01:00 and verify recovery. Genuine cold app startup is separate, not automatically tested by this flow. Stop safely at critical thermal state, battery <=15%, low disk or changed workload/foreground/renderer. On explicit stop cancel timed window; bounded trace can finish separately, never certify stopped run. Unsupported diagnostics should log exact reason, continue only when safe. No falsely successful stage. Do not insist on a full two-hour physical run if first diagnostic already fails; user should stop and provide logs so defect is diagnosed. This is recommended triage, not new feature implementation.

## 8. Shizuku / Perfetto and battery: known remaining limitations

`PitwallShellDiagnosticsService.kt`, `ShizukuDiagnostics.kt`, `DiagnosticLogs.kt`, `PlanJBatteryCapture.kt`, `PlanJBatteryEvidence.kt`.
- User previously reported native-allocations trace failed: IllegalStateException after permission. Original UI only logged exception class, exact reason unknown. Earlier shell snapshots showed meminfo/CPU/thermal/battery/APK identity working, gfxinfo and SurfaceFlinger partial/truncated; smaps_rollup permission denied.
- Shell service uses fixed Binder protocol, shell UID 2000, caller UID/PID and pidof checks, bounded command output and timeout; no arbitrary shell commands or security policy change. In-app own smaps attempt, bounded filter before truncation, full error detail redacted and logged. Perfetto uses unique output path, documented stdin config (-c -), no precreating file in restricted dirs; producer query diagnostic not gate (lazy producer may not appear). Native 90s android.heapprofd, Java 25s android.java_hprof, system 60s linux.ftrace; caps 64 MiB, actual target PID consistency, bytes/hash and interval. MediaStore Download/Pitwall .pftrace exports. Profileable/debuggable and vendor support still need real validation. Never assert a nonempty trace proves producer data.
- If advanced trace fails in 1045, locate PLAN_J_TRACE_FAILURE and PLAN_J_SHIZUKU_CONNECTION_FAILURE, exit, timeout, bytes, actual producer message, service identity; examine permission, SELinux, target profileability, config syntax, producer coverage and file access. Respect platform permissions; no rooting/DRM changes. Validate actual native sample/table data with `scripts/plan_j_trace_export.py` and established trace utilities. Keep exact-build symbols for native allocation analysis. Avoid overlapping profiling with energy windows. Advanced traces are separate potentially intrusive measurements.
- Earlier 1037 two 120s windows (retained vs atlas/plain native): median PSS 581.303 vs 544.854 MiB (~6.3% lower), peak 639.062 vs 589.037; graphics ~237.5 vs 237.3; GL submits ~49.97 vs 49.90fps, slow UI frames ~35.7 vs 36.5%. Not a matched repeated AB/BA experiment. Charge-voltage estimate ~2.846W vs ~3.383W while reported current suggests ~2.9mW vs ~2.8mW (~1000x inconsistency). Do not infer Samsung units or rank battery. New raw recomputation rejects BATTERY_GAUGE_DISAGREEMENT while allowing separate screen qualification. Energy is whole-device estimate, not attributable app-only consumption. Never treat unavailable data as zero.
- 120Hz adaptive versus 60Hz fixed, brightness, actual source qualities, network, temperature, battery percent, charging state, same content/position/layout/audio/subtitles, load and decoder identity matter. One sequential run has order and heat bias; compare candidates with matched repeated blocks (existing guide calls for three matched AB/BA blocks). Five-minute battery windows replace old ten-minute minimum; more samples may still be needed. User wants evidence before defaults change.

## 9. How to analyze next uploaded results

Collect all rotated pitwall log segments, pitwall-auto-*.json and referenced .pftrace files. Do not rely only on summary or retained context duplicate lines. Validate source SHA, version, APK digest, device fingerprint, PID and run/capture IDs, and seal log hashes. No double counting. First establish run inventory with `scripts/plan_j_auto_summary.py` (expected 49, correct order, no duplicates or missing completed stages). Saved != qualified. Verify actual per-stage durations and START/END, captureId, trace file/hash/producer, seek requests and commits, READY events, activation and effective flags (original or activated), no unexpected fallback, one Rust decoder, no hidden changes to workload. For timed windows use `scripts/plan_j_physical.py`, `scripts/plan_j_shizuku.py`, `scripts/plan_j_seal.py`, `scripts/plan_j_compare.py`, `scripts/plan_j_lifecycle.py`. For trace exports `scripts/plan_j_trace_export.py`. Read current scripts for CLI syntax; do not guess.

Metrics per renderer: actual video decode/render counts, dropped/skipped frames, unique GL latches/submits and cadence, physical scanout only if measured, UI FrameMetrics and deadline misses, driver movement FPS, tower sample/change/render cost, CPU app and system, GPU stages vs completion, PSS/RSS/Java/native/graphics/allocator ownership, GC, BufferQueue/backpressure, buffering, seek recovery, responsiveness, resource retirement and growth, thermal, battery current/voltage/charge/energy/gauge agreement. Compare median/p95/peak, normalized rates and coverage, not raw totals for unequal durations. Do not add overlapping memory accounting categories or equate GL swap to physical presentation. Include confidence/missing reasons. The 1044 failed auto run is excluded from ranking. Physical 1042 named activation evidence not proof of stable final version or a winner.

Present table with Original and all six fixed candidates, successful/failed/skipped/incomplete per diagnostic; matched workload/actual route; memory, FPS, UI, CPU/GPU, thermal/battery, caveats. Identify primary/secondary candidate only when evidence warrants. User previously asked if 100% sure; answer honestly and distinguish code, CI, physical verification. If new physical logs missing, do not invent conclusions.

## 10. CI / connector operating instructions

Use connected GitHub/Composio tools, not public web for private repo. Discover current schemas. Current source was modified using Composio remote workbench session swim (if persisted, root /tmp/planj1036/cooldarshak-the predecessor project-d4b13e5; may be stale or absent in new chat; reload exact current HEAD). Avoid reliance on session state. GitHub wrapper fetch_workflow_run_jobs returns first page only; use GITHUB_LIST_JOBS_FOR_A_WORKFLOW_RUN with per_page=100 and pagination for full inventory. fetch_workflow_job_logs for each failure; list and download artifacts for exact logs. Inspect all failure causes, distinguish downstream publication blocker. Reuse only exact compatible artifact provenance. New production source normally requires exact-source release proof. Do not submit another build just because handover was committed. Documentation-only changes do not trigger this workflow on Architecture G.

For production change: check actual HEAD, create consolidated tree/commit with correct parent, inspect diff, compare-and-swap branch update with expected SHA (no force); no main. Mandatory `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` and tests update for production changes. Before commit run `python3 -m unittest discover -s scripts -p 'test_*.py'` (1045 443 passed in ~48s) and validate_change_set(changed_paths), Android12 guard review, relevant syntax checks. Host tests are not Android runtime. Retain release gates, actual Android unit tests, critical correctness API31/API36/TV, route/ownership soak and 912 playback cases (736 original +176 named/representative Custom overlaps = 8 feed shards). Only explicit hardware capability fallback where authorized; never hide geometry/activation failure. Check real output, not merely workflow start.

Last verified dispatch inputs, via GITHUB_CREATE_A_WORKFLOW_DISPATCH_EVENT on android-debug-apk.yml ref feature/architecture-g-rust-stitching: plan_i_phase=plan-j-release, android_emulator_proof_only=true, rust_feed_matrix_proof=true, rust_adaptive_proof=false, hud_deep_proof=false, host_proof_only=false, android_unit_proof_only=false, android_test_layout=parallel, rust_research_tier=focused. Verify workflow input definitions before reuse, including actual publication gate behavior. No need for new dispatch until required. User wants strict under 15 min; inspect bottlenecks before any changes, preserve necessary coverage. Continue failed/skipped/dependent exact-source jobs when appropriate, not unsafe artifact substitution.

## 11. Pending acceptance checklist

- [x] 1045 exact-source CI passed, including new actual-playback deferred-seek regression.
- [ ] Confirm actual downloadable APK artifact and install exact 1045 source on phone.
- [ ] Confirm real first stage lasts 90 seconds (or precise unsupported/failure status); no erroneous 10–15 second loop.
- [ ] Check all 49 outcomes and correct five-minute endurance in physical run, trace validation, actual capture boundaries, preservation/restoration and safety stops.
- [ ] Verify advanced Shizuku trace permissions and producer content, not simply export. Investigate detailed failure if still present.
- [ ] Verify battery gauge agreement; if inconclusive, do not rank energy; design fair matched follow-ups.
- [ ] Validate all seven named profiles with real overlap, touch/resize/labels/captions and actual renderer activation. Representative Custom and TV cross-device physical evidence separately.
- [ ] Analyze matched mobile evidence and propose primary/secondary only after qualified data. No default promotion without owner decision.
- [ ] Continue Plan J TV, casting and event work according to authoritative plan and user authorization after mobile checkpoint. Keep overtake popup (1s), DPAD, cast baked overlay and commentary obligations visible; do not assume complete.
- [ ] True cold startup, physical scanout, vendor GPU flags, full raster budget behavior and repeated energy trials remain distinct acceptance tasks.

End of handover. Start by verifying the current repository and Build 1045 checkpoint, then respond to the user's next specific request. Do not silently rerun Plan I, claim completion based on host source tests, or trigger new builds merely to check status.
