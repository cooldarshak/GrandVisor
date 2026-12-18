# Plan S: Near-instant playback — consolidated Build 1118 physical evidence and implementation plan

Date: 2026-12-07 IST. Branch: feature/architecture-g-rust-stitching.
Tested APK: 1118, 1.0.2236, commit 813f5828c09483cc5becec56d1a97e17a6fb4dc0. Prior app correction commit 1ea0c9d66fae25f1622daced328af7a4dd1d1e9b, not physically verified. Handover HEAD 2067326d09e199bf890535642f7c0a3e0da2e42d.
Prior full handover: [Build 1118 handover](handovers/PITWALL_BUILD_1118_PHYSICAL_TEST_REVIEW_AND_PLAN_S_NEAR_INSTANT_PLAYBACK_HANDOVER_2026-12-07.md).
User approved starting S-20, S-25, S-26, S-29 first, with remaining requirements retained. No build dispatch authorized in this instruction.

## 1. Objective and constraints
Netflix/YouTube/F1 TV-class near-instant first **correct moving presented picture**, startup, seek, resume, multiview creation, feed changes, quality changes, and recovery, including poor networks. Retain Architecture G, Rust intended production default, one composed HEVC stream / one legitimate Widevine session where required / one video decoder in single mode; preserve multi-decoder mode, Android 12+ phone and TV, exact manually selected quality, AUTO policy, audio/commentary, captions, authorization, layout presets, free/snap, track map callouts/geometry, timing tower, DPAD, Google Cast and Pitwall Cast. GLES + HWUI mobile baseline; TV separately qualified (TCL 55C655, software DRM ON). No architecture reset, unsafe parser relaxation, DRM bypass, invalid cached picture presented as new, or unconditional eight-worker policy. No proprietary implementation claims.

## 2. Evidence inventory and provenance
pitwall-20261207-054255-726.log.zip: five rotated logs ~21.6 MB uncompressed; PlanR.zip: 15 profile checkpoints and three aggregate JSON reports (profile, real-route observation, scenario); pitwall-system-1796626845470-d7a0d3fd-c2dc-4a2f-9450-77bbd23b4152.pftrace.gz: ~64 MB compressed. All aggregate reports identify tested 1118 source and SM-S908E Android 16. Prior missing NO_PREFETCH and NO_REUSE recovered. 14/15 playback + transitions complete, 5/15 benchmark-qualified. 15 checkpoints match aggregate. Scenario 12 cells and 51 actions. Prior evidence retained via linked handover; numbers below from consolidated review; distinguish physical presentation from codec/readiness.

## 3. Complete profile results
Four feeds, 1080p main + three 540p, 1920x2176 composed output, CLEAR_FINITE, one decoder, GLES+HWUI map+tower, 1x, 60s steady. PSS MiB. Timings ms. Sequential observational runs, not randomized.
| Profile | Restart to codec | Seek ready | Mean PSS | Qualification / steady evidence |
|---|---:|---:|---:|---|
| STANDARD | 4264 | 2259 | 551.6 | MEASURED; actual negotiated protocol unknown; 93 steady complete |
| HTTP1 | 6348 | 2309 | 562.7 | INCONCLUSIVE_PROTOCOL; 85 steady HTTP/1.1 |
| HTTP2 | 8868 | 2681 | 580.4 | INCONCLUSIVE_PROTOCOL; 87 steady h2 |
| HTTP3 | 6805 | 2565 | 590.2 | INCONCLUSIVE_PROTOCOL; actual h2, 0 h3 |
| RUST_HTTP1 | 8330 | 2723 | 596.3 | INCONCLUSIVE_PROTOCOL; 93 steady HTTP/1.1 |
| RUST_HTTP2 | 8362 | 1831 | 610.6 | INCONCLUSIVE_PROTOCOL; 90 steady h2 |
| RUST_HTTP3 | failed | N/A | N/A | INCOMPLETE; 9 opened/9 failed, 0 bytes |
| NO_PREFETCH | 8760 | 2210 | 613.8 | MEASURED |
| NO_REUSE | 5670 | 2678 | 621.7 | MEASURED; 813 ms buffering |
| SOURCE_ORDER | 4648 | 1678 | 629.7 | MEASURED |
| FULL_RUST_PROOF | 6458 | 2093 | 646.5 | INCONCLUSIVE_NATIVE; 16 exact proofs |
| PROGRESSIVE_NATIVE | 6572 | 2280 | 647.3 | INCONCLUSIVE_NATIVE_FALLBACK; 16 exact, 0 progressive |
| RANGE_2 | 6549 | 2530 | 646.5 | INCONCLUSIVE_RANGE; 8 declines, 0 assemblies |
| RANGE_4 | 27980 | 3409 | 666.7 | INCONCLUSIVE_RANGE; 19 declines, 0 assemblies, 610 ms buffering; cellular confound |
| NO_EARLY_INSPECTION | 10531 | 7588 | 660.5 | MEASURED; cellular confound |

All completed windows zero incremental decoder drops, ~3000 decoder outputs/window (not physical FPS); all 14 completed steady windows zero failed steady requests; startup failures not necessarily true network failures; use completion deltas. Standard 148 opened/closed, 138 complete, 9 partial, 1 failed, 142432647 bytes. HTTP1 128/124/2/2, 126533626 bytes. No recorded source-fragment hits. Mean graphics PSS ~246.7→331.5 MiB, mean process PSS 551.6→666.7 (+20.9%), peak 710.1. CPU 1.61–1.76 core-equivalents; battery temp 35.8→38.4 C, light→moderate thermal; energy unavailable. Map swap ~49–53 Hz, mean submission 0.62–0.89 ms; slow app-window frames ~29–33%; diagnostic identities capped at 32, ~3000 omitted samples/window. Standard provisional fastest; source order 9% slower restart, no reuse 33%, HTTP1 49%, Rust HTTP1 95%, Rust HTTP2 96%, no prefetch 105%, HTTP2 108%. No-prefetch observation supports preparation; no reuse buffering supports investigating reuse, not causal proof. FULL_RUST_PROOF is correctness overhead, not expected performance winner.

Transport implementation verified: PlanRMediaTransport.kt uses Media3 DefaultHttpDataSource.Factory for STANDARD (actual wire protocol not instrumented), separate lazy OkHttp for HTTP1/2 (h2 may negotiate h1), Cronet for HTTP3 (actual h2), Reqwest for native. Not isolated HTTP-version comparison. Rust HTTP3 native unavailable / origin recovery admission timeout / native timeout; existing scene retained. Cause unresolved (CDN/UDP/provider/config). Native pool exists per mode and roots hash, idle timeout 30s, max idle per host 3, connect/read 8s, retirement in experiment; improve not duplicate. Transfer percentiles cumulative not steady-only.
| Profile | First-byte p50 ms | Transfer p50 ms | Transfer p95 ms |
|---|---:|---:|---:|
| Standard | 76 | 591 | 2294 |
| HTTP1 | 103 | 706 | 2121 |
| HTTP2 | 503 | 872 | 1887 |
| HTTP3 | 509 | 892 | 1801 |
| Rust HTTP1 | 109 | 637 | 2507 |
| Rust HTTP2 | 411 | 864 | 1819 |
| Source order | 74 | 778 | 2228 |
| Progressive native | 92 | 612 | 2019 |

## 4. Scenario matrix, device efficiency and transitions
1/4/8 feeds at 1920x1080 / 2880x2176 / 3840x2176 respectively, one decoder; different 4-feed resolution from profile series. All 12 windows completed ~60s with ~3000 outputs, zero incremental drops. Sequential thermal/refresh variation confounds causal comparisons.
| Overlay | CPU core % 1/4/8 | PSS MiB 1/4/8 | Graphics MiB 1/4/8 |
|---|---|---|---|
| Both | 144.1/163.7/184.4 | 434.6/708.8/746.2 | 102.9/333.3/372.2 |
| Map | 135.4/160.1/178.4 | 342.0/671.1/733.1 | 73.1/301.9/361.3 |
| Tower | 98.8/135.5/157.0 | 347.3/662.7/738.4 | 71.0/301.3/360.9 |
| Neither | 70.5/109.4/148.6 | 360.3/658.9/716.9 | 66.0/292.7/350.0 |
Map swaps both 52.4/56.4/50.6 Hz, map only 58.1/59.7/53.4; tower data ~2 Hz (not animation FPS). Map apparent larger mobile CPU contributor; video graphics dominates at high count. Temperature 36.8→38.9 C; energy unavailable all cells, app power/GPU utilization not established. Earlier 1110 CPU core % both/map/tower/neither 1:147.9/137.4/76.2/73.5; 4:168.9/159.9/126.3/111.3; 8:189.6/181.2/153.2/137.5, unmatched context only.
| Overlay | 1→4 ms | 4→8 ms | Seek 1/4/8 ms |
|---|---:|---:|---|
| Both | 5079 | 13909 | 88/2631/2789 |
| Map | 3868 | 5830 | 552/1856/2242 |
| Tower | 3715 | 7131 | 363/2496/2686 |
| Neither | 4010 | 6102 | 261/1699/2256 |
Observed medians 3939.0 and 6616.5 ms. 51 actions READY, not necessarily prompt or physically presented. Quality change/restore: 1=1121/645, 4=3858/4126, 8=11744/10421 ms; replace silent feed 6013, restore 4705; composed→single 923–1181; layout 52/58, overlays 51–67. Layout changes preserve owner. Scenario pause/resume ~304–315 includes deliberate 300 ms pause; profile isPlaying 0–1 ms not visible resume. Polling 40–50 ms and seek window -1000/+10000 ms weaken fidelity.

## 5. Perfetto and raw logs
Trace ~60s, PID 7161, 39450 packets, 223.1 MB uncompressed packet payload, 16889 matched FrameTimeline starts/ends. Four-feed separate observation only, not entire matrix. Activity surface 4208 frames: 458 on time, 3750 late (89.1%); app deadline missed 1798 (42.7%), app buffer stuffing 2214 (52.6%), SF stuffing 316 (7.5%), SF CPU missed 213 (5.1%); overlapping bitmasks. Median frame duration 8.16 ms, p95 24.99. SF display 4230: 3667 on time, 546 late, 17 dropped. Not per-video frame counts. Observation 59852 ms duration, advanced 59854, 2993 incremental codec outputs, 0 new drops (5 prior), no observed buffering, CPU 184.5%, PSS 605.9, graphics 265.0, map 49.4 Hz. Trace processor unavailable/download failed; raw protobuf FrameTimeline decode used; exact scheduler/GPU/fence/layer attribution incomplete.
Across rotated logs distinct warning records: 2677 BufferQueue free-slot wait timeouts; 4434 detach-slot messages; 17 native progressive UNSUPPORTED rejections. Not equal to actual video freezes. Watchdog main-thread incidents 11:13:22 IST 2001 ms viewer/navigation, 12:29:20 1249 ms lazy list, 12:29:26 1251 ms text drawing; not confirmed OS ANRs. Final PSS PID25839 132.9 MiB, PID7161 175.1 MiB, both graphics 0; accumulation during playback, permanent leak not established.

## 6. Startup critical path and root causes
32 complete internal timelines: final fragment ready median/min/max 4002/1174/12324 ms; host installed→prepared consumption 727/341/2344; consumption→codec init 56/38/312; init→first callback 116/40/284; total internal→callback 4861/1970/14220. Medians not additive, different clock origin from external scenario.
502 group operations fetch median/p95/max 1768/3477/8455 ms; composition 53/459/864; verification 0/6/15 (resolution, not absent); total 1931/3643/8610. Four-feed 418 ops, median 7.70 MB input, max per-feed queue median 1 ms, max 979 ms, all four workers; eight-feed 84 ops, 14.43 MB, median max queue 968 ms, max 1712, 70/84 four workers and 14/84 eight. Scheduler already adaptive: low RAM/TV/thermal/headroom constraints, do not permanently force eight.
Confirmed freeze ordering: AppState.kt 4293–4320 at tested SHA pauses current programme/host BEFORE session.prepareHandoffAt; that method may fetch missing data after freeze. 21/32 cached (2–31 ms), 11/32 missing (731–4170 ms, median 1920). Existing boundary wait ≤350 ms only when successor cached. Existing prepared lease is good foundation; move network/proof before freeze, atomically acquire exact ready lease and commit against actual clock, never chase indefinitely, safe retained-owner failure. Single decoder release/replacement cannot be treated as instantaneous.
ProgressiveNetworkCapture waits for declared source buffers and reserves extra memory; can push actual prefixes but finish requires full inputs and independent matching. 0 qualified progressive proofs, 17 unsupported; distinguish overlap from partial delivery. Exact root rejection unresolved. Range 27 declines no assemblies; strong ETag and exact Content-Range required, don't relax.
Ranked causes: (1) freeze before media readiness, (2) source fetch dominates, (3) eight-feed queueing, (4) post-install Media3 consumption gap, cause unresolved, (5) progressive rejection, (6) app-window buffer stuffing, exact layer cause unresolved, (7) overlay CPU, (8) transient memory/owner churn, (9) native H3 failure, (10) range no assemblies, (11) zero recorded source cache hits, (12) watchdog stalls, (13) readiness vs presentation, (14) poor network qualification missing, (15) TV/cast missing. No permanent leak or protocol superiority inferred.

## 7. Existing implementation and outstanding RF
Targeted source audit at tested and/or current branch: AppState, FeedPlayer, ArchiveCompositionStartup, ArchivePreparedHandoff, HevcArchiveVodSession, F1ArchiveFeedCapture, F1HlsFeedCapture, PlanRMediaTransport, NativePlanRMediaSource, native media_http.rs, ArchiveNetworkParallelism, CmafHttpReader, ProgressiveNetworkCapture, NativeClearArchiveBridge, NativeClearArchiveJob, FiniteArchiveMetadataReuse, ArchiveBufferPolicy, ArchiveAheadFetch, PlanRRangeReader, HudMediaClock, SingleDecoderSceneView, PlanROverlayEvidence, PlanRProductionBenchmark. Reuse existing pools, leases, bounded caches, exact certificates, generation fences, sidecar preparation, adaptive concurrency, native engine, shared HUD clock, renderer and retirement. Audit not exhaustive.
## 6. Latest committed corrections and open issues (source 1ea0c9d)

| ID | Implemented correction | Remaining verification |
|---|---|---|
| RF-B01 | Separate clean steady-only protocol/native proof from failed startup | Verify actual report semantics, don't promote partial qualification to full pass |
| RF-B02 | Profile execution result separate from network-matched comparison | Wi-Fi/cellular/unknown classification; verify real route and network samples |
| RF-B03 | Automatic retained-scene strict Rust H3 preflight records terminal transport/timeout failure rather than repeated unavailable attempts | Exact exception/phase path, safe restoration; real H3 transport still unresolved |
| RF-B04 | Exact trial owner native failure categories | Validate cancellation/timeout/IO/admission boundaries |
| RF-B05 | Bound two failed range-entity proof probes per trial, busy/pressure declines outside budget | Verify one successful route not unfairly suppressed; no relaxed safety checks |
| RF-B06 | Range rejection reasons | Need actual new reports to establish CDN capability |
| RF-B07 | PREVIOUS_SCENE_RETAINED_JVM_BOOTSTRAP rather than USER_DISABLED for intentional defer | Verify no accidental loss of Rust preference/old owner |
| RF-B08 | Progressive decline classification, complete-native fallback distinct | Actual progressive production and original rejection unresolved |
| RF-B09 | Diagnostic overlay identity cap 32 -> 128 | Ensure omitted probes reduce and diagnostics overhead acceptable |
| RF-B10 | Tests/ledger updated | 47 relevant source checks passed; full CI still needed |

Changed production files: PlanRBenchmarkQualification.kt, PlanRProductionBenchmark.kt, PlanRProductionProfile.kt, PlanRMediaTransport.kt, NativePlanRMediaSource.kt, AppState.kt, PlanROverlayEvidence.kt, tiled/PlanRRangeReader.kt, ProgressiveNetworkCapture.kt, NativeClearArchiveBridge.kt, F1ArchiveFeedCapture.kt, F1HlsFeedCapture.kt. Changed tests: PlanRBenchmarkQualificationTest.kt, PlanRProductionProfileTest.kt, scripts/test_pitwall_production_wiring.py. Updated two ledgers. No claim of verified actual behavior from source checks alone.

Prior resource optimization commits: retain immutable ordered raster sets, batched leases and stable label raster reuse, GLES2 VBO with fallback and dirty geometry updates, atlas/instancing/cache revision fences, exact timestamp map-hit/draw sample sharing on mobile, independent TV background sampler, shared HUD media clock for standard GLES+HWUI, changed-row-only tower invalidation, hidden ticker/GL cache retirement. Preserve labels/callouts, gestures, map quality and cadence. Native complete fallback on strict progressive parser rejection with independent exact proof, workspace trim on rejected job, installed-init fence on revisiting failed sequence. Original native sequence 647 cause still not established.

Audit opportunities, NOT confirmed bugs: tower-only shared clock frequency and stationary snapshot allocations; worker/cache lifetime and hidden visibility races; graphics owner release/driver cache vs true leak; map dirty uploads may change most sprites each frame; tower text preparation ownership; progressive memory admission versus actual exact output capacity; source provenance and unsupported trailing metadata; failure accounting may include legitimate cancellation. Inspect actual implementation before changing. Do not relax buffer/DRM/CMAF safety to improve numbers.



RF-01–15 remain: cancellation/recovery; native transport; immutable ownership; BufferQueue causality; startup concurrency; retained exact handoff; map; combined overlays; native rejection; exact cache semantics; progressive execution; eight-feed seek; report persistence/cancel; EGL retry; thermal/power. R-01 through R-10W remain in acceptance ledger; particularly R01 actual presentation, R10E native network publication, R10G retirement, R10R transitions, R10T cast, R10U freeze vs preparation. No closure from source checks alone.

## 8. Industry research and feasibility
Netflix browsing-time authorized manifest/licensing preparation and foreground priority; YouTube/Google QUIC reduces cross-stream TCP blocking in suitable conditions, not universally faster; YouTube TV server composition is experience reference only, not available backend; AWS F1 TV describes synchronized HEVC tile rewriting/merging, supports architectural direction; Android Media3/Meta preload prioritization; Apple LL-HLS partial segments/preload hints when advertised. Research references to reverify: https://netflixtechblog.com/ ; https://blog.youtube/ ; https://aws.amazon.com/blogs/media/ ; https://developer.android.com/media/media3/exoplayer/preloading-media/preloadmanager ; https://developer.apple.com/documentation/http-live-streaming ; https://developer.android.com/games/sdk/frame-pacing/ . These entry points are not proof of proprietary implementation or measured comparison. No controlled comparison against official apps.
Full input group throughput floor (ms): 5 Mbps 12325/23092; 10 6163/11546; 25 2465/4618; 50 1233/2309; 100 616/1155 (4/8 feeds, 7.70/14.43 MB). Excludes RTT/loss/processing. Prepared/partial authorized media and exact reuse change critical path; cold insufficient-bandwidth targets cannot be guaranteed. Do not silently downgrade manual quality.

## 7. Full original Plan S (proposed; retain IDs and extend rather than replacing)

**Goal:** Netflix/YouTube/F1 TV-class perceived startup, playback and transition efficiency within the authorized F1 TV client-side single-decoder constraints. Improve actual end-to-end first presented moving picture, not merely network timings. Keep Plan R and RF obligations intact.

| ID | Original optimization | Priority | Investigation/acceptance direction for revision |
|---|---|---|---|
| S-01 | Persistent Rust HTTP connection pools | Critical | Audit native client lifetime by mode, roots, origin, account/network; reuse compatible pools across transitions; prove handshake reduction without stale owners |
| S-02 | Intelligent HTTP/1.1, HTTP/2 and HTTP/3 selection | Critical | Compare same real workload; adaptive production policy distinct from strict experiment; prove ALPN, fallback, backoff and network-change behavior |
| S-03 | DNS, TLS and QUIC connection prewarming | High | Authorized likely-origin only, bounded concurrent work; measure cold/warm RTT and actual reused sessions, no speculative license bypass |
| S-04 | Authorized manifest and initialization prefetch | Critical | Exact account/entitlement/URI/range/expiry/caching ownership; prepare before Play where allowed; respect no-store/no-cache/live/protected policy |
| S-05 | Predictive feed preparation | Critical | Preload selected/default likely feeds and playhead, cancellable, memory/traffic/thermal bounded; no unnecessary eight-feed speculative downloads |
| S-06 | Actual network-progressive Rust stitching | Critical | Real network prefixes, synchronized pictures, exact references and verified publication, not complete-input simulation; explain every decline |
| S-07 | Independently validated partial-fragment delivery | Critical | Only valid authorized independently decodable media boundaries; full container/slice/encryption/timing proof where required, actual useful publication before full group when supported |
| S-08 | Direct native-to-Media3 buffer delivery | Critical | Audit native lease/DirectByteBuffer/native read path and copy counters, Media3 contract, bounded lifetime and cancellation |
| S-09 | Eliminate unnecessary Kotlin/Rust byte copies | High | Count actual allocations/copies across HTTP -> JNI -> arena -> compositor -> Media3; no unsafe reuse or mutation |
| S-10 | Persistent native engine and reusable memory arenas | Critical | Exact generation reuse, avoid repeated creation without concurrent memory overload; preserve decoder/DRM fences |
| S-11 | Decoder and player reuse during feed changes | Critical | Compatible reuse only, no extra decoder in single mode, preserve current moving video/audio and exact first new generation |
| S-12 | Media3 PreloadManager integration where compatible | High | Inspect current custom factories and direct/archive paths, compare benefit vs duplication; reuse existing owner rather than instantiate redundant player |
| S-13 | Parallel manifest, audio, video and caption preparation | Critical | Independent bounded tasks, preserve selected programme/CC and sync; defer only optional work that needn't gate first picture |
| S-14 | Per-feed network prioritization | High | Prioritize next useful aligned group and main/audio dependencies; compare source-order vs measured slow-source-first, prevent starvation |
| S-15 | Adaptive buffering based on actual network performance | Critical | Use real throughput/RTT/segment cadence, maintain useful buffer with bounded memory; never lower manually fixed quality silently |
| S-16 | Preserve existing moving video during layout transitions | Critical | No decoder/network restart for layout-only changes; old scene stays valid until actual new scene; distinguish visual continuity and replacement latency |
| S-17 | Avoid redundant startup verification while preserving safety | Critical | Reuse exact certified init/media/geometry identities; no skip of required proof on different bytes, DRM or ownership epoch |
| S-18 | Network recovery without unnecessary playback restart | Critical | Bounded retries, route recovery, cancel stale requests, keep healthy owners; classify auth vs network vs unsupported |
| S-19 | Memory and graphics resource reuse | High | Retire old graphics/codec/native buffers; map/tower independent workload cost, stable PSS/endurance and TV low-RAM budget |
| S-20 | Millisecond-level startup and physical presentation measurements | Critical | Input timestamp -> source -> network -> proof -> install -> actual first NEW moving picture, physical presentation and separate codec readiness |
| S-21 | Optimize buffered and unbuffered seeking | Critical | Exact seek target and clock, cached/uncached separate, 1/4/8 feeds and audio/CC |
| S-22 | Mobile and low-RAM Android TV optimization | Critical | Device-specific tuning, independent defaults, no assumption phone capacity applies to TV |
| S-23 | Preserve negotiated DRM ownership where compatible | Critical | Legitimate authenticated DRM only, reuse when platform/entitlement permits, no bypass/keys extraction or weakened verification |
| S-24 | Production testing under poor and unstable networks | Critical | Matched controlled and naturally degraded networks, actual authorization, throughput/loss/recovery/stall outcomes, no synthetic-only acceptance |

Some or many items have existing partial/complete implementations in Architecture G and Plan R. Reconcile each with current source; specify reuse, extension, replacement only where necessary. Do not automatically install all 24 optimizations or assign fictional expected gains. Rank by critical path evidence, expected benefit and complexity.

### Original performance targets (milliseconds; not achieved or guaranteed)

| Operation | Proposed target |
|---|---:|
| Layout-only change | 16–50 ms |
| Track map/tower enable or disable | 16–100 ms |
| Buffered resume | 50–150 ms |
| Buffered seek | 100–250 ms |
| Preloaded single-feed startup | 100–300 ms |
| Preloaded four-feed startup | 200–500 ms |
| Preloaded eight-feed startup | 300–800 ms |
| Preprepared feed addition/replacement | 200–500 ms |
| Unbuffered seek on good network | 300–1000 ms |
| Completely cold startup on good network | 800–2000 ms |
| Decoder frame drops | 0 target |
| Driver movement | Stable 50–60 FPS where supported |
| Visible spinner for prepared transitions | None |

Qualify cold process/login launch, cold playback selection, warm session with new content, warm HTTP cold media, fully prepared startup, same-replay restart, new feed, multiple feed changes, seek, pause/resume, layout-only, quality changes and cast separately. Cold start on poor network has a physics-dependent lower bound; explicitly measure both uninterrupted prior picture and first correct new picture. Record p50/p95/p99 only with sufficient repeated samples; single-run startup values are observations. Do not use cached old picture or delayed input registration to meet metric. Define device refresh and display layer evidence before reporting physical FPS.



## 9. Revised authoritative S-01–S-38 scope (original IDs retained)
P0 confirmed critical path/correctness; P1 high-value; P2 conditional proof. No duplicate pipelines.
| ID | Requirement and implementation direction | Priority | Acceptance / gate |
|---|---|---|---|
| S-01 | Extend existing Reqwest compatible pools; isolate auth, origin, network; retire stale owners | P1 | Actual reused sessions, reduced handshakes without stale credentials |
| S-02 | Intelligent protocol selection; separate strict profile vs adaptive production, ALPN and bounded fallback | P1 | Matched repeated results and real negotiation before promotion |
| S-03 | Bounded DNS/TLS/QUIC prewarm authorized origins; cancel on route change | P1 | Reduced cold RTT and no speculative starvation |
| S-04 | Authorized manifest/init prefetch on likely event, exact TTL/auth scope | P0 | Useful metadata prepared before selection, no forbidden cache |
| S-05 | Predict likely feeds/playhead/presets; cancellable budgeted preparation | P0 | Prepared transitions hit target, bounded waste |
| S-06 | Resolve native progressive declines, prove real prefix overlap | P1 | Nonzero network prefix exact proofs and actual overlap, no unsafe parser |
| S-07 | Independently validated partial output only at legal aligned random access | P2 | Earlier useful publication with exact timing/DRM proof or safe fallback |
| S-08 | Extend native fragment leases to Media3, remove unnecessary intermediates | P1 | Measured copies reduced, no orphan lease |
| S-09 | Count/trim JNI and Kotlin/Rust packet copies | P1 | Allocations/copies reduced, exact content preserved |
| S-10 | Compatible persistent native engine and arena ownership | P1 | No stale output or excess overlapping capacities |
| S-11 | Reuse compatible decoder/player, no second decoder | P0 | Actual correct first new frame; ownership invariant |
| S-12 | Media3 PreloadManager compatible direct routes, no duplicate archive prefetch | P1 | Measured improvement, shared allocator/owner, no extra decoder |
| S-13 | Concurrent manifest/video/audio/caption preparation; optional work not gating | P0 | Critical path reduced, selected programme and captions preserved |
| S-14 | Deadline-aware per-feed priorities, no starvation | P0 | Reduced slowest aligned group time |
| S-15 | Adaptive buffer based on throughput/RTT/consumption/pressure | P1 | Fewer stalls, bounded memory, fixed quality retained |
| S-16 | Preserve old moving scene, cosmetic changes never restart | P0 | No avoidable freeze and exact replacement presentation |
| S-17 | Reuse exact certified verification where identity matches | P1 | Independent proof retained, no cross-epoch misuse |
| S-18 | Bounded network recovery without full unnecessary restart | P0 | Route switch/retry recovers correct generation |
| S-19 | Graphics/native/Java resource reuse and retirement | P0 | Less transient PSS and owner churn |
| S-20 | Input→prepare→install→first correct physical presentation, old-frame continuity | P0 | Distinct timestamps, generation/PTS/layer correlation; unsupported physical N/A |
| S-21 | Cached and uncached seek separately, cancel obsolete work | P0 | Exact target visible, 100–250 ms buffered target |
| S-22 | Independent mobile/low-RAM TV budgets and tuning | P0 | Physical mobile/TV qualification, no unsafe forced concurrency |
| S-23 | Preserve legitimate Widevine/entitlement/session ownership | P0 | Protected replay/live, no bypass or weakened security |
| S-24 | Real production poor/unstable network testing | P0 | Actual latency/recovery/stalls under matched conditions |
| S-25 | Two-phase prepared handoff: AppState, ArchiveCompositionStartup, ArchivePreparedHandoff, HevcArchiveVodSession; pre-acquire exact validated lease before freeze; revalidate authoritative clock; bounded retry/rollback | P0 | Zero network fetching after intentional freeze; cached frozen p95 ≤20 ms; prepared 250–500 ms; zero extra decoder/wrong readiness |
| S-26 | FeedPlayer/HevcArchiveVodSession/Media3 scheduler: investigate source preparation, manifest availability, allocator/player dispatch; remove demonstrated avoidable gap | P0 | Prepared host→fragment consumption p95 <100 ms where feasible, no forced unsafe buffer reduction |
| S-27 | Incremental feed/quality replacement, retain unchanged exact media and init; rebuild output only as needed | P0 | Prepared add/replace 200–500 ms, 8-feed quality 300–800 ms, exact quality |
| S-28 | Bounded negative capability cache for range, exact 206/strong ETag/extent; safe complete fallback | P1 | Valid assemblies + net improvement or disable unsupported path |
| S-29 | Upgrade PlanR benchmark: actual intent timestamp, prepare, last moving old frame, first new codec/presented frame, freeze/spinner, separate pause/resume, strict seek/owner generation, event timestamps vs polling | P0 | No pause dwell counted as resume, no stale frame success; physical qualification only with independent evidence |
| S-30 | Deadline/throughput-aware 4/8 network worker admission | P0 | Eliminate ~968 ms queue median when capacity allows; low RAM limits |
| S-31 | SurfaceTexture/BufferQueue/GLES frame pacing and fences, EGL damage/Android pacing where compatible | P0 | ≥95% on-time app presentation matched normal workload; no video regression |
| S-32 | Remove main-thread navigation/lazy-layout/text stalls, offload safe prep | P0 | No watchdog stalls or app-attributable UI freezes ≥700 ms |
| S-33 | Demand-driven HUD clock; motion interpolation; cached track; changed rows only; animation-only frame cadence; stop hidden/paused work | P0 | ≥25% reduction incremental overlay CPU under matched conditions with identical visual quality |
| S-34 | Cache eligibility/hits separate for metadata/init/source/composed/cert/lease; no weakening TTL/auth | P1 | Real useful hits in eligible repeat requests; explain misses |
| S-35 | Arena/allocator/retired fragment/surface/texture/parked-player/JNI lifetime | P0 | ≥15% initial matched eight-feed PSS reduction goal; stable endurance, idle graphics near baseline; no orphan owner |
| S-36 | Coordinate native/network/speculation/buffer admission with playback first | P0 | Avoid backpressure/starvation; bounded foreground priority |
| S-37 | Source alignment, representation/random-access/partial/range capability model | P1 | Only independently valid paths; safe fallback |
| S-38 | Cross-device/feature regression: live/replay, DRM, direct/multi, single/multi-decoder, captions, commentary, layouts, overlays, cast, TV DPAD | P0 | Physical phone and TV separately, no feature loss |

## 10. Targets and qualification
All targets proposed, not achieved/guaranteed: cosmetic layout 16–50 ms, overlay toggle 16–100, buffered resume 50–150, buffered seek 100–250, preloaded 1/4/8 start 100–300/200–500/300–800, prepared add/replace/4-feed quality 200–500, 8-feed quality 300–800, good-network unbuffered seek 300–1000, cold start 800–2000, zero network fetch during intentional freeze, zero decoder drops target, stable 50–60 map FPS where supported, no spinner for prepared transition. Compare actual first correct moving new frame and old-frame continuity separately. Physical first-frame metrics are not interchangeable with callback. 4-feed creation median 3939→500 (87.3% gap); 8-feed median 6617→800 (87.9%); worst 13909→800 (94.2%); replacement 6013→500 (91.7%); 4-quality 3858→500 (87.0%); 8-quality 11744→800 (93.2%). Unmatched preparedness, not predicted gains.
Production benchmark 1x, 1/4/8 feeds, all four overlay configurations; cold process/login, cold selection, warm process, warm transport/cold media, fully prepared, resume/seek cached vs uncached, single/multi feed change, quality, layout, network recovery, endurance, protected live/replay, cast. Real authorized content, same quality/layout/route/refresh/brightness/thermal, repeated interleaved observations; at least 20 exploratory repetitions, larger sample for percentile qualification, no p99 from handful. Poor network scenarios 100+/50/25/10/5 Mbps, RTT 30/100/250 ms, loss 1/3%, interruptions and Wi-Fi/cellular switches, throughput fluctuation, unavailable protocol. Distinguish sufficient throughput vs unsustainable fixed-quality workload. Metrics latency, actual presentation, CPU/PSS/graphics/native/Java, energy if available, temp, bytes/waste, buffer/decoder, exact quality. Keep phone and TV separate. No synthetic-only acceptance.

## 11. Implementation priority and consolidation
1. Critical playback path: S-20, S-25, S-26, S-29 (approved first). Truthful measurement, prevent premature freeze, address post-install delay.
2. Prepare before request: S-04, S-05, S-11, S-13, S-16, S-17, S-21, S-27, S-34.
3. Network delivery/recovery: S-01, S-02, S-03, S-14, S-15, S-18, S-28, S-30, S-36.
4. Native/resource efficiency: S-06, S-07, S-08, S-09, S-10, S-12, S-19, S-35, S-37.
5. Renderer/device: S-22, S-31, S-32, S-33.
6. Qualification: S-23, S-24, S-38 plus remaining RF/R acceptance.
Internal dependency groups, not six independent builds. Consolidated coding within approved scope; no duplicate implementations. CI correctness before APK, reuse only exact compatible green evidence, retry only failed/dependent jobs, under 15 minutes where feasible without skipping safety gates, no automatic dispatch. Standard provisional; Rust compositor retained; strict native H1/H2 optimize/qualify, H3 resolve and prove actual h3, source order comparator, full verification correctness, progressive conditional, range conditional, prefetch/reuse retain and improve, GLES+HWUI harden, independent TV policy.
## 12. Limits and status
No physical first-new-frame proof, standard wire protocol unknown, exact H3/progressive causes unresolved, Perfetto scheduler/GPU/fence incomplete, no controlled TV/cast/protected-live/poor-network comparison, energy unavailable, targeted not exhaustive repo audit. Later RF changes not tested in 1118. No implementation or performance claim from writing this plan. All 38 retained; only first four authorized to start.
