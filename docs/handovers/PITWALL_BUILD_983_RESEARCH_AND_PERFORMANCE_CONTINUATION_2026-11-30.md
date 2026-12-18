# Pitwall F1 TV — Build 983 research and performance continuation
Date: 2026-11-30. This file is the complete starting prompt for a new research/engineering chat. It is a documentation-only handover, not authorization to make further changes.

## 1. Instructions to the new chat

Read this entire file, then read the complete master plan at `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` (including its historical evidence and B972-R/R4 appendices), the earlier handover `docs/handovers/PITWALL_BUILD_975_B972_R4_FULL_SCOPE_CONTINUATION_2026-11-30.md`, their referenced handovers, actual source, tests and relevant commits. Do not merely summarize the previous chat. Verify live branch HEAD, CI outcomes, exact source SHA, and actual retained artifacts before making claims.

The user wants a fresh, thorough, evidence-led research and analysis exercise to find solutions to our remaining performance and reliability issues. Search primary Android/AOSP, Media3, Khronos/EGL/GLES, Rust/JNI, Perfetto, public engineering articles from video streaming companies, and relevant open-source projects worldwide. Inspect actual implementations and licenses where relevant. Explain which techniques can be applied to Pitwall's real pipeline, why they would help, and what quantitative experiment could disprove each hypothesis. Distinguish documented practice from inference. Do not claim that Netflix, YouTube, MultiViewer or another product uses an undocumented private technique.

Start with investigation, not speculative implementation. Return findings, source references, candidate solutions, risk, measurable acceptance criteria and a consolidated implementation plan mapped to existing B972/R4 IDs. Do not create a new unrelated architecture plan or add new features. Obtain explicit user approval before implementing the new proposed research-driven changes. Prior approved work is described below; this research-first request does not itself authorize changing code, defaults, main or publication policy. Do not promise background work. The user works entirely on a phone and does not have a PC.

## 2. Repository and verified baseline

- Repository: `cooldarshak/the predecessor project`.
- Active branch: `feature/architecture-g-rust-stitching`.
- Build 983 exact tested source: `2e8df08a41663b810876eaf2734ae015b02ae550`.
- Build 983 workflow: prior repository actions/runs/46417279046 — completed successfully.
- Build 983 passed M66 exact Media3 allocator host proof, M75 isolated native Rust stitching host proof, full Python/Kotlin/JVM/build job, mandatory API31 phone and constrained API31 TV instrumentation, API36 phone compatibility instrumentation and final intermediate gate. Separate JVM-boundary-only job was skipped by workflow mode, not an additional pass. API36 is compatibility coverage, not the full 44-trial API31 comparison.
- Handover commit is intentionally documentation-only and will advance HEAD beyond the tested source; do not claim CI tested the new docs commit. Check for intervening source commits.
- Build 972 on main remains protected and untouched; reference workflow prior repository actions/runs/46337808172. Do not merge, force-push, rebase, rename or publish a distributable APK without appropriate approval.
- Intermediate CI uses `.github/workflows/android-debug-apk.yml` with `android_emulator_proof_only=true`, `android_unit_proof_only=false`, `host_proof_only=false`. Assembly/encrypted staging and test-only gate do not mean a distributable APK was released.
- Build 983 is a green development baseline, not physical-device acceptance or sign-off of all B972/R4 requirements.

## 3. Non-negotiable requirements and environment

Preserve the legitimate F1 TV login/entitlement, Widevine, software DRM setting required by TCL, audio programme selection/commentary, captions, playback controls, layout/presets/resize/DPAD, both single- and multiple-decoder modes, Android phone and TV parity, Google Cast and Pitwall Cast. Preserve Architecture G: on-device HEVC/CMAF stitching using bounded native Rust arenas, JNI direct buffers, one Media3/MediaCodec video decoder and a composed output surface. Kotlin/Compose UI remains; no rewrite, paid OpenF1, DRM weakening, protected-surface readback or unnecessary decoder/transcode. Keep existing device-specific workarounds. Research must preserve current functionality and be constrained by actual memory and video budgets.

- User's Samsung Galaxy S22 Ultra: SM-S908E, adaptive 120 Hz capability, test 60 Hz and adaptive/high refresh where available. Verify current OS from fresh logs; historical logs differ by OS version. User can currently test mobile only.
- TCL 55C655 Android TV: Android 12/API31, device G09, historical logs show 32-bit process, Amlogic HEVC and 60 Hz, approximately 2 GB RAM class. Exact hardware/GPU/firmware capabilities require physical evidence; do not assume a marketed chipset is confirmed. No physical TV test presently available.
- Android 12/API31 minimum supported app and benchmark OS. Preserve newer API compatibility, native armv7/arm64 and x86 emulator proof ABIs. Raising minSdk does not itself guarantee runtime speed.
- CI TV proxy: API31 Android TV x86, 32-bit guest, 2048 MB configured RAM, 2 vCPUs, SwiftShader; earlier validated MemTotal 2,015,688 KiB. Check the actual profile per run. It is NOT a Cortex-A55/Mali/Amlogic/Widevine hardware simulator. Do not infer hardware HEVC, thermal/power, graphics memory bandwidth or secure scanout from it.
- Performance objective: smooth, stable video first (50 fps source where available, 1x and 1.5x, seeks, layout changes), low RAM, smooth map dots and attached labels, timely accurate tower, robust Cast. Preserve the existing fixed angled label callouts, legibility and smooth movement. Do not add a new SignalR topic or telemetry/strategy feature: user explicitly deferred that research.

## 4. Recent implementation and CI lineage

Read actual commits, not just their descriptions. Key runs and commits:
- 978 (46391926863): API31 comparison failed generation-scoped rendered counters. 0af0f1e replaced the invalid subtraction with independent real frame metadata and fresh EGL submissions. 979 (46395601349): TV and API36 passed; API31 phone clear TextureView recreation test failed. e2337ab corrected test initial pause and attachment/seek ordering; 980 (46399864461) all mandatory gates passed.
- 03b39b9: exact duplicate retained-frame suppression, stable tower layout identity, transparent base region crop, adjacent GLES sprite batching with original painter order, bounded vertex storage.
- ec6cf96: expanded paired comparisons to independent map, tower, both, video-only workloads.
- 12dd1fe: replay HTTP establishment overlaps authoritative clock resolution, position spool throttling and avoid joined prefix copy. Run 981 (46405666263) green.
- 5ae18e7: obsolete pre-31 PiP/alarm/surface hint branches removed.
- c414b6b: idempotent duplicate surfaceCreated acknowledgement.
- d6b5e78: recorder acquisition/release off Main, generation-safe live connection and bounded SignalR ingress (128 items, 8 Mi UTF-16 characters; reconnect on overflow rather than discard individual deltas).
- 940d489: asynchronous diagnostic logging controls, bounded mailbox. Run 982 (46410904664) green.
- 86397ed: remaining three identified explicit obsolete SDK checks removed and Build 982 benchmark evidence recorded; retain newer guards and hardware checks.
- 5ed0692: distinct track/edge/pit/tower labels for native/GLES stage diagnostics.
- 6028ae8: Perfetto trace CPU interval clipping, app-owned trace stages.
- 17ec107: CAF WebGL cached geometry, skip unchanged picture redraws; no full browser timing overlays.
- e17b76f: mandatory source regression for panel-specific role wiring.
- 2e8df08: optional one-current-segment warmup before freezing a visible advancing clear archive fallback; final frozen target remains authoritative. No increased cache capacity/decoder count, possible one extra fetch, no proof of faster real F1 startup.
- Build 983 green at 2e8df08. No new SignalR features, Compose still default.

## 5. Raw benchmark evidence (recalculated directly from ZIPs)

Download authenticated GitHub Actions artifacts, do not substitute summaries or unrelated runs. Artifacts may expire; verify availability, report gaps rather than fabricate data. Archive them locally if available. Source links:
| Build | Run ID | TV API31 artifact | Phone API31 artifact |
|---|---:|---:|---:|
| 979 | 46395601349 | 15367998203 | not used in this comparison |
| 981 | 46405666263 | 15372424088 | 15372238742 |
| 982 | 46410904664 | 15375598806 | 15376163394 |
| 983 | 46417279046 | 15379785397 | 15378816567 |

Build 983 links: TV raw reports (prior repository actions/runs/46417279046/artifacts/15379785397), phone raw reports (prior repository actions/runs/46417279046/artifacts/15378816567), Android12 source inventory (prior repository actions/runs/46417279046/artifacts/15377668779), APK footprint/R8/dependencies (prior repository actions/runs/46417279046/artifacts/15377344246), unit reports (prior repository actions/runs/46417279046/artifacts/15377294400).

Files inside instrumentation ZIPs: `pitwall-overlay-production-tv31-lowram.txt`, corresponding `-MAP.txt`, `-TOWER.txt`, `-OFF.txt`, phone31 equivalents, RenderNode/instrumentation logs and emulator profile where present. Parse only actual PitwallOverlayTrial records from production scope reports, not duplicate copies in combined logs. Build 979 has 18 BOTH trials; 981 onward has 18 BOTH + 18 MAP + 6 TOWER + 2 OFF = 44 per API31 guest. Real production map/tower functions driven by seeded 22-driver/22-row synthetic data with two-tile clear HEVC playback, real Media3 callbacks and fresh EGL submissions. 1x phase approximately 1.5s, pause, seek, 1.5x phase approximately 4s; actual phase durations in later rows. Track/edge/pit modes, Compose, Native View+RenderNode, GLES dedicated thread with hints off/on. Default Compose; static/event layers still Compose in candidates. Native/GLES are alternate foreground renderers, not wholesale rewrites.

Tables below: arithmetic mean of trial-level P95 window TOTAL_DURATION (ms), not pooled percentile; exclude hints=true, combined/map n=6 Compose, n=6 Native, n=3 GLES; tower n=2/2/1. OFF n=2 has no host-window metrics; unavailable is not zero misses or zero frame time. CPU is total process CPU ms / elapsed ms, one core=100%; PSS is mean after-trial KiB/1024. Window deadline misses are weighted by reports, not decoder or physical display drops. Fresh submission counts are independent actual EGL submissions, not guaranteed physical scanout; phase elapsed times are needed for rate calculations. Cumulative decoder counters are generation-scoped and cannot be naively differenced across seek/repeat.

### Combined TV P95, all 3 map modes
| Build | Compose | Native | GLES |
|---|---:|---:|---:|
| 979 | 413.0 | 410.6 | 403.8 |
| 981 | 381.0 | 348.7 | 327.9 |
| 982 | 670.7 | 532.1 | 538.2 |
| 983 | 339.9 | 335.1 | 323.0 |

### Build 983 TV full summary
| Scope/backend | n | P95 ms | PSS MiB | CPU % | Fresh 1x | Fresh 1.5x | Window misses % |
|---|---:|---:|---:|---:|---:|---:|---:|
| BOTH Compose | 6 | 339.9 | 184.1 | 108.3 | 15.2 | 40.0 | 95.0 |
| BOTH Native | 6 | 335.1 | 183.0 | 106.7 | 15.8 | 40.7 | 95.7 |
| BOTH GLES | 3 | 323.0 | 190.7 | 115.3 | 13.7 | 32.3 | 97.1 |
| MAP Compose | 6 | 245.6 | 170.3 | 98.4 | 14.3 | 36.2 | 90.9 |
| MAP Native | 6 | 257.4 | 172.8 | 96.6 | 14.3 | 36.3 | 89.6 |
| MAP GLES | 3 | 273.1 | 177.4 | 109.0 | 12.7 | 34.0 | 99.1 |
| TOWER Compose | 2 | 170.0 | 177.7 | 96.8 | 27.0 | 66.5 | 100.0 |
| TOWER Native | 2 | 139.1 | 178.9 | 85.8 | 27.5 | 73.5 | 100.0 |
| TOWER GLES | 1 | 120.3 | 180.7 | 92.8 | 23.0 | 59.0 | 87.7 |
| OFF Compose | 2 | unavailable | 156.0 | 63.1 | 33.5 | 90.0 | unavailable |

### Mobile API31 comparison
| Scope/backend | 981 P95 | 982 P95 | 983 P95 | 983 PSS MiB | 983 fresh 1.5x |
|---|---:|---:|---:|---:|---:|
| BOTH Compose | 383.8 | 245.6 | 267.8 | 179.2 | 28.8 |
| BOTH Native | 314.1 | 247.6 | 269.8 | 182.1 | 30.7 |
| BOTH GLES | 300.7 | 228.8 | 240.0 | 187.6 | 26.7 |
| MAP Compose | 236.4 | 189.7 | 199.6 | 163.2 | 27.7 |
| MAP Native | 224.6 | 188.3 | 183.5 | 169.4 | 28.0 |
| MAP GLES | 220.2 | 172.7 | 195.0 | 171.0 | 27.7 |
| TOWER Compose | 281.1 | 170.3 | 119.6 | 172.3 | 64.5 |
| TOWER Native | 156.2 | 156.9 | 94.5 | 177.0 | 71.0 |
| TOWER GLES | 123.3 | 147.2 | 87.5 | 182.8 | 48.0 |
| OFF Compose | unavailable | unavailable | unavailable | 152.7 | 93.0 |

Interpretation:
- Latest TV window P95 improved versus 982 by 37–49%, but 983 BOTH fresh 1.5x submissions are LOWER than 982 (Compose 48.3→40.0; Native 48.3→40.7; GLES 40.7→32.3). Never call this a net video improvement based on window frame time. Even 981→983 is not consistently favorable.
- Native tower is most promising: TV tower-only P95 ~18% lower than Compose, CPU 85.8 vs 96.8%, fresh 1.5x 73.5 vs 66.5. GLES tower P95 lower again but fewer video submissions than Native or Compose. Native combined PSS essentially stable vs 982; GLES costs additional PSS and CPU in this fixture.
- TV map-only Compose has best P95, Native slightly lower CPU and marginally higher video submissions; GLES worse. Map workload seems the stronger bottleneck, but independent samples are short and shared software-emulator scheduling confounds causal attribution.
- Mobile tower P95 improves vs 982; combined mobile P95 regresses. Near-100% UI deadline misses show severe proxy load, not hardware acceptance. Graphics PSS reported zero; unavailable, not no graphics allocation. ADPF hint capability was unavailable in prior TV trial; inspect raw availability and avoid claiming power improvement.
- No matched Build 972 direct benchmark, no physical 50fps evidence, no thermal/power or 4K hardware proof, no real F1 archive startup, Cast buffering, or historical ANR root-cause proof. Compare exact same variant/config and matched exposure; never count zero/unavailable metrics as success.

## 6. Remaining workstreams — retain existing IDs

This status distinguishes implemented source from remaining engineering and evidence. Read actual master plan for full scope. All 21 are NOT coding-complete.
| ID | Current state and next research question |
|---|---|
| B972-01 | Three map modes supported by all candidates; investigate sampling/projection/label placement/static flags/alpha, per-panel compositing, unnecessary redraw, pixel/interaction parity, load under real video. |
| B972-02 | Bounded ANR evidence and Main-blocking fixes exist; inspect historical/new traces and source-proven lock contention. No proven historical root cause. |
| B972-03 | Receiver-centred clock epoch/RTT/seek/speed coverage exists; validate bounded prediction coverage and timing delta with actual receiver. |
| B972-04 | Replay index/spool/geometry reuse and parallel connection implemented; measure real cold/warm startup, partial publication, cache and data readiness. |
| B972-05 | Tower region caching and alternative panel renderers exist; dirty-row parity, scrolling, resizing, font/opacity, native vs GLES cost and long-run behavior. |
| B972-06 | Timestamp-valid seek publication implemented; stress repeated seeks/preview and stale generations. |
| B972-07 | HLS behind-live-window and retention fixes, bounded relay response; repeated recovery/endurance and real receiver behavior. |
| B972-08 | Cast lifecycle and ownership fixes; foreground-service screen-off/controller-only, reconnect, load replacement and resource retirement. |
| B972-09 | Google CAF full timing overlays still incomplete. Research capability-gated authorized clear route, registration, bounded versioned geometry/table/motion, media-time interpolation, explicit acknowledgement and fallback. Preserve consent for video-only; never bypass DRM or assume CAF registration. |
| B972-10 | Startup stages and optional handoff warmup exist; identify actual dominant latency, prevent additional decoder or excessive fetching, measure real startup. |
| B972-11 | BufferQueue lifecycle and timing probes exist; audit producer/consumer ownership, backpressure, detach/reattach and independent latch; distinguish counters from queue depth. |
| B972-12 | Capture pacing implemented; verify overload, FBO ownership and audio/video sync, no duplicate video work. |
| B972-13 | Retry staggering, bounded live queue and reconnect implemented; test concurrent retries/outages, cancellation and recovery; process-wide bounds not proven. |
| R4-01 | Identified explicit obsolete SDK guards removed; manually inspect reflection, annotations and legacy dependencies; preserve newer/device-specific checks. |
| R4-02 | Alternative rendering and 44-trial benchmark implemented; strengthen matched comparisons, parity and attribution. |
| R4-03 | Optional ADPF owner-thread hints implemented, default off; actual supported device benefit/thermal/power unresolved. |
| R4-04 | Refresh/frame pacing and trace analysis partly implemented; physical 50/60/120Hz and compositor/decoder correlation unresolved. |
| R4-05 | Surface lifetime fixes and inventory; audit secure/nonsecure lifecycle, decoder ownership, release and UI visibility; no speculative SurfaceControl switch. |
| R4-06 | Bounded memory/duplicate work/thread fixes; allocation and GPU ownership audit incomplete, prove low RAM, no regression. |
| R4-07 | Actual footprint, R8 mapping, dependency and ABI inventory artifacts generated; manual keep/JNI/reflection/variant/upgrade audit incomplete. APK size != runtime RAM. |
| R4-08 | Mandatory emulator/host gates expanded and green; stronger fidelity/endurance/hybrid experiments and physical acceptance still required. |

## 7. Research priorities and decision rules

1. Start with video-first causal profiling, not further blanket renderer rewrites. Examine raw stage logs by actual track/edge/pit/tower owner, phase durations, sampled/recorded/uploaded/overwritten counts, CPU/GC/PSS, frame metrics, EGL wait and decoder fresh output. Identify whether projection/label/text, UI traversal, texture upload/overdraw, shared EGL/display contention or emulated decoding is limiting each workload. Do not treat all map modes as identical.
2. Evaluate the **unimplemented/unapproved hybrid hypothesis**: Compose map + Native View/RenderNode tower (also compare reverse and GLES where justified). Independent measurements suggest Native tower could help without the additional GL worker/texture cost. Do not promote it from isolated tests. Design a reversible per-panel configuration and matched within-run paired trials against Compose+Compose, Native+Native, GLES+GLES, OFF/MAP/TOWER controls. Balance trial order, repeat runs, record actual host/guest constraints, randomized/paired comparison and variability, not a single best run. Preserve existing renderer fallback and behavior. Consider whether retaining static layers, event-driven dirty regions, interpolation only when data moves, or bounded update scheduling helps more than switching APIs.
3. Investigate actual Android frame pacing/SurfaceFlinger, HEVC decoder/BufferQueue, EGL and RenderThread ownership. Consult AOSP/Android documentation and working examples. Distinguish decoded timestamps, latch, successful EGL swap, compositor actual presentation, and display scanout. Never delay buffer release or trade audio/DRM for apparent UI smoothness. Examine high-refresh cadence and 1.5x thinning without introducing video starvation.
4. Investigate memory and long-lived owners from real allocations, PSS and graphics evidence. Earlier project historical memory regressions should be read from source handovers, not directly compared to these much smaller synthetic trials. Inspect cache bounds, bitmap and texture ownership, copy/retire patterns, main-thread writer locks, archive and cast queue lifetimes. Prior M60–M75 speculative settings did not produce accepted benefits; avoid reintroducing ineffective settings or repeating failed work.
5. Investigate B972-09, B972-10, B972-02 and R4-07 remaining gaps explicitly. Separate genuine source fixes from external prerequisites or missing physical evidence. No blanket closure because tests pass.
6. Produce an actionable consolidated plan: for every proposed change give source file/symbol, evidence, hypothesis, expected trade-off, preserved functionality, implementation strategy, regression and rollback plan, experiment design, acceptance threshold, and workstream ID. Rank by probable actual benefit and confidence; reject speculative changes with no testable basis. Do not start coding merely because a solution exists.

Priority acceptance: video throughput/cadence no regression vs matched control, no additional active decoder, no loss of map/tower accuracy or feature parity, stable bounded PSS/graphics where measurable, no lifecycle/ANR/reconnect regression. Existing proposed physical gates: map CPU p95 <=4ms, tower dirty-row p95 <=2ms, receiver clock p95 <=300ms, no sustained Cast prediction saturation, no video or RAM regression. These are targets, not achieved results. Physical TV acceptance is blocked until user can test; CI proxy remains mandatory and user can test phone when an approved APK is eventually produced. No final APK publication until full approved coding scope and mandatory gates complete.

## 8. Source and testing starting points

- `app/src/main/java/app/the predecessor project/TrackMap.kt`, `PitCircle.kt`, `Laptop.kt`, `TvTowerRow.kt`, `CircuitLabels.kt`, `OverlayRetainedDrawing.kt`, `OverlayPositionSampler.kt`, `OverlayTowerSampler.kt`, `OverlaySpriteRenderer.kt`, `OverlayGlSprites.kt`, `OverlayPerformanceProbe.kt`, `OverlayWorkHint.kt`, `WindowFrameDiagnostics.kt`.
- `scene/SingleDecoderSceneView.kt`, `scene/ProtectedDecoderSceneView.kt`, `scene/SceneAsyncTextureLatch.kt`, `scene/SceneFramePacing.kt`, `scene/SceneFrameCadenceGate.kt`, `scene/SceneCodecTimestampCorrelation.kt`, `DirectSurfaceLifecycle.kt`, `DirectSurfaceRecovery.kt`, `ComposedCodecBufferFactory.kt`, `FeedPlayer.kt`, `AppState.kt` under same main Java package.
- `LiveTiming.kt`, `ReplayPositionSpool.kt`, `LiveConnection.kt`, `LiveFeed.kt`, `LiveRecorder.kt`, `DiagnosticLogs.kt`, `tiled/HevcArchiveVodSession.kt`, `tiled/ArchiveCompositionStartup.kt`, `tiled/ArchiveSegmentDelivery.kt`, `tiled/NativeClearArchiveBridge.kt`.
- `cast/CastTimingPublisher.kt`, `cast/CastTimingProtocol.kt`, `cast/CastTimingLayer.kt`, `cast/CastOverlayDeliveryPolicy.kt`, `cast/local/` receiver/connection/service, `web/cast/receiver.mjs`, `web/cast/cast-scene-controller.mjs`, `web/cast/receiver-model.mjs`.
- `app/src/androidTest/java/app/the predecessor project/OverlayProductionComparisonAndroidTest.kt`, `OverlaySpriteRendererAndroidTest.kt`, scene tests and existing archive/cast instrumentation; corresponding `app/src/test/java/` regressions.
- `scripts/run_rendernode_instrumentation.sh`, `scripts/analyze_pitwall_overlay_ab.py`, `scripts/android12_audit.py`, `scripts/test_overlay_runtime_wiring.py`, relevant footprint, source inventory, macrobenchmark and workflow scripts; read actual tree to locate all supporting files.

## 9. Required first response from new chat

Report verified HEAD and latest CI, audit source and artifacts, then provide deep research results and a prioritized solution plan using the existing workstream IDs. Explicitly state what was measured, what is inferred, what still cannot be verified, what would falsify each proposed optimization, and which changes require approval. Do not automatically implement the hybrid hypothesis or any new SignalR features. Do not repeat prior unsupported claims that all 21 requirements are complete. User wants genuine progress, not endless speculative batches and optimistic green-build summaries.
