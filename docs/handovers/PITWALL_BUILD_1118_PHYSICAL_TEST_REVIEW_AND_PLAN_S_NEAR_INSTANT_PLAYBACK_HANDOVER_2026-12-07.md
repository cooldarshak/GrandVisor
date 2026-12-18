# New-chat handover: Build 1118 physical evidence, remaining tests, and Plan S near-instant playback

**Date:** 2026-12-07 (IST)  
**Repository:** cooldarshak/the predecessor project  
**Branch:** feature/architecture-g-rust-stitching  
**Installed/tested APK:** Build 1118, the predecessor project 1.0.2236, source 813f5828c09483cc5becec56d1a97e17a6fb4dc0  
**Latest application-code commit at handover:** 1ea0c9d66fae25f1622daced328af7a4dd1d1e9b  
**Purpose:** Analyze the user's additional real-device test attachments, reconcile all physical evidence, show detailed results, and then revise, append and expand Plan S. This handover is not authorization to implement Plan S or trigger another build.

## 1. Prompt to the new chat (authoritative instructions)

Read this entire handover and continue on the existing repository and branch. Darshak will attach additional logs and JSON reports, potentially compressed logs, system traces, renderer benchmarks, scenario matrices, other playback profiles or phone/TV tests. First inspect and analyze every supplied attachment, correlate it with the previously analyzed Build 1118 evidence below and with the actual source revision that produced it. Investigate all anomalies and code paths, identify genuine defects and distinguish them from unsupported experiments, incomplete evidence, infrastructure problems, network variability, and benchmark/reporting defects.

Show the user the findings and results in detail BEFORE revising Plan S. Produce device-specific and workload-specific result tables, conclusions in plain English, quantified performance, root causes supported by evidence, and remaining blockers. Review the latest source and existing Plan R/RF corrections; do not repeat work or introduce parallel implementations. Then update/modify/append/expand the complete Plan S below, retaining its original objective and coverage. Include additional worthwhile optimizations exposed by the new logs and research, rank by expected benefit/risk/evidence, specify precise implementation and measurable acceptance for each item, and show a clear gap analysis between current code and proposed changes.

Do not automatically start coding Plan S, change production defaults, dispatch another APK or start a synthetic performance campaign merely because this handover exists. The user's immediate request is investigation, results, then an updated plan. Obtain explicit approval for the implementation batch after presenting the revised plan. If the next user message explicitly authorizes coding corrections, honor that scope, consolidate the work, and keep verified and unverified status distinct. No unnecessary builds while the remaining physical tests on 1118 are still being gathered.

Never fabricate missing stages, metrics, citations, file access, test results, or percentages. Use actual source and actual logs. A green build is not proof of physical performance; additional logging is not itself a playback fix. State exactly what is known, what is inferred, and what remains unresolved. Do not ask the user to repeat information already available; if an essential original attachment is genuinely unavailable, identify it and proceed with the evidence at hand. Avoid stopping after an arbitrary small fraction of the analysis. The user wants a complete consolidated investigation, not a sequence of repetitive partial audits.

## 2. Preserve the exact user question that initiated Plan S

> Shouldnt http 1.1, 2, 3 be better than standard? And infact should nt be rust http 1.1, 2, 3 and other things we tested be better than standard? Also still numbers are not in milliseconds, I would take example of netflix, youtube here who are poineers in this. Even in bad network they can do playback plus make composed view combining multi video into single instant even f1 tv does it instant without lag or spinner spining

Interpretation: the user wants substantive end-to-end improvements, not just successful protocol negotiation or incremental diagnostics. Compare with the experience of Netflix, YouTube, YouTube TV and official F1 TV, including degraded-network behavior, multiview creation, initial playback, buffered/unbuffered seeks, feed additions/replacements and every kind of startup. The target is near-instant visible moving video, not merely a READY callback, a quicker API request or a static placeholder. The user expects Rust and newer protocols to justify their complexity with actual performance benefits. They do not want unnecessary work that delays APK availability.

### Prior answer and reasoning to carry forward

- Experimental alternatives intended as optimizations should demonstrate a worthwhile advantage over Standard before promotion. Not every Plan R profile is an optimization: FULL_RUST_PROOF intentionally performs differential verification, NO_PREFETCH and NO_REUSE remove optimizations, NO_EARLY_INSPECTION is an ablation, SOURCE_ORDER is a scheduling comparator, RANGE_2/RANGE_4 are conditional experiments. These need not beat Standard.
- STANDARD is an existing transport/composition configuration, not an HTTP version. Its actual protocol was unknown in these reports; determine the real production factory, negotiated protocol, connection reuse and request ownership before claiming a protocol comparison. A forced HTTP version and different HTTP library also change pooling, handshake and retry behavior.
- HTTP/1.1 can be competitive with warm independent connections. HTTP/2 multiplexes requests over fewer connections but TCP loss may block streams sharing a connection. HTTP/3/QUIC reduces transport-level cross-stream blocking and can improve connection establishment/resumption and recovery on suitable networks; it is not unconditionally faster, and requires server/CDN and network support. Rust can reduce copies and native processing overhead but does not make network RTT or bandwidth inherently better.
- Build 1118's Standard restart was 4264 ms; Rust HTTP/2 8362 ms (about 96% longer). This is one run of the end-to-end restart, not an isolated benchmark of HTTP/2, nor statistically qualified proof of a permanent winner. On earlier 1110, HTTP/2 startup was 3208 ms versus Standard 4596 ms, demonstrating why single observations cannot establish universal superiority.
- The startup critical path includes discovery, authorization, playlist/init retrieval, media fetch, inspection, differential/bitstream validation, composition, player/codec preparation and actual presentation. Merely optimizing network transfer cannot remove the other dependencies. Audit actual overlap rather than assuming every stage is serial.
- The proposed direction is prepare authorized likely-next media ahead of selection, keep useful connections warm, parallelize independent work, reuse verified exact metadata and bounded native resources, overlap downloads and native stitching, and publish only independently validated playable media to one decoder. Keep the old video moving during compatible transitions until new output is actually ready; no fake new-feed success from an old picture.
- Keep Architecture G, production Rust, single decoder default and GLES + HWUI; no architectural reset. Standard is the provisional best observed configuration for the particular 1118 run, not the permanent winner. No further application code was changed by the Plan S discussion itself.

## 3. Research context from the prior Plan S discussion

The previous response described these industry approaches. Treat them as research leads and prior conclusions, not as independently reproduced facts in this handover. Original chat citation references are not portable bibliographic URLs; re-open authoritative publications if the new chat makes detailed claims or expands the plan. Do not invent proprietary implementation details or claim that the official app always starts instantly.

| Reference product | Prior discussion | Relevant application to Pitwall |
|---|---|---|
| Netflix | Browsing-time manifest/license preparation, adaptive streaming, CDN and startup optimization | Anticipate likely play requests, prepare authorized metadata and normal DRM work, overlap independent steps |
| YouTube | QUIC/HTTP3, connection reuse and adaptive buffering | Measure real ALPN/protocol, persistent pools, loss and congestion handling, avoid unnecessary recovery |
| YouTube TV | Server-side multiview composition described publicly | Useful experience benchmark but unavailable server infrastructure; do not assume we can replicate backend composition locally or redistribute protected streams |
| Meta/Instagram/Facebook | Android Media3 PreloadManager adoption and preloading | Evaluate compatible preload paths, especially direct feed playback; do not add a second video decoder or duplicate custom archive prefetch |
| F1 TV / AWS | Prior response cited public AWS discussion of synchronized source encoding and client-side HEVC tile bitstream rewriting/merging | Closest relevant architectural reference; inspect actual packaging, synchronization, random-access alignment, verified tile compatibility and how startup can avoid redundant work |
| Apple LL-HLS/CMAF | Partial segments and preload hints | Use only when actually advertised/available and authorized; investigate partial delivery without assuming the F1 CDN provides it |

Reverify official sources, current Android Media3 APIs and QUIC library behavior using current public documentation. Useful official entry points: https://developer.android.com/media/media3/exoplayer/preloading-media/preloadmanager ; https://developer.apple.com/documentation/http-live-streaming ; https://netflixtechblog.com/ ; https://blog.youtube/ ; https://aws.amazon.com/blogs/media/ ; https://developer.android.com/games/sdk/frame-pacing/ . These are research entry points, not citations proving every table claim. Find the exact F1/AWS article, Google QUIC/YouTube performance publication and Meta Media3 case study. Distinguish measured results from vendor claims and our inference. Previous research about Maglev is in Plan R; do not copy GPL code into the app.

Practical limitation: Netflix/YouTube/F1 control media packaging, CDN and server infrastructure. We consume authorized F1 TV offers; cannot alter its origin encoder, manufacture independent partial segments, assume supported HTTP3, skip required decryption/verification, or guarantee sub-second fresh downloads on insufficient bandwidth. At aggregate input bitrate B Mbps, a complete D-second group needs roughly B*D/8 MB before overhead; if all that data is on the critical path, throughput alone imposes a startup floor. Preloading, valid partial media, reuse and smaller *authorized* startup renditions under AUTO policy can change the critical path. Never silently lower manually requested feed quality. Avoid blank screen/spinner by useful preparation and retaining valid playing owners, not concealing failures.

## 4. Repository, builds and exact-source provenance

- Installed 1118 source: 813f5828c09483cc5becec56d1a97e17a6fb4dc0; workflow run prior repository actions/runs/47753112339 .
- Latest app change: prior repository commit/1ea0c9d66fae25f1622daced328af7a4dd1d1e9b ; tree d476f2fe5d94de34b2cff2e5f5b4f8a24008847f. 17 files changed, 47/47 relevant host source-wiring checks passed on hash-verified source. Full Android compile, actual lint, JVM tests and physical verification of this commit were NOT executed. No new APK dispatched. This Markdown handover is a docs-only descendant; check real HEAD before editing.
- 1114 (47734334012): 19/20 G0 workers green, TV worker hung in emulator cleanup after successful tests; cancelled. Repair commit 7721deb9220023e9e3f36754618433eaca4d83a0 replaced G0 emulator lifecycle with bounded process group cleanup and repaired native response ownership/cancellation/recovery. Do not misinterpret infrastructure hangs as app faults.
- 17efbef88f22e45381a93cdc3059ef85397cdf7c and 12f3d9c69b24bf7462ad85306f5a318e76deb480: RF-04/07/08/09 resource and renderer optimization, discussed below.
- 1115 (47748884067): five host assertions failed (521 tests); fixed in da1e7a13bc6a81324ca2fc17dd1bae8d319aeea1.
- 1116 (47750193743): four stale mock instrumentation footer failures (12 versus 13); corrected in b38fb3305a4de005e7889863adc991657029cafa. 27 relevant tests actually passed.
- 1117 (47751087273): host/native/browser passed, Kotlin compilation and instrumentation compilation succeeded, single reported lint error SuspiciousIndentation in PlanRProductionBenchmark.kt. Whitespace-only correction and regression in 813f5828c09483cc5becec56d1a97e17a6fb4dc0, leading to 1118.
- 1118: compilation, lint, native and critical correctness passed; G0 worker tv31-lowram-g0releaseperf-w03 initially failed to boot within 15 minutes. Only failed jobs and dependent gates were retried; user subsequently obtained and physically tested the APK. Do not assume all CI jobs or final artifact provenance from prior summaries: verify actual run and artifact metadata if needed.
- Previous detailed handover: docs/handovers/PITWALL_BUILD_1114_CONSOLIDATED_RF_AND_ALL_PLAN_R_PROFILES_HANDOVER_2026-12-07.md.
- Authoritative ledger: docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md (large; read relevant sections rather than dumping everything) and docs/PITWALL_PLAN_R_ACCEPTANCE_2026-12-06.md (latest dated appendices). Plan S below is proposed, not yet an approved implementation ledger.

## 5. Previously analyzed Build 1118 physical tests (do not redo blindly)

Nine JSON checkpoints plus first rotated device log (18,728 lines, around 5 MiB), run 425592398, source 813f5828c09483cc5becec56d1a97e17a6fb4dc0. The first log capture ID was 25839-425555569, segment 1, 2026-12-07T05:42:55.748644Z. Checkpoints have name pattern pitwall-plan-r-425592398-stage-N.json. Do not assume exact filenames or full attachment availability: these numbers are prior analysis, not a newly reproduced parse. Use subsequent uploads to recover missing evidence and correct any earlier analysis if warranted. The previous review recovered stages 4–7 from log stage records. Stages 8 and 9 were missing. 12 complete measured playback windows and 1 failed profile out of 15; no final aggregate was supplied in that batch.

Workload: Samsung Galaxy S22 Ultra SM-S908E, Android 16 API 36, 120 Hz display reported, local authorized replay content 1000010453, four feeds (channel-1025 main 1080p audible; channel-1009, -1016, -1011 each 540p), FEATURED layout, TRACK map and tower on, J-MOB-03 GLES + HWUI, one composed HEVC decoder 1920x2176, anchor 3600000 ms, 1x, 60000 ms steady measurement each. CLEAR_FINITE route. Same user selected feed quality preserved. No casting result included. Distinguish startup-to-codec callback from real physical first moving picture.

| Stage | Profile | Restart to codec (ms) | Seek ready (ms, rounded) | Mean PSS MiB | Result |
|---:|---|---:|---:|---:|---|
| 1 | STANDARD | 4264 | 2260 | 551.6 | Measured; actual transport unknown |
| 2 | HTTP1 | 6348 | 2310 | 562.7 | Steady HTTP/1.1 verified; startup unqualified |
| 3 | HTTP2 | 8868 | 2680 | 580.4 | Steady h2 verified; startup unqualified |
| 4 | HTTP3 | 6805 | 2570 | 590.2 | Cronet negotiated h2, no h3 |
| 5 | RUST_HTTP1 | 8330 | 2720 | 596.3 | Steady HTTP/1.1 verified |
| 6 | RUST_HTTP2 | 8362 | 1830 | 610.6 | Steady h2 verified |
| 7 | RUST_HTTP3 | FAILED | N/A | N/A | Strict native transport startup failure, existing scene retained |
| 8 | NO_PREFETCH | Unknown | Unknown | Unknown | Missing evidence |
| 9 | NO_REUSE | Unknown | Unknown | Unknown | Missing evidence |
| 10 | SOURCE_ORDER | 4648 | 1680 | 629.7 | Measured |
| 11 | FULL_RUST_PROOF | 6458 | 2090 | 646.5 | 16 exact proofs |
| 12 | PROGRESSIVE_NATIVE | 6572 | 2280 | 647.3 | Zero progressive proofs |
| 13 | RANGE_2 | 6549 | 2530 | 646.5 | 8 declines; 0 assemblies |
| 14 | RANGE_4 | 27980 | 3410 | 666.7 | 19 declines; 0 assemblies; cellular confound |
| 15 | NO_EARLY_INSPECTION | 10530 | 7590 | 660.5 | Cellular confound |

Prior conclusion: Standard fastest observed restart; SOURCE_ORDER promising seek/restart but no statistically reliable winner. Rust HTTP1 and HTTP2 genuinely transferred data with the requested protocol during steady windows; they no longer show the earlier 1110 universal startup failure. HTTP3 in either implementation is NOT proven. Do not replace Standard based on protocol marketing or this single comparison.

| Profile | Matched completed requests in steady completion delta | Failed steady completion delta |
|---|---:|---:|
| HTTP1 | 85 | 0 |
| HTTP2 | 87 | 0 |
| HTTP3 | 0 (actual h2) | 0 |
| RUST_HTTP1 | 93 | 0 |
| RUST_HTTP2 | 90 | 0 |
| RUST_HTTP3 | No measured steady window | N/A |

Important accounting: steadyNetwork in old report is cumulative THROUGH steady, not steady-only; use startupToSteadyCompletionDelta or exact boundary subtraction. Requests opened in startup can finish in steady; do not subtract percentile values to manufacture steady p95. Raw full transfer and first-byte arrays may permit slicing by completion order if proven. Startup failures/partials can arise from normal cancellation, preflight or actual network failure; correlate exact owner and exception. For STANDARD, total opened/closed 148, complete 138, partial 9, failed 1, bytes 142432647; startup complete 45, steady completions 93; transfer p50/p95/p99 591/2294/2645 ms, first-byte p50 76 ms. HTTP1 total opened/closed 128, complete 124, partial 2, failed 2, bytes 126533626; transfer p50/p95/p99 706/2121/3092 ms, first-byte p50 103 ms; startup 39 completed, steady 85. Both full observed windows had about 3000 decoder output buffers, zero decoder drops; all 12 completed windows had zero incremental drops, approximately 50 decoder outputs/s. This is not physical presentation FPS.

Additional findings:
- Strict Rust HTTP3 hit native transport unavailable, recovery admission timeout and native timeout. Old scene retained; new generation not installed. Real cause unknown (QUIC reachability, CDN, network, client or configuration). Preserve actual protocol requirement; don't count h2 as h3 or replace safe TLS verification.
- FULL_RUST_PROOF 1 startup +15 steady exact proofs. One startup fallback labelled USER_DISABLED was actually intentional retained-old-scene JVM preflight. No evidence user disabled Rust. Progressive trial had zero qualifying network prefix/complete progressive proofs; new instrumentation does not make it work.
- RANGE_4 had 13 failed startup requests, four native worker backpressure events and 610 ms buffering according to prior review. Network moved from Wi-Fi to cellular around last stages; not a fair same-network performance comparison. Range assembly requires valid 206, exact Content-Range, same URI and strong ETag, bounded extent, same identity and clear media. Do not remove these checks to get a green result.
- Mean PSS 551.6 -> 666.7 MiB (20.9% increase), peak 710.1 MiB. Graphics mean PSS 246.7 -> 331.5 MiB. CPU 1.61–1.76 core-equivalents. Battery temp 35.8 -> 38.4 C; thermal light -> moderate. Energy counter unavailable; GPU utilization not independently measured. Treat rising PSS as resource accumulation concern, not proven leak. Separate process PSS from external codec/GPU, native arenas, Java heap, and visible dma-buf descriptors; never sum overlapping capacities.
- Map swap work 49–53 Hz; map submission mean 0.62–0.89 ms. Slow application-window frames approximately 29–33%; 643 BufferQueue refusals, not 643 confirmed physical frozen frames. Roughly 3000 omitted overlay samples/window due to 32-identity diagnostic cap. No map-only or tower-only control in this profile series, no causal attribution of full resource use to map from it alone.
- 1110 previous matrix provides contextual comparison (not matched 1118): at 1 feed CPU core-percent both/map/tower/neither 147.9/137.4/76.2/73.5; at 4 feeds 168.9/159.9/126.3/111.3; at 8 feeds 189.6/181.2/153.2/137.5. Refresh and thermal differed, so don't treat as causal proof or measured gain. Prior trace severe app-window jank was not decoder dropped-frame percentage. See earlier handover for matrix PSS, timing and trace provenance.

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

## 8. Instructions for analyzing the next uploads

1. Inventory files by filename, type, capture ID, segment, PID, source SHA, build, device, UTC/uptime, workload, trial/scene generation and capture interval. Match all reports to exact APK source, not current HEAD. Deduplicate rotated context and repeated checkpoints. Detect truncated files, missing stages, aborted runs and overwritten duplicate artifacts. Treat new logs from 1118 and reports from other builds as different evidence.
2. Parse JSON structurally and full raw logs; identify errors, stalls, retries, codec/Surface lifecycle, transport actual protocols, memory and frame pacing. If trace supplied, use actual Perfetto schema/trace processor when available, report exact track/layer/window attribution and limitations. Do not substitute app-window timing for video-layer or panel display. Avoid sending signed media URLs or tokens into external searches; redact credentials in notes.
3. Produce a 15-profile results table per relevant workload: exact restart ms, startup substage timings, seek/resume ms, steady advanced/duration, rendered/dropped counts, buffer episodes/duration, actual protocol and matched bytes/requests, startup/steady failures, native admission/proofs, progressive evidence, range outcomes, network type/validity, CPU/PSS/graphics, energy/temperature, comparison and confidence. Recover missing 8/9 only from actual evidence. Recompute prior summary if new files contradict it. Differentiate actual operation, qualification and comparison result.
4. Investigate realistic startup dependency graph using timestamps and generation ownership: UI intent, existing retained owner, PLAY/API/entitlement, manifest/master/child discovery, init, DRM license if applicable, first source byte, first complete aligned picture/group, reference work, native admission/worker wait, copy/validation, publication, decoder prepare/release, first decoded buffer and first physical new frame. Show total elapsed and overlap; don't sum parallel durations. Find the longest avoidable dependency. Compare existing optimized Standard vs forced protocols and Rust variants; establish actual Standard negotiated transport first.
5. For transport: examine DNS, socket/TLS/QUIC handshake, pool reuse, CDN same-origin/redirect, authenticated response behavior, request fan-out, bytes and range headers, timeout/retry/recovery admission, throughput vs media bitrate, cancellations and error classifications. Distinguish QUIC provider ready from actual h3. No fallback masquerading as h3; retain normal secure fallback policy for production when approved.
6. For composition: correlate every finite/rolling/protected route, exact source timing/geometry/quality, native fragment proof, progressive first useful picture vs download completion, actual output publication, worker pressure and fallback. Full verification must be separate from normal cost. If no actual prefix evidence, inspect real declared extent, trailing box shape, init/rate geometry, progressive admission/ownership. Do not assume original sequence 647 rejection had a specific cause. No unsafe parser relaxation.
7. For resources: compare only matched 1/4/8-feed map-only, tower-only, both, neither at same renderer, quality, playback clock, refresh, brightness, network and temperature. Report CPU core-equivalents, process PSS/graphics/native/Java breakdown, peak/steady/end-after-release, buffer owner lifetime, GL raster/geometry/upload metrics, worker queues, GC, frame deadlines and diagnostic overhead. Separate retained caches from leak; use repeated transitions and post-release observations. Battery energy unavailable -> N/A, device-wide battery current/power not app attribution. Do not discard otherwise useful playback logs just because brightness/network changed; qualify each metric separately.
8. For TV/cast: preserve separate phone/TV decisions. Check software DRM, RAM, thermal, renderer, DPAD, real device first frame and moving map/tower. Cast pending unless attached evidence actually proves it, distinguish Google Cast/Pitwall Cast and baked receiver. Do not infer from phone.
9. Show key findings and ranked root causes before expanding Plan S. Use clear confirmed/likely/unresolved terminology, specific evidence and source references, actionable fixes vs needed tests. Include matched tables and explain why each profile did or didn't help. Do not use missing evidence as a reason to restart the entire plan.
10. Revise Plan S in place conceptually, preserve S-01 through S-24, add new IDs for distinct work as needed (e.g. S-25 onward), and identify existing work that can be reused. Include exact files/components, dependencies, risks, memory/DRM/quality/ownership guardrails, phone vs TV tuning, measurable acceptance and stop/go criteria. Group into one later consolidated coding batch or justified dependency batches if user approves. Give an explicit status for each pre-existing RF and Plan R obligation relevant to the new evidence. Do not auto-dispatch CI or claim implementation completed from plan writing.

## 9. Existing architecture and non-negotiable requirements

User is a Lead Business Analyst and operates from phone, no PC. Explain results without assuming coding expertise; prefer exact numbers in ms and concise clear tables. No repeated invented completion percentages. No em dashes in user-facing prose. Preserve all app features: Android 12+, phone and TV; Rust production single-decoder default and multi-decoder capability; one composed HEVC stream -> one legitimate Widevine session/Media3 video decoder/output surface for single decoder; audio/commentary, captions, entitlement/login, exact selected quality, seeking, layouts and named presets, snap/free layout, map/tower resize/opacity/labels/callout geometry, TV DPAD, Google Cast and Pitwall Cast. Mobile J-MOB-03 GLES+HWUI default; TV configuration independent. TV TCL 55C655 low-RAM class, software DRM ON for its testing. Phone Galaxy S22 Ultra Android 16 observed. No DRM bypass, unsafe certificate trust, cross-origin auth leakage or prohibited protected-frame extraction. No new infrastructure dependency without rationale.

RF-01 cancellation/recovery; RF-02 native transport runtime; RF-03 immutable source ownership; RF-04 BufferQueue and compositor causality; RF-05 startup concurrency; RF-06 replacement owner retention and exact handoff; RF-07 map resource use; RF-08 combined tower/map; RF-09 native stitching rejection; RF-10 bounded exact authorized cache semantics; RF-11 progressive execution; RF-12 eight-feed seek and stale work; RF-13 report persistence/cancel; RF-14 EGL identifier retry/backoff; RF-15 thermal/power. Plan R R-01 through R-10W and frozen gates remain, see authoritative ledgers. In particular R01 actual presentation, R10E real native network publication, R10G owner retirement, R10R transitions, R10T paired cast, R10U preparation vs actual freeze. No closure just from CI.

## 10. Source navigation and workflow

Primary code under app/src/main/java/app/the predecessor project/:
- PlanRProductionProfile.kt, PlanRProductionBenchmark.kt, PlanRBenchmarkQualification.kt, PlanRMediaTransport.kt, NativePlanRMediaSource.kt, NativePlanRHttp.java, AppState.kt, FeedPlayer.kt, MediaOriginRecovery implementation, NetworkRetryBudget, relevant Media3 factory and preload/load control.
- tiled/F1ArchiveFeedCapture.kt, F1HlsFeedCapture.kt, F1DashFeedCapture.kt, HevcArchiveVodSession.kt, ArchiveCompositionStartup.kt, ArchiveNetworkParallelism.kt, ArchiveFetchBatch.kt, ArchiveAheadFetch.kt, ArchivePreparedHandoff.kt, ArchiveBufferPolicy.kt, FiniteArchiveMetadataReuse.kt, NativeClearArchiveBridge.kt, NativeClearArchiveJob.kt, ProgressiveNetworkCapture.kt, ProtectedProgressivePictureCache.kt, CmafHttpReader.kt, PlanRRangeReader.kt, SpeculativeMemoryAdmission.kt.
- HudMediaClock.kt, TrackMap.kt, MapDotMotion.kt, OverlayPositionSampler.kt, OverlayGlSprites.kt, OverlaySpriteRenderer.kt, OverlayRasterOwnership.kt, OverlayRetainedDrawing.kt, OverlayHudScheduler.kt, PlanROverlayEvidence.kt, Laptop.kt and TvTowerRow.kt (verify paths), PlanRWindowFrameAccumulator.kt, HudPresentationProbe.kt, scene/SingleDecoderSceneView.kt, SceneDecoderIngress.kt, SceneBufferQueueEvidence.kt, SceneFrameCadenceGate.kt; ProcessMemoryDiagnostic and DiagnosticLogs.kt.
- native/architecture-g/src/media_http.rs, atlas_job.rs, clear_atlas.rs, cmaf_input.rs, progressive_network.rs, engine.rs, jni_bridge.rs and related parser/HEVC/DRM proof modules.
- Relevant JVM/Android tests and scripts/test_pitwall_production_wiring.py, scripts/test_overlay_runtime_wiring.py, scripts/test_instrumentation_gate_collection.py, scripts/test_emulator_shards.py, scripts/emulator_shards.py, scripts/run_rendernode_instrumentation.sh. Existing GLES test inventory count 13 must match real tests and mock output; do not reintroduce stale counts.

Use GitHub tools directly or authorized Composio for exact repository reads, commits and CI. Check branch HEAD and tree, verify candidate blobs and tests, create consolidated commit with compare-and-set expected parent, never force push. Document evidence in existing ledgers for later actual app-code changes. For workflow, prefer exact-source APK testing and publication, reuse only compatible green artifacts, do not repeat unchanged heavy benchmark jobs. User wants personal testing APK promptly, strict under 15 min where possible, no infrastructure waits of 40–60 min, no unnecessary synthetic tests. Consider separating explicitly labeled personal-testing APK delivery from extended performance qualification, but do not unilaterally remove mandatory safety/correctness checks or mislabel unqualified release. If a worker fails, inspect logs and retry only failed/dependent work when appropriate. The last successful dispatch mode was plan-j-release with parallel test layout, android_emulator_proof_only=true (special mode publishes installable APK after gates), rust_feed_matrix_proof=true, rust_adaptive_proof=false, hud_deep_proof=false, host_proof_only=false, android_unit_proof_only=false, rust_research_tier=focused. Verify current workflow rather than assuming flags still valid. No new dispatch now.

## 11. Expected deliverable from new chat

A. Inventory and provenance of additional attachments and completeness.  
B. Detailed real results and comparisons in milliseconds with device/workload distinctions, including updated all-15 profile table and overlay/scenario findings when available.  
C. Root cause investigation tied to actual logs/code, including corrected earlier findings if warranted.  
D. Status of existing committed fixes and actual remaining RF/Plan R gaps.  
E. Revised complete Plan S, with all original 24 items plus evidence-backed additions, priorities, implementation locations, dependencies, quantitative acceptance, and constraints.  
F. Recommendation of what to implement, what to retain, what to avoid, and what cannot be decided from current evidence.  
G. Ask for explicit implementation approval only after delivering the requested results and revised plan, unless user already authorized that implementation in the new conversation. No APK until appropriate authorization and consolidated coding/test completion.

**End of handover.**
