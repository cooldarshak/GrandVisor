# Pitwall Plan SF — Progressive playback, transition correctness and performance

**Date:** 2026-12-08  
**Branch:** `feature/architecture-g-rust-stitching`  
**Baseline:** Build 1128, `90c91298275318fe7acdeff6a9286d0c046761e3`  
**Scope:** SF-01 through SF-29 inclusive.  
**Status:** SF-01 source implemented. Host geometry and applicable phone/TV Android emulator checks passed on run #1130. Physical acceptance is outstanding. SF-02 source and regression tests are committed for the next consolidated CI run. SF-03 source changes and regressions are committed for consolidated CI; exact-source compilation and physical acceptance remain pending. SF-04 through SF-29 are open.

## 1. Objective and non-negotiable requirements

Resolve both the earlier Build 1126 lag and the Build 1128 feed-transition corruption, incorrect single-feed sizing and missing real progressive playback. Target near-instant playback for cold and warm startup, add/remove feeds, and seeks; report actual millisecond timings instead of assuming a transport change improves them. Smoothness, correct pictures, selected video quality and bounded resources must coexist.

- Architecture G / Rust stitching remains mandatory for production compositions; no JVM stitching or hidden fallback. One video decoder by default, including handoffs; never acquire an extra video decoder just to hide a transition. Preserve supported multiple-decoder mode as a separate user choice.
- Preserve authorized F1 TV entitlement, Widevine/security requirements, audio/commentary, subtitles, per-feed quality selection, playback speed and existing recovery semantics. Fail closed on invalid native output, never bypass DRM.
- Preserve phone/Android TV parity (Android 12+), independent renderer preferences, Google Cast and Pitwall Cast, DPAD navigation, manual free arrangement, Snap, named/saved layouts, map/tower position and size, and intentional overlap. Map/tower smoothness is a priority. Do not impose a new keep-clear rule on intentionally overlapping overlays.
- Use current mobile renderer J-MOB-03 as the reference, with actual TV configurations independent. No renderer or feature removal as a shortcut. No automatic quality reduction to obtain a passing benchmark.
- Keep the focused player Layout > Diagnostics > Run automatic progressive Rust playback test, separate from the long Plan R profile comparison.
- Implement as a consolidated correction batch, using existing compatible artifacts and evidence where input identity permits. Target CI APK availability under 15 minutes, with a 20-minute upper goal from prior instructions; don't silently skip required gates to meet timing. Explicitly label diagnostic-only APKs as such.
- No assertion of 100% completion from static wiring, a green compilation, decoder FPS, or a scenario runner's COMPLETE status alone.

## 2. Evidence from physical tests

### 2.1 Build 1126: earlier slow, laggy application

Source commit `4e28ab3ec1e9dc92fd15364a968019f44e824be9`; signed app recovered through Build 1127. Samsung SM-S908E, Android 16, Wi-Fi, J-MOB-03, FEATURED, timing tower and track map enabled; one 1080p main plus three 540p feeds.

Evidence files:
- `pitwall-20261208-013406-513.log.txt`
- `pitwall-20261208-014407-718.log.txt`
- `pitwall-plan-r-497430009-stage-1.json`
- `pitwall-plan-r-497430009-stage-2.json`
- `pitwall-plan-r-497430009-stage-3.json`

| Metric | Standard | HTTP/1.1 | HTTP/2 |
|---|---:|---:|---:|
| Startup (ms) | 10240 | 7215 (unqualified) | Incomplete |
| Seek ready (ms) | 940 | 5318 | N/A |
| Median first byte (ms) | 654 | 112 | 529 |
| Transfer P95 (ms) | 2509 | 2186 | 3627 |
| Codec output FPS | ~50 | ~50 | Unqualified |
| Decoder drops in measured steady windows | 0 | 0 | Unqualified |
| Slow UI frames | 28.2% | 33.5% | 29.5% |
| UI frame P95 (ms, bucket upper bound) | 23 | 30 | 45 |
| Mean measured GPU frame time (ms) | 2.20 | 2.25 | 2.24 |
| Map render submission rate (Hz) | 52.1 | 52.1 | 48.1 |
| Maximum map render/swap time (ms) | 25 | 13.5 | 61.5 |

HTTP/2 stopped during the steady window after a workload/diagnostics change. The full comparison did not reach the progressive profile. Do not interpret these partial results as a profile ranking or evidence of progressive failure.

Earlier log review identified:
- Worst UI frame 2441 ms at approximately 07:14:27, before the composed decoder was running: animation/callback phase about 1864 ms, draw about 318 ms, remaining elapsed about 259 ms. At 120 Hz the nominal frame interval is 8.33 ms. Replay timing initialization, feed preparation and UI changes occurred in the same period. The exact blocking callback is not established.
- Peak process PSS 785819 KiB (~767.4 MiB); graphics 411724 KiB (~402.1 MiB), about 52% of the former when compared as reported peaks. Do not treat separate peaks as a same-time decomposition without checking the samples.
- Cumulative Java allocations approximately 7.08 GiB, not live RAM; 222 collections and 14130 ms cumulative GC time (not stop-the-world pause time); severe thermal status (3). Full preparation/preflight observed up to 14598 ms.
- Repeated nonblocking BufferQueue refusals; codec output progressing does not establish physical presentation. Neither the refusals nor aggregate GPU data alone establishes the exact cause of each lost/stalled display frame.
- No reported JVM stitching fallback in these measured windows. No crash/OOM proven by these files.

### 2.2 Build 1128: automatic progressive suite and visible transition defects

Source commit `90c91298275318fe7acdeff6a9286d0c046761e3`, version 1.0.2256, S22 Ultra / Android 16. Evidence: user screenshot of single-feed geometry, automatic progressive JSON, capture id `22433-501042820` segments 1 and 2. The screenshot shows a video using roughly 60% of screen width while roughly 75% is available before the tower. Map overlap is intentional. The user also reports corrupted tiles on 8-to-4 and 8-to-1 transitions.

| Action (ms) | 1 feed | 4 feeds | 8 feeds |
|---|---:|---:|---:|
| Cold restart/composition readiness | 2151 | 7342 | 10044 |
| Forward seek | 685 | 3165 | 4129 |
| Backward seek | 642 | 2194 | 1984 |
| Codec output FPS | ~50 | ~50 | ~50 |
| Decoder drops in measured windows | 0 | 0 | 0 |
| CPU use, one-core equivalent | 136% | 160% | 169% |
| Map submission/swap rate (Hz) | 53.6 | 56.9 | 52.2 |
| Peak PSS (MiB) | 413.2 | 808.3 | 943.3 |
| Peak graphics PSS (MiB) | 113.5 | 351.1 | 415.1 |

8-to-4 readiness: 6407 ms; 4-to-1: 2034 ms. Eight-feed memory rose from roughly 579 MiB to 940 MiB in the observed minute and later fell after reduction. This is excessive growth during playback, not proof of a permanent leak.

Transition sequence from the log review:
- 08:24:29: eight-feed encoded atlas 3840 x 2176.
- 08:25:41: renderer describes eight sources but four destination windows.
- 08:25:43: replacement four-feed atlas 2880 x 2176.
- 08:25:44: codec confirms new size.
- 08:25:48 and 08:26:03: renderer still reports eight sources.

Eight sources / four windows can be legitimate while deliberately retaining an old atlas in preparation; it becomes a correctness defect when the codec has switched to the new atlas but the renderer has not. Strong evidence of stale renderer geometry; not proof of corrupted Rust bitstream. Source inspection found non-observable `FeedPlayer.archiveVodSession`, renderer ownership keyed mainly by player identity, and geometry invalidation dependent on a new scene reaching the renderer. These are candidates for correction and verification, not proof of every underlying cause.

| Progressive evidence | Observed |
|---|---:|
| Native independent progressive proofs | 45 |
| Pictures processed during network transfer | 857 |
| Network/composition overlap (ms) | 1339 |
| Independent prefix packaging probes attempted | 3 |
| Independent prefix packaging probes succeeded | 0 |
| Early local Media3 reads | 0 |
| Render callbacks before complete parent receive | 0 |
| Reported JVM stitching fallbacks | 0 |
| Controlled progressive interruption/retry | Not exercised |

The sampled F1 replay playlists do not advertise HLS parts. Inspection found three aligned IDR candidates per sampled segment (including two internal candidates); estimated earliest aligned candidate at ~3–17% of parent extent in sampled media. An IDR candidate is not proof that a standalone CMAF unit is independently valid. Investigate why prefix validation fails. The upstream parent representation is not under Pitwall's control; remove avoidable dependencies in Pitwall, not the original F1 media format. Complete-parent validation/caching/recovery may still be necessary, and protected routes retain their security requirements.

The marker `COLD_NATIVE_PREFIX_TRANSFER` was emitted despite `fullFrames=true` and `earlyNativePrefix=false`. Correct this reporting. COMPLETE meant the runner completed scheduled actions, not that tile correctness, early presentation or recovery passed.

## 3. Full work breakdown

See the implementation record below for current status. P0 = correctness or release-blocking objective; P1 = optimization required within this plan. A source-level implementation is distinct from passing automated and physical evidence.

### SF-01 — Single-feed video uses available layout space (P0)
Recalculate geometry on committed multi-to-single transitions, not old saved multiview slots. For automatic layouts, fit the largest aspect-correct 16:9 video in the available region respecting explicitly reserved tower/radio and screen bounds; do not reserve an overlapping map. Preserve user-directed custom geometry and explicit keep-clear choices; don't overwrite saved layouts. Inspect `AppState.layOut`, `layoutIfRequested`, `Layouts`, restored composition bounds and direct video/control slot agreement. Validate 8→1, 4→1, repeated transitions, portrait/landscape, TV, Snap, tower/map combinations.

### SF-02 — Make atlas session and geometry observable (P0)
Publish an observable installed atlas descriptor covering owner identity, generation, ordered source labels, exact coded/display dimensions, crop rectangles and rate. Avoid reading unobserved mutable session fields or independently mutable geometry. Verify same-player replacement triggers Viewer and both renderer bindings; distinguish pending from committed state.

### SF-03 — Atomic Rust/MediaCodec/GLES atlas synchronization (P0)
Define one generation contract across native output, Media3 format/codec ownership and scene sampling. Publish coherent descriptors; fence frames against the installed/validated generation and the matching input surface. Only retain old atlas until the new output is eligible. Do not infer format compatibility merely from dimensions or player identity. Handle rollback and retirement without an extra video decoder, and verify mismatched generations cannot become visible.

### SF-04 — Stale texture and coordinates prevention (P0)
Audit `SingleDecoderSceneView`, `ProtectedDecoderSceneView`, asynchronous latches, texture buffer sizing, readiness epoch and queued render work. Reject stale frames/callbacks after a transition. Rebind/reset when required, reuse only on proven compatible change, retain a safe last picture or explicit preparation state instead of showing wrong tiles. Test late callbacks and rapid cancel/replacement.

### SF-05 — Every supported feed transition (P0)
Exercise additions, removals, replacement/reorder and return to direct single feed across counts 1–8, including 8→4, 8→1, 4→1, 1→4, 1→8, 4→8, equal-count swaps and quality changes. Verify ordered identities, crop bounds and correct decoder/media ownership. Use real route assertions, synthetic labelled source content and physical replay. Preserve selected audio, captions and playback position.

### SF-06 — Preserve overlap, overlays and named layouts (P0)
Keep map/tower movable, resizable and independent from atlas identity. Respect intentional stacking/overlap, opacity, lock and saved geometry. Only enforce explicit reservations. Regression-test free arrangement, Snap, default and named presets, orientation, TV DPAD, and both casting paths. Do not globally alter layout defaults as a shortcut.

### SF-07 — Exact prefix packaging rejection diagnosis (P0)
Trace actual source extents, moof/mdat structure, sync flags/IDRs, timebase/cadence, signed CTS offsets, native admission, parameter sets, output geometry, first-independent-unit validation, early reader availability and cache/prefetch interaction. Record bounded redacted reason counters for each failed stage, not a single ambiguous null/zero. Match traces to the exact session/segment/epoch; reproduce with legal fixture data and observed F1 media properties. Keep strict validation; no forced acceptance.

### SF-08 — Real early native-to-Media3 delivery (P0)
Deliver independently validated native-owned units through the existing Media3 route while the parent download continues. Cover eligible cold, warm and continuous paths and native lease lifetime, bounded queues and backpressure. Use legal random-access units and ordered sample timelines, preserve captions/DRM. Demonstrate first read and actual Media3 render callback strictly before the parent receive-complete event, correlated to the same generation/segment; distinguish callback from physical presentation.

### SF-09 — Remove unnecessary complete-parent waits (P0)
Audit first-fragment preparation, stationary/moving handoff, seeking, prefetched/cached paths, repeated initialization/MPD work, and internal aligned random-access candidates. Retain full validation, caching and retry checks where genuinely required; log eligibility and each unavoidable wait. Ensure timeline continuity, cancellation, retry verification, duplicate prevention and stale generation fencing. Never claim upstream monolithic CMAF was eliminated or protected/unsupported media can always be split.

### SF-10 — Reduce post-install Media3 delay (P0)
Instrument source installation, initialization, track selection, audio/caption readiness, codec configure, first sample, first render and qualified output. Remove redundant preparation and waits; reuse compatible installed sources/decoders only when proven safe. Measure all cold/warm/add/remove/seek timings at 1× in milliseconds. Do not use an artificial fixed delay to declare readiness.

### SF-11 — Native staging, graphics and Media3 memory (P1)
Quantify arenas, progressive input copies, speculative reservations, source caches, allocator blocks, atlas buffers and graphics owners; bound and release each by generation. Reduce retained full-parent duplicates and oversized staging where safe. Preserve selected qualities, frame correctness and cancellation/recovery. Compare 1/4/8 feed peak, end, slope and post-transition retirement; report native/Java/graphics separately.

### SF-12 — BufferQueue contention and UI freezes (P1)
Correlate frame metrics, producer refusal counters, latch/presentation events and UI/RenderThread/GL scheduling with workload and generation. Distinguish nonblocking refusals from actual physical losses; locate stalls with thread-level traces. Validate long UI frames and buffer contention improve without hiding telemetry.

### SF-13 — Visual correctness in automatic tests (P0)
Extend focused automatic test to check expected source count, unique identities, atlas/source crop geometry, destination coverage and generation. Use labelled fixtures and image/visual assertions where authorized, including transitions and direct surface output. Expose per-action visual qualification and detect stale mappings; do not claim log-only checks prove screen pixels. Ensure user can stop and restore original selection/visuals.

### SF-14 — Diagnostic truth and pass criteria (P0)
Fix `COLD_NATIVE_PREFIX_TRANSFER` to require genuine early data; separate prefix packaging, reads, parent receipt, verified finalization, first-render callback and physical scanout. Report per-action PASS/FAIL/UNVERIFIED/NOT_EXERCISED/INAPPLICABLE; COMPLETE only describes run termination. Report measured early-render eligibility and actual fault injection/retry independently. Preserve redacted exact timestamps, trial, epoch and source identity; don't turn missing evidence into success.

### SF-15 — Mobile, TV, casting and mandatory Rust regressions (P0)
Run production-route, native/Kotlin, Android compilation, instrumentation and focused physical checks with clear/protected finite/rolling paths as applicable. Verify single-decoder ownership, no reachable JVM stitching fallback, failure/cancel paths, entitlement, Widevine, audio/caption selection, quality and Cast behavior. Separate authorized actual-route evidence from fixture/reference parity. Preserve both Google Cast and Pitwall Cast and Android 12+.

### SF-16 — Eliminate blocking main-thread work (P0)
Capture Perfetto/FrameTimeline/scheduler stacks and instrument replay load, state publication, feed-preparation and UI callbacks around slow frames. Move actual CPU/IO/blocking waits off the main thread; publish small immutable state in bounded updates. No speculative threading changes without ownership/cancellation proof. Verify severe freezes and input responsiveness under transitions and steady playback.

### SF-17 — Optimize replay timing initialization (P0)
Profile cache restore, decode/parse, preview/timing index creation, signal processing and state install. Reuse validated data and avoid full copies/repeated parsing; defer nonessential work without delaying or corrupting tower/map correctness. Verify real replay timing continuity, seek epochs, first-visible timing latency and resource cost.

### SF-18 — TextureView/HWUI contention (P0)
Measure actual route and compare existing capture-compatible TextureView and independent SurfaceView options where supported. Isolate video output from overlay/UI work without breaking window capture, secure output, z-order, captions, casting, replay clip or intentional overlap. Use qualified presentation/cadence data, not a blind renderer switch.

### SF-19 — BufferQueue ownership and latching (P0)
Audit dequeue/acquire/release, SurfaceTexture latch scheduling, output generation, decoder surface detach/attach and EGL retirement. Limit pending buffers and unnecessary latches; ensure no stale queue ownership, busy spin or unbounded waiting. Check frame correlation, timeouts, graphics lifetime and presentation under rapid transitions.

### SF-20 — Graphics allocations and retention (P0)
Profile actual atlas, decoder, EGL/window, HUD, GPU and capture resources; avoid duplicate owners and excess output area where layout/capture permits. Reclaim obsolete buffers/contexts and verify retirement; measure graphics PSS and visible DMA-BUF size separately from residency and GPU logical reservations. Test repeated 8→4→1 and overlays/casting.

### SF-21 — Eliminate unnecessary Java allocations and media copies (P0)
Use allocation/heap evidence to locate hot allocations, large arrays, prefix/parent copies, timing/overlay objects and JNI transfer costs. Prefer existing bounded native-owned/direct buffer routes, reusable scratch and stable structures; verify ownership and zeroization/security where required. Measure allocation rate and retained objects; do not confuse total allocated bytes with live memory.

### SF-22 — Reduce garbage collection churn (P0)
Address SF-21 root allocations and object lifetimes rather than manually forcing GC or increasing heap. Record collections/minute, GC duration, actual pause distribution, allocation rate and retained heap across matched windows. Verify responsiveness and no leak regression, including repeated transitions and long replay.

### SF-23 — CPU scheduling and worker contention (P1)
Measure main, RenderThread, GL, native stitch/fetch, media, timing and diagnostics workers; identify runnable delays, locks, oversubscription and redundant scheduling. Bound concurrency and prioritize foreground playback/render deadlines without starving audio, map/tower or background cancellation. Prove changes on both phone and low-RAM TV.

### SF-24 — Map/tower invalidation without motion regression (P0)
Keep selected renderers and shared media-clock alignment. Update only changed tower rows; cache stable track/label data; separate motion updates from expensive static work; avoid redundant Compose invalidation. Preserve all label-placement, nonoverlap with track lines, driver-dot/arrow, P1-first tower, resizing and opacity requirements. Measure motion and presentation, not just callback rates. No throttling that sacrifices visible smoothness or correctness.

### SF-25 — 60 Hz versus 120 Hz pacing (P0)
Run controlled matched trials at both display rates on phone and actual TV refresh modes; capture actual display refresh, requested rates, frame release/latch timing, intended-vsync deadlines and physical presentation. Align 50 fps media appropriately and keep HUD motion smooth. Do not assume 120 Hz always helps or force a global refresh-rate change. Preserve user settings.

### SF-26 — Thermal pressure without lowering quality (P1)
Collect thermal state, temperature, power/current/energy where available, CPU/GPU load and throttling during matched windows and endurance. Reduce unnecessary work, allocations and wakeups. Keep per-feed quality and decoder mode fixed for comparison. Distinguish policy-driven thermal behavior from actual OS status and record ambient/device conditions when known.

### SF-27 — Diagnostic collection overhead (P1)
Profile logging, snapshots, JSON, traces and aggregation on the same workload with recording on/off. Move costly collection/serialization off critical paths and use bounded sampling; retain critical transition/failure evidence, compression and prior 1 GiB trace limit preference. Preserve physical test usability and privacy. Never silence useful failures to improve apparent performance.

### SF-28 — Qualify actual physical video presentation (P0)
Distinguish codec output, release callback, texture latch, scene draw/swap, SurfaceFlinger presentation and physical scanout. Use authorized FrameTimeline/SurfaceFlinger evidence where available and physical observation; mark unsupported metrics unmeasured. Correlate same generation, timeline and output path; measure presentation cadence, stalls, drops and time to first visible correct picture. No screenshot/capture bypass of protected content.

### SF-29 — Performance regression gates (P0)
Create matched baseline/candidate measurements for startup, seeks, feed transitions, visual correctness, display cadence, memory, CPU/GPU, GC, thermals, buffer ownership and recovery. Require positive early-delivery evidence on eligible routes, no corrupted tiles and no JVM fallback. Set numeric budgets from reproducible baseline/target tests; proposed budgets require explicit confirmation if not already agreed. Block release on correctness or missing required evidence; label device-dependent or unavailable scenarios accurately. Retain artifacts, logs, provenance, test results and reproducible inputs.

## 4. Consolidated implementation order

This dependency order is proposed, not a change to the 29-item scope.

| Workstream | Items | Dependency and output |
|---|---|---|
| A — Safe layout and atlas transitions | SF-01–06 | Coherent generation/geometry contract, exact ownership and correct layout, before aggressive decoder reuse or rendering optimization |
| B — Progressive delivery | SF-07–10 | Identify rejection first, then validated early units and safe handoff/seek; retain full validation/security |
| C — Evidence and functional safeguards | SF-13–15 | Add alongside A/B; truthful qualification, native/Android regressions |
| D — Rendering and resource correction | SF-11–12, SF-16–27 | Use instrumented call-site evidence; optimize after correctness contract, preserve quality and features |
| E — End-to-end acceptance | SF-28–29 | Correlate physical presentation, run matched regressions and release gates across supported devices/routes |

Use the earlier Build 1126 evidence as lag baseline and Build 1128 as focused progressive/transition baseline. Do not treat differing workloads or incomplete benchmark stages as equivalent. Avoid repeated full builds between small corrections; one coherent batch, review source and tests before dispatch. Keep each SF item traceable to changed files, tests and actual measured evidence.

## 5. Verification matrix and evidence contract

| Dimension | Required coverage |
|---|---|
| Devices | Physical S22 Ultra and TCL Android TV class; relevant supported Android 12+ emulator fixtures |
| Playback | 1, 4, 8 feeds at 1× for 60-second steady windows; transition correctness across 1–8 counts |
| Startup | Cold direct, cold composed, warm composed; moving and stationary handoffs; add/remove |
| Seek | Forward/backward, cached/uncached, repeated and cancelled |
| Overlays | Both, map only, tower only, neither; intentional overlap and reservations |
| Media | Authorized clear/protected, finite/rolling/live as supported; report eligibility rather than silently skipping |
| Networks | Wi-Fi and cellular in separate runs; actual protocol, transport and validation recorded |
| Recovery | Controlled app-only timeout after eligible early prefix; exact retry and duplicate prevention; real network loss separately if feasible |
| Presentation | Correct source pixels, geometry, first visible picture, frame pacing, stale-generation rejection |
| Features | Audio/commentary, captions, per-feed resolution, named layouts, DPAD, Google Cast and Pitwall Cast |
| Resources | CPU, GPU, PSS, graphics, native/Java, Media3, allocation/GC, battery/thermal, owner retirement and repeated-cycle growth |

The automatic runner must cover 1/4/8, cold startup, add/remove, seeks and controlled interruption. Android network switching remains manual: run the suite separately on Wi-Fi and mobile data. A synthetic timeout is not a physical radio outage. Real physical presentation/visual qualification must remain distinct from internal counters. Record absolute timings with monotonic timestamps, build SHA, device, renderer, refresh, route, quality, overlay state, thermal state and action identity. Keep both machine-readable JSON and redacted diagnostic logs.

## 6. Definition of done

For every SF-01–SF-29 record implementation status, exact source/test references, executed results, physical evidence and unresolved constraints. Use distinct states: OPEN, IMPLEMENTED_UNVERIFIED, AUTOMATED_PASS, PHYSICAL_PASS, BLOCKED/FAILED, and NOT_APPLICABLE with justification. Do not assign fabricated completion percentages.

- No visible stale/corrupted tiles or incorrect automatic single-feed sizing on required transitions.
- Mandatory Rust production stitching, one decoder in single-decoder mode, safe cancellation/recovery and no security regression.
- Independently valid early fragments and actual Media3 render evidence before parent receipt completion on eligible media; no unsupported universal claim.
- Demonstrated improvement against matched lag/startup/memory/presentation baselines, with no quality or overlay-smoothness tradeoff hidden in the test.
- All applicable compilation, Rust and Kotlin regression, production-route and required instrumentation gates pass; physical acceptance remains explicit.
- Diagnostic APKs may be used to gather physical evidence without representing a full release pass. Reuse only artifacts whose source/input identity is proven. Do not re-sign/relabel old binaries as new code.

## 7. Implementation record

| Item | Source and automated evidence | Outstanding verification |
|---|---|---|
| SF-01 | **AUTOMATED_PASS** for host layout geometry and applicable Android integration checks on `5ff4580`. `AppState.kt`, `Layouts.kt` and `Viewer.kt` handle stale resume geometry, current reservations and the controls transform. The three new `LayoutsTest` cases reproduced the geometry defects on the 6981ecbd baseline; all 23 tests passed against the fix. The central ledger records route and build evidence. | GitHub Actions #1130 (prior repository actions/runs/47981069921) passed Android compilation and the phone/TV integration jobs containing `SingleFeedRelayoutAndroidTest`. The run failed overall when the final repair gate (prior repository actions/runs/47981069921/job/147204714967) required research results in repair mode. Confirm actual phone/TV presentation on 8→1, 4→1 and 2→1, both removal routes, manual or named layouts, protected/rolling playback and relevant cast/capture output. |
| SF-02 | **IMPLEMENTED_UNVERIFIED**. Publish one observable installed atlas descriptor after successful finite Media3 installation, or after rolling installation/geometry publication. Its generation reaches both renderer bindings even when the player and atlas dimensions are unchanged. Descriptor regressions cover generation, ordered labels, crops and layout-only changes. | Run Android compilation and regressions in the next consolidated GitHub Actions run. Validate same-player feed changes on device. |
| SF-03 through SF-29 | **OPEN** | The Build 1128 atlas corruption, lack of qualified early delivery, lag and physical acceptance remain tracked by their original requirements. |


## SF-03 source continuation — 2026-12-08

Source implementation in this consolidated change:
- Finite Rust archive descriptors carry the session-specific DASH representation identity already used by the validated archive MPD. Rolling protected/clear sources receive unique representation and MediaItem identities; ordinary compatible rolling refreshes keep their identity and decoder input.
- The installed generation is armed at Media3 source dispatch, before another atlas can reach an old renderer. The Viewer creates a separate input owner per descriptor generation, including equal-size reorder and crop replacements; layout-only movement retains its owner. The old generation cannot sample the replacement. Both GLES backends and the baked Cast texture route check the exact installed generation, bound surface, Media3 output acknowledgement, unique frame timestamp and representation plus coded/display size. No extra video player/decoder is acquired. Native output validation and Widevine ownership are unchanged.
- A changed rolling atlas prepares a separate validated source while the existing source plays, preserves the DASH clock anchor, admits the exact current position and verifies the real replacement timeline before resuming. Failure follows the existing recovery/rollback path rather than clamping to unrelated content or relabelling queued pictures. Same-session audio changes keep the existing atlas descriptor.
- Added bounded frame metadata and successful EGL submission evidence; no physical scanout claim. Host regression sources cover same-size reordered generations, reused PTS, stale surfaces, rollback, missing/wrong format, late owner callbacks, exact rolling clock/window conversion and submission evidence. Existing real production playback matrix now requires the installed generation to be submitted by GLES on composed fixtures.

Verification: source changes and regression sources only. No local Gradle/Rust build or test; no new APK build dispatched as requested. Run the consolidated exact-source GitHub Actions Android/host/native gates and real phone/TV/cast protected and clear transitions. Device-specific SurfaceTexture timestamp and Format identity behaviour, rolling clock replacement, actual decoder reuse, visual correctness and physical smoothness are not yet qualified. SF-04 onward and the other Plan S/SF acceptance records remain separate.

## Cloud continuation — source checkpoint from 2576deb9

SF-03/04 additional source safeguards: all frame correlation resets invalidate atlas submission evidence, stale callbacks cannot finish a new handoff, and fixture-only zero generations cannot authorize installed-atlas sampling. SF-05/13/14 additional implementation: all available directed feed-count transitions, equal-count substitutions and selected quality changes are scheduled after the three steady windows, with independent metadata/geometry and readiness verdicts. SF-08 records upstream receipt for both cold timeline admission paths and rejects contradictory render timestamps. SF-21/22/27 reduce diagnostic allocation frequency and add off-main cumulative ART counters. SF-29 introduces a conservative focused-report gate with matched-declared-workload comparison; never claims physical or release acceptance. These are source changes, not physical closures. See the central ledger for source provenance and executed checks once the consolidated validation finishes. All original acceptance rows and screenshot priorities are retained.
